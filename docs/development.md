# MediaCodecApp 开发文档

## 1. 技术栈

- Android 应用工程
- Java 8
- Gradle Android Plugin
- Android SDK 33
- minSdk 28
- targetSdk 33
- NDK 21.4.7075529
- CMake 3.18.1
- NDK `AMediaCodec`
- Java `MediaCodec`
- OpenGL ES 2.0

## 2. 工程结构

```text
MediaCodecApp
├── app
│   ├── build.gradle
│   └── src/main
│       ├── AndroidManifest.xml
│       ├── assets
│       │   ├── h264_720P.dat
│       │   ├── h264_1080P.dat
│       │   ├── h264_4K.dat
│       │   ├── h265_720P.dat
│       │   ├── h265_1080P.dat
│       │   └── h265_4K.dat
│       ├── cpp
│       │   ├── CMakeLists.txt
│       │   ├── native-lib.cpp
│       │   ├── live_decoder.h
│       │   └── live_decoder.cpp
│       ├── java/com/mediakit
│       │   ├── MainActivity.java
│       │   ├── GridActivity.java
│       │   ├── TaskController.java
│       │   ├── IDecoder.java
│       │   ├── NativeDecoder.java
│       │   ├── LiveStreamDecoder.java
│       │   ├── LiveVideoDecoder.java
│       │   ├── FileStreamFeeder.java
│       │   ├── NaluStreamParser.java
│       │   ├── H264PlayApi.java
│       │   ├── GridDecodeCell.java
│       │   ├── DecoderGLSurfaceView.java
│       │   ├── DriverView.java
│       │   └── Result.java
│       └── res/layout
│           ├── activity_main.xml
│           └── activity_grid.xml
├── build.gradle
├── settings.gradle
└── gradle/wrapper
```

## 3. 模块职责

### 3.1 UI 层

`MainActivity`

- 单路解码测试入口。
- 负责初始化参数选择控件。
- 负责切换渲染目标。
- 负责展示测试结果。
- 负责进入多宫格页面。

`GridActivity`

- 多宫格并发解码测试入口。
- 动态创建 1/4/6/9/12/16 宫格。
- 控制全开、全停和单格启停。
- 每秒刷新各格子的 FPS 和分辨率。

### 3.2 控制层

`TaskController`

- 单路测试的核心控制器。
- 管理 Surface 生命周期。
- 管理测试参数。
- 根据测试模式创建 `NativeDecoder` 或 `LiveStreamDecoder`。
- 管理开始、停止、自动停止和同步触发。

`IDecoder`

- 单路解码器公共接口。
- 当前有两个实现：
  - `NativeDecoder`
  - `LiveStreamDecoder`

### 3.3 文件模式解码

`NativeDecoder`

- Java 到 JNI 的桥接类。
- 对应 `native-lib.cpp` 中的 `Java_com_mediakit_NativeDecoder_*` 方法。
- 负责启动 native 解码、停止 native 解码、触发同步帧请求和解析 native 统计结果。

`native-lib.cpp`

- 构建为 `native-lib.so`。
- 使用 NDK `AMediaCodec` 执行硬件解码。
- 包含单路文件测试用的全局 `Decoder`。
- 也暴露 `H264PlayApi` 使用的 native 实例接口。

### 3.4 实时流模式解码

`LiveStreamDecoder`

- 将 assets 裸流包装成实时流测试路径。
- 创建 `LiveVideoDecoder`。
- 创建 `NaluStreamParser` 和 `FileStreamFeeder`。
- 对外实现统一的 `IDecoder` 接口。

`LiveVideoDecoder`

- 使用 Java `MediaCodec.Callback` 异步解码。
- 实现低延时配置、有界队列、保关键帧、超时丢帧和延时统计。
- 更接近真实实时流解码场景。

`FileStreamFeeder`

- 使用独立线程模拟实时数据源。
- 非同步模式下按目标帧率主动喂帧。
- 同步模式下等待 `requestFrame()` 信号再喂帧。

`NaluStreamParser`

- 解析 H.264/H.265 Annex-B 裸流。
- 输出包含起始码的 NALU 切片。
- 支持循环播放和 IDR 回绕。

### 3.5 多宫格解码

`GridDecodeCell`

- 管理单个宫格的解码生命周期。
- 每个格子拥有独立 `SurfaceView`、`H264PlayApi`、`DirectByteBuffer` 和 feeder 线程。

`H264PlayApi`

- 多宫格 native 解码 API。
- 使用指针实例模型，每个 Java 对象对应一个 native `LiveDecoder`。
- 支持绑定 `DirectByteBuffer`、设置 Surface、喂帧、读取 FPS、读取分辨率和读取平均延时。

`live_decoder.cpp`

- native 多实例实时解码实现。
- 使用 NDK `AMediaCodec`。
- 支持 H.264/H.265。
- 支持动态分辨率更新。

### 3.6 渲染辅助

`DecoderGLSurfaceView`

- 使用 `SurfaceTexture + GL_TEXTURE_EXTERNAL_OES` 接收解码输出。
- 使用 OpenGL ES 2.0 将外部纹理绘制到屏幕。

`DriverView`

- 一个 1dp 的自绘 View。
- 在同步模式下通过 `onDraw()` 触发 `TaskController.onUiDraw()`。
- 用于模拟绘制信号驱动解码喂帧。

## 4. 构建配置

### 4.1 Android 配置

关键配置位于 `app/build.gradle`：

```gradle
android {
    namespace 'com.mediakit'
    compileSdk 33
    ndkVersion "21.4.7075529"

    defaultConfig {
        applicationId "com.mediakit"
        minSdk 28
        targetSdk 33
        versionCode 1
        versionName "1.0"
    }
}
```

### 4.2 ABI

当前 native 构建支持：

```gradle
abiFilters 'arm64-v8a', 'armeabi-v7a'
```

### 4.3 CMake

`app/src/main/cpp/CMakeLists.txt` 构建 `native-lib`，源码包括：

- `native-lib.cpp`
- `live_decoder.cpp`

链接库包括：

- `log`
- `android`
- `mediandk`

## 5. 本地构建

Windows PowerShell：

```powershell
.\gradlew.bat assembleDebug
```

生成 APK 路径通常为：

```text
app/build/outputs/apk/debug/app-debug.apk
```

如果 Android Studio 打开项目，直接选择 `app` 运行即可。

## 6. 新增测试码流

### 6.1 命名规则

现有代码按以下规则自动拼接资源名：

```text
{codec}_{resolution}.dat
```

其中：

- H.264 对应 `h264`
- H.265 对应 `h265`
- 分辨率当前支持 `720P`、`1080P`、`4K`

示例：

```text
h264_1080P.dat
h265_4K.dat
```

### 6.2 新增同规格码流

如果只是替换现有规格测试素材：

1. 保持原文件名不变。
2. 将新的 Annex-B 裸流放入 `app/src/main/assets`。
3. 重新构建安装。

### 6.3 新增分辨率

如果要新增 `2K`、`480P` 等分辨率，需要同时修改：

- `MainActivity` 的分辨率 Spinner。
- `GridActivity` 的分辨率 Spinner。
- `TaskController.buildFlag()` 的分辨率 flag。
- `TaskController.getVideoName()` 的资源名映射。
- `LiveStreamDecoder.start()` 的宽高解析。
- `GridActivity.startCell()` 的宽高解析。
- native `native-lib.cpp` 中对应 flags 的宽高解析。

## 7. 新增编码格式

当前只支持：

- H.264 / AVC
- H.265 / HEVC

如果新增编码格式，需要处理：

- UI Spinner 选项。
- Java flags 定义。
- assets 命名规则。
- Java `MediaFormat` MIME 类型。
- native `AMediaCodec_createDecoderByType()` MIME 类型。
- NALU 或码流解析逻辑。
- 关键帧识别逻辑。

新增编码不是单点改动，需要同步修改 Java 和 C++ 两侧。

## 8. JNI 接口说明

### 8.1 NativeDecoder 接口

Java 类：`NativeDecoder`

native 方法：

```java
private native void startDecode(Surface surface, ByteBuffer buffer, int flags);
private native int[] stopDecode();
public native void requestFrame();
public native void setSyncMode(boolean enabled);
```

对应 C++ JNI：

- `Java_com_mediakit_NativeDecoder_startDecode`
- `Java_com_mediakit_NativeDecoder_stopDecode`
- `Java_com_mediakit_NativeDecoder_requestFrame`
- `Java_com_mediakit_NativeDecoder_setSyncMode`

### 8.2 H264PlayApi 接口

Java 类：`H264PlayApi`

native 方法包括：

- `nativeCreate`
- `nativeDestroy`
- `nativeBindBuffer`
- `nativeSetResolution`
- `nativeUpdateResolution`
- `nativeSetVideoSurface`
- `nativeUpdateVideoSurface`
- `nativeSetVideoFrame`
- `nativeGetResolution`
- `nativeGetFrameNum`
- `nativeGetAvgLatencyUs`

该接口使用 `jlong ptr` 保存 native 实例指针，支持多宫格多实例并发。

## 9. flags 约定

单路测试中，Java 和 native 通过 flags 传递配置。

当前 Java 定义位于 `TaskController`：

```java
FLAG_SIZE_1080P = 0
FLAG_SIZE_720P  = 1
FLAG_SIZE_4K    = 2
FLAG_H265       = 1 << 2
FLAG_AUTO_FINISH = 1 << 5
FLAG_FPS_70     = 1 << 8
FLAG_FPS_80     = 1 << 9
FLAG_FPS_90     = 1 << 10
FLAG_FPS_30     = 1 << 11
FLAG_FPS_50     = 1 << 12
```

修改 flags 时必须保持 Java 和 C++ 两侧一致。

## 10. 线程模型

### 10.1 单路文件模式

- Java 主线程负责 UI 和生命周期。
- native 层负责解码线程和统计。
- `TaskController` 停止时从 native 拉取统计结果。

### 10.2 单路实时流模式

- Java 主线程负责 UI 和生命周期。
- `FileStreamFeeder` 使用独立线程模拟输入流。
- `LiveVideoDecoder` 使用 `HandlerThread` 承载 `MediaCodec.Callback`。
- 输入队列和空闲 input index 通过锁保护。

### 10.3 多宫格模式

- 每个 `GridDecodeCell` 使用独立 feeder 线程。
- 每个 `H264PlayApi` 对应独立 native 解码实例。
- 每个格子独立 Surface 输出。

## 11. 资源生命周期注意事项

### 11.1 Surface

- Surface 不可用时不能启动解码。
- Surface 销毁时必须停止解码。
- `TextureView` 创建的 `Surface` 当前由 `TaskController` 持有，切换或销毁时需要关注释放策略。

### 11.2 DirectByteBuffer

- native 解码期间必须保持 Java 层 `DirectByteBuffer` 引用。
- `TaskController` 使用 `mCurrentBuffer` 防止 buffer 在 native 使用期间被 GC。
- 多宫格中，填充 buffer 与 `setVideoFrame()` 必须在同一 feeder 线程完成。

### 11.3 native 指针

- `H264PlayApi.destroy()` 后，该 Java 对象不能继续使用。
- 多宫格停止时必须释放 native 实例，避免 codec 和 Surface 泄漏。

## 12. 调试建议

### 12.1 常用日志 tag

代码中常见 tag：

- `TaskController`
- `native_decoder`
- `LiveVideoDecoder`
- `FileStreamFeeder`
- `GridActivity`
- `GridDecodeCell`

查看日志示例：

```powershell
adb logcat | findstr /i "TaskController LiveVideoDecoder native_decoder GridDecodeCell"
```

### 12.2 黑屏排查

优先检查：

1. Surface 是否已创建。
2. assets 文件是否能加载。
3. 码流是否为 Annex-B 格式。
4. 首帧前是否包含 SPS/PPS 或 VPS/SPS/PPS。
5. H.264/H.265 选择是否与文件实际编码一致。
6. 分辨率配置是否与码流差异过大。
7. native 或 Java codec 是否报 `configure`、`queueInputBuffer`、`dequeueOutputBuffer` 错误。

### 12.3 延时异常排查

优先检查：

1. 目标帧率是否过高。
2. 同步模式是否导致喂帧间隔过长。
3. `LiveVideoDecoder` 是否出现大量 `dropLate` 或 `dropQ`。
4. 设备硬解是否支持当前编码、分辨率和帧率组合。
5. `KEY_LOW_LATENCY` 是否在当前系统版本生效。

### 12.4 多宫格卡顿排查

优先检查：

1. 宫格数量是否超过设备硬解并发能力。
2. 是否选择了 4K 多路。
3. 每格 FPS 是否持续为 0。
4. native 实例是否创建失败。
5. Surface 是否还未 ready。

## 13. 常见开发任务

### 13.1 修改默认参数

默认参数由各 Spinner 的选项顺序决定。要修改默认选择，可以在 `MainActivity.onCreate()` 或 `GridActivity.onCreate()` 中调用对应 Spinner 的 `setSelection()`。

### 13.2 调整测试时长

修改 `MainActivity` 中的：

```java
private static final int[] DURATION_SEC = {0, 10, 30, 60};
```

同时修改时长 Spinner 文案，保证数组和 UI 选项一一对应。

### 13.3 调整实时流队列策略

主要修改 `LiveVideoDecoder`：

- `MAX_QUEUE_SIZE`
- `MAX_RENDER_AGE_US`
- `enqueueDroppingOldest()`
- `onOutputBufferAvailable()`

修改后需要重点验证低端设备、4K、高帧率和弱性能场景。

### 13.4 调整同步触发节奏

主要修改：

- `DriverView.onDraw()`
- `TaskController.onUiDraw()`
- native `requestFrame()` 节流逻辑
- `FileStreamFeeder.requestFrame()`

同步逻辑影响延时统计和画面流畅性，修改后需要同时验证文件模式和实时流模式。

## 14. 验证清单

每次改动解码相关逻辑后，建议至少验证：

- H.264 720P 单路播放
- H.264 1080P 单路播放
- H.265 1080P 单路播放
- 4K 单路播放
- `SurfaceView` 渲染
- `TextureView` 渲染
- `GLSurfaceView` 渲染
- 文件模式延时统计
- 实时流模式延时统计
- 多宫格 4 路并发
- 页面切后台再恢复
- 测试中手动停止
- 固定时长自动停止

## 15. 已知边界

- 项目依赖 Android 硬件解码能力，不同设备表现差异较大。
- `KEY_LOW_LATENCY` 仅 Android R 及以上有标准字段。
- 多路 4K 并发通常受设备硬解实例数、内存带宽和 Surface 合成能力限制。
- 当前内置资源为裸流 `.dat`，不是 MP4、TS、FLV 等容器格式。
- 当前解析器面向 Annex-B 起始码格式，不处理 AVCC/HVCC 长度前缀格式。

