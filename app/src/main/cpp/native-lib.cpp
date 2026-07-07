// ============================================================================
//  native-lib.cpp
//
//  基于 NDK AMediaCodec (C API, 同步 dequeue) 的低延时硬件解码测试库。
//  使用 NALU 切片喂流 + 帧率节流，统计每帧 cost = now - pts 的
//  平均/方差/极值/丢帧率，用于评估不同渲染目标与同步模式下的解码延时。
//
//  包名 com.mediakit，故 JNI 符号为 Java_com_mediakit_NativeDecoder_*。
// ============================================================================

#include <jni.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/log.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <sys/system_properties.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>
#include <cstring>
#include <cstdlib>
#include <cstdint>
#include <vector>
#include <list>
#include <thread>
#include <mutex>
#include <condition_variable>
#include <atomic>
#include <chrono>
#include <string>

#include "live_decoder.h"

#define LOG_TAG "native_decoder"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---- flags 位定义 (与 Java TaskController.buildFlag 对齐) ----
#define FLAG_SIZE_MASK   0x3      // bit0-1: 0=1080P 1=720P 2=4K
#define FLAG_H265        (1 << 2)
#define FLAG_AUTO_FINISH (1 << 5)
#define FLAG_FPS_60_70   (1 << 6)
#define FLAG_FPS_60_80   (1 << 7)
#define FLAG_FPS_70      (1 << 8)
#define FLAG_FPS_80      (1 << 9)
#define FLAG_FPS_90      (1 << 10)
#define FLAG_FPS_30      (1 << 11)
#define FLAG_FPS_50      (1 << 12)

// MTK ES 私有数据里的 344 字节 base64 常量
static const char kMtkBase64[] =
    "BjEw4RD05uz4/PEGBY+4kKiLCXhNmtu6LTddXzv+y8tcSaXgG"
    "STDuup/nPD4MAA3EIOzj+HLvxjbjjHbx170PSRIBmooLnrr1"
    "syt9nQ+42BXT67mvM+/b+vZXi2Okt4BhmWSk9gxu4hnj2UOT"
    "XW44A8Akhc2dtfwhAcztPSe9Izrg5YwY8mMjAIhi1Z+lWDrG"
    "VVt1kkrx++eXoeVCdV/mi4IFoa+43ui/49MrRynvSGdwynD/"
    "Z/ftutG4uugrJadOcF+t2fx4rQeX0PwtUHyAIxSpM7Ue9wfB"
    "tXj4DTjshvFQyR0uAVFBMHDkMqDOsLOShzUELYrUFfNTKsQT"
    "t6N/A==";

// ============================================================================
//  NALU 辅助函数
// ============================================================================
static int getH265Type(const uint8_t* data, int off) {
    const uint8_t* p = data + off;
    if (p[3] == 1) return p[4];
    return (p[2] == 1) ? p[3] : 0;
}

static int getH264Type(const uint8_t* data, int off) {
    const uint8_t* p = data + off;
    if (p[2] == 1) return p[3] & 0x1f;
    if (p[3] != 1) return 0;
    return p[4] & 0x1f;
}

// 扫描下一个 NALU 起始码 (00 00 00 01 / 00 00 01) 位置，未找到返回 -1
static int findByFrame(const uint8_t* data, int start, int end) {
    int limit = end - 4;
    for (int i = start; i < limit; i++) {
        if (data[i] == 0 && data[i+1] == 0 && data[i+2] == 0 && data[i+3] == 1) return i;
        if (data[i] == 0 && data[i+1] == 0 && data[i+2] == 1) return i;
    }
    return -1;
}

static bool isIdrFrame(const uint8_t* data, int off, bool isHevc) {
    if (isHevc) {
        int t = getH265Type(data, off);
        return (unsigned)(t - 32) < 11u;     // 32..42
    }
    return getH264Type(data, off) == 5;
}

// ============================================================================
//  Decoder
// ============================================================================
class Decoder {
public:
    AMediaCodec* codec = nullptr;
    void (*callback)(int) = nullptr;     // 完成回调 → Java notify(1)

    // 码流
    const uint8_t* buf = nullptr;
    int  size = 0;
    int  startIndex = 0;
    int  firstIDR = -1;

    // 配置
    bool isHevc = false;
    bool autoFinish = false;
    bool mtkFlag = false;
    int  frameIntervalUs = 16666;        // 60fps 默认
    int  jitterUs = 0;

    // 运行
    std::atomic<bool> running{false};
    std::atomic<bool> stopped{true};     // 生命周期哨兵：true=已停止/未启动，stopCodec 幂等依据
    int  frameReqFlag = 0;
    int64_t baselineUs = 0;              // requestFrame 节流基准

    // 线程
    std::thread* inputThread = nullptr;
    std::thread* outputThread = nullptr;

    // 统计
    int  badCount[100] = {0};
    int  realBadCount[100] = {0};
    std::list<int> costList;             // 每帧 cost (μs)
    int64_t startTimeUs = 0;
    int64_t frameCounter = 0;

    // 同步
    std::mutex mutex;
    std::condition_variable cv;

    // JNI
    JNIEnv* env = nullptr;

    // ---- 方法 ----
    void parse_options(AMediaFormat* fmt, unsigned int flags);
    void config(unsigned int flags, ANativeWindow* win);
    void runCodec(const void* buf, int size, ANativeWindow* win, void (*cb)(int));
    std::vector<int> stopCodec();
    void requestFrame();
    void setJNIEnv(JNIEnv* e) { env = e; }
    std::string getCurrentPackageName();
    void setMTKESInfo();
    int  makeMTKEsData();
    ~Decoder();
};

// ---- parse_options: flags → MediaFormat key + 创建 codec ----
void Decoder::parse_options(AMediaFormat* fmt, unsigned int flags) {
    int w, h;
    switch (flags & FLAG_SIZE_MASK) {
        case 1:  w = 1280; h = 720;  break;   // 720P
        case 2:  w = 3840; h = 2160; break;   // 4K
        default: w = 1920; h = 1080; break;   // 1080P
    }
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH,  w);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, h);
    // 按分辨率给足输入 buffer（不限制分辨率），下限 4MB。避免大 IDR 被截断。
    {
        long need = (long)w * h * 3 / 2;
        if (need < 4 * 1024 * 1024) need = 4 * 1024 * 1024;
        AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_MAX_INPUT_SIZE, (int32_t)need);
    }

    isHevc = (flags & FLAG_H265) != 0;
    const char* mime = isHevc ? "video/hevc" : "video/avc";
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, mime);
    codec = AMediaCodec_createDecoderByType(mime);

    // 帧率间隔 / 抖动
    if      (flags & FLAG_FPS_60_70) { jitterUs = 4000; }
    else if (flags & FLAG_FPS_60_80) { jitterUs = 6000; }
    else if (flags & FLAG_FPS_70)    { frameIntervalUs = 14286; }
    else if (flags & FLAG_FPS_80)    { frameIntervalUs = 12500; }
    else if (flags & FLAG_FPS_90)    { frameIntervalUs = 11111; }
    else if (flags & FLAG_FPS_30)    { frameIntervalUs = 33333; }
    else if (flags & FLAG_FPS_50)    { frameIntervalUs = 20000; }
    else                             { frameIntervalUs = 16666; }

    autoFinish = (flags & FLAG_AUTO_FINISH) != 0;
}

// ---- config: 低延时配置 + configure + MTK 探测 ----
// 低延时三件套均为 setInt32(key, 1)。
void Decoder::config(unsigned int flags, ANativeWindow* win) {
    // 不在此 acquire：window 生命周期由调用方(startDecode)的 fromSurface/release 配对管理，
    // configure 时 codec 会自行持有所需引用。此处多加 acquire 会导致引用计数泄漏、window 永不释放。
    AMediaFormat* fmt = AMediaFormat_new();
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, 60);
    AMediaFormat_setInt32(fmt, "low-latency", 1);
    AMediaFormat_setInt32(fmt, "vendor.low-latency.enable", 1);
    AMediaFormat_setInt32(fmt, "vendor.START.low-latency.enable", 1);

    parse_options(fmt, flags);

    char prop[32] = {0};
    __system_property_get("ro.build.version.sdk", prop);
    int apiLevel = atoi(prop);
    LOGI("api level %d", apiLevel);

    // Android 10+ 直接 configure；低版本先试 flag=2(SECURE) 失败再回退 0。
    media_status_t r;
    if (apiLevel >= 29) {
        r = AMediaCodec_configure(codec, fmt, win, nullptr, 0);
    } else {
        r = AMediaCodec_configure(codec, fmt, win, nullptr, 2);
        if ((int32_t)r < 0) r = AMediaCodec_configure(codec, fmt, win, nullptr, 0);
    }
    AMediaFormat_delete(fmt);

    // 探测 MTK chipID
    AMediaFormat* outFmt = AMediaCodec_getOutputFormat(codec);
    if (outFmt) {
        const char* chip = nullptr;
        if (AMediaFormat_getString(outFmt, "vendor.START.get-chipID", &chip) && chip && chip[0]) {
            LOGI("get mtk vendor.START.get-chipID, value is %s", chip);
            mtkFlag = true;
        }
    }
    LOGI("config result %d, use tags num 3", r);
}

void Decoder::setMTKESInfo() {
    AMediaFormat* outFmt = AMediaCodec_getOutputFormat(codec);
    if (!outFmt) return;
    const char* chip = nullptr;
    if (!AMediaFormat_getString(outFmt, "vendor.START.get-chipID", &chip) || !chip || !chip[0]) return;
    LOGI("get mtk vendor.START.get-chipID, value is %s", chip);
    mtkFlag = true;
}

// ---- makeMTKEsData: 构造 Tencent-START 私有 ES 投喂 ----
// 段1: "Tencent-START\0" + u32(nameLen) + 包名
// 段2: "Tencent-START\0" + u32(344) + 344 字节 base64
int Decoder::makeMTKEsData() {
    ssize_t index;
    while ((index = AMediaCodec_dequeueInputBuffer(codec, 10000)) < 0) usleep(1000);
    size_t outSize = 0;
    uint8_t* inBuf = AMediaCodec_getInputBuffer(codec, index, &outSize);
    if (!inBuf) return -1;

    std::string pkg = getCurrentPackageName();
    size_t nameLen = pkg.size();
    size_t need = 18 + nameLen + 18 + 344;
    if (outSize < need) {                           // input buffer 不足以容纳私有 ES
        LOGE("makeMTKEsData: input buffer %zu < need %zu", outSize, need);
        return -1;
    }

    memcpy(inBuf, "Tencent-START", 13);
    inBuf[13] = 0;
    *(uint32_t*)(inBuf + 14) = (uint32_t)nameLen;
    memcpy(inBuf + 18, pkg.data(), nameLen);

    size_t off = 18 + nameLen;
    memcpy(inBuf + off, "Tencent-START", 13);
    inBuf[off + 13] = 0;
    *(uint32_t*)(inBuf + off + 14) = 344;
    memcpy(inBuf + off + 18, kMtkBase64, 344);

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t ptsUs = (int64_t)ts.tv_sec * 1000000 + ts.tv_nsec / 1000;
    media_status_t ret = AMediaCodec_queueInputBuffer(codec, index, 0, need, ptsUs, 0);
    LOGI("makeMTKEsData ret is %d", ret);
    return ret;
}

// ---- getCurrentPackageName: ActivityThread.currentActivityThread().getApplication().getPackageName() ----
std::string Decoder::getCurrentPackageName() {
    if (!env) return std::string();
    JNIEnv* e = env;
    jclass cls = e->FindClass("android/app/ActivityThread");
    if (!cls) return std::string();
    jmethodID mid = e->GetStaticMethodID(cls, "currentActivityThread", "()Landroid/app/ActivityThread;");
    jobject at = e->CallStaticObjectMethod(cls, mid);
    if (!at) return std::string();
    mid = e->GetMethodID(cls, "getApplication", "()Landroid/app/Application;");
    jobject app = e->CallObjectMethod(at, mid);
    if (!app) return std::string();
    jclass appCls = e->GetObjectClass(app);
    mid = e->GetMethodID(appCls, "getPackageName", "()Ljava/lang/String;");
    jstring jpkg = (jstring)e->CallObjectMethod(app, mid);
    if (!jpkg) return std::string();

    const char* chars = e->GetStringUTFChars(jpkg, nullptr);
    std::string result(chars ? chars : "");
    e->ReleaseStringUTFChars(jpkg, chars);
    e->DeleteLocalRef(jpkg);
    e->DeleteLocalRef(appCls);
    e->DeleteLocalRef(app);
    e->DeleteLocalRef(at);
    e->DeleteLocalRef(cls);
    return result;
}

// ---- onInputAvailable: NALU 切片喂流 ----
// 喂流始终从"旧 startIndex"开始(firstIDR 只作搜索起点/回绕点)，
// 否则首次会跳过 IDR 前的 SPS/PPS → codec 无法解码 → 黑屏。
static void onInputAvailable(AMediaCodec* codec, Decoder* thiz, int index) {
    if (index < 0) return;
    const uint8_t* buf = thiz->buf;
    int size  = thiz->size;
    int start = thiz->startIndex;          // 旧 startIndex (首次=0, 含 SPS/PPS)

    // 首次：找到第一个 IDR 作为搜索锚点 (不改动 start)
    int searchFrom;
    if (thiz->firstIDR == -1) {
        int i = start;
        while (!isIdrFrame(buf, i, thiz->isHevc))
            i = findByFrame(buf, i + 3, size);
        thiz->firstIDR = i;
        searchFrom = i;                  // 首帧从 firstIDR+3 搜（确保首喂含 SPS/PPS/IDR）
    } else {
        searchFrom = start;              // 后续从当前 startIndex+3 搜
    }
    // 从 searchFrom+3 找下一帧边界
    int next = findByFrame(buf, searchFrom + 3, size);

    int feedStart, feedLen;
    if (next == -1) {                       // 到末尾：喂剩余尾部，下次从 firstIDR 回绕
        feedStart = start;
        feedLen   = size - start;
        thiz->startIndex = thiz->firstIDR;
    } else {
        feedStart = start;
        feedLen   = next - start;
        thiz->startIndex = next;
    }

    if (feedLen <= 0) return;               // 无可喂内容，等下次调用

    size_t outSize = 0;
    uint8_t* inBuf = AMediaCodec_getInputBuffer(codec, index, &outSize);
    if (!inBuf) return;
    if (feedLen > (int)outSize) feedLen = (int)outSize;
    memcpy(inBuf, buf + feedStart, feedLen);

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t nowUs = (int64_t)ts.tv_sec * 1000000 + ts.tv_nsec / 1000;

    bool isIdr = isIdrFrame(buf, feedStart, thiz->isHevc);
    LOGI("decode input, current: %lld, number: %d, isIdr: %s, buffer index: %d",
         (long long)nowUs, thiz->frameReqFlag, isIdr ? "true" : "false", index);

    if (AMediaCodec_queueInputBuffer(codec, index, 0, feedLen, nowUs, 0) != AMEDIA_OK) return;
}

// ---- onOutputAvailable: 出帧统计 ----
static void onOutputAvailable(AMediaCodec* codec, Decoder* thiz, int index, AMediaCodecBufferInfo* info) {
    if (index < 0) return;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t nowUs = (int64_t)ts.tv_sec * 1000000 + ts.tv_nsec / 1000;
    int64_t pts  = info->presentationTimeUs;
    int64_t cost = nowUs - pts;
    int64_t counter = thiz->frameCounter;

    if (counter >= 201) {                       // 跳过前 201 帧热身
        if (cost >= 10001) {                    // >10ms
            int bucket = (int)((nowUs - thiz->startTimeUs) / 1200000000LL); // 20 分钟桶
            if (bucket < 0) bucket = 0;
            if (bucket < 100) thiz->badCount[bucket]++;
            if (cost > thiz->frameIntervalUs && bucket < 100)
                thiz->realBadCount[bucket]++;   // 丢帧
        }
        thiz->costList.push_back((int)cost);
    }

    LOGI("decode output, cost: %lld, source: %lld, current: %lld, buffer index: %d",
         (long long)cost, (long long)pts, (long long)nowUs, index);
    AMediaCodec_releaseOutputBuffer(codec, index, true);
    thiz->frameCounter++;

    if (thiz->autoFinish && cost >= 10001 && counter >= 201 && thiz->callback)
        thiz->callback(1);
}

// ---- 线程入口 ----
// 输入线程: dequeue → 喂帧 → 按目标帧率 pacing (cv.wait_for interval)。
// 同步模式下 requestFrame 的 notify_one 会提前唤醒输入线程，但其作用是
// 对齐绘制信号而非阻塞——喂帧节奏始终由 interval 兜底，不会卡死。
static void inputThreadLoop(Decoder* thiz) {
    setpriority(PRIO_PROCESS, 0, -8);           // 提升输入线程优先级，降低喂帧抖动
    AMediaCodec* codec = thiz->codec;
    while (thiz->running) {
        int idx = AMediaCodec_dequeueInputBuffer(codec, 10000);
        if (idx < 0) {
            std::unique_lock<std::mutex> lk(thiz->mutex);
            thiz->cv.wait_for(lk, std::chrono::milliseconds(1));
            continue;
        }
        thiz->frameReqFlag++;
        onInputAvailable(codec, thiz, idx);

        // 按 target fps 有限等待
        std::unique_lock<std::mutex> lk(thiz->mutex);
        thiz->cv.wait_for(lk, std::chrono::microseconds(thiz->frameIntervalUs));
    }
}
static void outputThreadLoop(Decoder* thiz) {
    setpriority(PRIO_PROCESS, 0, -8);
    AMediaCodec* codec = thiz->codec;
    while (thiz->running) {
        AMediaCodecBufferInfo info;
        int idx = AMediaCodec_dequeueOutputBuffer(codec, &info, 10000);
        if (idx >= 0) onOutputAvailable(codec, thiz, idx, &info);
        else if (idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED)
            AMediaCodec_getOutputFormat(codec);
    }
}

// ---- runCodec: 启动器 ----
void Decoder::runCodec(const void* buf, int size, ANativeWindow* win, void (*cb)(int)) {
    callback = cb;
    costList.clear();
    memset(badCount, 0, sizeof(badCount));
    memset(realBadCount, 0, sizeof(realBadCount));
    this->buf = (const uint8_t*)buf;
    this->size = size;
    startIndex = 0;
    firstIDR = -1;
    running = true;
    stopped = false;

    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    startTimeUs = (int64_t)ts.tv_sec * 1000000 + ts.tv_nsec / 1000;
    frameCounter = 0;

    AMediaCodec_start(codec);
    if (mtkFlag) makeMTKEsData();

    inputThread  = new std::thread(inputThreadLoop, this);
    outputThread = new std::thread(outputThreadLoop, this);
    LOGI("started %d", 0);
}

// ---- stopCodec: 停止 + 收集统计 ----
std::vector<int> Decoder::stopCodec() {
    // 幂等：surfaceDestroyed→stopTask、手动停止、析构可能并发/重复进入，
    // 已停止时直接返回空统计，避免对 nullptr codec 调 stop/delete 崩溃。
    if (stopped.exchange(true)) return std::vector<int>();
    running = false;
    cv.notify_all();   // 唤醒可能在 wait_for 的输入线程，使其立即退出
    if (inputThread)  { inputThread->join();  delete inputThread;  inputThread = nullptr; }
    if (outputThread) { outputThread->join(); delete outputThread; outputThread = nullptr; }
    if (codec) {
        AMediaCodec_stop(codec);
        AMediaCodec_delete(codec);
        codec = nullptr;
    }

    std::vector<int> result;
    result.reserve(200 + costList.size());
    for (int i = 0; i < 100; i++) result.push_back(badCount[i]);
    for (int i = 0; i < 100; i++) result.push_back(realBadCount[i]);
    for (int v : costList) result.push_back(v);
    return result;
}

// ---- requestFrame: 2000us 节流, notify_one 唤醒输入线程 ----
void Decoder::requestFrame() {
    if (!running) return;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t nowUs = (int64_t)ts.tv_sec * 1000000 + ts.tv_nsec / 1000;
    if (nowUs - baselineUs < 2000) return;     // 节流：两次触发至少间隔 2ms
    baselineUs = nowUs;                        // 更新基准，否则节流失效
    frameReqFlag = 0;
    std::lock_guard<std::mutex> lk(mutex);
    cv.notify_one();
}

Decoder::~Decoder() {
    if (running) stopCodec();
}

// ============================================================================
//  全局 + JNI 回调
// ============================================================================
static JavaVM* g_javaVM = nullptr;
static jobject g_nativeRef = nullptr;
static Decoder g_decoder;
static std::mutex g_lifecycleMutex;   // 序列化 startDecode/stopDecode，保护 g_nativeRef 生命周期

// native 完成 → 回调 Java NativeDecoder.notify(1)
static void notifyCallback(int code) {
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_javaVM->GetEnv((void**)&env, JNI_VERSION_1_4) != JNI_OK) {
        if (g_javaVM->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    if (g_nativeRef) {
        jclass cls = env->GetObjectClass(g_nativeRef);
        jmethodID mid = env->GetMethodID(cls, "notify", "(I)V");
        if (mid) env->CallVoidMethod(g_nativeRef, mid, code);
        env->DeleteLocalRef(cls);
    }
    if (attached) g_javaVM->DetachCurrentThread();
}

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    g_javaVM = vm;
    return JNI_VERSION_1_4;
}

JNIEXPORT void JNICALL
Java_com_mediakit_NativeDecoder_startDecode(JNIEnv* env, jobject thiz,
        jobject surface, jobject byteBuffer, jint flags) {
    std::lock_guard<std::mutex> lk(g_lifecycleMutex);
    g_decoder.stopCodec();   // 幂等：若上一路未停干净，先收尾，避免线程/codec 泄漏

    if (g_nativeRef == nullptr) g_nativeRef = env->NewGlobalRef(thiz);
    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    void* buf = env->GetDirectBufferAddress(byteBuffer);
    jlong size = env->GetDirectBufferCapacity(byteBuffer);

    g_decoder.setJNIEnv(env);
    g_decoder.config((unsigned int)flags, win);
    g_decoder.runCodec(buf, (int)size, win, notifyCallback);

    ANativeWindow_release(win);   // 配对 fromSurface 的 +1 引用；codec 已在 configure 时持有自己的引用
}

JNIEXPORT jintArray JNICALL
Java_com_mediakit_NativeDecoder_stopDecode(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lk(g_lifecycleMutex);
    std::vector<int> stats = g_decoder.stopCodec();
    jintArray arr = env->NewIntArray((jsize)stats.size());
    if (!arr) return nullptr;
    env->SetIntArrayRegion(arr, 0, (jsize)stats.size(), stats.data());
    if (g_nativeRef) {
        env->DeleteGlobalRef(g_nativeRef);
        g_nativeRef = nullptr;
    }
    return arr;
}

JNIEXPORT void JNICALL
Java_com_mediakit_NativeDecoder_requestFrame(JNIEnv*, jobject) {
    g_decoder.requestFrame();
}

JNIEXPORT void JNICALL
Java_com_mediakit_NativeDecoder_setSyncMode(JNIEnv*, jobject, jboolean enabled) {
    // 同步节流由 Java 端 requestFrame 驱动；native 仅用 frameIntervalUs 兜底，
    // 此处不阻塞输入线程。退出同步模式时唤醒可能阻塞的输入线程。
    if (!enabled) g_decoder.cv.notify_all();
}

// ============================================================================
//  实时流解码器 JNI 桥（com.mediakit.H264PlayApi）
//
//  指针实例模型：nativeCreate 返回 LiveDecoder* （以 jlong 传回 Java）。
//  bindBuffer 绑定 DirectByteBuffer（复用 TCP 接收缓冲），setVideoFrame(len) 从
//  绑定 buffer 取一个完整 Annex-B 包解码上屏。数据在 native，零跨层拷贝。
//  符号绑定包名+类名，不可更改（对齐原 ffmpeg 软解 API，硬解无缝替换）。
// ============================================================================

// 每个 H264PlayApi 实例持有一个 Surface window，随 destroy 释放。
static std::mutex g_liveWinMutex;

JNIEXPORT jlong JNICALL
Java_com_mediakit_H264PlayApi_nativeCreate(JNIEnv*, jobject, jint videoType) {
    live::LiveDecoder* d = live::create((int)videoType);
    return reinterpret_cast<jlong>(d);
}

JNIEXPORT void JNICALL
Java_com_mediakit_H264PlayApi_nativeDestroy(JNIEnv*, jobject, jlong ptr) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    live::destroy(d);
}

JNIEXPORT void JNICALL
Java_com_mediakit_H264PlayApi_nativeBindBuffer(JNIEnv* env, jobject,
        jlong ptr, jobject buf) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    if (!d) return;
    void* addr = env->GetDirectBufferAddress(buf);
    jlong cap = env->GetDirectBufferCapacity(buf);
    live::bindBuffer(d, addr, (int)cap);
}

JNIEXPORT void JNICALL
Java_com_mediakit_H264PlayApi_nativeSetResolution(JNIEnv*, jobject,
        jlong ptr, jint w, jint h) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    live::setResolution(d, (int)w, (int)h);
}

JNIEXPORT void JNICALL
Java_com_mediakit_H264PlayApi_nativeUpdateResolution(JNIEnv*, jobject,
        jlong ptr, jint w, jint h) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    live::updateResolution(d, (int)w, (int)h);
}

JNIEXPORT jboolean JNICALL
Java_com_mediakit_H264PlayApi_nativeSetVideoSurface(JNIEnv* env, jobject,
        jlong ptr, jobject surface) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    if (!d) return JNI_FALSE;
    std::lock_guard<std::mutex> lk(g_liveWinMutex);
    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    if (!win) return JNI_FALSE;
    bool ok = live::setSurface(d, win);
    // codec 已在 configure 时持有 window 引用，这里释放本次 fromSurface 的 +1
    ANativeWindow_release(win);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_mediakit_H264PlayApi_nativeUpdateVideoSurface(JNIEnv*, jobject, jlong ptr) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    live::updateSurface(d);
}

JNIEXPORT void JNICALL
Java_com_mediakit_H264PlayApi_nativeSetVideoFrame(JNIEnv*, jobject,
        jlong ptr, jint len) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    live::setVideoFrame(d, (int)len);
}

JNIEXPORT jint JNICALL
Java_com_mediakit_H264PlayApi_nativeGetResolution(JNIEnv*, jobject, jlong ptr) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    return (jint)live::getResolution(d);
}

JNIEXPORT jint JNICALL
Java_com_mediakit_H264PlayApi_nativeGetFrameNum(JNIEnv*, jobject, jlong ptr) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    return (jint)live::getFrameNum(d);
}

JNIEXPORT jint JNICALL
Java_com_mediakit_H264PlayApi_nativeGetAvgLatencyUs(JNIEnv*, jobject, jlong ptr) {
    auto* d = reinterpret_cast<live::LiveDecoder*>(ptr);
    return (jint)live::getAvgLatencyUs(d);
}

}  // extern "C"
