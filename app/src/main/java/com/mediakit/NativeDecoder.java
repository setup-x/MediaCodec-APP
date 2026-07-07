package com.mediakit;

import android.view.Surface;
import java.nio.ByteBuffer;

/**
 * 文件延时测试解码器（实现 {@link IDecoder}）——走原始 native-lib.so（同步 dequeue）。
 *
 * JNI 对应 native-lib.cpp（符号 Java_com_mediakit_NativeDecoder_*）：
 *   startDecode(Surface, ByteBuffer, int flags)  启动解码
 *   stopDecode() -> int[]                        停止并返回统计
 *   requestFrame()                               同步模式下触发喂一帧
 *   setSyncMode(boolean)                         切换同步模式
 *
 * native 测试完成时通过 JNI 回调本类 notify(1)。
 *
 * flags 位掩码（与 TaskController.buildFlag 一致）：
 *   bit0-1 分辨率(0=1080P,1=720P,2=4K) | bit2 H265
 *   | bit5 AutoFinish | bit6/7 波动档 | bit8..12 fps(70/80/90/30/50)
 */
public class NativeDecoder implements IDecoder {
    static { System.loadLibrary("native-lib"); }

    private native void startDecode(Surface surface, ByteBuffer buffer, int flags);
    private native int[] stopDecode();
    public native void requestFrame();
    public native void setSyncMode(boolean enabled);

    private Runnable interrupt;

    /** native 完成回调入口（native 通过 JNI 调用 notify(1)）。 */
    public void notify(int code) {
        if (code == 1 && interrupt != null) {
            interrupt.run();
        }
    }

    @Override
    public void start(Surface surface, ByteBuffer buffer, int flags, Runnable onDone) {
        this.interrupt = onDone;
        startDecode(surface, buffer, flags);
    }

    /**
     * 解析 stopDecode() 返回的统计数组并填充 Result。
     *
     * 数组布局：[0..99]=badCount, [100..199]=realBadCount, [200..]=每帧解码耗时(μs)。
     * average 用总体均值，deviation 用样本标准差 (n-1)。cost 数量 < 2 时返回空 Result 以避免除零。
     */
    @Override
    public Result stop() {
        int[] raw = stopDecode();
        Result r = new Result();
        r.badCount = new int[100];
        r.realBadCount = new int[100];
        if (raw == null || raw.length <= 201) return r;   // 至少需要 2 个 cost 样本

        for (int i = 0; i < 100; i++) {
            r.badCount[i] = raw[i];
            r.realBadCount[i] = raw[i + 100];
        }

        r.min = raw[200];
        r.max = raw[200];
        long sum = 0;
        for (int i = 200; i < raw.length; i++) {
            int v = raw[i];
            if (r.max < v) r.max = v;
            if (r.min > v) r.min = v;
            sum += v;
        }
        int n = raw.length - 200;
        r.average = (int) (sum / n);
        long var = 0;
        for (int i = 200; i < raw.length; i++) {
            long d = raw[i] - r.average;
            var += d * d;
        }
        r.deviation = (int) Math.sqrt(var / (n - 1));     // 样本标准差
        return r;
    }
}
