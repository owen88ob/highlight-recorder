# 高光回录(Highlight Recorder)

[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%208.0%2B-green.svg)]()
[![Version](https://img.shields.io/badge/Version-v1.3.0-red.svg)](https://github.com/owen88ob/highlight-recorder/releases/tag/v1.3.0)
[![Website](https://img.shields.io/badge/Website-宣传页-orange.svg)](https://owen88ob.github.io/highlight-recorder/)

Android「游戏高光回录」App,类似一加游戏相机:后台持续循环录制屏幕(环形缓冲),
按下悬浮球立即把**按下前 N 秒**的画面保存为 MP4。

> 宣传页:https://owen88ob.github.io/highlight-recorder/

## 功能

- **社区(v1.3.0 新增)**:注册/登录社区账号,把本地高光**直传社区**(STS 分片断点续传,
  文件不过社区服务器),可选封面截选,上传后自动跟进转码/审核状态,一键分享视频链接;
  「我的社区视频」查看全部状态(转码中/审核中/已发布/未通过)。详见下方「社区功能」一节。
- 悬浮球全局可用:单击 = 保存前 N 秒回放;长按 = 停止录制(未录制时拉起 App 开始)。
- 环形回录:MediaProjection + VirtualDisplay → MediaCodec 硬件编码(H.264/H.265),
  按关键帧切 1 秒分片,只保留最近 N+2 秒,保存时从 IDR 边界拼接,无花屏。
- **整局录制(v1.3.0)**:独立开始/结束整局,按关键帧自动封段、同格式无损合并;
  跨屏幕旋转分卷恢复,强杀崩溃后自动合成已封段;可与循环回录并行,互不打断。
- **护眼色彩补偿(v1.3.0)**:系统护眼开启时 GPU 通路做着色器逆增益补偿,成片不偏黄;
  护眼关闭优先直连编码器输入。回录/整局画面全黑仅留声音的采样器冲突已根治。
- 音频:内录(AudioPlaybackCapture,Android 10+)/ 麦克风 / **内录+麦克风实时混音**(PCM 相加截幅,单音轨输出)/ 静音;麦克风自动兼容单声道设备。
- 设置:回退时长(15–300s)、分辨率(跟随屏幕/720p/1080p/2K/4K)、帧率(30/60/90/120fps)、
  码率(预设三档或自定义 1–60Mbps)、编码器、音频来源、悬浮窗外观。
- 亮暗主题跟随系统;设置页内含作者赞助入口(爱发电)。
- 视频库:缩略图、时长、大小,名称/标签搜索,支持播放 / 分享 / 删除;长按进入多选,可全选、批量分享、批量删除;
  删除先进回收站(默认 30 天自动清理,可恢复/彻底删除)。大图网格滚动性能优化。
- 前台服务 + 常驻通知(通知栏可直接"保存回放 / 停止");
  低电量 / 低内存自动降码率,内存危急时暂停录制并在通知提示。
- 性能优化:默认 720p 录制、编码器限速(`KEY_MAX_FPS_TO_ENCODER`)、
  best-effort 优先级为游戏让路、强制硬件编码器,高刷屏游戏场景掉帧极小。

## 构建

环境:JDK 17+(开发用 21),Gradle Wrapper 自带。

```bash
./gradlew assembleDebug        # 产出 app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest    # 环形缓冲 / PTS 重定基单元测试
```

SDK 路径在 `local.properties`(本仓库使用项目内 `.android-sdk/`,已在 .gitignore 排除)。
在自己机器上构建:改成你的 SDK 路径或用 Android Studio 打开自动生成。

## 社区功能(v1.3.0+)

把本地高光上传到[高光回录社区站](https://hrec.top)(协议冻结稿:社区站仓库 `docs/03-App对接指南.md`)。

**配置**(上传前必做):

1. 复制 `local.properties.example` 的内容到你的 `local.properties`;
2. 把 `APP_SIGN_SECRET` 填成正式值(**必须与社区站 `deploy/.env` 的
   `APP_SIGN_SECRET_V{versionCode}` 一致**,当前 versionCode=11 → 服务端配 `APP_SIGN_SECRET_V11`);
   不填默认 `dev-secret-change-me`,上传接口会 401「App 签名校验失败」。
3. ⚠️ 本期 secret 走 BuildConfig 注入,APK 可被反编译读出(安全边界见社区站方案书 §6.1);
   **NDK 硬化(libappsign.so)是后续项**。

**使用路径**:

- 登录/注册:设置 → 社区账号 → 去登录/注册(注册要过图形验证码 + 邮箱验证码)。
- 上传:视频库 → 条目「上传到社区」→ 填标题/描述 →(可选)拖进度条选封面 → 开始上传。
  退到后台也会继续(WorkManager),系统通知里看进度;完成后提示「已发布/审核中」。
- 我的社区视频:设置 → 社区账号 → 我的社区视频(看每条的状态与观看数)。
- 调试服务器地址(**仅 debug 包可见**):设置 → 社区服务器,改成
  `http://192.168.x.x:3000` 可连开发机/局域网后端联调(备案前的主要联调方式)。

**已知事项**:

- 上传断点续传记录与待传缓存文件在 `cacheDir`,清应用数据会丢续传进度(不影响已传完的)。
- 上传中杀进程:WorkManager 会在网络可用时自动重跑(分片续传,不从头再来)。
- 上传/登录走的设备时间必须大致准确(签名时间窗 ±5 分钟)。

## 使用流程

1. 安装 APK,首次打开进入引导页,逐项授权:
   悬浮窗 → 了解屏幕录制机制 → 通知 → 存储(仅 Android 9-)→ 电池优化白名单(建议)。
2. 主页点「开始循环录制」,在系统弹窗中确认屏幕录制(Android 14+ 每次都要确认,正常)。
3. 切到游戏,正常游玩——App 在后台持续缓冲最近 N 秒。
4. 打出高光后,**单击悬浮球**(或通知栏「保存回放」),几秒后 Toast 提示保存成功。
5. 回 App「视频库」查看 / 播放 / 分享;文件在 `Movies/高光回录/`。
6. 长按悬浮球或主页「停止录制」结束循环录制。

## 权限说明

| 权限 | 用途 |
|------|------|
| SYSTEM_ALERT_WINDOW | 游戏全屏上显示悬浮球 |
| MediaProjection(每次会话同意) | 采集屏幕画面,系统强制每次确认 |
| POST_NOTIFICATIONS(13+) | 前台服务常驻通知 |
| RECORD_AUDIO(可选) | 音频来源选「麦克风」或「内录+麦克风」时 |
| WRITE_EXTERNAL_STORAGE(仅 ≤28) | 老系统保存视频 |
| 电池优化白名单(可选) | 防后台被杀 |

## 技术要点

- **环形缓冲**(`buffer/RingSegmentBuffer`):编码输出按实际到达的关键帧切片
  (不假设 `KEY_I_FRAME_INTERVAL=1` 一定生效),容量 N+2 秒,旧分片自动逐出;
  快照起点必为 IDR。
- **保存**(`buffer/ClipWriter`):快照只拷引用,录制不中断;PTS 重定基为 0;
  MediaMuxer 封装,经 MediaStore 落盘 `Movies/高光回录/`。
- **零原始帧**:VirtualDisplay 直送编码器 inputSurface,全程无 Bitmap/帧拷贝。
- 单元测试:`RingSegmentBufferTest`(逐出/快照/IDR 对齐)、`AudioRingBufferTest`、
  `PtsRebaserTest`(重定基单调性、音视频裁剪)。

## 已知限制

- DRM 保护内容(部分视频 App)无法录制,画面为黑屏,这是系统限制。
- Android 14+ 每次开始录制都要点一次系统确认,无法跳过。
- 内录取决于目标 App 的音频捕获策略(`allowAudioPlaybackCapture`),被拒绝时自动静默为无音频;
  混音模式下内录不可用则自动退化为纯麦克风。
- 部分机型编码器不严格遵守 1 秒 I 帧间隔,此时分片略长于 1 秒(功能不受影响,
  因为分片边界按实际关键帧切)。
- 保存的回放时长可能比 N 略短:起点要回溯到最近一个关键帧边界。

## 目录结构

```
app/src/main/java/com/highlightrecorder/
├── capture/    采集编码:CapturePipeline / VideoEncoder / AudioCaptureEncoder
├── buffer/     环形缓冲:RingSegmentBuffer / AudioRingBuffer / PtsRebaser / ClipWriter
├── service/    前台服务:RecordingService(生命周期/通知/降级)
├── overlay/    悬浮窗:OverlayManager / FloatingButtonView
├── ui/         Compose 页面:引导/主页/设置/视频库 + MainViewModel
└── data/       设置(DataStore)/ 视频库(MediaStore)
```
