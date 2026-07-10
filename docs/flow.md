# MediaCodecApp 流程文档

## 1. 项目定位

MediaCodecApp 是一个 Android 硬件解码测试应用，用于验证 H.264/H.265 裸流在不同分辨率、帧率、渲染目标、同步策略和解码实现下的播放与延时表现。

应用包含两个主要页面：

- 单路解码测试页：用于单路播放、延时统计和不同解码路径对比。
- 多宫格解码测试页：用于多路并发硬解压力测试。

## 2. 应用启动流程

1. Android 启动 `MainActivity`。
2. `MainActivity.onCreate()` 加载 `activity_main.xml`。
3. 页面初始化顶部参数栏、视频渲染层和底部结果区。
4. `TaskController` 注册到三类渲染目标：
   - `SurfaceView`
   - `TextureView`
   - `DecoderGLSurfaceView`
5. 当用户点击“开始测试”时，当前 UI 参数被写入 `TaskController`。
6. `TaskController.startTask()` 根据测试模式创建对应解码器并启动解码。

## 3. 单路解码测试流程

### 3.1 用户参数

单路测试页支持以下参数：

- 测试模式：`文件(SO)`、`实时流`
- 渲染目标：`SurfaceView`、`TextureView`、`GLSurfaceView`
- 编码格式：`H.264`、`H.265`
- 分辨率：`1080P`、`720P`、`4K`
- 帧率：`60FPS`、`70FPS`、`80FPS`、`90FPS`、`30FPS`、`50FPS`
- 同步模式：`不要同步`、`即时同步`、`延迟同步`
- 测试时长：`手动停止`、`10秒`、`30秒`、`60秒`

### 3.2 启动步骤

1. 用户点击“开始测试”。
2. `MainActivity` 读取 Spinner 当前选择。
3. `MainActivity` 调用 `TaskController` 的参数设置方法：
   - `setCodec()`
   - `setSize()`
   - `setFps()`
   - `setSyncOption()`
   - `setDuration()`
   - `setTestMode()`
4. `TaskController.startTask()` 检查当前 `Surface` 是否可用。
5. 如果 `Surface` 未就绪，则设置 `mWaitSurface = true`，等待 Surface 回调后继续启动。
6. 如果 `Surface` 已就绪，则加载 `assets` 下对应的测试码流。
7. 根据测试模式创建解码器：
   - `文件(SO)`：创建 `NativeDecoder`
   - `实时流`：创建 `LiveStreamDecoder`
8. 调用 `IDecoder.start(surface, buffer, flags, onDone)` 启动解码。
9. UI 按钮文案切换为“停止”，底部结果区显示“测试中”。

### 3.3 停止步骤

触发停止的方式有三种：

- 用户再次点击按钮。
- 页面进入 `onPause()`。
- 设置了固定测试时长后，到时间自动停止。

停止流程：

1. `TaskController.stopTask()` 移除自动停止回调。
2. 调用当前解码器的 `stop()`。
3. 解码器返回 `Result`。
4. `MainActivity.onTaskStopped()` 将结果显示到底部结果区。

### 3.4 结果统计

结果包含：

- 测试时长
- 平均解码延时
- 延时标准差
- 最大延时
- 最小延时

内部统计单位是微秒，UI 显示时换算为毫秒。

## 4. 文件(SO) 解码流程

文件模式使用 `NativeDecoder`，底层走 `native-lib.so`。

流程如下：

1. Java 层加载 `native-lib`。
2. `NativeDecoder.start()` 调用 JNI `startDecode(surface, buffer, flags)`。
3. C++ 层从 `DirectByteBuffer` 读取完整裸流。
4. C++ 层使用 NDK `AMediaCodec` 创建硬件解码器。
5. 根据 flags 设置编码格式、分辨率、帧率和同步策略。
6. 解码线程循环执行：
   - 查找下一段 NALU 或帧数据。
   - 获取输入 buffer。
   - 写入码流数据。
   - 入队解码。
   - 获取输出 buffer。
   - 释放输出 buffer 到 Surface 上屏。
7. C++ 侧记录每帧耗时。
8. 停止时 JNI `stopDecode()` 返回统计数组。
9. `NativeDecoder.stop()` 将数组转换为 `Result`。

该模式主要用于复用原始 native 测试路径，适合对比 NDK 同步 dequeue 解码性能。

## 5. 实时流解码流程

实时流模式使用 `LiveStreamDecoder`，核心解码器是 `LiveVideoDecoder`。

流程如下：

1. `LiveStreamDecoder.start()` 将 `DirectByteBuffer` 复制为 `byte[]`。
2. 根据 flags 解析编码格式、分辨率、帧率和自动结束配置。
3. 创建 `LiveVideoDecoder`。
4. `LiveVideoDecoder.start()` 使用 Java `MediaCodec` 创建硬件解码器。
5. 配置低延时相关参数：
   - `MediaFormat.KEY_PRIORITY`
   - `MediaFormat.KEY_OPERATING_RATE`
   - Android R 及以上设置 `MediaFormat.KEY_LOW_LATENCY`
6. 创建 `NaluStreamParser` 解析 Annex-B 裸流。
7. 创建 `FileStreamFeeder` 模拟实时数据源。
8. `FileStreamFeeder` 按帧率或同步信号喂入 NALU。
9. `LiveVideoDecoder` 使用 `MediaCodec.Callback` 异步处理输入输出。
10. 输出端统计解码耗时，并根据帧龄决定上屏或丢弃。

实时流模式的目标是模拟真实推流场景，重点观察低延时、队列堆积和丢帧策略。

## 6. 同步模式流程

同步模式通过 `DriverView` 产生绘制信号，并由 `TaskController.onUiDraw()` 驱动解码喂帧。

### 6.1 不要同步

- `FileStreamFeeder` 或 native 解码线程按目标帧率主动喂帧。
- `DriverView` 不参与喂帧节奏。

### 6.2 即时同步

- `DriverView.onDraw()` 触发 `TaskController.onUiDraw()`。
- `TaskController` 立即调用 `mDecoder.requestFrame()`。
- 解码器收到请求后喂入一帧。

### 6.3 延迟同步

- `DriverView.onDraw()` 触发 `TaskController.onUiDraw()`。
- `TaskController` 延迟约 8ms 后调用 `mDecoder.requestFrame()`。
- 用于模拟绘制信号与解码触发之间存在偏移的情况。

## 7. 渲染目标流程

### 7.1 SurfaceView

1. `SurfaceHolder.Callback.surfaceCreated()` 回调。
2. `TaskController` 保存 `holder.getSurface()`。
3. 解码器直接输出到该 Surface。

### 7.2 TextureView

1. `TextureView.SurfaceTextureListener.onSurfaceTextureAvailable()` 回调。
2. `TaskController` 使用 `new Surface(surfaceTexture)` 创建 Surface。
3. 解码器输出到 TextureView 对应 Surface。

### 7.3 GLSurfaceView

1. `DecoderGLSurfaceView` 创建 OpenGL ES 2.0 渲染器。
2. 渲染器创建 `GL_TEXTURE_EXTERNAL_OES`。
3. 渲染器创建绑定该纹理的 `SurfaceTexture`。
4. `TaskController` 将 `SurfaceTexture` 包装为 Surface。
5. 解码器输出到 SurfaceTexture。
6. GL 线程在 `onDrawFrame()` 中调用 `updateTexImage()`，再将外部纹理绘制到屏幕。

## 8. 多宫格解码流程

多宫格页面由 `GridActivity` 管理。

### 8.1 页面初始化

1. `GridActivity.onCreate()` 加载 `activity_grid.xml`。
2. 初始化宫格数、编码格式、分辨率、帧率 Spinner。
3. 默认构建 1 宫格。
4. 每秒刷新每个格子的 FPS 和分辨率状态。

### 8.2 构建宫格

1. 用户选择宫格数量。
2. `GridActivity.buildGrid()` 停止当前全部格子。
3. 清空 `GridLayout`。
4. 根据宫格数量设置行列数。
5. 动态创建每个格子：
   - `FrameLayout`
   - `SurfaceView`
   - 状态 `TextView`
   - `GridDecodeCell`

支持的宫格数量：

- 1
- 4
- 6
- 9
- 12
- 16

### 8.3 单格启动

1. 用户点击某个格子，或点击“全开”。
2. `GridActivity.startCell()` 加载对应 assets 裸流。
3. 创建或复用该格子的 `GridDecodeCell`。
4. `GridDecodeCell` 创建 `H264PlayApi`。
5. `H264PlayApi` 通过 JNI 创建 C++ `LiveDecoder` 实例。
6. 单格 feeder 线程循环解析 NALU 并按帧率喂入 native 解码器。
7. native 解码器将视频输出到该格子的 Surface。

### 8.4 单格停止

1. 用户再次点击该格子，或点击“全停”。
2. `GridDecodeCell.stop()` 停止 feeder 线程。
3. 调用 `H264PlayApi.destroy()` 释放 native 实例。
4. 状态文本恢复为空闲。

## 9. 码流解析流程

`NaluStreamParser` 负责解析 H.264/H.265 Annex-B 裸流。

核心规则：

- 识别 `00 00 01` 和 `00 00 00 01` 起始码。
- 首轮从文件头开始喂，确保 SPS/PPS/VPS 等参数集被送入解码器。
- 记录第一个 IDR 位置。
- 播放到文件末尾后回绕到第一个 IDR，而不是回到文件头。
- 回绕从 IDR 开始，保证循环播放时参考链相对完整。

## 10. 内置测试资源

内置码流位于 `app/src/main/assets`：

- `h264_720P.dat`
- `h264_1080P.dat`
- `h264_4K.dat`
- `h265_720P.dat`
- `h265_1080P.dat`
- `h265_4K.dat`

资源命名规则：

```text
{codec}_{resolution}.dat
```

示例：

```text
h264_1080P.dat
h265_4K.dat
```

## 11. 页面生命周期处理

### 11.1 MainActivity

- `onPause()`：停止当前测试，并暂停 `GLSurfaceView`。
- `onResume()`：恢复 `GLSurfaceView`。
- `onWindowFocusChanged()`：重新应用沉浸式全屏。

### 11.2 GridActivity

- `onPause()`：停止全部宫格。
- `onDestroy()`：移除刷新回调并停止全部宫格。

## 12. 核心数据流

单路文件模式：

```text
assets .dat
  -> TaskController.loadAsset()
  -> DirectByteBuffer
  -> NativeDecoder
  -> JNI native-lib.cpp
  -> AMediaCodec
  -> Surface
  -> Result
```

单路实时流模式：

```text
assets .dat
  -> LiveStreamDecoder
  -> NaluStreamParser
  -> FileStreamFeeder
  -> LiveVideoDecoder
  -> MediaCodec.Callback
  -> Surface
  -> Result
```

多宫格模式：

```text
assets .dat
  -> GridActivity.loadAsset()
  -> GridDecodeCell
  -> NaluStreamParser
  -> H264PlayApi
  -> JNI LiveDecoder
  -> AMediaCodec
  -> SurfaceView cell
```

