# HUD 显示补盲摄像头画面 —— 可行性逆向（2026-10-18）

> 结论先行：**HUD 的画面确实由 Android 侧产生并推给 QNX 盒子**，
> 通路已定位到函数级（`CMapService::SendHUDData` → WebSocket 二进制帧）。
> 但载荷是导航私有协议（命令字 + 图像），**尚未解出完整帧格式**；
> 要落地还需要：解协议 → 抢/并行一条 WS 通道 → 实车验证。

---

## 1. 关键反转：HUD 不是「纯 QNX 渲染」

上一版结论（`hud-architecture.md`）说「HUD 由 QNX 渲染、Android 没有画面通道」，
**只对了一半**：Android 没有 HUD **显示**（没有 `DISPLAY_TYPE_HUD`），
但 Android 的导航进程一直在**往 HUD 盒子推画面数据**。

实车证据（`/proc/net/tcp`，2026-10-18）：

```
172.16.119.1:39138 → 172.16.119.2:10002  ESTABLISHED  uid=1000
172.16.119.1:39136 → 172.16.119.2:10002  ESTABLISHED  uid=1000   (IPv6-mapped)
```

发送方身份已确认：

| 项 | 值 |
|---|---|
| 包名 | `com.incall.apps.navi.service` |
| uid | **1000（`android.uid.system`）** ← 与 socket 的 uid 完全一致 |
| APK | `/system/priv-app/NaviService/NaviService.apk`（311 MB） |
| 真正的库 | APK 内 `lib/arm64-v8a/libMXNavi.so`（**15 MB**） |
| 本地副本 | `%TEMP%\opencode\mxn\mxn15.so` |

> 注意：`/system/app/MXNaviDemo/lib/arm64/libMXNavi.so` 是 **178 MB** 的另一个库，
> 不含 HUD 代码（那是 demo 的地图数据）。别再抓错。

---

## 2. HUD 发送链路（函数级，已还原）

### 2.1 字符串与 RTTI 定位

```
0xC3BEE7  ws://172.16.119.2:10002
0xC3BEF9  10002
0xC3BEFF  ##### m_WebSocket->dispatch %s
0xC3BF60  ZN12easywsclient9WebSocket8dispatchIZN11service_map11CMapService
          11SendHUDDataEPcRKmE3$_2EEvT_E9_Callback      ← lambda 的类型名
0xC3BEC3  WSCreatorProc RetryLeftTimes = %d
0xBA984D  HUDRenderMain                                  ← 渲染线程名
```

### 2.2 `CMapService::SendHUDData` = `fcn.0090abcc`

签名与还原一致：`SendHUDData(char* data, unsigned long const& len)`

```
0x90abf0  ldr  x0, [x19, 0x1d8]   ; this->m_WebSocket
0x90abf8  ldr  x8, [x0]           ; vtable
0x90abfc  ldr  w2, [x2]           ; len
0x90ac00  ldr  x8, [x8, 0x30]
0x90ac04  blr  x8                 ; WebSocket.sendBinary(data, len)
0x90ac08  ldr  x0, [x19, 0x1d8]
0x90ac0c  mov  w1, #0
0x90ac14  ldr  x8, [x8, 0x10]
0x90ac18  blr  x8                 ; 第二次虚调用（poll/send）
0x90ac20  adrp x8, 0xe9b000
0x90ac24  add  x8, x8, 0x7a8      ; lambda 的 vtable = 0xE9B7A8
0x90ac2c  stp  x8, x9, [sp]
0x90ac38  ldr  x8, [x8, 0x50]
0x90ac3c  blr  x8                 ; WebSocket.dispatch(lambda)
```

**结论：`SendHUDData` 不做任何再封装**，调用方给什么字节就发什么。
载荷格式完全由上层决定。

### 2.3 连接建立后先发一个 6 字节命令

WS 创建线程（`fcn.0090ab1c`，日志串 `WSCreatorProc RetryLeftTimes`）在连上后：

```
w8 = 0x7F ; w9 = 6
str  w8, [sp, 0x10]      ; 首字节 0x7F
strh wzr, [sp, 0x14]     ; 后两字节 0
SendHUDData(this, sp+0x10, 6)
→ 实际发出： 7F 00 00 00 00 00
```

→ **WS 上是「命令字节 + 参数」的协议**，不是纯裸帧。`0x7F` 是初始化/注册类命令。

### 2.4 另一条通道：UDP 10003（状态类）

`HudDataSender`（全局单例、懒加载，构造函数 `fcn.00902f58`）：

```
socket(AF_INET, SOCK_DGRAM, 0x11)
sockaddr: 02 00 27 13  → sin_port = 0x2713 = 10003
inet_pton(AF_INET, "172.16.119.2")
```

报文格式（上一轮已完全逆出）：

```
offset 0: uint16 seq
offset 2: uint8  totalChunks
offset 3: uint8  chunkIndex
offset 4: payload（≤4092）
单条总长上限约 1 MB
```

这是**状态/小消息**通道；大画面走 WS。

---

## 3. HUD 收到的是「图」

库里的渲染与图像能力（导入/符号级证据）：

```
rfw::CReadPixels::Set(x,y,w,h,fmt,type)        → glReadPixels      @0x224d3c
rfw::CNreEglSurface::Init                      → eglCreatePbufferSurface
rfw::NreSnapshot::GetSnapshot_png / _jpg / _bmp / _mem
tdefl_write_image_to_png_file_in_memory
UTILS_DecordJpeg / DecordPng / DecodePngBuffer
CMapServiceCallBackInterface::OnSnapshoted(char const*, unsigned long const&)
```

含义：

1. 导航会 **EGL 离屏渲染 → glReadPixels 抓帧**；
2. 引擎自带 **PNG / JPEG / BMP 编码器**；
3. 地图服务对外提供 **快照字节回调**（`OnSnapshoted`，`char* + len`）。

→ 所以 HUD 侧拿到的是**像素/编码图**，这为「把摄像头画面塞进去」提供了基础：
只要格式对，图像本身是可以替换的。

---

## 3.5 ✅ 协议已完整解出（Java 层源码级）

关键类（在 `com.incall.apps.navi.service` 的 `classes4.dex` 里）：

```
com.incall.apps.navi.service.nbl.sd.externalproxy.util.HUDUtil
  static final byte[] HUD_HEAD          = { 0x7F }
  static final byte[] HUD_CONTROL       = new byte[1]      // 运行时填入命令字
  static final byte[] HUD_EMPTY_LENGTH  = { 0,0,0,0 }
  static final byte[] HUD_EMPTY_CONTENT = { 0,0,0,0xFF }
  static void sendData(byte cmd, ScreenshotDataInfo info, WebSocketClient ws)
```

`sendData` 的字节码还原成 Java：

```java
byte[] png = (info != null) ? info.getPNGByteData() : null;   // ← PNG 编码后的图
HUD_CONTROL[0] = cmd;
int len = (png == null) ? 10 : 6 + png.length;
byte[] buf = new byte[len];
buf[0] = (byte)0x7F;                       // HUD_HEAD
buf[1] = cmd;                              // HUD_CONTROL
if (png == null) {
    System.arraycopy(HUD_EMPTY_LENGTH,  0, buf, 2, 4);   // 00 00 00 00
    System.arraycopy(HUD_EMPTY_CONTENT, 0, buf, 6, 4);   // 00 00 00 FF
} else {
    System.arraycopy(intToByte(png.length), 0, buf, 2, 4); // 大端 32 位长度 = 6 + png.length
    System.arraycopy(png, 0, buf, 6, png.length);
}
ws.send(buf);                              // WebSocket 二进制帧
```

`intToByte(int)` = 大端 4 字节。

### 报文格式（最终）

```
偏移 0   : 0x7F                   魔数
偏移 1   : 命令字
偏移 2-5 : uint32 大端 总长度（= 6 + PNG 长度；空包为 0）
偏移 6   : PNG 字节（空包时为 00 00 00 FF，总长 10）
```

### 命令字（来自 `MapBusiness$3` 等调用点）

| 命令 | 调用点 | 含义 | 负载 |
|---|---|---|---|
| `0x00` | `createPresentMap` | 初始化 / 建立显示 | 空 |
| `0x01` | `onFirstRender` | 首帧就绪 | 空 |
| `0x02` | `lambda$$1$MapBusiness$3`（每次截图） | **图像帧** | **PNG** |
| `0x02` | `onDestroyMap` | 清屏 | 空 |

调用点原文（`classes5.dex`，`MapBusiness$3.lambda$$1$MapBusiness$3`）：

```java
externalServiceInner.sendDataByWebSocket(
    "ws://172.16.119.2:10002",
    (byte) 2,                  // const/4 v2, #int 2
    screenshotDataInfo);
```

### 图片的生产方式

```
MapController.startCommonScreenshot / startScreenshotForBitmaps
  → AutoNavi GBL  MapDevice.setScreenshotRect + setScreenshotMode
  → IEGLScreenshotObserver 回调 Bitmap
  → ScreenshotDataInfo(PNG bytes)
  → HUDUtil.sendData(0x02, info, ws)
```

HUD 尺寸常量：`WHUDHelper.<clinit>` 里出现 **243 × 200**（与 Android 那块 243×200 虚拟显示一致）。

### 端到端链路（已验证的部分）

| 环节 | 状态 |
|---|---|
| WS 握手 `ws://172.16.119.2:10002` → `101 Switching Protocols`（Server: WebSocket++/0.8.2） | ✅ 实测 |
| 服务端不主动下发任何数据；也不回 ACK | ✅ 实测 |
| 按上述格式发送 `0x00/0x01/0x02+PNG`：连接不被断开、无报错 | ✅ 实测 |
| 画面是否真的被显示 | ⏳ **未验证** —— 见 §4 |

---

## 4. 还缺什么（这是目前真正的门槛）

| # | 未知项 | 影响 | 现状 |
|---|---|---|---|
| 1 | WS 帧的完整结构 | 决定能不能造出合法帧 | ✅ **已解**（见 §3.5） |
| 2 | 图像编码 | 决定发送端怎么编码 | ✅ **已解：PNG** |
| 3 | 盒子是否接受**第二个**发送方、如何仲裁 | 决定能否并行注入 | ❌ **关键未知**（见下） |
| 4 | 平均码率 | 决定「快照型」还是「视频型」 | ✅ 实测：**突发式**，突发时约 2.2 MB/s，空闲为 0 |

### 4.1 实车实验结果（2026-10-18）

按协议发送了多组探针，盒子**全部静默接受**，但 **HUD 画面无任何变化**：

| 探针 | 内容 | 结果 |
|---|---|---|
| A | 握手 + 6 字节 `7F 00 00 00 00 00` | 无反应 |
| B | `0x00` 空包 → `0x02` + 243×200 PNG | 无反应 |
| C | `0x01` 空包 → `0x02` + 243×200/480×240 PNG | 无反应 |
| D | `0x00` → `0x01` → `0x02` + **纯白 800×480 / 243×200** | 无反应 |
| E | 6 字节 init → `0x02` + 纯白 800×480 | 无反应 |
| F | **force-stop 导航后**发纯白图 | 无反应（且 HUD 左侧 SR 画面**完全没变**） |

### 4.2 关键观察

1. **HUD 左侧的「SR 画面」不是导航推的图** —— 停掉导航后它一点都不变，
   说明那块由 QNX/ADAS 侧渲染或缓存，与 WS 通道无关。
2. 用户确认：**只有导航进行中，HUD 左侧才会显示地图**。
   → WS 推的 PNG 是 **HUD 地图模式** 的画面，当前不在该模式，因此即使收到也不显示。
3. 盒子接受并存的多条连接（导航两条 + 我们的），**不会踢掉旧连接**。
4. 盒子对非法/未知内容**不报错、不断连接**，因此无法用回包判断是否被接受。

### 4.3 下一步（唯一有效验证）

**在导航进行中（HUD 左侧出现地图）时，发送一帧纯白图。**

- 若左侧变白 → 协议完全成立，注入可行；
- 若仍无变化 → 盒子按连接/会话做了归属绑定，需要另找「注册」方式。

### 4.4 ❌ 实车最终结论（2026-10-18，导航进行中）

在**导航进行中、HUD 左侧地图正在实时刷新**的状态下，做了完整的对照实验：

| 测试 | 内容 | 结果 |
|---|---|---|
| G | 8 种尺寸 × 8 种颜色（240×240 / 300×200 / 320×240 / 400×240 / 480×240 / 512×256 / 640×240 / 800×480），每种连发 6 帧 | **全程仍显示导航地图，无任何颜色出现** |
| H | force-stop `com.incall.apps.navi.service` + `com.incall.apps.navi` 后，发 `init6 + 纯白 800×480` | 无变化；且强制停止后仍有 **uid 1000 的连接**存活（端口 AE4C / AE3E），说明还有别的 system 应用占着该通道 |

**结论：**

1. **协议已 100% 解出**（§3.5），这一点是确定成果。
2. 盒子在 TCP/WebSocket 层**接受**我们的连接（101，持续 `ESTABLISHED`，不报错不断开），
   但**从不把我们发的内容渲染到 HUD**。
3. 无法通过 force-stop 导航拿到「唯一客户端」的干净状态 ——
   还有其它 uid=1000 进程持有到 `172.16.119.2:10002` 的连接。
4. 因此推断：**HUD 通道按「会话/进程归属」绑定**，
   不是任何能连上 10002 的客户端都能当画面源。

**可行性判定：** 在没有厂商配合或 **root 级注入导航进程**的前提下，
「第三方 App 把画面送到 HUD」**不可行**。继续投入的性价比很低。

**仍然有效的东西：**

- §3.5 的协议描述可直接用于将来任何需要"往 HUD 发图"的场合
  （若有 root 或厂商授权，可让导航进程代发）。
- 若将来拿到 root：可以 hook `HUDUtil.sendData` 或替换 `ScreenshotDataInfo` 的 PNG，
  这时协议知识立刻可用。

### 4.5 2026-12-17：应用商店版 ShellApp 也不行

有人问「壳是通过长安应用商店安装的，和侧载的 carapp 不同，能不能借它的身份投 HUD？」
实车核对结果：**安装渠道不改变能力**。

- `com.lushu.q07shell`：`userId=10059`（普通第三方 UID），`installerPackageName=com.changan.appmarket`，
  `pkgFlags=[HAS_CODE ALLOW_CLEAR_USER_DATA LARGE_HEAP]`，没有 system/privileged 标志，
  不是 `android.uid.system` 共享用户；清单里也没有 `ADD_TRUSTED_DISPLAY`。
- 用壳自己的包名当 caller 调 CA SDK：
  `TEST_CA pkg=com.lushu.q07shell` → `{"code":-1001,"codeMsg":"app未授权..."}`，
  应用商店安装并不会把它加进 CA 白名单。
- `dumpsys car_service` 里仍然只有 `displayType=1`（MAIN）的 zone 配置，
  没有任何 `DISPLAY_TYPE_HUD`；`dumpsys display` 只有 display 0/1/2/10，
  10 是 243×200 的 "HDMI 屏幕"（导航 HUD 渲染用的尺寸），之前对 1/2/10 直接渲染都试过，HUD 无反应。
- HUD 盒子的画面入口仍然是系统导航（uid 1000）的 `ws://172.16.119.2:10002`；
  之前第三方连接能握手但帧不被渲染，安装方式不会改变这一点。
- CA SDK 里和 HUD 有关的只有模式/亮度/高度/调节（`set_hud_switch`、HUD 自动亮度等），
  没有图像/视频接口；车机自带的盲区事件（`EVENT_SHOW_BLIND_RL_CAMERA` 等）也没有证据被 HUD 使用。

**结论：ShellApp（无论应用商店还是侧载）无法把转向灯摄像头画面投到 HUD。**
它只能把画面投到中控悬浮窗或副驾屏（标准 Android display）；HUD 只能等厂商开放或系统级注入。

### 4.6 HUD 控制链路（2026-12-17 REA 分析系统层）

用 REA 7.2.0（JADX 0.8.0）分析 `/system/app/IncallVehicleSettingNew`、`/system/app/IncallSdkService`、
`/system/lib64/libmultiservice.so` 和 `/system/bin/camultiservice` 得到完整链路：

```
vehiclesetting (com.incall.apps.display.DisPlayRepository)
  CaSdkManager.callService("event_module", "meter_service", "send_msg_to_meter",
      {type:17, key:'{"adjust_status":<s>,"value":<v>}'})
    → IncallSdkService (system, uid 1000)
      MeterServiceImpl.callMethodSync
        → MeterModelBase.handle2QnxMessage(..., type=17)
          → DoubleInteractiveProxy.sendAckDataToMeter(17, 0, keyJson)
            → binder service "DoubleInteractive" (com.incall.doublesdk.IMeterInteractive)
              → native daemon camultiservice (root, libmultiservice.so 的 CaMultiService/CaSocketClient)
                → TCP 172.16.117.2:10001  (QNX/仪表/HUD 盒子，和 172.16.119.2 同一台设备)
```

- 实车 `ss -tnp` 可见 `172.16.117.1:xxxxx -> 172.16.117.2:10001 ESTAB`。
- `MeterServiceImpl` 支持 `send_msg_to_meter` / `send_ack_msg_to_meter` / `send_control_msg_to_meter`。
- type=17（HUD）的 adjust_status：`6`=显示模式 0~3，`4`=颜色/主题 0/1，
  `8`=HUD 开关 0/1，`9`=歌词开关 0/1（上层取反）；`status=8,value=0` 时还会额外发
  `sendHUDMsgToQnx(0,0)`（adjust_status=0）。`status=6,value=3` 需要配置
  `SoftwareService1.HUD_MAP_MODE.didKey` 允许 3/4。
- 其它入口：`net_setting/auto_brightness_service` 的 `GET/SET_HUD_AUTO_BRIGHTNESS`；
  `business_forward/hud_adjust_service` 的 `get/set_hud_adjust_mode`（sdkservice CA 服务表里
  当前没有注册，调用返回 -1000 未找到 Service）；HUD 状态回读是 CA 事件 `qnx_0x8010`
  （`HudFeedBackData`: res_mode/res_topic/res_horizontal/res_brightness/res_height/res_switch/
  res_lyrics_switch）。
- 这条 10001 控制通道只收 JSON 状态/设置消息，不是图像流；HUD 图像通道仍是导航占用的
  `172.16.119.2:10002` WebSocket。
- ShellApp 借 `caller=com.changan.acscenter` 调 `event_module/meter_service` 的探测调用返回 0
  （未被 -1001 拒），说明有权限走这条控制链；`net_setting` 调用会进 sdkservice 后 NPE，
  `business_forward/hud_adjust_service` 未注册。

---

---

## 5. 下一步（按投入产出排序）

### 第 1 步：量一下真实码率（5 分钟，需车机亮屏）

```sh
adb shell "ss -tin | grep -A1 172.16.119.2:10002"
# 等 10 秒再采一次，比较 bytes_acked 增量
```

- 若增量 ≈ 0 → WS 是**事件驱动**（导航只在需要时推图）→ 「快照注入」完全可行。
- 若增量 ~10 MB/10s → 是**持续视频流** → 注入会与导航抢带宽/抢画面。

### 第 2 步：静态解协议（不需要车，可离线做）

- 反汇编 `case.0x90c714` 分发表，枚举命令字；
- 找 `OnSnapshoted` 的实现与它的调用者，看图像字节是否直接进 `SendHUDData`；
- 找 `SendHUDData` 的虚表槽（`CMapServiceInterface`），定位渲染侧准备 buffer 的位置，
  读出 header 字段（宽/高/格式/编码长度）。

### 第 3 步：探针（低风险，需车机 + 停车）

在 app 里加一个**调试用**的最小 WS 客户端：

1. 连 `ws://172.16.119.2:10002`；
2. 先发 `7F 00 00 00 00 00`；
3. 再发一帧**已知内容**的候选格式（纯色/棋盘格），逐种试；
4. 观察 HUD 是否出现。

⚠️ 风险控制：

- `172.16.119.2` 同时承载**仪表**，只做**合法 WebSocket 二进制帧**，不发畸形包；
- 必须在**停车**状态做；
- 一旦发现仪表异常立刻停止。

---

## 6. 现实评估

**能做到吗？** 原理上可以 —— HUD 的图像源就在 Android 侧，且是图像而非封闭指令流。

**代价与风险：**

- 需要复刻一个**系统级导航的私有协议**（无文档、随 OTA 变化）；
- 导航进程持续占用同一条 WS 通道，注入大概率会**与导航互相覆盖**；
  除非能找到「多客户端/多图层」的仲裁方式；
- HUD 与仪表共用一台 QNX 盒子，属于安全相关显示，调试必须停车；
- 车机 OTA 后协议/地址可能全变（本次就遇到了 `libMXNavi.so` 版本差异）。

**建议路线：** 先做第 1、2 步（成本低、信息量大），
用结论决定是否值得进入第 3 步的实车注入试验。

---

## 7. 工具与产物

| 项 | 位置 |
|---|---|
| r2 6.2.4 | `%TEMP%\opencode\r2\x\radare2-6.2.4-w64\bin\radare2.exe` |
| 15 MB 目标库 | `%TEMP%\opencode\mxn\mxn15.so` |
| 178 MB 干扰库（demo） | `%TEMP%\opencode\mxn\libMXNavi.so` |
| 车辆设置 APK（含 HUD/盲区字符串） | `%TEMP%\opencode\hud\vs.apk` |

r2 常用命令（本库 paddr == vaddr，可直接用文件偏移）：

```
r2 -e bin.relocs.apply=true -A -q -c 'axt @ 0xc3bee7; q' mxn15.so
r2 -e bin.relocs.apply=true -A -q -c 's 0x90ac20; pd 80; q' mxn15.so
```

---

## 8. 顺带确认的其它事实

- 车辆设置（`com.incall.apps.vehiclesetting`，154 MB）里有：
  `EVENT_SHOW_BLIND_RL_CAMERA` / `EVENT_SHOW_BLIND_RR_CAMERA`（左右后视盲区事件）、
  `HUD_MAP_MODE` / `HUD_AR_MODE` / `HUD_ADJUST_KEY` / `QNX_HUD_INFO_PREFIX` / `RES_HUD_MEMORY_SWITCH`。
  → 车机本身有「盲区影像」事件，但它们是**整车信号**，第三方无法伪造 CAN 事件；
    也没有证据表明 HUD 订阅了这两个事件。
- `navi.service` 导出了一个 `com.incall.apps.navi.service.NaviService`（3 个 filter），
  但未发现任何「发送 HUD 数据」的 AIDL —— HUD 推送是进程内 native 行为。


---

## 9. 2026-12-18 HUD 10002 协议抓包与最终方案（实车验证）

### 9.1 VPN 本地劫持抓包（普通 VpnService 路由抓不到直连网段）

- 普通 `VpnService.Builder.addRoute("172.16.119.2", 32)` 无效：Android 11 的 `ip rule 9000 lookup main`
  优先于 VPN 的 `12000 lookup tun0`，而 main 表里有 `172.16.119.0/24 dev eth0` 直连路由，
  发往 172.16.119.2 的包仍走 eth0。
- 可行办法：在 `VpnService.Builder` 里 `addAddress("172.16.119.2", 32)` + `addRoute("172.16.119.2", 32)`，
  让 tun0 占用 HUD 盒子 IP；`ip rule 0 lookup local` 的本地路由优先，所有应用发往 172.16.119.2 的
  TCP/UDP 都落到本机协议栈，由 carapp 的 `HudVpnService` 在本机监听 TCP 10002（手写 WebSocket 101 握手）
  和 UDP 10003 记录 payload。`ip route get 172.16.119.2` 变为 `local ... dev lo table local`。
- 抓包代码在 `carapp/.../HudVpnService.java`（实验工具，默认不运行，force-stop carapp 即恢复 eth0 路由）。

### 9.2 navi.service 实际发出的内容

- WS#1（Java `MapBusiness/HUDUtil`，IPv6，随机 Sec-WebSocket-Key）：
  - 建连后只发一次 cmd=0 包：`7F 00 00 00 00 01 00 00 00 FF`（`HUDUtil` 空包，建立 HUD 图像显示）；
  - 之后只发 WebSocket PING（约每 2s），不发图像。
- WS#2（native `libMXNavi.so` `CMapService` easywsclient，IPv4，固定 Key `x3JJ...`）：
  - 图像帧是 **cmd=3 原始 RGB565**：`7F 03 + uint16 LE 宽 + uint16 LE 高 + RGB565LE 像素`；
    默认 **250×220**（6 + 250×220×2 = 110006 字节/帧），约 20fps、约 2.2MB/s，是 SR/地图画面竞争的来源；
  - 没有先发 6 字节“初始化”包；压制停流时它才发 6 字节 `7F 00 00 00 00 00`（清屏/停止）；
  - 恢复推流时直接继续发 cmd=3 帧，不再发额外开始包。
- 抓包期间没有看到 navi 往 UDP 10003 发任何报文（包括压制/恢复切换时）。
- 结论：QNX HUD 的图像区单独显示时必须用 **cmd=3 RGB565** 帧驱动；之前用 cmd=2 JPEG 只在 native
  仍在推 cmd=3 时能插进去闪烁显示，native 一停就整块空白。

### 9.3 压制 native SR 与最终显示

- 压制/恢复仍用 `CaSdkService2` 的 `qnx_0x8010` 注入（带 `res_lyrics_switch`、`res_hud_memory_switch`）：
  - `res_switch=1,res_mode=0,res_topic=2` → 日志 `setHUDStatusInfo, ... displayMode[0 / 2]` →
    `ExitHDLaneMap` / `PauseRender`，native 发 6 字节停止包并停发 10002；
  - `res_switch=1,res_mode=0,res_topic=0` → `displayMode[2 / 0]` / `ContinueRender`，native 恢复 cmd=3 流。
  - 实测压制后（native 已停、连接不断）我们的 cmd=3 流仍能流畅独占 HUD 图像区，不会黑屏。
- 方向：QNX 对 cmd=3 的行序是**上下翻转**（底行优先，类似 OpenGL glReadPixels）。只需把位图行序上下翻转，
  保持每行左右顺序；整体倒序（旋转 180°）会造成左右镜像。实车确认上下翻行后测试图/摄像头方向正常。
- 带宽：RGB565 每帧 `6 + W×H×2` 字节，753×254@30 约 11MB/s；建议 20~30fps。

### 9.4 已集成进插件

- `HudTestPush`：测试图与左/右摄像头都改为 cmd=3 RGB565，建连先发 cmd=0 空包，按 HUD 行序上下翻转；
  摄像头源复用 `CameraOverlay` 隐藏 TextureView（640×360 抓帧→裁剪/镜像/亮度→RGB565）。
- `Q07Plugin`：HUD 页「开始/应用」或 `HUD_TEST` 广播启动时自动注入 `res_topic=2` 压制 native 并开始推流；
  「停止」/出错/`onDestroy` 自动注入 `res_topic=0` 恢复系统 SR。
- 实车验证：250×220@30 测试图流畅独占、方向正常；左摄像头 753×254@30 新帧约 22fps、编码约 25fps、
  发送约 30fps，画面正常不卡；停止后系统 SR 自动恢复。
- 正式入口在 **摄像头页**：三个开关「总开关（侧摄像头）」「车机画面显示」「HUD画面显示」（默认都开）。
  - 总开关关闭：不弹车机窗口、不推 HUD，并释放 RTSP 预连；车机画面显示/HUD画面显示是两个输出开关。
  - HUD画面显示：打左/右转向灯自动推对应侧摄像头到 HUD（固定 16:9：H=254 撑满、W=452，30fps，
    原始 RGB565 cmd=3，自动暂停/恢复系统 SR，亮度取 HUD 页实时设置）；灭灯并按摄像头页「转向灯灭后延迟关闭」
    延时后停止并恢复 SR；左右切换复用同一流不重复发压制事件。
  - 亮度：HUD 页亮度输入框实时改动立即生效并保存；CameraOverlay 抓帧固定 16:9（640×360），
    HUD 按比例完整显示不裁剪不拉伸（H=254 时 W=round(254×16/9)=452），避免 753×254 拉伸变形。
  - HUD页仍保留调试：测试图、左/右摄像头、转向灯联动（`hud_src=3` / `HUD_TEST source=3`）与 W/H/FPS/亮度参数。
  - 延迟实测（753×254 高帧重复发送会造成发送队列堆积）：摄像头改为只发新帧、60fps 抓帧、复用抓帧缓冲、
    SO_SNDBUF=64KB、直接 RGB_565 拷贝后，app 内部抓帧→编码→写入约 6~20ms；250×220 原始帧主观几乎无感，
    452×254 原始帧（16:9 撑满 H=254）约 5.7MB/s、主观延迟可接受。
  - 已用 `SIMTURN` 模拟左/右/切换/灭灯验证：自动压制 SR、推流、停止、恢复 SR 及总开关/HUD画面显示开关联动日志均正常。

---

## 10. 2026-12-19 新方向：通过 ILaneBinder 直接拿原车 SR 画面（不走 VPN）

### 10.1 VPN 代理出口方案不可行

- `VpnService.addAddress("172.16.119.2", 32)` 后 `local 172.16.119.2 dev lo table local` 命中
  `ip rule 0`，本应用所有发往 172.16.119.2 的 socket 都被本地接管；
- `SO_BINDTODEVICE eth0`/绑定源地址只能让 SYN 出去，真盒子回来的 SYN-ACK 源地址是
  172.16.119.2，而该地址在本机是 local 地址，`eth0/accept_local=0` 按 martian 丢弃，
  shell 无权限写 `/proc/sys/net/ipv4/conf/eth0/accept_local`；
- 因此“本地劫持导航的 10002 流 + 转发到同一 IP 的真 HUD”在无 root 下走不通。
  实验用的 `HudVpnTestService` / `VpnConsentActivity` 已从 carapp 删除。

### 10.2 NaviService 的 AIDL 入口（NaviService V04.0122）

`Naviservice` 导出 `com.incall.apps.navi.service.NaviService` 无权限，第三方可 bind：

| 接口 / 调用 | transact code | 说明 |
|---|---|---|
| `INaviBinder.getMapBinder()` | 1 | 已有（NaviHudControl） |
| `INaviBinder.getLaneBinder()` | 21 | 返回 `ILaneBinder` |
| `ILaneBinder.init(int, int, IRemoteCall)` | 1 | 初始化车道导航 SDK（view0 尺寸） |
| `ILaneBinder.getHDLaneMapStatus()` | 4 | 未初始化返回 -1 |
| `ILaneBinder.attachSurface(int viewId, int w, int h, Surface)` | 13 | 把车道视图渲染到调用方 Surface |
| `ILaneBinder.detachSurface(int viewId)` | 14 | 解除 Surface |
| `ILaneBinder.changeDayNightMode(int)` | 16 | 日夜模式 |
| `ILaneBinder.EnterHDLaneMap()` | 17 | 进入 HDLaneMap（恢复渲染） |
| `ILaneBinder.ExitHDLaneMap()` | 18 | 退出 HDLaneMap（暂停渲染） |
| `ILaneBinder.setMapToUFO(int,int)` | 25 | |
| `ILaneBinder.setMapStyle(int)` | 28 | |
| `ILaneBinder.resetMapview()` | 33 | |
| `ILaneBinder.setRenderBackColor(float×4)` | 40 | |
| `ILaneBinder.resizeView(int×5)` | 41 | |

`IMapBinder` 里还有 `startCommonScreenshot`(code 60) / `stopScreenshot`(code 62)，
`startVirtualDisplayMap2`(code 67) 在该版本是空实现；`startVirtualDisplayMap`(code 66) 会新建
一个独立 map client（H.264 编码回传），不是 HUD 的 SR 页面。

### 10.3 车道视图 view 0 / view 1（CLaneNaviSDKInitialize）

`com.mxnavi.navican.CommonIF.CLaneNaviSDKInitialize` 初始化时：

```java
Native.attachView(0, 1, 1, 250, 220);
new Thread(() -> Native.attachSurface(1, 250, 220, null, null)).start();
```

- **viewId=1 = Native.VIEW_HUD**，固定 250×220，就是原车 HUD 的 SR/车道画面来源；
  原生 HUD 推流的 cmd=3 帧长 6+250×220×2 = 110006 字节与此完全对应。
- **viewId=0 = Native.VIEW_SR**，中控屏车道级 SR 视图，`LaneMapTextureView` 通过
  `LaneManager.attachSurface(0, w, h, surface)` 挂载。
- `BizLaneServiceImpl.attachSurface` 直接转发 `Native.attachSurface(viewId, w, h, null, surface)`，
  所以第三方可以传 view 0 或 view 1 + 自己的 ImageReader Surface。

### 10.4 压制原车 HUD 与保持 SR 渲染的关键顺序

- `qnx_0x8010` 注入 `res_topic=2` → native `CMapService.setHUDStatusInfo` 判定 HUD 非激活
  → 调 `ExitHDLaneMap`（发 6 字节 `7F 00 00 00 00 00` 停 10002）+ `PauseRender`，
  此时车道引擎停止渲染，直接抓 Surface 会冻结。
- 解决：压制后再调用 `ILaneBinder.EnterHDLaneMap()`（native JNI → CMapService 虚表 +0x3c0，
  mode=0，不满足发送条件）→ 恢复车道引擎 `ContinueRender`，但 `setHUDStatusInfo` 保存的
  字段仍是 `res_topic=2`，HUD 数据发送 guard 为 false，原车不再往 10002 推帧；
  我们则从自己的 Surface 拿到实时 250×220 SR 画面。
- 恢复时先停我们的推流并 `detachSurface`，再注入 `res_topic=0`（active 0→1 会再次
  `EnterHDLaneMap` + `ContinueRender`），原车 SR 推流恢复。
- 实现见 `shellplugin/src/com/lushu/plugin/LaneSrCapture.java`、`HudTestPush.java`、
  `Q07Plugin.java`：摄像头页新增「HUD 同屏显示原车 SR」开关（默认开）；首帧合成发出后
  才压制原车，watchdog 在渲染暂停后自动补 `EnterHDLaneMap`；无导航/车道视图 1.25s 无帧时
  自动回退旧版全屏摄像头。调试广播 `LANE_TEST`（op=start/stop/snap/enter/exit/attach，
  view=0/1）和 `HUD_TEST composite=1` 用于实车验证；抓到的首帧保存到
  `/sdcard/Android/data/com.changan.acscenter/files/lane_sr_first.png` 与
  `lane_composite_first.png`。
- **待实车验证**：view 1 Surface 挂载/卸载后原车 SR 能否正常恢复；压制+Enter 后帧是否连续；
  view 1 与 view 0 画面差异；合成延迟/CPU。默认先用 **view 0**（主屏 SR 视图，detach 是
  LaneMapTextureView 正常路径，不会破坏 HUD 的 view 1 内部 Surface）；确认 view 1 挂载/卸载安全后
  可用 `LANE_TEST view=1` 对比并持久化 `lane_view=1`。未验证前若异常可关闭开关或 `LANE_TEST op=stop`。

---

## 11. 2026-12-19 最终方案：本地 VPN 桥接接管原车 HUD 推流（实车验证稳定）

> 本节结论覆盖 10.1 中“无 root 无法在本机把 172.16.119.2 的 10002 转发到真实 HUD”的判断：
> 用 AOSP 公开 **platform** 公签的极小 helper 打开 `eth0/accept_local=1`，即可让 relay socket
> 同时用 `SO_BINDTODEVICE=eth0` 访问真实 HUD。

### 11.1 根因（native 逆向结论）

- `CMapService::setHUDStatusInfo(hudDisplay, colorMode, displayMode)` 中：
  - `hudDisplay==1 && displayMode==0` 这个条件同时作为 HUD 发送 guard（`isHUDActive`，vtable+0xe0）与
    view1 渲染状态机：0→1 调用 `EnterHDLaneMap(view=1)`，1→0 调用 `ExitHDLaneMap(view=1)`；
  - `ExitHDLaneMap(view=1)` 触发 `BC_ExitHDLaneMap` → `PIF_MAP_PauseView` → `PauseRender Render[1]`，
    并发送 6 字节 `7F 00 00 00 00 00` 停止 10002 推流；
  - 所以 `qnx_0x8010 res_topic=2` 压制 native 推流必然冻结 view1，无法一边停 native 一边抓 view1；
  - 公开 JNI `Native.EnterHDLaneMap()/ExitHDLaneMap()` 只调用 `view=0` 的槽位，不能单独恢复 view1。
- 最终不再压制 native 渲染，而是把 native 的 HUD WebSocket 流量**本地截走**，让 view1 继续实时渲染。

### 11.2 本地桥接实现

1. **平台签名 helper**（`tools/nethelper`，包名 `de.dsa.ford.otaflash`，利用 CAKJ 白名单未安装槽位）：
   - 车机系统应用（含 framework-res/`android`）使用的是 AOSP 公开 **platform** 公签：
     证书 SHA-256 `c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8`
     （`platform.pk8` / `platform.x509.pem`；不是 `testkey` 的 `a40da8...`）。
   - helper 只请求 `NETWORK_STACK`（平台签名可授予），通过 `ServiceManager.getService("netd")`
     原始 binder `transact(18)` 调 `INetd.setProcSysNet(4, 1, "eth0", "accept_local", "0|1")`
     （实测 `which=1` 是接口路径，`which=0` 报 Bad category，`which=2` 报 ENOENT）。
2. **carapp `HudProxyVpnService`**（`shellplugin/src/com/lushu/plugin/HudProxyVpnService.java`）：
   - 启动时先让 helper 将 `eth0/accept_local=1`，再建立 `VpnService`：
     `addAddress("172.16.119.2", 32)` + `addRoute("172.16.119.2", 32)`；
   - 绑定 `0.0.0.0:10002` 作为 native sink，绑定 `127.0.0.1:10022` 作为我方 composite pusher 的本地入口；
   - VPN 建立后 navi.service 的 native WS 重连到本地 sink；sink 完成 WebSocket 101 握手并持续读空（丢弃）
     native 的 250×220 cmd=3 帧，原生渲染线程 view1 仍按原逻辑出帧，不暂停；
   - `HudTestPush` 的 composite 模式改为连接 `127.0.0.1:10022`；桥接服务 accept 后，用
     `Socket.bind(172.16.119.1)` + `VpnService.protect(s)` + `SO_BINDTODEVICE=eth0` 连接真实
     HUD `172.16.119.2:10002`（`Os.setsockoptIfreq(fd, SOL_SOCKET=1, SO_BINDTODEVICE=25, "eth0")`
     反射取得 fd 通过 `Socket.getFileDescriptor$()`），在两端之间做全双工 TCP 透传；
   - 因 `172.16.119.2` 同时是 tun0 本地地址，真实 HUD 返回的 SYN-ACK 源地址也是本地地址；
     `accept_local=1` 使 eth0 接受该包；`SO_BINDTODEVICE` 使出站 SYN 仍从 eth0 发往真实 HUD。
3. **停止恢复**：
   - `HudTestPush.stop()` 关闭 pusher socket，随后 `HudProxyVpnService.stop()` 关闭 listeners/所有连接/tun0，
     并让 helper 把 `accept_local=0`；native WSCreatorProc 约 3s 后重连真实 HUD，原车 SR 恢复；
   - ShellService 启动时也会发一次 helper `accept_local=0`，清理进程被强杀后遗留的 sysctl 状态。
4. **VPN 授权**：首次使用 `VpnService.prepare()` 会弹系统 VPN 授权；已授权后
   `HudVpnConsentActivity` 直接启动服务。安装器安装 carapp + nethelper，并提示首次点允许。

### 11.3 实车验证（2026-12-19，`HUD_TEST source=2 composite=1 mask=0 fps=30 bright=1.1`）

- 日志确认：
  - `Q07HudBridge: bridge up sink=172.16.119.2:10002 proxy=127.0.0.1:10022`
  - `Q07HudBridge: upstream connected /172.16.119.1:<port> in 5ms`
  - `Q07HudBridge: native sink ws ok /172.16.119.2:<port>`
  - `Q07LaneSr: start view=1 250x220` / `first SR frame view=1`
  - `Q07HudTest: composite loop lane=250x220 cam=452x254 at 301,0 out=753x254`
  - `Q07HudTest: composite frames=... fps≈20`（按 view1 出帧同步）
- `ss -tn`：native（uid=1000）WS 目标为本地 `172.16.119.2:10002`（被 sink 接住），
  真实 HUD 方向只有 bridge 由 `172.16.119.1%eth0` 发起的单一上游连接；原车 250×220 帧不再到达真实 HUD。
- 用户实车确认：HUD 753×254 画面稳定、无闪烁/无覆盖，左侧透明 SR（view1）与右侧 452×254 摄像头均正常。
- 关闭 `HUD_TEST_STOP` 后：bridge stopped，`accept_local=0`，tun0 消失，native 重新直连真实 HUD，
  HUD 恢复原车 SR。
- 自动转向路径（`SIMTURN turn=2`）同样走 `HudProxyVpnService.start` + composite view1 + bridge，
  停止时随 `HudTestPush.stop()` 自动关闭桥接并恢复。

### 11.4 HUD 页原车流劫持开关（MODE_SNIFF）

- `HudProxyVpnService` 增加 `startSniff(ctx)` / `MODE_SNIFF`：同样用 tun0 占用 `172.16.119.2` 并监听本地 10002，但 sink 不再是丢弃，而是把 native 的 WebSocket 字节流原样转发到真实 HUD（`openUpstream()`），同时用 `WsSniffParser` 解析下行帧。
- `Q07Plugin` HUD 页顶部新增「原车 HUD 流劫持」开关 + 预览框；打开开关自动停掉我方 composite 推流，关闭后 `accept_local=0`、tun0 关闭、native 重新直连真实 HUD。
- 2026-12-19 实车验证：原车流只有 `cmd=3` RGB565 `250×220`（6+250×220×2=110006 B，约 20fps）的 SR/车道 3D 画面帧，另有 `cmd=0` 空包和 WS PING；预览框实时显示该原始帧，4s 左右转发约 55MB，日志 `sniff sink closed bytes=...`，关闭后 `accept_local=0`、无 tun0、native 直连恢复。
- HUD 上其他文字/图标（车速、转向等）不走 10002 这条数据流，因此劫持该流只能拿到 250×220 的 SR 画面。
### 11.5 HUD 右侧导航提示（10001 数据通道）

- HUD 上右侧的转向箭头 + 距离（如右转 208m 迎春街）**不在 10002 图像流里**，是 HUD/QNX 根据 10001 通道收到的导航 JSON 自己绘制的，没有对应的像素帧可抓。
- 10001（`172.16.117.2:10001`）由 `camultiservice` 的 TCP 链路承载，帧格式：`A5 FF 5A FF` + uint32 BE 类型 + uint32 BE 负载长度 + 4B 序号 + JSON 负载 + `5A FF A5 FF`；心跳/ACK 为 24B 无负载帧。
- 其中 type=5（`sendAckDataToMeter-5`）是车道/导航引导 JSON：`{"arrive_time":...,"backLaneType":...,"back_lane":[1,4],"distance_intersection":208,"formway":1,"front_lane":[255,0],"lane_show_hide":1,"navigation_enable":1,"navigation_icon":3,"nextRouteName":"迎春街","remain_mileage":9040,"remain_time":1149,...}`，约每 2 分钟或在导航状态变化时下发；`navigation_icon=3` 对应右转。type=34 是歌词数据。
- `MODE_SNIFF` 下除 10002 外同时用 VPN 占用 `172.16.117.2` 并监听 `0.0.0.0:10001`，原样双向转发到真实 `172.16.117.2:10001`（源 `172.16.117.1` + `SO_BINDTODEVICE=eth0`），并用 `CtrlSniffParser` 解析 c2s 帧；`Q07Plugin` 的 HUD 页显示抓到的导航提示数据。关闭开关后 10001 连接恢复原车直连。
### 11.6 转向灯结束闪烁根因与空闲透传

- 结束转向灯后约 2~3 秒 HUD 原车 SR 会再闪一下：VpnService 建立/停止时 netd 会销毁 uid 1000 到 172.16.119.2 的 socket；native WS#2 重连很快，但 Java `MapBusiness/HUDUtil` WS#1 固定 3 秒后重连；在普通模式下 `createPresentMap` 因 `current state not support display` 会经 WS#1 发 `cmd=0` 空包，QNX HUD 收到后会重置/切换图像通道，导致原车 SR 闪烁一次。
- 修复：`HudProxyVpnService` 增加 `MODE_PASSTHROUGH`。转向灯结束不关闭 VPN/桥接，而是切到空闲透传：`HudTestPush.stopToPassthrough()` 停合成和 LaneSrCapture 后把 bridge 切到 passthrough，关闭 native 连接使其重连；sink 按握手 `Sec-WebSocket-Key` 区分两条连接：
  - native（固定 key `x3JJHMbDL1EzLkh9GBhXDw==`）：直通模式下把客户端握手和后续 WebSocket 帧原样转发到真实 HUD；合成模式下本地 101 后丢弃。
  - Java WS#1（随机 key）：本地 101 并保持连接（回 PONG），吞掉 cmd=0 与 PING，永远不转发到真实 HUD；因此不会再因 3 秒重连清屏闪烁。
- 下次转向灯直接 `MODE_PASSTHROUGH -> MODE_COMPOSITE` 原地切换（不重建 VPN、不断开 Java WS#1），结束后再回 passthrough；`accept_local=1`、tun0 与桥接服务在插件存活期间保持运行（插件销毁/服务停止时恢复 accept_local=0）。
### 11.7 转向灯未预连一侧先预热摄像头再切 HUD

- 问题：左转默认未预连 RTSP，旧流程先启 VPN 桥接（截断原车 HUD SR）再等 `HudTestPush` 摄像头首帧；左侧 RTSP 建连+解码约 0.6~1.3s，期间 HUD 原车 SR 已消失，直到合成首帧出来才一起出现。
- 修复：`CameraOverlay.warmCapture(side)` 先在隐藏窗口里启动该侧 RTSP（不显示、不动另一侧预连）；`Q07Plugin.startHudAutoSide` 在复合路径先调用 `warmCapture` 并后台轮询 `hasRenderedFrame(side)`（20ms 间隔，最长 6s，期间保持原车 SR 直连），首帧渲染完成后再启动 `HudProxyVpnService`、`LaneSrCapture` 与 `HudTestPush` 合成。实车冷左转验证：`prewarm camera side=1` 0.63s 后 `prewarm done ready=true` 才 `bridge up`，约 0.25s 内发出首帧合成。
### 11.8 合成 SR 垂直居中

- 用户对比：合成后的左 SR 比原车 HUD SR 偏上。原车 QNX HUD 在 254 高画面区内垂直居中显示 250×220 SR（上下各留 17px）；`LaneSrCapture.fillFrameLeft` 原先把 view1 贴在 y=0 顶部。已改为 `yOff=(outH-height)/2`，水平仍在 x=0 左侧，与原车一致。
