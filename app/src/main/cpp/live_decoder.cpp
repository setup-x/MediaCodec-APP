// ============================================================================
//  live_decoder.cpp
//
//  NDK AMediaCodec 实时流硬件解码器（指针实例模型）。见 live_decoder.h。
//
//  【同步 dequeue 模型】—— 与已验证能出画面的 native-lib.cpp 同款，不用异步回调
//  （NDK 异步回调在部分 SoC/RK 上不稳定）：
//   - 输入线程：dequeueInputBuffer 拿空闲 index → 从 pending 取一包喂；无包则短等；
//   - 输出线程：dequeueOutputBuffer 拿解码帧 → releaseOutputBuffer 上屏；
//   - setVideoFrame：只把数据塞进 pending 队列（有界，超限丢最老非关键包）；
//   - 首关键帧门控：首个关键帧前的包全丢；
//   - 动态分辨率：updateResolution 重建 codec（不依赖自适应，兼容所有设备）。
// ============================================================================
#include "live_decoder.h"

#include <android/native_window.h>
#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <sys/system_properties.h>
#include <sys/resource.h>
#include <unistd.h>
#include <time.h>
#include <cstring>
#include <cstdlib>
#include <vector>
#include <list>
#include <mutex>
#include <condition_variable>
#include <atomic>
#include <thread>

#define LT "live_decoder"
#define LI(...) __android_log_print(ANDROID_LOG_INFO,  LT, __VA_ARGS__)
#define LE(...) __android_log_print(ANDROID_LOG_ERROR, LT, __VA_ARGS__)

namespace live {

static const int MAX_QUEUE_SIZE = 8;                 // 待喂队列上限（吸收抖动）
static const int MIN_INPUT_SIZE = 4 * 1024 * 1024;   // 输入 buffer 下限

static int inputSizeFor(int w, int h) {
    long need = (long)w * h * 3 / 2;
    if (need < MIN_INPUT_SIZE) need = MIN_INPUT_SIZE;
    return (int)need;
}

struct Packet {
    std::vector<uint8_t> data;
    bool keyFrame;
};

static int64_t nowUs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000 + ts.tv_nsec / 1000;
}

// ============================================================================
//  LiveDecoder 实例
// ============================================================================
class LiveDecoder {
public:
    explicit LiveDecoder(int videoType)
        : isHevc(videoType == VIDEO_H265) {}

    bool isHevc;
    AMediaCodec* codec = nullptr;
    std::atomic<bool> running{false};
    bool hasKey = false;
    std::atomic<int64_t> baseUs{-1};   // 首帧输入时刻基准（供延时换算，跨输入/输出线程读）
    std::atomic<int> curRes{0};      // 低16宽 高16高

    int cfgW = 1920, cfgH = 1080;
    ANativeWindow* win = nullptr;

    const uint8_t* boundBuf = nullptr;
    int boundCap = 0;

    std::mutex mutex;                // 保护 pending
    std::condition_variable cv;
    std::list<Packet> pending;

    std::thread* inputThread = nullptr;
    std::thread* outputThread = nullptr;

    std::atomic<int> frameNum{0};    // 上屏帧数（getFrameNum 清零）
    std::atomic<int> statFed{0}, statOut{0}, statDropQ{0};
    std::atomic<int64_t> lastStatUs{-1};

    // 解码延时统计（输入排队→输出出帧）：sum/count，getAvgLatencyUs 读取即清零
    std::atomic<int64_t> latSumUs{0};
    std::atomic<int> latCount{0};

    int64_t nextPtsUs() {
        int64_t t = nowUs();
        if (baseUs.load() < 0) baseUs.store(t);
        return t - baseUs.load();
    }
};

static bool startCodecLocked(LiveDecoder* d);
static void stopCodecLocked(LiveDecoder* d);

// ---- 关键帧检测（含起始码，兼容 3/4 字节；整包首个 NAL 头判定）----
static bool isKeyFrame(const uint8_t* f, int len, bool isHevc) {
    if (!f || len < 5) return false;
    int p;
    if (f[0] == 0 && f[1] == 0 && f[2] == 0 && f[3] == 1) p = 4;
    else if (f[0] == 0 && f[1] == 0 && f[2] == 1) p = 3;
    else return false;
    if (p >= len) return false;
    if (isHevc) {
        int type = (f[p] >> 1) & 0x3f;
        return type == 32 || type == 33 || type == 34 || (type >= 16 && type <= 21);
    } else {
        int type = f[p] & 0x1f;
        return type == 7 || type == 8 || type == 5;
    }
}

// ---- 入队丢最老非关键包（持锁调用）----
static void enqueueDroppingOldest(LiveDecoder* d, Packet&& pkt) {
    d->pending.push_back(std::move(pkt));
    while ((int)d->pending.size() > MAX_QUEUE_SIZE) {
        bool removed = false;
        for (auto it = d->pending.begin(); it != d->pending.end(); ++it) {
            if (!it->keyFrame) { d->pending.erase(it); removed = true; d->statDropQ++; break; }
        }
        if (!removed) { d->pending.pop_front(); d->statDropQ++; }
    }
}

static void maybeLogStats(LiveDecoder* d) {
    int64_t now = nowUs();
    int64_t last = d->lastStatUs.load();
    if (last < 0) { d->lastStatUs = now; return; }
    if (now - last < 1000000) return;
    if (!d->lastStatUs.compare_exchange_strong(last, now)) return;
    int pending;
    { std::lock_guard<std::mutex> lk(d->mutex); pending = (int)d->pending.size(); }
    LI("stat fed=%d out=%d dropQ=%d pending=%d",
       d->statFed.exchange(0), d->statOut.exchange(0), d->statDropQ.exchange(0), pending);
}

// ============================================================================
//  输入线程：dequeue 空闲 index → 从 pending 取一包喂
// ============================================================================
static void inputLoop(LiveDecoder* d) {
    setpriority(PRIO_PROCESS, 0, -8);
    LI("inputLoop start");
    AMediaCodec* codec = d->codec;
    while (d->running) {
        ssize_t idx = AMediaCodec_dequeueInputBuffer(codec, 10000);   // 10ms 超时
        if (idx < 0) continue;

        // 拿到 index 必须用掉，绝不能丢弃（丢了就永久少一个输入 buffer → 最终饥饿）。
        // 持锁等到 pending 有数据再喂；running 变 false 时带 index 退出。
        Packet pkt;
        {
            std::unique_lock<std::mutex> lk(d->mutex);
            while (d->running && d->pending.empty()) {
                d->cv.wait_for(lk, std::chrono::milliseconds(20));
            }
            if (!d->running) break;
            pkt = std::move(d->pending.front());
            d->pending.pop_front();
        }

        size_t cap = 0;
        uint8_t* in = AMediaCodec_getInputBuffer(codec, idx, &cap);
        if (!in) continue;
        int len = (int)pkt.data.size();
        if ((size_t)len > cap) { LE("packet %d > cap %zu, drop", len, cap); continue; }
        memcpy(in, pkt.data.data(), len);
        media_status_t r = AMediaCodec_queueInputBuffer(codec, idx, 0, len, d->nextPtsUs(), 0);
        if (r != AMEDIA_OK) LE("queueInputBuffer failed %d", (int)r);
        else d->statFed++;
    }
    LI("inputLoop exit");
}

// ============================================================================
//  输出线程：dequeue 解码帧 → release 上屏
// ============================================================================
static void outputLoop(LiveDecoder* d) {
    setpriority(PRIO_PROCESS, 0, -8);
    LI("outputLoop start");
    AMediaCodec* codec = d->codec;
    while (d->running) {
        AMediaCodecBufferInfo info;
        ssize_t idx = AMediaCodec_dequeueOutputBuffer(codec, &info, 10000);
        if (idx >= 0) {
            AMediaCodec_releaseOutputBuffer(codec, idx, true);   // 一律上屏
            d->frameNum++;
            d->statOut++;
            // 解码延时 = 出帧时刻 - baseUs - 该帧输入时打的 pts
            int64_t base = d->baseUs.load();
            if (base >= 0 && info.presentationTimeUs >= 0) {
                int64_t lat = nowUs() - base - info.presentationTimeUs;
                if (lat >= 0 && lat < 5000000) {   // 过滤异常样本（>5s 视为无效）
                    d->latSumUs += lat;
                    d->latCount++;
                }
            }
            maybeLogStats(d);
        } else if (idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat* f = AMediaCodec_getOutputFormat(codec);
            if (f) {
                int32_t w = 0, h = 0;
                AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_WIDTH, &w);
                AMediaFormat_getInt32(f, AMEDIAFORMAT_KEY_HEIGHT, &h);
                if (w > 0 && h > 0) d->curRes = (w & 0xffff) | ((h & 0xffff) << 16);
                LI("output format changed %dx%d", w, h);
                AMediaFormat_delete(f);
            }
        }
        // INFO_TRY_AGAIN_LATER 等：继续循环
    }
}

// ============================================================================
//  configure + 启动线程（持锁调用）
// ============================================================================
static bool startCodecLocked(LiveDecoder* d) {
    const char* mime = d->isHevc ? "video/hevc" : "video/avc";
    d->codec = AMediaCodec_createDecoderByType(mime);
    if (!d->codec) { LE("createDecoderByType failed"); return false; }

    AMediaFormat* fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, mime);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH,  d->cfgW);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, d->cfgH);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, inputSizeFor(d->cfgW, d->cfgH));
    AMediaFormat_setInt32(fmt, "low-latency", 1);

    media_status_t r = AMediaCodec_configure(d->codec, fmt, d->win, nullptr, 0);
    AMediaFormat_delete(fmt);
    if (r != AMEDIA_OK) { LE("configure failed %d", (int)r);
        AMediaCodec_delete(d->codec); d->codec = nullptr; return false; }

    if (AMediaCodec_start(d->codec) != AMEDIA_OK) {
        LE("start failed");
        AMediaCodec_delete(d->codec); d->codec = nullptr; return false;
    }

    d->running = true;
    d->inputThread  = new std::thread(inputLoop, d);
    d->outputThread = new std::thread(outputLoop, d);
    return true;
}

// ---- 停止线程 + 释放 codec（持锁进入，内部会临时解锁 join）----
static void stopCodecLocked(LiveDecoder* d) {
    d->running = false;
    d->cv.notify_all();
    // join 前必须放锁：输入线程可能在等 cv/锁
    std::thread* it = d->inputThread;  d->inputThread = nullptr;
    std::thread* ot = d->outputThread; d->outputThread = nullptr;
    d->mutex.unlock();
    if (it) { it->join(); delete it; }
    if (ot) { ot->join(); delete ot; }
    d->mutex.lock();
    if (d->codec) {
        AMediaCodec_stop(d->codec);
        AMediaCodec_delete(d->codec);
        d->codec = nullptr;
    }
    d->pending.clear();
    d->hasKey = false;
    d->baseUs = -1;
}

// ============================================================================
//  接口实现
// ============================================================================
LiveDecoder* create(int videoType) {
    auto* d = new LiveDecoder(videoType);
    LI("create videoType=%d (hevc=%d)", videoType, d->isHevc ? 1 : 0);
    return d;
}

void bindBuffer(LiveDecoder* d, void* addr, int cap) {
    if (!d) return;
    d->boundBuf = static_cast<const uint8_t*>(addr);
    d->boundCap = cap;
}

void setResolution(LiveDecoder* d, int w, int h) {
    if (!d || w <= 0 || h <= 0) return;
    d->cfgW = w;
    d->cfgH = h;
    LI("setResolution %dx%d", w, h);
}

bool setSurface(LiveDecoder* d, ANativeWindow* win) {
    if (!d || !win) return false;
    std::lock_guard<std::mutex> lk(d->mutex);
    if (d->codec) return true;
    ANativeWindow_acquire(win);
    d->win = win;
    bool ok = startCodecLocked(d);
    if (!ok) { ANativeWindow_release(d->win); d->win = nullptr; }
    LI("setSurface %s, cfg=%dx%d", ok ? "ok" : "FAILED", d->cfgW, d->cfgH);
    return ok;
}

void updateSurface(LiveDecoder* d) {
    if (d) LI("updateSurface (no-op)");
}

void updateResolution(LiveDecoder* d, int w, int h) {
    if (!d || w <= 0 || h <= 0) return;
    std::lock_guard<std::mutex> lk(d->mutex);
    if (w == d->cfgW && h == d->cfgH && d->codec) return;
    d->cfgW = w;
    d->cfgH = h;
    if (!d->win) { LE("updateResolution: no window"); return; }
    LI("updateResolution %dx%d, rebuilding", w, h);
    stopCodecLocked(d);
    if (!startCodecLocked(d)) LE("updateResolution: rebuild failed");
}

void setVideoFrame(LiveDecoder* d, int len) {
    if (!d || !d->running || !d->codec) return;
    if (!d->boundBuf || len <= 0 || len > d->boundCap) { LE("setVideoFrame: bad len %d", len); return; }

    const uint8_t* src = d->boundBuf;
    bool key = isKeyFrame(src, len, d->isHevc);
    if (!d->hasKey) {
        if (key) { d->hasKey = true; LI("first keyframe, start decoding. len=%d", len); }
        else return;
    }

    Packet pkt;
    pkt.data.assign(src, src + len);   // 立即拷贝，返回后 buffer 可复用
    pkt.keyFrame = key;

    std::lock_guard<std::mutex> lk(d->mutex);
    enqueueDroppingOldest(d, std::move(pkt));
    d->cv.notify_one();   // 唤醒可能在等数据的输入线程
}

int getResolution(LiveDecoder* d) {
    return d ? d->curRes.load() : 0;
}

int getFrameNum(LiveDecoder* d) {
    return d ? d->frameNum.exchange(0) : 0;
}

int getAvgLatencyUs(LiveDecoder* d) {
    if (!d) return 0;
    int n = d->latCount.exchange(0);
    int64_t sum = d->latSumUs.exchange(0);
    return n > 0 ? (int)(sum / n) : 0;
}

void destroy(LiveDecoder* d) {
    if (!d) return;
    {
        std::lock_guard<std::mutex> lk(d->mutex);
        if (d->codec) stopCodecLocked(d);
        if (d->win) { ANativeWindow_release(d->win); d->win = nullptr; }
    }
    LI("destroy");
    delete d;
}

}  // namespace live
