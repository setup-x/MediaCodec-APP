package com.mediakit;

import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.nio.ByteBuffer;

/**
 * 多宫格中的单格解码控制器：一格 = 一个 SurfaceView + 一个 {@link H264PlayApi}（so）
 * + 一个独立 DirectByteBuffer + 一个独立喂帧线程，读取 assets 的 .dat 裸流循环解码。
 *
 * 每格可独立 {@link #start(byte[], boolean, int, int)} / {@link #stop()}，互不影响。
 *
 * 线程约束：H264PlayApi.setVideoFrame 复用绑定的 DirectByteBuffer，必须与填充该
 * buffer 的线程一致，故填充与 setVideoFrame 都在本格的 feeder 线程内完成。
 */
public class GridDecodeCell implements SurfaceHolder.Callback {
    private static final String TAG = "GridDecodeCell";

    private final int index;
    private final SurfaceView view;

    private H264PlayApi api;
    private Surface surface;
    private volatile boolean surfaceReady;

    private Thread feeder;
    private volatile boolean running;

    // 待启动配置（surface 未就绪时暂存，就绪后启动）
    private boolean pendingStart;
    private byte[] pendingData;
    private boolean pendingHevc;
    private int pendingW, pendingH, pendingIntervalUs;

    public GridDecodeCell(int index, SurfaceView view) {
        this.index = index;
        this.view = view;
        view.getHolder().addCallback(this);
    }

    /**
     * 启动本格解码。若 surface 未就绪，暂存配置待就绪后自动启动。
     * @param data          .dat 码流字节
     * @param isHevc        true=H265
     * @param w/h           分辨率（configure 初值）
     * @param frameIntervalUs 喂帧节拍
     */
    public synchronized void start(byte[] data, boolean isHevc, int w, int h, int frameIntervalUs) {
        if (running) return;
        if (!surfaceReady) {              // surface 没好，暂存
            pendingStart = true;
            pendingData = data; pendingHevc = isHevc;
            pendingW = w; pendingH = h; pendingIntervalUs = frameIntervalUs;
            return;
        }
        startInternal(data, isHevc, w, h, frameIntervalUs);
    }

    private void startInternal(byte[] data, boolean isHevc, int w, int h, int frameIntervalUs) {
        running = true;
        api = H264PlayApi.create(isHevc ? H264PlayApi.VIDEO_H265 : H264PlayApi.VIDEO_H264);
        api.setResolution(w, h);
        api.setVideoSurface(surface);

        final NaluStreamParser parser = new NaluStreamParser(data, isHevc);
        feeder = new Thread(() -> {
          try {
            // 按分辨率给足 buffer（不限制分辨率），与 native inputSizeFor 口径一致
            int cap = Math.max(w * h * 3 / 2, 4 * 1024 * 1024);
            ByteBuffer buf = ByteBuffer.allocateDirect(cap);
            api.bindByteBuffer(buf);

            // 按目标帧率的绝对时间节拍喂帧：下一帧应喂时刻 = 起点 + n*间隔，
            // 补偿切片/拷贝/setVideoFrame 的耗时，喂帧速率更接近目标 fps（不累积漂移）。
            final long intervalNs = frameIntervalUs * 1000L;
            long nextDueNs = System.nanoTime();
            while (running) {
                NaluStreamParser.Slice s = parser.next();
                if (s == null) { Log.e(TAG, "cell " + index + " no NALU"); break; }
                int len = s.length;
                if (len > buf.capacity()) {          // 极端大帧：扩容重绑，绝不截断
                    buf = ByteBuffer.allocateDirect(len);
                    api.bindByteBuffer(buf);
                }
                buf.clear();
                buf.put(parser.data(), s.offset, len);
                api.setVideoFrame(len);

                // 节拍：睡到下一帧应喂时刻；若已落后则不睡（追赶），并把基准拉回当前
                nextDueNs += intervalNs;
                long sleepNs = nextDueNs - System.nanoTime();
                if (sleepNs > 0) {
                    try { Thread.sleep(sleepNs / 1000000L, (int) (sleepNs % 1000000L)); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
                } else {
                    nextDueNs = System.nanoTime();
                }
            }
            Log.d(TAG, "cell " + index + " feeder exit");
          } catch (Throwable t) {
            Log.e(TAG, "cell " + index + " feeder CRASH", t);
          }
        }, "grid-feeder-" + index);
        feeder.start();
        Log.d(TAG, "cell " + index + " started " + w + "x" + h + " hevc=" + isHevc);
    }

    public synchronized void stop() {
        pendingStart = false;
        if (!running) return;
        running = false;
        if (feeder != null) {
            try { feeder.join(1000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            feeder = null;
        }
        if (api != null) { api.destroy(); api = null; }
        Log.d(TAG, "cell " + index + " stopped");
    }

    public synchronized boolean isRunning() { return running; }

    /** 当前上屏帧数（读取清零），供上层刷新状态。 */
    public int getFrameNum() {
        return api != null ? api.getFrameNum() : 0;
    }

    /** 当前平均解码延时（微秒，读取清零），未解码返回 0。 */
    public int getAvgLatencyUs() {
        return api != null ? api.getAvgLatencyUs() : 0;
    }

    /** 当前解码分辨率 [w, h]，未解码成功返回 {0,0}。 */
    public int[] getResolution() {
        return api != null ? api.getResolution() : new int[]{0, 0};
    }

    // ---- SurfaceHolder.Callback ----
    @Override
    public synchronized void surfaceCreated(SurfaceHolder holder) {
        surface = holder.getSurface();
        surfaceReady = true;
        if (pendingStart) {              // 有暂存的启动请求，现在执行
            pendingStart = false;
            startInternal(pendingData, pendingHevc, pendingW, pendingH, pendingIntervalUs);
            pendingData = null;
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}

    @Override
    public synchronized void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stop();
        surface = null;
    }
}
