package com.mediakit;

import android.util.Log;

/**
 * 文件码流喂帧器：把 assets 里的 .dat 裸流当作"实时流源"，按目标帧率把 NALU
 * 一帧帧下发给 {@link LiveVideoDecoder}，从而复用实时流解码路径来做延时测试。
 *
 * 用一个独立线程模拟发送端：
 *  - 异步模式：按 frameIntervalUs 定时喂一帧（sleep pacing）；
 *  - 同步模式：不主动喂，等 {@link #requestFrame()}（由绘制信号触发）驱动喂一帧；
 *  - 循环：{@link NaluStreamParser} 喂到末尾自动回绕 firstIDR，持续供帧。
 *
 * 与真实实时流的差异：文件流可回绕重喂，故不涉及丢帧不可恢复问题；它只是把
 * LiveVideoDecoder 的输入端接上一个"稳定节拍的帧源"，用于量解码延时。
 */
public class FileStreamFeeder {
    private static final String TAG = "FileStreamFeeder";

    private final NaluStreamParser parser;
    private final LiveVideoDecoder decoder;
    private final int frameIntervalUs;
    private final boolean syncMode;

    private Thread thread;
    private volatile boolean running;

    // 同步模式：绘制信号 → 允许喂一帧
    private final Object gate = new Object();
    private volatile boolean tokenReady;

    public FileStreamFeeder(NaluStreamParser parser, LiveVideoDecoder decoder,
                            int frameIntervalUs, boolean syncMode) {
        this.parser = parser;
        this.decoder = decoder;
        this.frameIntervalUs = frameIntervalUs;
        this.syncMode = syncMode;
    }

    public void start() {
        running = true;
        thread = new Thread(this::loop, "file-feeder");
        thread.start();
    }

    public void stop() {
        running = false;
        synchronized (gate) { gate.notifyAll(); }   // 唤醒可能在等 token 的线程
        if (thread != null) {
            try { thread.join(1000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            thread = null;
        }
    }

    /** 同步模式下由绘制信号触发喂一帧（异步模式忽略）。 */
    public void requestFrame() {
        if (!syncMode) return;
        synchronized (gate) { tokenReady = true; gate.notify(); }
    }

    private void loop() {
        byte[] data = parser.data();
        while (running) {
            if (syncMode) {                          // 等绘制信号放行
                synchronized (gate) {
                    while (running && !tokenReady) {
                        try { gate.wait(); } catch (InterruptedException e) { return; }
                    }
                    tokenReady = false;
                }
                if (!running) break;
            }

            NaluStreamParser.Slice s = parser.next();
            if (s == null) { Log.e(TAG, "no NALU (bad stream)"); break; }

            byte[] nalu = new byte[s.length];         // 切出一个完整 NALU（含起始码）
            System.arraycopy(data, s.offset, nalu, 0, s.length);
            decoder.sendFrame(nalu);

            if (!syncMode) sleepUs(frameIntervalUs);  // 异步模式按帧率节拍
        }
    }

    private static void sleepUs(int us) {
        try {
            Thread.sleep(us / 1000, (int) (us % 1000) * 1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
