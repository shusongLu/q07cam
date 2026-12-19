# 侧摄像头画面（RTSP + 厂商 FFmpeg）逆向笔记

> 目标：在悬浮窗里显示**打转向灯时对应侧的摄像头画面**。
> 结论：**已跑通** —— 车机自带的侧视 RTSP 流（H.265），用**厂商自己的 FFmpeg 播放器**渲染进我们的 SurfaceView。

---

## 1. 侧摄像头是 RTSP 流

在 EVS 应用（`com.changan.evs.appservice`，车机路径 `/system/app/CaEvsAppService/CaEvsAppService.apk`）
的 `com.incall.apps.avmservice.utils.ViewAssistConstant` 里找到：

```
RTSP_URL_LT = rtsp://172.16.6.26:8888/lt     ← 左
RTSP_URL_RT = rtsp://172.16.6.26:8888/rt     ← 右
```

车机有 `vlan6 = 172.16.6.50/24`，和 `172.16.6.26` 同网段，**ping 0.5ms**，
`OPTIONS` 返回 `RTSP/1.0 200 OK / Public: OPTIONS, DESCRIBE, SETUP, PLAY`。

**SDP**：

```
m=video 0 RTP/AVP 127
a=rtpmap:127 H265/90000      ← ★ H.265
a=framerate:30
```

## 2. 为什么系统 MediaPlayer 播不了

```
RTSPSource: DESCRIBE completed with result 0 (Success)
RTSPSource: Unsupported format. Ignoring track #1.        ← ★ 就这一句
RTSPSource: SETUP(1) completed with result -1010
MediaPlayerNative: error (1, -2147483648)
```

Android 的 `RTSPSource` **不认 RTSP 里的 H.265**，直接把 track 丢掉 → 没有轨道 → 报错。
（`MediaExtractor` 也一样，走同一套 NuPlayer。）

## 3. 正解：复用厂商的 FFmpeg 播放器

### 3.1 厂商的播放器是什么

`com.incall.camedia.CaMediaPlayer`（在 EVS APK 的 **classes2.dex**）是 **JNI 包的原生播放器**：

```java
static { System.loadLibrary("ffmpeg"); }     // ← 关键
private static native long nativeCreate();
private static native int  nativeSetDataSource(long, String);
private static native int  nativeSetSurface(long, android.view.Surface);
private static native int  nativePlay(long, android.view.Surface);
private static native int  nativeGetStates(long);
private static native int  nativeClose(long);
private static native int  nativeRelease(long);
private static native void nativeSetOption(long, int, String, String);
private static native void nativeSetOption(long, int, String, long);
private static native void nativeRegisterMediaInfoCallback(long, MediaInfoCallback);
private static native void nativeUnRegisterMediaInfoCallback(long);
```

`.so` 就在同一个 APK 里：`lib/arm64-v8a/libffmpeg.so`（**14.8 MB，只依赖系统库** ——
FFmpeg 是静态编进去的，所以不用带 libavcodec/libavformat）。

### 3.2 关键技巧：同包同名类

`libffmpeg.so` 里**没有** `Java_com_incall_camedia_*` 符号 —— 它用
`JNI_OnLoad` + **`RegisterNatives`** 动态注册。而 `RegisterNatives` 的目标是
`FindClass("com/incall/camedia/CaMediaPlayer")` 找到的那个类。

**所以我们自己写一个同包同名的类**（`tools/overlay/com/incall/camedia/CaMediaPlayer.java`），
方法名与签名和厂商完全一致，`System.load("/data/local/tmp/q07lib/libffmpeg.so")`
之后原生方法就绑到我们自己的类上了 —— **完全不需要他们的 dex**。

> 注意：`BaseDexClassLoader.findLibrary` 是 `final`，不能靠重写 `findLibrary`
> 让 `System.loadLibrary("ffmpeg")` 找到我们推送的 .so，所以要走"同名类"这条路。

### 3.3 实测

```
[cam] new CaMediaPlayer() ...
[cam] created
[cam] setDataSource(rtsp://172.16.6.26:8888/lt) -> 0
[cam] setSurface -> 0
[cam] play(surface) -> 0
[cam] t+1s getStates=1      ← 在播
```

截图确认：中控屏上出现**实时摄像头画面** ✓

## 4. 顺带记录：Camera2 走不通

车机有 6 个摄像头，但连一个都开不了：

```
REJECT device 0 client for package android (PID 9155),
  reason: '6: connectHelper:1747: Camera "0" disabled by policy'
```

`libcameraservice.so` 里被厂商加了策略：

```
%s:%d: Camera "%s" disabled by policy
com.incall.apps.facecollect
com.incall.apps.wisdomid
```

（"disabled by policy" 的格式串就在 `libcameraservice.so` 偏移 0x788B4 附近，
两个包名紧挨着。）

所以：**走 RTSP，不要碰 Camera2。**

---

## 5. 交付物

| 文件 | 作用 |
|---|---|
| `tools/overlay/com/incall/camedia/CaMediaPlayer.java` | 与厂商同名的 JNI 兼容类 |
| `tools/overlay/com/incall/camedia/MediaInfoCallback.java` | 占位接口（配签名） |
| `tools/overlay/Main.java` | 转向灯联动：左→`/lt`，右→`/rt`，灭→关 |
| `tools/build-overlay.ps1` | 自动从 APK 提取 `libffmpeg.so` 并推送 |
| `tools/run-overlay.ps1` | 缺 `libffmpeg.so` 时自动补推 |

摄像头窗口贴着文字面板下方：`(470, 745)`，`720×405`。

---

## 6. 2026-12-13 右侧预连“一帧后冻住”

- 现象：右侧预连，打右转能显示，但画面很快停住；左侧按需起播正常。
- `Q07Rtsp [camstat]`：frames 约 25/s，gaps/broken/inTimeout 都是 0 —— 流没断，是显示层问题。
- 原因：预连的 player 一直 `render=false` 解码但**从未渲染过**；右转沿用这个 player，
  `armReveal` 打开渲染后只画出第一帧，后续不再更新。左侧没有预连，首次显示会新建 player。
- 修复：`OverlayService.resumeSide()` 只复用 `player.hasRendered()==true` 的播放器；
  预连的（从未渲染）首次显示直接 `stop()` + 重建（和左侧一样），之后再次打灯再复用。
- **2026-12-13 进一步**：预连会话还活着时 `stop()` 再重建，会和旧 RTSP 会话抢发送口，
  实测右转 `信号->起播 11293ms`，看起来像“不出来”。最终**禁用预连**
  （`setupPreconnect()` 不再 `ensureSide`，左右都按需起播），首次打灯新建会话，
  之后复用已渲染的 player；右侧首次显示约 1s 量级。
- **2026-12-13 再进一步（真正的不出来）**：禁用预连后，`updateCamera` 每 100ms 调
  `startSide()`，而 `s.started=true` 原先是等 `p.start()`（RTSP 握手几百 ms）之后才设，
  于是 100ms 内又进 `startSide()`，重复 `p.start()` / 重复 PLAY / 重复会话。
  live log 里 17:47:17~18 可见每 ~100ms 一条 `start rtsp://.../rt`，开了几十个 session，
  右侧永远等不到稳定流。
  修复：`startSide()` 在**投递 camExec 之前**就 `s.started=true` 占位；
  `surface==null` 或 `p.start` 抛异常时再置 false 让 surfaceCreated 重试。
  这样每次打灯只起一个会话。最终：预连禁用 + started 先占位。
- **2026-12-13 再修（真正的循环点）**：只给 `startSide` 加 started 仍然刷屏——因为
  `updateCamera` 每 100ms 还会进 `resumeSide`，而 `resumeSide` 发现 player 存在、
  `hasRendered()==false` 就每 100ms `stop()+startSide()`，live log 17:49 仍是每 100ms
  一条 `start rtsp://.../rt`。修复：`CamSide` 增加 `startAt`/`restarting`；
  `resumeSide` 在 `started && now-startAt < 5000` 或 `restarting` 时直接 return，
  只在起播超过 5 秒仍没画面时才 stop+重建。现在：预连禁用 + startSide 占位 +
  resumeSide 5 秒保护，每次打灯只起一个会话。

## 7. 2026-12-19 新插件 CameraOverlay 的右转不出画面（预连 player 死掉后不重试）

- 2 小时实车反馈：右转灯打了没有画面，左转灯有画面。
- 设备日志显示启动时 `preconnect mask=2`（只预连右侧），右侧 `TextureView` 已成功 available，
  但如果预连时 RTSP `start()` 失败/被相机服务拒绝，旧 `CameraOverlay` 会留下一个 `player != null`
  但 `isPlaying()==false` 的死对象；`ensureSideStart()` 只在 `player == null` 时才 `startPlayer()`，
  于是 `showUi(SIDE_RIGHT)` 永远停在 `pendingShow`（`renderedFrames==0`），
  HUD 侧 `hasRenderedFrame(2)` 也永远为 false，`HudTestPush.compositeLoop` 永远不发送合成帧。
  左侧若按需首次启动成功，就能正常显示，与实车现象一致。
- 修复（新插件 `CameraOverlay`）：
  - `Side` 增加 `lastStartAt/starting`，`startPlayer()` 串行化并在后台线程 `p.start()` 后检查
    `p.isPlaying()`；失败/过期则清空 `player`，不再保留死对象；
  - `ensureSideStart()` / `showUi()` 在按需显示时检测 `player==null || !isPlaying()` 或
    `lastRecv() > 4s`，立即清 `renderedFrames` 并重新 `startPlayer(force=true)`；
  - 增加 `healthTick`（1s 定时，只要任一侧窗口还在）：`player==null` 1.2s 后重试、停止 2s 后重启、
    8s 无 RTP 包视为卡死重启；窗口 `removeWindow` 时停止；
  - 这样即使开机时右侧预连失败，1~2s 内会自动重试，或右转按下时立刻重建，
    `renderedFrames` 到位后窗口与 HUD composite 都能正常显示。

