package com.mediakit;

import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * 实时流测试编排层（实现 {@link IDecoder}）。
 *
 * 把 assets 的 .dat 裸流经 {@link FileStreamFeeder} 当作实时流源，按目标帧率
 * 下发给 {@link LiveVideoDecoder}（异步会合 + 丢帧保实时 + 内置延时统计），
 * 用实时流解码器复现解码延时测试。
 *
 * 分层：
 *   NaluStreamParser  —— 纯解析：byte[] → NALU 分片（可换成真实时流数据源）
 *   FileStreamFeeder  —— 帧源：按帧率/同步信号把 NALU 喂给解码器（模拟发送端）
 *   LiveVideoDecoder  —— 实时流解码引擎：异步会合、丢帧保实时、延时统计
 *   LiveStreamDecoder —— 本类：编排 + 对上层暴露统一接口
 */
public class LiveStreamDecoder implements IDecoder {

    // ---- flags 位定义（与 TaskController.buildFlag 对齐）----
    private static final int FLAG_SIZE_MASK   = 0x3;
    private static final int FLAG_H265        = 1 << 2;
    private static final int FLAG_AUTO_FINISH = 1 << 5;
    private static final int FLAG_FPS_70      = 1 << 8;
    private static final int FLAG_FPS_80      = 1 << 9;
    private static final int FLAG_FPS_90      = 1 << 10;
    private static final int FLAG_FPS_30      = 1 << 11;
    private static final int FLAG_FPS_50      = 1 << 12;

    private LiveVideoDecoder mDecoder;
    private FileStreamFeeder mFeeder;
    private boolean mSyncMode;

    @Override
    public void setSyncMode(boolean enabled) {
        mSyncMode = enabled;
    }

    @Override
    public void start(Surface surface, ByteBuffer buffer, int flags, Runnable onDone) {
        // DirectByteBuffer → byte[]
        ByteBuffer dup = buffer.duplicate();
        byte[] data = new byte[dup.remaining()];
        dup.get(data);

        boolean isHevc = (flags & FLAG_H265) != 0;
        int w, h;
        switch (flags & FLAG_SIZE_MASK) {
            case 1:  w = 1280; h = 720;  break;   // 720P
            case 2:  w = 3840; h = 2160; break;   // 4K
            default: w = 1920; h = 1080; break;   // 1080P
        }
        int frameIntervalUs = frameInterval(flags);
        boolean autoFinish = (flags & FLAG_AUTO_FINISH) != 0;

        // 实时流解码器 + 延时统计
        mDecoder = new LiveVideoDecoder(isHevc, w, h);
        mDecoder.setSurface(surface);
        mDecoder.setStatConfig(frameIntervalUs, autoFinish, onDone);
        if (!mDecoder.start()) return;

        // 文件帧源：把 .dat 按帧率/同步信号当实时流喂进解码器
        NaluStreamParser parser = new NaluStreamParser(data, isHevc);
        mFeeder = new FileStreamFeeder(parser, mDecoder, frameIntervalUs, mSyncMode);
        mFeeder.start();
    }

    @Override
    public Result stop() {
        if (mFeeder != null) { mFeeder.stop(); mFeeder = null; }
        if (mDecoder == null) return new Result();
        mDecoder.stop();
        Result r = mDecoder.getResult();
        mDecoder = null;
        return r;
    }

    @Override
    public void requestFrame() {
        if (mFeeder != null) mFeeder.requestFrame();
    }

    private static int frameInterval(int flags) {
        if ((flags & FLAG_FPS_70) != 0) return 14286;
        if ((flags & FLAG_FPS_80) != 0) return 12500;
        if ((flags & FLAG_FPS_90) != 0) return 11111;
        if ((flags & FLAG_FPS_30) != 0) return 33333;
        if ((flags & FLAG_FPS_50) != 0) return 20000;
        return 16666;   // 60fps 默认
    }
}
