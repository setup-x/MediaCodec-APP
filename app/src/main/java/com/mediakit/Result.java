package com.mediakit;

// 解码测试结果。布局与 stopDecode() 返回的 int[] 对应：
// [0..99]   = badCount     (每 20 分钟一桶, >10ms 帧数)
// [100..199]= realBadCount (丢帧数, cost > 帧间隔)
// [200..]   = 每帧解码耗时(μs)，用于算平均/方差/极值
public class Result {
    public int average;      // 平均延时 (μs)
    public int deviation;    // 标准差 (μs)
    public int min;
    public int max;
    public int[] badCount;
    public int[] realBadCount;
}
