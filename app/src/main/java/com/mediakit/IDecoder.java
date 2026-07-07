package com.mediakit;

import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * 解码器公共接口。两种实现按主页"测试模式"切换：
 *   - {@link NativeDecoder}     文件延时测试：走原始 native-lib.so（同步 dequeue）
 *   - {@link LiveStreamDecoder} 实时流测试：走纯 Java 实时流解码器（异步会合 + 丢帧保实时）
 */
public interface IDecoder {
    /** 启动解码。onDone 为 autoFinish 完成回调。 */
    void start(Surface surface, ByteBuffer buffer, int flags, Runnable onDone);

    /** 停止并返回延时统计。 */
    Result stop();

    /** 同步模式下由绘制信号触发喂一帧。 */
    void requestFrame();

    /** 设置同步模式（需在 start 前调用）。 */
    void setSyncMode(boolean enabled);
}
