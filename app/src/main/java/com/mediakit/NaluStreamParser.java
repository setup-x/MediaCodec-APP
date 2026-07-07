package com.mediakit;

/**
 * H.264 / H.265 裸流（Annex-B）NALU 解析器 —— 纯解析逻辑，无 MediaCodec、无线程。
 *
 * 职责：把一段内存码流（byte[]）按 NALU 起始码切成一片片，供解码器按数据流喂入。
 * 与解码器解耦——同一份解码器既可吃这个文件解析器的输出，也可吃实时推流的帧。
 *
 * 切片语义（与原 native 喂流一致）：
 *  - 首片从 startIndex=0 开始，携带 IDR 前的 SPS/PPS，否则 codec 缺参数集黑屏；
 *  - firstIDR 仅作搜索锚点与末尾回绕点；
 *  - 喂到末尾后回绕到 firstIDR（而非 0），保证循环播放每轮从 IDR 起、参考链完整。
 */
public class NaluStreamParser {

    /** 一个待喂分片：引用原数组的 [offset, offset+length)，零拷贝。 */
    public static final class Slice {
        public final int offset;
        public final int length;
        Slice(int offset, int length) { this.offset = offset; this.length = length; }
    }

    private final byte[] data;
    private final int size;
    private final boolean isHevc;

    private int startIndex = 0;
    private int firstIDR = -1;

    public NaluStreamParser(byte[] data, boolean isHevc) {
        this.data = data;
        this.size = data.length;
        this.isHevc = isHevc;
    }

    /**
     * 取下一个待喂分片；循环流，正常不返回 null。
     * @return 分片；仅当码流无 IDR（异常）时返回 null。
     */
    public Slice next() {
        int start = startIndex;

        int searchFrom;
        if (firstIDR == -1) {                       // 首次：定位第一个 IDR 作锚点
            int i = start;
            while (!isIdrFrame(data, i, isHevc)) {
                i = findByFrame(data, i + 3, size);
                if (i < 0) return null;             // 无 IDR，异常码流
            }
            firstIDR = i;
            searchFrom = i;                         // 但喂流仍从 start(=0) 起，含 SPS/PPS
        } else {
            searchFrom = start;
        }

        int next = findByFrame(data, searchFrom + 3, size);

        int feedStart, feedLen;
        if (next == -1) {                           // 末尾：喂尾部，下轮从 firstIDR 回绕
            feedStart = start;
            feedLen = size - start;
            startIndex = firstIDR;
        } else {
            feedStart = start;
            feedLen = next - start;
            startIndex = next;
        }
        if (feedLen <= 0) return null;
        return new Slice(feedStart, feedLen);
    }

    /** 回到流首，重新开始（重复测试时用）。 */
    public void reset() {
        startIndex = 0;
        firstIDR = -1;
    }

    public byte[] data() { return data; }

    // ========================================================================
    //  NALU 底层辅助（与 native 一致）
    // ========================================================================

    /** 扫描下一个 NALU 起始码 (00 00 00 01 / 00 00 01)，未找到返回 -1。 */
    public static int findByFrame(byte[] d, int start, int end) {
        int limit = end - 4;
        for (int i = start; i < limit; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 0 && d[i + 3] == 1) return i;
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) return i;
        }
        return -1;
    }

    public static boolean isIdrFrame(byte[] d, int off, boolean isHevc) {
        if (isHevc) {
            int t = getH265Type(d, off);
            return (t - 32) >= 0 && (t - 32) < 11;   // 32..42
        }
        return getH264Type(d, off) == 5;
    }

    public static int getH264Type(byte[] d, int off) {
        if ((d[off + 2] & 0xff) == 1) return d[off + 3] & 0x1f;
        if ((d[off + 3] & 0xff) != 1) return 0;
        return d[off + 4] & 0x1f;
    }

    public static int getH265Type(byte[] d, int off) {
        if ((d[off + 3] & 0xff) == 1) return (d[off + 4] & 0xff) ;
        return ((d[off + 2] & 0xff) == 1) ? (d[off + 3] & 0xff) : 0;
    }
}
