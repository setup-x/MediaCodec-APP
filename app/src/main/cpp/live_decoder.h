// ============================================================================
//  live_decoder.h
//
//  NDK AMediaCodec 异步实时流硬件解码器（H.264 / H.265，低延时，动态分辨率）。
//
//  指针实例模型：create 返回一个 LiveDecoder* （以 jlong 传回 Java），
//  所有操作按实例进行，支持多路并存。数据经 bindBuffer 绑定的 DirectByteBuffer
//  复用（可直接复用 TCP 接收缓冲），setVideoFrame(len) 从绑定 buffer 取一个完整
//  Annex-B 包（含起始码，可含多个 NALU 如 SPS+PPS+IDR）解码上屏。
//
//  解码采用异步回调 + 两队列会合（待喂包 ⇄ 空闲输入 index），绝不喂空帧；
//  分辨率变化经 updateResolution 重建 codec（不依赖自适应播放，兼容所有设备）。
// ============================================================================
#ifndef MEDIACODEC_LIVE_DECODER_H
#define MEDIACODEC_LIVE_DECODER_H

#include <cstdint>

struct ANativeWindow;

namespace live {

/** 视频编码类型（对应 Java 侧 videoDataType）。 */
enum VideoType { VIDEO_H264 = 0, VIDEO_H265 = 1 };

class LiveDecoder;   // 前置声明，实现细节封装在 .cpp

/** 创建实例（仅分配，不启动 codec；codec 在 setSurface 时启动）。 */
LiveDecoder* create(int videoType);

/** 销毁并回收（销毁后指针不可复用）。 */
void destroy(LiveDecoder* d);

/** 绑定 DirectByteBuffer 基址（setVideoFrame 从此读数据）。 */
void bindBuffer(LiveDecoder* d, void* directBufAddr, int capacity);

/** 设置初始/预期分辨率（setSurface 前调用，作为 configure 初值与自适应基准）。 */
void setResolution(LiveDecoder* d, int w, int h);

/**
 * 更新分辨率（运行中调用）。若新分辨率在自适应上限内，自适应播放自动处理，仅记录；
 * 若超过上限，则重建 codec 以新的上限重新 configure。
 */
void updateResolution(LiveDecoder* d, int w, int h);

/** 设置 Surface 对应的 window 并启动解码。返回 true=成功。 */
bool setSurface(LiveDecoder* d, ANativeWindow* win);

/** Surface 尺寸变化通知（自适应播放通常无需处理，仅记录）。 */
void updateSurface(LiveDecoder* d);

/** 从绑定 buffer 取 len 字节作为一个完整 Annex-B 包解码。首关键帧前丢弃。 */
void setVideoFrame(LiveDecoder* d, int len);

/** 当前解码分辨率：低16位宽、高16位高；未解码成功返回 0。 */
int getResolution(LiveDecoder* d);

/** 取自上次调用以来上屏的帧数（读取即清零）。 */
int getFrameNum(LiveDecoder* d);

/** 取自上次调用以来的平均解码延时（微秒，输入排队→输出出帧）；读取即清零，无样本返回 0。 */
int getAvgLatencyUs(LiveDecoder* d);

}  // namespace live

#endif  // MEDIACODEC_LIVE_DECODER_H
