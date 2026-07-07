package com.mediakit;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.TextureView;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * 测试控制器：负责加载码流、配置渲染目标、驱动 native 解码器并收集结果。
 *
 * 渲染目标：SurfaceView / TextureView / GLSurfaceView。
 * 同步模式：不要同步 / 即时同步 / 延迟同步(8ms)——由 DriverView 的绘制信号触发 requestFrame。
 * 自动停止：setDuration(>0) 后到点自动 stopTask；0 表示手动停止。
 */
public class TaskController implements SurfaceHolder.Callback, TextureView.SurfaceTextureListener,
        DecoderGLSurfaceView.OnSurfaceReady, DriverView.UiNotify {
    private static final String TAG = "TaskController";
    private static final String NT_TAG = "native_decoder";

    public static final int SYNC_NONE      = 0;   // 不要同步
    public static final int SYNC_IMMEDIATE = 1;   // 即时同步
    public static final int SYNC_DELAYED   = 2;   // 延迟同步

    public static final int VIEW_SURFACE = 0;
    public static final int VIEW_TEXTURE = 1;
    public static final int VIEW_GL      = 2;

    public static final int MODE_FILE_NATIVE = 0;   // 文件延时测试：走原始 native-lib.so
    public static final int MODE_LIVE_STREAM = 1;   // 实时流测试：走纯 Java 实时流解码器

    // flags 位定义（与 native-lib.cpp 对齐）
    public static final int FLAG_SIZE_1080P = 0, FLAG_SIZE_720P = 1, FLAG_SIZE_4K = 2;
    public static final int FLAG_H265        = 1 << 2;
    public static final int FLAG_AUTO_FINISH = 1 << 5;
    public static final int FLAG_FPS_60_70   = 1 << 6;   // 预留：UI 未暴露
    public static final int FLAG_FPS_60_80   = 1 << 7;   // 预留：UI 未暴露
    public static final int FLAG_FPS_70      = 1 << 8;
    public static final int FLAG_FPS_80      = 1 << 9;
    public static final int FLAG_FPS_90      = 1 << 10;
    public static final int FLAG_FPS_30      = 1 << 11;
    public static final int FLAG_FPS_50      = 1 << 12;

    private final Context mContext;
    private final Handler mHandler = new Handler();
    private final Callback mCallback;

    private IDecoder mDecoder;
    private Surface mSurface;
    private ByteBuffer mCurrentBuffer;   // 持有 DirectByteBuffer 引用，防止 native 用期间被 GC
    private boolean mRunning;
    private boolean mWaitSurface;
    private long mStartTime;

    private int mViewType = VIEW_SURFACE;
    private int mCodecIdx = 0;
    private int mSizeIdx  = 0;
    private int mFpsIdx   = 0;
    private int mSyncOption = SYNC_NONE;
    private long mLastNotifyTime = 0;
    private int mDurationSec = 0;              // 0=手动停止, >0=自动定时停止(秒)
    private int mTestMode = MODE_FILE_NATIVE;  // 测试模式：文件(native) / 实时流(Java)

    public void setDuration(int sec) { mDurationSec = sec; }

    private final Runnable mStopRunnable = () -> { if (mRunning) stopTask(); };

    public interface Callback {
        void onTaskStarted();
        void onTaskStopped(Result result);
    }

    public TaskController(Context context, Callback cb) {
        this.mContext = context;
        this.mCallback = cb;
    }

    public void setViewType(int t) { mViewType = t; }
    public void setCodec(int idx) { mCodecIdx = idx; }
    public void setSize(int idx)  { mSizeIdx = idx; }
    public void setFps(int idx)   { mFpsIdx = idx; }
    public void setSyncOption(int opt) { mSyncOption = opt; }
    public void setTestMode(int mode) { mTestMode = mode; }
    public boolean isRunning() { return mRunning; }

    private String getVideoName() {
        String c = mCodecIdx == 1 ? "h265" : "h264";
        String s = mSizeIdx == 0 ? "1080P" : mSizeIdx == 1 ? "720P" : "4K";
        return c + "_" + s + ".dat";
    }

    private int buildFlag() {
        int f = (mSizeIdx == 1) ? FLAG_SIZE_720P : (mSizeIdx == 2) ? FLAG_SIZE_4K : FLAG_SIZE_1080P;
        if (mCodecIdx == 1) f |= FLAG_H265;
        switch (mFpsIdx) {
            case 1: f |= FLAG_FPS_70; break;
            case 2: f |= FLAG_FPS_80; break;
            case 3: f |= FLAG_FPS_90; break;
            case 4: f |= FLAG_FPS_30; break;
            case 5: f |= FLAG_FPS_50; break;
            default: f |= 0; break;   // 60FPS：native 默认 16666us
        }
        return f;
    }

    private ByteBuffer loadAsset(String name) {
        try (InputStream in = mContext.getAssets().open(name)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] tmp = new byte[8192];
            int n;
            while ((n = in.read(tmp)) > 0) out.write(tmp, 0, n);
            byte[] data = out.toByteArray();
            ByteBuffer buf = ByteBuffer.allocateDirect(data.length);
            buf.put(data);
            buf.flip();
            return buf;
        } catch (Exception e) {
            Log.e(TAG, "loadAsset failed: " + name, e);
            return null;
        }
    }

    public void startTask() {
        if (mRunning) return;
        if (mSurface == null) {       // surface 还没好，等回调里启动
            mWaitSurface = true;
            return;
        }
        mDecoder = (mTestMode == MODE_LIVE_STREAM) ? new LiveStreamDecoder() : new NativeDecoder();
        ByteBuffer buf = loadAsset(getVideoName());
        if (buf == null) return;
        mCurrentBuffer = buf;            // 持有引用，native 线程用期间不被 GC
        mRunning = true;
        mStartTime = System.currentTimeMillis();
        mDecoder.setSyncMode(mSyncOption != SYNC_NONE);  // 同步模式：由 DriverView 触发 requestFrame
        mDecoder.start(mSurface, buf, buildFlag(), () -> mHandler.post(this::stopTask));
        mCallback.onTaskStarted();

        if (mDurationSec > 0) {          // 自动定时停止
            mHandler.postDelayed(mStopRunnable, mDurationSec * 1000L);
        }
    }

    public void stopTask() {
        if (!mRunning) return;
        mHandler.removeCallbacks(mStopRunnable);
        mRunning = false;
        Result r = mDecoder.stop();
        mCurrentBuffer = null;           // native 已 stopCodec，释放引用
        mCallback.onTaskStopped(r);
    }

    // ---- DriverView.UiNotify: 同步模式下由绘制信号驱动 requestFrame ----
    @Override
    public boolean onUiDraw() {
        if (mSyncOption == SYNC_NONE) return false;     // 不同步：DriverView 停止自绘
        if (mDecoder == null) return true;              // 同步开但解码器未就绪：保持自绘
        final long now = System.currentTimeMillis();
        if (now - mLastNotifyTime < 20) {               // 20ms 节流
            return true;
        }
        if (mSyncOption == SYNC_DELAYED) {              // 延迟同步：延迟 8ms
            mHandler.postDelayed(() -> {
                Log.e(NT_TAG, "request decode signal late");
                mLastNotifyTime = now + 8;
                mDecoder.requestFrame();
            }, 8);
        } else {                                        // 即时同步
            Log.e(NT_TAG, "request decode signal");
            mLastNotifyTime = now;
            mDecoder.requestFrame();
        }
        return true;                                    // 同步开：让 DriverView 继续自绘
    }

    private void onSurfaceReady(Surface s) {
        mSurface = s;
        if (mWaitSurface) {
            mWaitSurface = false;
            startTask();
        }
    }

    // ---- SurfaceView ----
    @Override public void surfaceCreated(SurfaceHolder holder) {
        if (mViewType == VIEW_SURFACE) onSurfaceReady(holder.getSurface());
    }
    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int h2) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        stopTask();
        if (mViewType == VIEW_SURFACE) mSurface = null;
    }

    // ---- TextureView ----
    @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        if (mViewType == VIEW_TEXTURE) onSurfaceReady(new Surface(st));
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        stopTask();
        return true;
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}

    // ---- GLSurfaceView ----
    @Override public void onSurfaceTextureReady(SurfaceTexture st) {
        if (mViewType == VIEW_GL) onSurfaceReady(new Surface(st));
    }
}
