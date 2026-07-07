package com.mediakit;

import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * 与视频播放的 JNI 通讯类。
 *
 * 本实现用 NDK AMediaCodec 硬件解码替换原 ffmpeg 软解，API 保持简洁一致。
 * 相比软解版去掉了 Hardware（R/B 对调是软解特有问题，硬解不需要）。
 *
 * 数据经 {@link #bindByteBuffer(ByteBuffer)} 绑定 DirectByteBuffer（可复用 TCP
 * 接收缓冲），{@link #setVideoFrame(int)} 传入一个完整 Annex-B 包的长度即可解码上屏。
 * 分辨率变化经 {@link #updateResolution(int, int)} 重建解码器处理，
 * {@link #getResolution()} 读当前分辨率。
 */
public class H264PlayApi {
    static { System.loadLibrary("native-lib"); }

    /** 视频编码类型。 */
    public static final int VIDEO_H264 = 0;
    public static final int VIDEO_H265 = 1;

    private volatile boolean isInit = false;
    private long ptr;

    public static H264PlayApi create(int videoDataType) {
        return new H264PlayApi(videoDataType);
    }

    private H264PlayApi(int videoDataType) {
        ptr = nativeCreate(videoDataType);
    }

    /**
     * 销毁，回收资源。
     * 注意：一旦销毁后，该类对象不可复用，必须重新创建。
     */
    public void destroy() {
        isInit = false;
        nativeDestroy(ptr);
        ptr = 0;
    }

    /**
     * 绑定一个 DirectByteBuffer 到 JNI 层，可直接复用 TCP 接收到的数据。
     *
     * @param buffer DirectByteBuffer 对象
     */
    public void bindByteBuffer(ByteBuffer buffer) {
        nativeBindBuffer(ptr, buffer);
    }

    /**
     * 设置显示的 Surface（并启动解码）。
     *
     * @param surface 关联的 Surface
     */
    public void setVideoSurface(Surface surface) {
        nativeSetVideoSurface(ptr, surface);
        isInit = true;
    }

    public void updateVideoSurface() {
        if (isInit) {
            nativeUpdateVideoSurface(ptr);
        }
    }

    /**
     * 设置初始/预期分辨率。应在 {@link #setVideoSurface(Surface)} 之前调用，
     * 作为解码器 configure 的初始宽高。不调用则默认 1920x1080。
     *
     * @param width  初始宽
     * @param height 初始高
     */
    public void setResolution(int width, int height) {
        nativeSetResolution(ptr, width, height);
    }

    /**
     * 更新分辨率（运行中调用）。分辨率变化时重建解码器（不依赖自适应播放，兼容所有设备）。
     * 重建后需发送端重发关键帧（SPS/PPS/IDR）。分辨率未变化则忽略。
     *
     * @param width  新宽
     * @param height 新高
     */
    public void updateResolution(int width, int height) {
        if (isInit) {
            nativeUpdateResolution(ptr, width, height);
        }
    }

    /**
     * 获取解码后视频的宽高。
     * 注意：必须正确解码后才能正确返回。
     *
     * @return [0]=width; [1]=height
     */
    public int[] getResolution() {
        int res = nativeGetResolution(ptr);
        return new int[]{res & 0xffff, (res >> 16) & 0xffff};
    }

    /**
     * 解码并显示一帧数据。实际数据保存在 {@link #bindByteBuffer(ByteBuffer)} 绑定的
     * DirectByteBuffer 中（一个完整 Annex-B 包，含起始码，可含多个 NALU）。
     * 请注意：JNI 层直接复用 ByteBuffer 中的数据，必须在同一线程中一次调用，
     * 上层不得在其他线程更改 ByteBuffer 中的数据。
     *
     * @param len 数据长度
     */
    public void setVideoFrame(int len) {
        if (isInit) {
            nativeSetVideoFrame(ptr, len);
        }
    }

    /** 获取显示到 Surface 的帧数（读取即清零）。 */
    public int getFrameNum() {
        if (isInit) {
            return nativeGetFrameNum(ptr);
        }
        return 0;
    }

    /** 获取平均解码延时（微秒，输入排队→出帧）。读取即清零，无样本返回 0。 */
    public int getAvgLatencyUs() {
        if (isInit) {
            return nativeGetAvgLatencyUs(ptr);
        }
        return 0;
    }

    // ---- JNI ----
    private native long nativeCreate(int videoType);
    private native void nativeDestroy(long ptr);
    private native void nativeBindBuffer(long ptr, Object buf);
    private native void nativeSetResolution(long ptr, int w, int h);
    private native void nativeUpdateResolution(long ptr, int w, int h);
    private native boolean nativeSetVideoSurface(long ptr, Surface surface);
    private native void nativeUpdateVideoSurface(long ptr);
    private native void nativeSetVideoFrame(long ptr, int len);
    private native int nativeGetResolution(long ptr);
    private native int nativeGetFrameNum(long ptr);
    private native int nativeGetAvgLatencyUs(long ptr);
}
