package com.mediakit;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 实时流硬件解码器（H.264 / H.265 裸流，低延时），并内置解码延时统计。
 *
 * 与文件测试路径（原始 native-lib.so，同步 dequeue）不同：实时流的帧
 * 只来一次、不可重发、到达节奏不可控，因此采用异步回调 + 两队列会合模型，不做 pacing。
 *
 * 设计（提炼自 AsynH265MediaCodecPlayerOpt 的实测优化版）：
 * <ul>
 *   <li><b>异步回调</b>：{@link MediaCodec.Callback} 跑在 HandlerThread，codec 主动推
 *       可用的输入/输出 index，无同步 dequeue 轮询、无 pacing。</li>
 *   <li><b>两队列会合</b>：{@code pendingFrames}（待喂帧）与 {@code parkedInputIndices}
 *       （接住的空闲输入 index）在 {@link #lock} 下配对。没数据就把 index 接住，
 *       <b>绝不喂空帧</b>；数据来了有接住的 index 就立即喂。</li>
 *   <li><b>有界队列 + 保关键帧</b>：队列上限 {@link #MAX_QUEUE_SIZE}，超限丢最老的
 *       非关键帧，避免丢 VPS/SPS/PPS/IDR 导致参考链断裂长时间花屏。</li>
 *   <li><b>输出端超时丢帧</b>：帧龄 &gt; {@link #MAX_RENDER_AGE_US} 直接丢弃不上屏，
 *       给端到端延迟设上限，并防止 Surface 反压回灌。</li>
 *   <li><b>即时 release</b>：拿到输出立即 release，让输出 buffer 尽快回池，避免 stall。</li>
 *   <li><b>首关键帧门控</b>：首个关键帧到达前的帧全丢（否则 codec 缺参数集报错）。</li>
 * </ul>
 *
 * <b>延时统计</b>：PTS = 喂入时刻，出帧 cost = now - pts 即入→出解码延时。所有出帧
 * （含被判超时丢弃的帧）都记入 cost，跳过前 201 帧热身，按 20 分钟桶累积 bad/realBad，
 * {@link #getResult()} 产出与文件测试口径一致的 {@link Result}。
 *
 * 线程模型：{@link #sendFrame} 由网络/数据源线程调用；回调在 HandlerThread。
 * 二者通过 {@link #lock} 同步共享队列。
 */
public class LiveVideoDecoder {
    private static final String TAG = "LiveVideoDecoder";

    /** 队列仅用于吸收瞬时抖动，不当缓冲池。 */
    private static final int MAX_QUEUE_SIZE = 4;
    /** 帧龄超过该值（微秒）视为积压，直接丢弃。 */
    private static final long MAX_RENDER_AGE_US = 60_000;
    /** 输入 buffer 上限（4MB，容纳大 IDR）。 */
    /** 输入 buffer 下限（小分辨率也给足；实际按 w*h*3/2 与此取大者）。 */
    private static final int MIN_INPUT_SIZE = 4 * 1024 * 1024;

    private final boolean isHevc;
    private int width, height;
    private Surface surface;

    private MediaCodec codec;
    private HandlerThread handlerThread;
    private Handler handler;

    private volatile boolean alive = false;
    private boolean hasKeyFrame = false;
    private long basePtsUs = -1;

    /** 生命周期锁：串行化 start/stop，保护 codec。 */
    private final Object codecLock = new Object();
    /** 队列锁：保护 pendingFrames 与 parkedInputIndices 的会合（网络线程 vs 回调线程）。 */
    private final Object lock = new Object();

    private final ArrayDeque<byte[]> pendingFrames = new ArrayDeque<>();
    private final ArrayDeque<Integer> parkedInputIndices = new ArrayDeque<>();

    // ---- 延时统计 ----
    private int frameIntervalUs = 16666;     // 目标帧间隔，用于 realBad 判定（cost > 帧间隔）
    private boolean autoFinish = false;      // 出现 >10ms 坏帧即回调完成
    private Runnable onFinish;
    private long startTimeRelUs = 0;         // 分桶基准（相对时钟起点=0，与 nextPtsUs 同基准）
    private long frameCounter = 0;
    private final int[] badCount = new int[100];
    private final int[] realBadCount = new int[100];
    private final List<Integer> costList = new ArrayList<>();

    // ---- 轻量运行统计（滚动日志）----
    private static final boolean STAT_LOG = true;
    private static final long STAT_WINDOW_US = 1_000_000;
    private volatile int renderedFrameNum = 0;
    private long lastStatUs = -1, lastRenderUs = -1, sumIntervalUs = 0;
    private int statRendered = 0, statDropLate = 0, statStarve = 0;
    private long statCostSumUs = 0;      // 窗口内 cost 累计（算平均延时）
    private int statCostMaxUs = 0;       // 窗口内最大 cost
    private final AtomicInteger statDropQueue = new AtomicInteger();

    public LiveVideoDecoder(boolean isHevc, int width, int height) {
        this.isHevc = isHevc;
        this.width = width;
        this.height = height;
    }

    public void setSurface(Surface s) { this.surface = s; }

    /** 配置延时统计参数（用于复现文件测试口径）。start 前调用。 */
    public void setStatConfig(int frameIntervalUs, boolean autoFinish, Runnable onFinish) {
        this.frameIntervalUs = frameIntervalUs;
        this.autoFinish = autoFinish;
        this.onFinish = onFinish;
    }

    // ========================================================================
    //  生命周期
    // ========================================================================
    public boolean start() {
        synchronized (codecLock) {
            if (codec != null) return true;
            if (surface == null || !surface.isValid()) {
                Log.e(TAG, "start: surface invalid");
                return false;
            }
            try {
                String mime = isHevc ? MediaFormat.MIMETYPE_VIDEO_HEVC
                                     : MediaFormat.MIMETYPE_VIDEO_AVC;
                codec = MediaCodec.createDecoderByType(mime);
                MediaFormat fmt = MediaFormat.createVideoFormat(mime, width, height);
                fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(width * height * 3 / 2, MIN_INPUT_SIZE));

                // 低延时 / 全速调度
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);            // 实时优先级
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 960);    // 全速解，别限频
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);     // 不为重排序缓存
                }
                // 部分 SoC 只认厂商私有键，按机型实测放开：
                // fmt.setInteger("vendor.low-latency.enable", 1);
                // fmt.setInteger("low-latency", 1);

                // 重置统计
                costList.clear();
                java.util.Arrays.fill(badCount, 0);
                java.util.Arrays.fill(realBadCount, 0);
                frameCounter = 0;
                startTimeRelUs = 0;          // 相对时钟起点=0（nextPtsUs 首次即置 basePtsUs）
                basePtsUs = -1;              // 重置 PTS 基准，确保输入/输出同基准从 0 起

                handlerThread = new HandlerThread("LiveDecodeThread");
                handlerThread.start();
                handler = new Handler(handlerThread.getLooper());

                alive = true;
                codec.setCallback(callback, handler);
                codec.configure(fmt, surface, null, 0);
                codec.start();
                Log.d(TAG, "start ok " + width + "x" + height + " hevc=" + isHevc);
                logCodecInfo(fmt);
                return true;
            } catch (IllegalStateException | IOException | IllegalArgumentException e) {
                Log.e(TAG, "start failed", e);
                alive = false;
                releaseQuietly();
                return false;
            }
        }
    }

    public void stop() {
        alive = false;
        // 1. 停 codec，让 native 停止回调
        synchronized (codecLock) {
            try {
                if (codec != null) { codec.stop(); codec.setCallback(null); }
            } catch (Exception e) { Log.w(TAG, "stop: " + e.getMessage()); }
        }
        // 2. 安全关闭回调线程
        if (handlerThread != null) {
            handlerThread.quitSafely();
            try { handlerThread.join(2000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            handlerThread = null;
            handler = null;
        }
        // 3. 清队列并释放（统计数据保留在 costList/badCount 中，供 getResult 读取）
        synchronized (codecLock) {
            synchronized (lock) {
                pendingFrames.clear();
                parkedInputIndices.clear();
            }
            releaseQuietly();
            hasKeyFrame = false;
            basePtsUs = -1;
        }
        Log.d(TAG, "stopped");
    }

    private void releaseQuietly() {
        if (codec != null) {
            try { codec.release(); } catch (Exception ignore) {}
            codec = null;
        }
    }

    /** 汇总延时统计（stop 后调用）。口径与文件测试的 NativeDecoder.stop 一致。 */
    public Result getResult() {
        Result r = new Result();
        r.badCount = badCount.clone();
        r.realBadCount = realBadCount.clone();
        int n = costList.size();
        if (n < 2) return r;
        r.min = costList.get(0);
        r.max = costList.get(0);
        long sum = 0;
        for (int v : costList) {
            if (v > r.max) r.max = v;
            if (v < r.min) r.min = v;
            sum += v;
        }
        r.average = (int) (sum / n);
        long var = 0;
        for (int v : costList) { long d = v - r.average; var += d * d; }
        r.deviation = (int) Math.sqrt(var / (n - 1));
        return r;
    }

    // ========================================================================
    //  数据源入口（网络/feeder 线程调用）
    // ========================================================================

    /**
     * 下发一个 NALU（含起始码）。数据立即拷贝，返回后 buf 可复用。
     * 首关键帧前的帧全部丢弃。
     * @return 已接收的字节数（0 表示未运行）。
     */
    public int sendFrame(ByteBuffer buf, int len) {
        if (!alive || codec == null) return 0;
        byte[] data = new byte[len];
        buf.clear();
        buf.limit(len);
        buf.get(data, 0, len);
        return sendFrame(data);
    }

    /** 下发一个 NALU（含起始码），data 会被解码器持有直至喂入。 */
    public int sendFrame(byte[] data) {
        if (!alive || codec == null || data == null || data.length == 0) return 0;

        if (!hasKeyFrame) {
            if (isKeyFrame(data, isHevc)) {
                hasKeyFrame = true;
                Log.d(TAG, "first keyframe received, start decoding. len=" + data.length);
            } else {
                return data.length;   // 丢弃首关键帧前的帧
            }
        }
        onFrame(data);
        return data.length;
    }

    /** 有接住的空闲 index 就立即喂，否则入队（队满丢非关键帧）。 */
    private void onFrame(byte[] data) {
        synchronized (lock) {
            if (!alive || codec == null) return;
            Integer idx = parkedInputIndices.pollFirst();
            if (idx != null) {
                feed(codec, idx, data);
            } else {
                enqueueDroppingOldest(data);
            }
        }
    }

    /** 入队；超限时丢最老的非关键帧，避免丢 VPS/SPS/PPS/IDR。持 lock 调用。 */
    private void enqueueDroppingOldest(byte[] data) {
        pendingFrames.addLast(data);
        while (pendingFrames.size() > MAX_QUEUE_SIZE) {
            boolean removed = false;
            Iterator<byte[]> it = pendingFrames.iterator();
            while (it.hasNext()) {
                if (!isKeyFrame(it.next(), isHevc)) {
                    it.remove();                 // 丢最老的非关键帧
                    removed = true;
                    statDropQueue.incrementAndGet();
                    break;
                }
            }
            if (!removed) {                      // 极端：全是关键帧，丢最老
                pendingFrames.pollFirst();
                statDropQueue.incrementAndGet();
            }
        }
    }

    // ========================================================================
    //  异步回调
    // ========================================================================
    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override
        public void onInputBufferAvailable(MediaCodec c, int index) {
            if (!alive) return;
            synchronized (lock) {
                if (!alive || codec == null) return;
                byte[] data = pendingFrames.pollFirst();
                if (data != null) {
                    feed(c, index, data);
                } else {
                    parkedInputIndices.addLast(index);   // 接住 index，不喂空帧
                    statStarve++;
                }
            }
        }

        @Override
        public void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo info) {
            if (!alive) return;
            try {
                // 关键：必须与喂帧端 nextPtsUs() 用同一相对基准，否则 cost 恒为巨大值 →
                // 每帧都被判超时丢弃 → 黑屏。
                long now = nextPtsUs();
                long cost = now - info.presentationTimeUs;   // = age，入→出解码延时

                // 窗口滚动统计累计（所有出帧，含随后被丢的超时帧）
                statCostSumUs += cost;
                if (cost > statCostMaxUs) statCostMaxUs = (int) cost;

                // 延时统计（所有出帧都计，含随后被丢的超时帧）
                if (frameCounter >= 201) {                   // 跳过前 201 帧热身
                    if (cost >= 10001) {                     // >10ms
                        int bucket = (int) ((now - startTimeRelUs) / 1200000000L);
                        if (bucket < 0) bucket = 0;
                        if (bucket < 100) badCount[bucket]++;
                        if (cost > frameIntervalUs && bucket < 100) realBadCount[bucket]++;
                    }
                    costList.add((int) cost);
                }

                if (cost > MAX_RENDER_AGE_US) {
                    c.releaseOutputBuffer(index, false);     // 积压帧：丢
                    statDropLate++;
                } else {
                    c.releaseOutputBuffer(index, true);      // 上屏
                    renderedFrameNum++;
                    recordRender(now);
                }
                frameCounter++;

                if (autoFinish && cost >= 10001 && frameCounter >= 202 && onFinish != null) {
                    onFinish.run();
                }
                maybeLogStats(now);
            } catch (IllegalStateException e) {
                Log.w(TAG, "onOutput: codec stopped");
            } catch (Exception e) {
                Log.e(TAG, "onOutput: " + e.getMessage(), e);
            }
        }

        @Override
        public void onError(MediaCodec c, MediaCodec.CodecException e) {
            Log.e(TAG, "onError: " + e);
        }

        @Override
        public void onOutputFormatChanged(MediaCodec c, MediaFormat format) {
            Log.d(TAG, "onOutputFormatChanged (codec 实际生效): " + fmtBrief(format));
            Log.d(TAG, "  full format = " + format);
        }
    };

    /** 填一帧到指定 input buffer 并入队解码。持 lock 调用。 */
    private void feed(MediaCodec c, int index, byte[] data) {
        try {
            ByteBuffer in = c.getInputBuffer(index);
            if (in == null) return;
            in.clear();
            in.put(data);
            c.queueInputBuffer(index, 0, data.length, nextPtsUs(), 0);
        } catch (IllegalStateException e) {
            Log.w(TAG, "feed: codec stopped");
        } catch (Exception e) {
            Log.e(TAG, "feed: " + e.getMessage(), e);
        }
    }

    /** 单调递增微秒 PTS（= 喂入时刻），出帧端据此算帧龄/延时。 */
    private long nextPtsUs() {
        long now = System.nanoTime() / 1000;
        if (basePtsUs < 0) basePtsUs = now;
        return now - basePtsUs;
    }

    public int getRenderedFrameNum() {
        int n = renderedFrameNum;
        renderedFrameNum = 0;
        return n;
    }

    // ========================================================================
    //  滚动统计（回调线程）
    // ========================================================================
    private void recordRender(long now) {
        statRendered++;
        if (lastRenderUs >= 0) sumIntervalUs += (now - lastRenderUs);
        lastRenderUs = now;
    }

    private void maybeLogStats(long now) {
        if (!STAT_LOG) return;
        if (lastStatUs < 0) { lastStatUs = now; return; }
        long elapsed = now - lastStatUs;
        if (elapsed < STAT_WINDOW_US) return;
        int fps = (int) (statRendered * 1_000_000L / elapsed);
        long avgGapMs = statRendered > 1 ? (sumIntervalUs / 1000 / (statRendered - 1)) : 0;
        int outFrames = statRendered + statDropLate;                 // 窗口内出帧总数
        long avgCostMs = outFrames > 0 ? (statCostSumUs / outFrames / 1000) : 0;
        int q, avail;
        synchronized (lock) { q = pendingFrames.size(); avail = parkedInputIndices.size(); }
        Log.d(TAG, "stat fps=" + fps + " avgCost=" + avgCostMs + "ms maxCost=" + (statCostMaxUs / 1000) + "ms"
                + " avgGap=" + avgGapMs + "ms"
                + " dropLate=" + statDropLate + " dropQ=" + statDropQueue.getAndSet(0)
                + " starve=" + statStarve + " | queue: pending=" + q + " parkedIdx=" + avail);
        lastStatUs = now;
        statRendered = 0; sumIntervalUs = 0; statDropLate = 0; statStarve = 0;
        statCostSumUs = 0; statCostMaxUs = 0;
    }

    // ========================================================================
    //  解码器信息打印（诊断低延时配置是否生效）
    // ========================================================================
    private void logCodecInfo(MediaFormat requested) {
        try {
            Log.d(TAG, "==== codec info ====");
            Log.d(TAG, "codec name = " + codec.getName());
            Log.d(TAG, "SDK_INT = " + Build.VERSION.SDK_INT
                    + " (KEY_LOW_LATENCY 需 API>=30/R 才有效)");

            // 请求的配置
            Log.d(TAG, "requested: " + fmtBrief(requested));

            // codec 实际生效的输入/输出 format —— 低延时/操作码率是否真被接受，看这里最准
            try {
                MediaFormat in = codec.getInputFormat();
                Log.d(TAG, "codec inputFormat : " + fmtBrief(in));
            } catch (Exception e) {
                Log.w(TAG, "getInputFormat n/a: " + e.getMessage());
            }
            try {
                MediaFormat out = codec.getOutputFormat();
                Log.d(TAG, "codec outputFormat: " + fmtBrief(out));
            } catch (Exception e) {
                Log.w(TAG, "getOutputFormat n/a: " + e.getMessage());
            }
            Log.d(TAG, "====================");
        } catch (Exception e) {
            Log.w(TAG, "logCodecInfo failed: " + e.getMessage());
        }
    }

    /** 摘取 format 里与低延时相关的关键项，缺失则标 n/a。 */
    private static String fmtBrief(MediaFormat f) {
        if (f == null) return "null";
        StringBuilder sb = new StringBuilder();
        sb.append("low-latency=").append(intOr(f, "low-latency"));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sb.append(" KEY_LOW_LATENCY=").append(intOr(f, MediaFormat.KEY_LOW_LATENCY));
        }
        sb.append(" vendor.low-latency.enable=").append(intOr(f, "vendor.low-latency.enable"));
        sb.append(" operating-rate=").append(intOr(f, MediaFormat.KEY_OPERATING_RATE));
        sb.append(" priority=").append(intOr(f, MediaFormat.KEY_PRIORITY));
        sb.append(" size=").append(intOr(f, MediaFormat.KEY_WIDTH))
          .append("x").append(intOr(f, MediaFormat.KEY_HEIGHT));
        return sb.toString();
    }

    private static String intOr(MediaFormat f, String key) {
        try {
            return f.containsKey(key) ? String.valueOf(f.getInteger(key)) : "n/a";
        } catch (Exception e) {
            return "err";
        }
    }

    // ========================================================================
    //  关键帧检测（含起始码，兼容 3/4 字节起始码）
    // ========================================================================
    static boolean isKeyFrame(byte[] f, boolean isHevc) {
        if (f == null || f.length < 5) return false;
        int p;   // 起始码后第一个 NAL 头字节位置
        if (f[0] == 0 && f[1] == 0 && f[2] == 0 && f[3] == 1) p = 4;
        else if (f[0] == 0 && f[1] == 0 && f[2] == 1) p = 3;
        else return false;
        if (p >= f.length) return false;

        if (isHevc) {
            int type = (f[p] >> 1) & 0x3f;
            // VPS=32 SPS=33 PPS=34 | IDR_W_RADL=19 IDR_N_LP=20 CRA=21 (16..21 IRAP)
            return type == 32 || type == 33 || type == 34 || (type >= 16 && type <= 21);
        } else {
            int type = f[p] & 0x1f;
            return type == 7 || type == 8 || type == 5;   // SPS / PPS / IDR
        }
    }
}
