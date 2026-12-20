# 车机整体性能检查 & 卡顿归因（2026-10-16）

设备：`192.168.137.167:5555`（se1000_car / Android 11 / 6 核）

## 结论速览

**车机卡顿 = CPU 争用**，元凶是**厂商预装的常驻系统应用**，
不是我们的 App（我们 CPU 11.6%、上下文切换约占 1.3%）。

⚠️ 注意区分两个排行（**切换数第一 ≠ CPU 第一**）：

| 口径 | 第一名 | 第二~五名 |
|---|---|---|
| **CPU（决定卡顿）** | navi 44.2% | sdkservice 36.2% / speechassistant 34.2% / soabridge 33.0% / dms 18.3% |
| **上下文切换数** | audio.service 26,900/秒（29.5%）| soabridge 4,027 / sdkservice 1,407 / **我们 1,289** / surfaceflinger 1,136 |

audio.service 切换数最多，但**只烧 11.9% 单核**（一次切换约 3 µs）；
真正吃掉 CPU 的是导航/SDK/语音助手。两者都要看，但**定"卡顿元凶"应以 CPU 为准**。

| 指标 | 实测 | 正常参考 | 判定 |
|---|---|---|---|
| CPU 使用 | 370 / 600（62%）| — | 偏高 |
| Load average | 11 ~ 25 | < 6 | ✗ 超额 2~4 倍 |
| **PSI cpu some** | **avg10 28.6% / avg60 31.9% / avg300 35.3%** | < 5% | ✗✗ **平均 30% 时间在等 CPU** |
| PSI io / memory | **0 / 0** | — | ✓ 排除 IO、内存 |
| 上下文切换 | **87k~147k 次/秒** | 5k~20k | ✗✗ 线程风暴 |
| CPU 频率 | cpu0 2.3GHz / cpu4 1.8GHz（满频）| — | ✓ 无降频 |
| 进程 / 线程 | 428 / ~4150 | — | 多 |

**PSI 是"卡"的直接量化**：`some avg300 = 35%` 意味着**长期有约 1/3 的时间，任务在排队等 CPU**。

## CPU 占用排行（% = 单核百分比）

| 进程 | 第一次 | 第二次 | 说明 |
|---|---|---|---|
| com.incall.apps.navi.service | 44% | 40% | 导航服务 |
| android.hardware.automotive.soabridge@1.0-service | 31% | 33% | **所有车辆信号的桥（最稳定）** |
| com.incall.apps.speechassistant | 80% | 30% | 语音助手（波动大）|
| com.incall.apps.sdkservice | 34% | 20% | SDK 服务（含 3 个进程）|
| com.desaysv.ivi.dms | 6.8% | 30% | 舱内监控 AI（波动大）|
| com.incall.apps.sdalauncher(:vpa) | 18% | 20% | 桌面 |
| vendor.hardware.g2d / surfaceflinger / audio | 14% / 6.8% / 14% | 13% / — / 10% | 图形与音频 |
| caevsserver / evs.appservice | 17% / 8.5% | 10% / 10% | EVS 相机 |
| **de.dsa.ford.otaflash（我们）** | **11%** | **10%** | ✓ 第 6~8 位 |

### 第三次（口径已修正，10 秒窗口，进程级 stat）

```
整机忙时 = 62.6% of 6 cores = 3.76 核          ← 与第一/二轮的 62% 吻合

  44.2%  com.incall.apps.navi.service
  36.2%  com.incall.apps.sdkservice
  34.2%  com.incall.apps.speechassistant
  33.0%  android.hardware.automotive.soabridge@1.0-service
  18.3%  com.desaysv.ivi.dms
  16.6%  com.incall.apps.sdalauncher
  11.9%  android.hardware.audio.service
  11.6%  de.dsa.ford.otaflash            ← 我们
   2.6%  com.incall.app.sdamediaservice
   1.8%  com.incall.apps.sdkservice:service2
  -------
  210.4% 合计（单核）= 整机 3.76 核忙时的 56%
```

## 上下文切换归因（20 秒窗口，含全部线程）

```
内核总计            146,917 次/秒
按进程求和           90,628 次/秒（覆盖 62%）

   42,187 /秒   android.hardware.audio.service   ← ★★★ 占 47%，头号来源
    6,952 /秒   soabridge@1.0-service
    5,138 /秒   com.incall.apps.navi.service
    2,799 /秒   smaupdateagent
    2,354 /秒   com.incall.apps.sdkservice
    2,289 /秒   com.desaysv.ivi.dms
    2,244 /秒   logd
    2,194 /秒   de.dsa.ford.otaflash              ← 我们，第 8 位（约 2.4%）
    1,990 /秒   caevsserver
    1,953 /秒   surfaceflinger
    1,840 /秒   sdalauncher:vpa
    ...
```

> 说明：上表来自"遍历 428 个进程"的口径。遍历本身耗时十几秒，每个进程的增量
> 实际跨越了「20 秒 + 遍历耗时」，所以**数字偏高**。下面是精确计时（设备端 `sleep 10`，
> 单进程全部线程）复核后的**权威值**。

### 精确复核（10 秒窗口，设备端计时）

```
内核总计（/proc/stat ctxt）        88,300 次/秒
被测 7 个进程合计                  35,316 次/秒（占 40%）

  26,005 /秒   android.hardware.audio.service   ← ★★★ 头号，占内核总量约 30%
   3,952 /秒   soabridge@1.0-service
   1,326 /秒   com.incall.apps.sdkservice
   1,159 /秒   de.dsa.ford.otaflash              ← 我们（第 4 位，约 1.3%）
   1,136 /秒   surfaceflinger
   1,092 /秒   com.desaysv.ivi.dms
     646 /秒   com.incall.apps.speechassistant
```

### audio.service 的两个常驻空转线程（已定位到线程级）

```
android.hardware.audio.service (pid 404) ── 26,893 次/秒 = 内核总量 91,302 的 29.5%
  ├─ audio_hal_cap   (tid 31410)   13,284 次/秒   采集
  └─ audio_hal_ref   (tid 31411)   13,271 次/秒   参考信号（AEC 回采）
     合计 ≈ 26,500 次/秒，CPU 仅 3.9% + 3.9% ≈ 8% 单核
```

- 对应的采集会话 `AudioIn_18E`（16kHz / 双声道 / 512 帧缓冲）
  → 正常应约 **31 次填充/秒**，实际却折算成 **26,500 次切换/秒**，**差 850 倍**。
- 这两个线程是**懒创建后永不退出的常驻工作线程**：`starttime` 显示约 1 小时前创建，
  之后语音助手重启并开了**新**采集会话（`AudioIn_1AE`），**没有新建** cap/ref 线程。
- 它们**与"当前是否在录音"脱钩**：两条采集会话都已 `Standby: yes` 时，仍在 24,500 次/秒。
- 本质是厂商音频 HAL（`/vendor/lib64/hw/audio.primary.se1000.so`）的**高频轮询缺陷**
  （不是忙等烧 CPU，是每 ~3 µs 一次的唤醒/睡眠循环）。

### ❌ 实测证伪："关掉语音唤醒能解决"

| 步骤 | `audio_hal_cap`+`ref` | 内核总切换 |
|---|---|---|
| 关闭前（语音助手运行中）| 22,787 次/秒 | 82,422 次/秒 |
| `pm disable-user com.incall.apps.speechassistant` 后 | **24,548 次/秒** | 85,785 次/秒 |

**语音助手被禁用、进程被杀、所有采集会话进入 standby，HAL 线程照旧空转。**
→ "关语音唤醒"这条捷径**不成立**；该空转是 HAL 的固有行为。
（已 `pm enable` 还原，包状态回到 healthy。）

### 其他录音持有者（均已排除为主因）

| pid | 进程 | 备注 |
|---|---|---|
| 1807 | `com.incall.apps.sdkservice:service2` | 有 AudioRecord 线程，但仅 1.8% CPU / 157 切换/秒 |
| 3471 | `com.changan.evs.appservice` | RecordMonitor（EVS 录像）|
| 567 | `/system/bin/canomicservice`（root）| 线程 `NomicRecordThre` |
| 1087 | `system_server` | SessionRecordTh |
| 1539 | `com.incall.app.sdamediaservice` | 持有常开输出轨（44.1kHz/MEDIA），仅 2.6% CPU |

### 能否修掉？—— 不能

- `adb root` 被禁（`ro.secure=1`、production build）→ 无法 `setprop ctl.restart vendor.audio-hal`。
- HAL 位于 `/vendor`，非 root 不可改。
- 唯一理论途径是**重启音频 HAL**（销毁这两个线程），但需要 root 或厂商 OTA。

## ⚠️ 方法论纠正（重要）

- `/proc/<pid>/status` 的 `ctxt_switches` **只统计该进程的主线程**，
  用它求和在多线程系统上会低估一个数量级（曾得出 5,386/秒 vs 内核 88,300/秒）。
  **必须遍历 `/proc/<pid>/task/*/status` 求和。**
- 举例：我们 App 按错误口径得出 "15 次/秒（占 0.02%）"，按正确口径是 **约 1,159 次/秒（约 1.3%）**。
- 遍历口径会**系统性高估**（增量跨越了遍历耗时），定稿数字一律以设备端精确计时为准。

### CPU 口径纠正（第二次踩坑）

- 测进程 CPU **必须用进程级 `/proc/<pid>/stat`**（字段 14+15），
  **不能**遍历 `/proc/<pid>/task/*/stat` 求和。
- 原因：进程级 stat 是**线程组累计时间，包含已退出线程**，而 `task/` 只列活线程。
- 例：`audio.service` 进程级 = 219,933 ticks，但 24 个活线程求和只有 33,152（**差 6.6 倍**）。
- 错误口径会得出"各进程合计 685%"这种**超过整机 600%** 的荒谬结果；
  正确口径下被测 10 个进程合计 210.4%（单核），整机忙时 3.76 核（62.6%），逻辑自洽。
- HZ 已确认 = **100**（`getconf CLK_TCK`）。
- 真实整机忙时可用 `/proc/stat` 的 `(total - idle - iowait)` 增量比算出，**不需要 HZ**。

## 可行动项（按收益）

| # | 动作 | 预计收益 | 代价 | 状态 |
|---|---|---|---|---|
| ~~1~~ | ~~关掉**语音唤醒**~~ | ~~消掉 audio.service 26k 切换~~ | — | ❌ **实测无效，已证伪** |
| 1 | 清掉**导航**后台 | 44% CPU（最大头）| 导航不可用 | 未测 |
| 2 | 关掉 **sdkservice / 语音助手** | 34~36% CPU | 语音/SDK 功能失效 | 未测 |
| 3 | 关掉舱内 **DMS** 监控 | 18% CPU | 失去疲劳监测 | 未测 |
| 4 | 我们：双路预连 → 只预连一侧 | ~5% CPU | 另一侧打灯要重连 | 可选 |

> 结论：**能真正降 CPU 的都是厂商预装应用，关掉就失去对应功能。**
> audio.service 那 26.9k 切换/秒修复不了（要 root 或 OTA），
> 且它只占 11.9% 单核 —— 即使修掉也解决不了卡顿。
> 我们的 App（11.6%）在 CPU 排行第 7~8 位，不是原因。

---

## 车机恢复出厂设置后的基线（2026-10-17）

用户重置了车机（我们的 App 随之被删除）。开机 ~27 分钟后复测。

### 数值

| 指标 | 重置前 | 重置后 |
|---|---|---|
| Load average | 11 ~ 25 | **8.19 / 8.04 / 6.90** |
| **PSI cpu some** | avg300 = **35.3%** | avg300 = **15.1%**（avg10 13.8）|
| PSI io / memory | 0 / 0 | 0 / 0 |
| 内核总上下文切换 | 88,300 /秒 | **104,105 /秒** |
| `audio_hal_cap`+`ref` | 26,005 /秒 | **31,893 /秒**（占内核 30.6%）|
| 活跃录音会话 | 有 | 有（`AudioIn_5E` Standby: no）|

### 🔑 重要推论：切换数高 ≠ 卡

重置后**上下文切换反而更高**（104k vs 88k），但 **PSI 压力几乎减半**（15% vs 35%）。
→ **切换风暴不是"卡"的成因，CPU 需求才是。** 之前把 audio.service 的 26k 切换
当成头号嫌疑是过度归因，应回到 CPU 口径（谁是 CPU 消耗大户）。

### audio.service 是"内核态"消耗

`dumpsys cpuinfo`：`10% android.hardware.audio.service: **1.3% user + 9.4% kernel**`
→ 印证了之前的判断：这不是在"算"，而是在**高频系统调用/唤醒**上烧时间
（与"一次切换约 3 µs"的估算一致）。

### 复查修正："懒创建后泄漏"说得太满

重置这一轮里 `audio_hal_cap`/`audio_hal_ref` 的 tid 是 **744/745**（很低），
说明它们在**开机早期**就已存在，不是"开机一小时后才创建"。
更准确的说法：**它们在第一次采集会话建立时创建，之后不再退出**（本轮语音助手很快就开了麦）。
"空转 ~30k/秒、与当前是否在录音脱钩、非 root 修不掉"这几条结论不变。

### 重置后的 CPU 排行（dumpsys cpuinfo，5 分钟窗口）

```
29%  com.incall.apps.speechassistant        27%  com.incall.apps.navi.service
24%  soabridge@1.0-service                  11%  com.incall.apps.sdkservice
11%  sdalauncher:vpa                        10%  android.hardware.audio.service（内核态为主）
9.3% sdalauncher                             9.2% system_server
7.6% surfaceflinger                          7.3% com.desaysv.ivi.dms
7.2% com.changan.evs.appservice              6.9% graphics.composer@2.1-service
6.1% systemui                                5.1% adasService
4.5% logd                                    4.2% logcollector
3.5% data-collect-center                     3.1% camera.provider@2.4-service
2.8% com.incall.SoaBridgeTransit             2.4% sdamediaservice / bluetooth
```

**同一批厂商应用，一个不少** —— 重置并不会让车机变快，只是把"我们 App"这一项清零了。

---

## 导航卡顿与"整机性能开关"排查（2026-11-29）

设备：`192.168.137.210:5555`，固件 `SWC.04.0125`，6 核（4×2.3 GHz + 2×1.8 GHz）。
触发条件：用户开导航模拟日常驾驶，滑动地图、看 SR 页都卡。

### 一句话结论

**整机已在最高性能档，不存在"再加速"的开关；导航 12–14 fps 是引擎自己的输出上限，
不是被抢 CPU，也不是频率不够。** 应用层能做的只剩体感微调。

### 15 分钟连续采样（180 个点，每 5 秒一个）

| 指标 | 平均 | 峰值 |
|---|---|---|
| 单核占用（6 核均） | 67.8% | 99% |
| PSI cpu some avg10 | 36.8% | 80.5%（74/180 个窗口 >40%） |
| navi.service | 86.9% | 196% |
| speechassistant | 45.7% | 222%（进程重启那一刻） |
| 我们 | 10.1% | 44%（打灯解码时） |
| surfaceflinger | 16.8% | 58% |
| 温度 | 36.5 °C | 38.7 °C（无降频） |
| UDP RcvbufErrors | +220 / 15 分钟（≈0.24/s） | — |

同一时段我们摄像头的 `[camstat]`：**71,496 帧，gaps=0 broken=0 inTimeout=0**。

> 采样脚本的坑：`dumpsys SurfaceFlinger --latency` 只能盯一个图层名，
> 用户切到 SR 页后画面换到 `SurfaceView ...#2`，#0 就再不出帧，
> 统计里会出现一片 `0 fps` —— 那是量具的问题，不是画面停了。
> 同时 `logcat` 环形缓冲只有 10 MiB，被 ~1265 行/秒的日志 5 秒冲一遍，
> 跑长采样必须在结束时立刻抓日志，否则 camstat 会被冲掉。

### 关键实验一：停语音能不能救地图（不能）

| 组 | 地图 fps（8 秒窗口） |
|---|---|
| A 语音在跑 | 12.4 / 11.4 / 13.8（均 12.5） |
| B `pm disable-user` 停语音 60 秒 | 12.5 / 13.4 / 14.0 / 13.9 / 14.2（均 13.6） |
| C 恢复语音 | 11.6 / 13.2 / 14.5（均 13.1） |

省出 ~0.5 核，地图**一帧都没多**，引擎 CPU 也没涨（90–125%）。
→ 之前"MxRenderMain 85% 时间处于 R 状态 = 排队等核"的判断**被推翻**：
R 只代表就绪，自旋轮询的线程永远是就绪的。它是**忙等**，不是被饿。

顺带：`am force-stop` 对语音无效（3 秒内自动重启），`kill -STOP` 被 DAC 拒绝，
只有 `pm disable-user --user 0` 能真停住，`pm enable` + `am start-foreground-service`
可完整恢复且不影响无障碍列表。

### 关键实验二：整机性能开关（有，但没用）

```
dumpsys android.hardware.power.IPower/default
  isPowerPerfSupported = false
  isFixPerfmodeSupported = true
```

唯一可写的开关是 `cmd power set-fixed-performance-mode-enabled true|false`（shell 有权限）：

| 阶段 | 地图 fps | 导航 CPU | 6 核均占用 |
|---|---|---|---|
| A 关（现状） | 14.1 / 13.4 | 99% | 75% |
| B 开 | 14.9 / 13.8 | 105–108% | 75% |
| C 关回 | 14.1 / 14.0 | 107–114% | 75% |

原因：频率早已钉死在最高。

```
cpu0–3: governor=performance, cur=2300 MHz, 可用最高 2300 MHz
cpu4–5: 无 governor,        cur=1800 MHz, 可用最高 1800 MHz
GPU   : governor=performance, min=max=800 MHz
```

### 静态分析（REA / JADX）看到的东西

| APK | 发现 |
|---|---|
| NaviService.apk（297 MB） | 内嵌高德 GBL 地图引擎；`RenderFpsConstants` 定义按场景的固定帧率常量（NORMAL/NAVI/GESTURE/ANIMATION/WATERWAVE）；`MapPerformanceCost` = HIGH/MEDIUM/LOW |
| NaviHMI.apk（59 MB） | `PerformanceMode` = `PERFORMANCE_PRIORITY` / `EXPERIENCE_FIRST`；但 `PerformanceModeKt` 在 `hmi.debug.constant` 包里，是 **调试功能** |
| SpeechAssistant.apk（151 MB） | 讯飞原生栈：唤醒 `libw_ivw*`、识别 `libw_esr*`、ONNX 15 MB、MNN 3.5 MB、TTS `libxtts` 25 MB；`recorder_thread` 只是把音频递进去的 Java 线程，无可调参数 |

`MapPerformanceCost` / `RenderFpsConstants` 的常量都被编译期内联（`trace_android_references` 返回 0），
改不了；也没有任何 `Settings.*` 键暴露给外部。

### 日志排查（无效，但记下来）

- 全机日志量 **~1265 行/秒**，其中 navi.service 545、soabridge 276、caevsserver 60、SoaBridgeTransit 51、我们 29（全是 SDK 的 `SoaBridgeAPI` 日志）。
- `persist.edc.*.log`（brain/bussisness/evs/hmi/map/speech）被 NaviHMI、SpeechAssistant 等十几个包读取，**但全设为 0 后日志量 1188 → 1204 行/秒，毫无变化**，不是总闸。
- `log.tag.Navigation=ERROR` 对导航无效（519 → 484 行/秒），其日志不走 `isLoggable`。
- 唯一有效的一条：`edcdiagnoseserver` 因缺 `libasf_softdiagcenter-user.so` **每 5 秒崩溃重启一次**（pid 一直在变）。
  `setprop ctl.stop edcdiagnoseserver` 后稳定为 `stopped`，不会自动拉起；恢复用 `setprop ctl.start edcdiagnoseserver`。

### 可行动项（2026-11-29 复核）

| # | 动作 | 收益 | 代价 | 状态 |
|---|---|---|---|---|
| 1 | `settings put global window_animation_scale 0.5` / `transition_animation_scale 0.5` | 过渡动画少渲染一半帧，**手感更跟手** | 无，可逆 | 建议 |
| 2 | `pm disable-user --user 0 com.incall.apps.speechassistant` | 省 0.4–0.6 核（整机 ~8%） | 失去"你好小安"、语音控车；**对地图 fps 无效** | 可选 |
| 3 | 关掉我们的侧摄像头预连 | 省 ~0.15 核 | 打灯弹窗慢 1–2 秒 | 不建议 |
| 4 | `ctl.stop edcdiagnoseserver` | 消掉每 5 秒一次崩溃重启 | 无（该服务本来就起不来） | 本次已停 |
| 5 | 清 `data-collect` 2 GB 日志 | 只省磁盘 | 无 | 可选 |

**不要碰**：`/vendor/bin/se-power` —— 它是给 `/dev/rpmsg_ctrl2` 开 MCU 通道的工具（内部还会调
`/system/bin/reboot`），没有帮助参数，执行后会把 shell 挂住。我们试探过一次，已确认无残留、
属性未变、系统正常。

### 补充排查（同日）：图层与常驻进程

- 导航 HMI 有 **两个同尺寸 SurfaceView（#0 / #1，各 1864×1296）** 交替出帧，
  任一时刻只有一个是活的（一次测到 #0=14.5、#1=15.9，另一次 #0=0、#1=15.9）。
  → 不是"同一张地图画两遍"，但也说明**固定图层名测 fps 会得到 0**，
  长采样必须两个都盯，或者按"时间戳最新"自动选。
- `SurfaceView - AvmAppWindow#0`（360 环视）只在环视打开时出现。
- `com.incall.apps.sdalauncher:vpa`（6.8%）= `model_vpa.vpa.RemoteService`，桌面常驻的
  语音/助手页进程，非独立包，无法单独停用。
- `com.changan.aiassist`、`com.incall.apps.wumaikge` 进程存在但各 <1%。
- 当前 30 秒窗口的 CPU 归属（单核 %）：导航 83、soabridge 33、sdkservice 30（+4.2 service3）、
  DMS 30（+2.7 event_tracking）、语音 29、g2d 14、caevsserver 11、audio 10、SF 10、
  evs.appservice 9.5、media.codec 8.1、composer 7.6、adasService 7.6、SoaBridgeTransit 7.4、
  vpa 6.8、**我们 6.2**、sdamediaservice 6.0、launcher 5.8、system_server 5.0。

除语音外，其余每一项都对应一个在用的功能或安全项（DMS 疲劳监测、EVS 环视、ADAS、信号桥），
**应用层没有可砍的余量**。

### ★ AOT 编译：唯一找到的"零功能损失"提升

厂商应用的 DEX 全部停在 `verify`（只校验、**不编译**，跑解释执行）：

```
com.incall.apps.navi.service    arm64: [status=verify] [reason=boot]
com.incall.apps.speechassistant arm64: [status=verify] [reason=boot]
com.incall.apps.sdkservice      arm64: [status=verify] [reason=boot]
com.changan.acscenter           arm64: [status=speed-profile]（我们自己装的，反而有编译）
```

原因：本该在设备空闲时跑的 `bg-dexopt-job` 永远不会执行 ——
这台车机的 Doze 是关掉的（`dumpsys deviceidle`：`mLightEnabled=false mDeepEnabled=false`），
所以系统应用从出厂到现在一直没被 AOT 编译过。

**做法**（shell 有权限，不需要 root）：

```sh
cmd package dump <pkg> | grep 'arm64:'     # 先看状态
pm compile -m speed -f <pkg>               # 全量 AOT，几十秒到几分钟
```

**实测收益（语音助手，同口径 40 秒窗口）**：

| 阶段 | CPU（单核 %） |
|---|---|
| 编译前 `verify` | 76 / 76 |
| 编译后 `speed`，刚重启 | 43 / 60 / 48 |
| 编译后 `speed`，半小时后复测 | **78 / 77 / 77** |

**结论：AOT 编译没有带来可测的收益。** 刚重启那三个低值是进程初始化未完成的过渡态，
等语音的唤醒引擎完全起来后，CPU 回到和编译前一模一样的水平。
原因很清楚：这些进程的热点都在 **native 代码**里（高德地图引擎、讯飞唤醒引擎、
soabridge HAL、g2d、EVS），AOT 只编译 Java/Kotlin 的 DEX，碰不到它们。

系统性验证也支持这一点：编译后整机 62–69%（≈3.7–4.1 核），编译前 63–66%，差异在噪声内。

**这件事仍然值得记录**：`verify` 状态说明这车机的 OTA 之后的 dexopt 没跑过
（Doze 被关，`bg-dexopt-job` 永不执行），属于配置缺陷。编译本身无害（磁盘 +300 MB），
但如果谁指望它"提速"，答案是**不会** —— 别在这上面浪费时间。

**已编译清单（2026-11-29）**：

| 包 | 之前 | 之后 | 耗时 |
|---|---|---|---|
| com.incall.apps.navi.service | verify | speed | 117 s |
| com.incall.apps.navi | verify | speed | 190 s |
| com.desaysv.ivi.dms | verify | speed | 243 s |
| com.incall.apps.sdalauncher | verify | speed | 390 s |
| com.changan.evs.appservice | verify | speed | 145 s |
| com.incall.app.sdamediaservice | verify | speed | 229 s |
| com.incall.apps.sdkservice | verify | speed | 41 s |
| com.incall.apps.speechassistant | verify | speed | 8 s |
| com.incall.SoaBridgeTransit | verify | **quicken**（只做了快速编译） | 21 s |

磁盘代价：`/data` 5.5 GB → 5.8 GB（+300 MB），剩余 33 GB。

**注意事项**：

- AOT 只加速 Java/Kotlin 部分。地图引擎的 `MxRenderMain` / `Map-Logical-0` /
  `GNaviMap-GL-0` 是 C++ native 线程，编译 DEX 对它们无效 —— 所以导航的 13 fps 不会变。
- 编译结果在 `/data/dalvik-cache`，**跨重启保留**；会被应用更新覆盖，
  或 `pm compile -m verify -f <pkg>` 撤销。
- 编译后进程必须重启才会加载 AOT 代码（`am force-stop` 后让它自然重启）。
- 想批量恢复原状：`pm compile -m verify -f <pkg>`。

**"让进程重启"这一段有坑（实测）**：

| 手段 | 结果 |
|---|---|
| `am force-stop <pkg>` | 对带 `android:persistent="true"` 的系统包（sdalauncher / sdkservice / dms / SoaBridgeTransit / sdamediaservice）**被静默忽略**，pid 不变，也不报错 |
| `am crash <pkg>` | 对 `SoaBridgeTransit`、`dms`、`evs.appservice` 有效（pid 会变，无崩溃对话框）；对 `sdalauncher`、`sdkservice` 仍无效 |
| `pm disable-user` → `pm enable` | 有效但侵入性大，仅对非持久包（如语音助手）建议使用 |
| 什么都不做 | 持久化系统包会在**下次开机/休眠唤醒**时自然加载 AOT。最稳的方案 |

本机实测：语音助手、navi.service、evs.appservice、SoaBridgeTransit、dms 已重新加载；
sdkservice / sdalauncher / sdamediaservice 等持久包会在下次开机后生效。

---

## 2026-12-20 导航"卡到重启"复盘与优化

设备：`192.168.137.99:5555`，`se1000_car` / Android 11，6 核。

### 1. 导航重启的直接原因：navi.service 原生崩溃（不是整机重启）

- 整机 uptime 55 min（boot `09:19:29`），09:19 之后没有整机重启记录；dropbox 在
  01:28 之后没有 `SYSTEM_BOOT`。当前导航进程 pid 15099 启动于 `09:44:40`
  （崩溃后 10 s 被系统拉起），此前是 pid 7603。
- dropbox `system_app_native_crash` / `SYSTEM_TOMBSTONE`（09:44:30）：
  - 进程 `com.incall.apps.navi.service` pid 7603，线程 `MxRenderMain`，signal 6 (SIGABRT)
  - `Abort message: 'fdsan: attempted to close file descriptor 112, expected to be
    unowned, actually owned by unique_fd ...'`
  - 栈：`Parcel::closeFileDescriptors` ← `BpGraphicBufferProducer::dequeueBuffer`
    ← `Surface::dequeueBuffer` ← `libGLES_mali.so` ← `libMXNavi.so`
    `rfw::CNreWindow::doRenderImpl` ← `NreTimer`（高德地图渲染线程）。
- 结论：高德地图引擎在 Mali GL 出队图形缓冲时触发 Android 11 fdsan 严格检查
  （Binder Parcel 里的 fd 被重复关闭），SIGABRT 后导航服务自动重启——用户感知就是
  "导航卡一下然后重启/路线没了"。这是厂商 `libMXNavi.so`/系统 Binder 的缺陷，
  应用层无 root 不能修；证据已留档，可向 4S/OTA 反馈。
  CPU 饱和不是这次崩溃的直接触发点，但会放大卡顿、延长恢复。
  另注意当前 navi 是服务自动拉起，重启后导航路线被清空属正常副作用。

### 2. 负载现场（10:00 左右）

| 状态 | 忙核（/6） | PSI cpu some avg10/60/300 | load |
|---|---|---|---|
| 能量中心 HomeActivity 前台 | 5.55 核（92%） | 36.1 / 38.1 / 49.7 | 14.97 / 19.46 / 24.00 |
| 按 HOME 回桌面后 | 2.29 核（38%） | 14.2 / 14.9 / 27.1 | 7.03 / 10.50 / 17.29 |

- 能量中心前台每 ~200 ms 刷新 `vehicle.drive.totalCurrent` 全屏重绘；页面频繁变化还
  触发语音助手 `SksAccessService` 反复遍历无障碍 UI 树并打巨量日志。
- 常驻大头（单核 %，桌面时）：navi.service 27.5、soabridge 27.5、our app 6~11、
  sdkservice 13.7、g2d/composer/SF ~10、caevsserver/audio/codec ~10、speechassistant 25.9~40.7。
- 日志量：能量页+导航时约 3400 行/秒；压掉后约 818 行/秒。

### 3. 语音助手 A/B（导航前台，2026-12-20）

| 组 | 忙核 | PSI avg10 | 备注 |
|---|---|---|---|
| `pm disable-user --user 0 com.incall.apps.speechassistant` | 2.44 | 15.5 | 省约 **0.44 核** |
| `pm enable` 恢复后 | 2.88 | 29.2 | speechassistant 40.7%，`recorder_thread` 仍占 62% 单核 |

- 与 11-29 结论一致：省 0.4~0.6 核，但**不增加地图 fps**（引擎忙等自旋封顶）。
- 当前已恢复开启（`pm list packages -d` 无 speechassistant）。
- 代价：失去"你好小安"、语音控车；可随时 `pm enable` + 拉起服务恢复。
  **长期停用需用户明确同意。**

### 4. 本次实际落地的优化

| 项 | 做法 | 效果 | 持久性/可逆 |
|---|---|---|---|
| 我方隐藏预连窗口 | `CameraOverlay.HIDDEN_W/H` 由 1642×923 全屏改为 **640×360**；`captureRelease` 时不在预连 mask 的侧直接移除窗口 | 我方进程单核占用由旧版 ~27% 降到 **6~11%**；`dumpsys window` 确认 `(918,0)(640x360) alpha=0.004`，打灯合成左右转首帧正常（右转 ~0.2 s，左转按需预热 ~1.4 s） | 已提交代码，随 APK 安装 |
| 我方 SoaBridge 日志 | `log.tag.SoaBridgeAPI=S` | 我方日志 492→95 行/2 s，稳定后约 1 行/3 s | 由插件启动时自动重放 |
| 导航/BC/厂商日志 | `log.tag.Navigation/BC/SYS/MXNavi=S`，`automotive.soa@1.0-utils-impl` / `soabridge@1.0-service` / `newImssdklibrary` / `CaEvs` / `AdasServiceEHR-D20251121` / `SoaBridge_Basc_*` = `W` | 总日志量约 3400→390~800 行/秒；logd CPU 从高峰 36% 降到 **1.1% 单核** | 由插件启动时自动重放 |
| 崩溃循环诊断服务 | `ctl.stop edcdiagnoseserver`（原本每 5 s 崩溃重启） | 消除重启循环 | 设置页「系统减负」开关控制，默认开；关掉即 `ctl.start` 恢复 |
| 采集/日志服务 | `ctl.stop logcollector; ctl.stop data-collect-center` | 空闲忙核 2.29→2.34（噪声内，无显著 CPU 收益），仅减少日志/诊断采集 | 同上，设置页「系统减负」开关控制 |
| 动画缩放 | `settings put global window_animation_scale 0.5`、`transition_animation_scale 0.5`、`animator_duration_scale 0.5` | 过渡帧减半，手感更跟手（无 CPU 数值收益） | 持久；设回 1.0 可逆 |
| 空闲 HUD 透传桥接 | 设计上打灯结束后保持 `MODE_PASSTHROUGH` VPN（防 cmd=0 闪烁）；测试后当前存在一个 passthrough VPN | 无操作时开销很小；force-stop 我方 App 后 ShellService 会拉回并清掉 VPN | 运行态 |

**自动化持久化（2026-12-20 实测）**：本机 `getenforce` = **Permissive**，App 进程可直接用
`SystemProperties.set` 写 `log.tag.*` 与 `ctl.stop`。`Q07Plugin.onCreate()` 里新增
`applyPerfTuningOnce()`（后台线程 `q07-perf-tune`），每次进程启动/开机自启时重放上述
15 个 log.tag 与 3 个 `ctl.stop`；实测重装后 `perf tuning reapplied 15/15`，
复位成 V 的属性恢复为 S/W，`logcollector` 从 running 再次变 stopped。
注意不要为此调用 `host.shell()`/本地 ADB：本机 App 的 ADB 密钥未授权时会触发新密钥生成和
连接重试（实测产生 `adb key generated` 与 30 次主机探测），与减负目的相反。

**诊断服务开关（2026-12-20 用户要求）**：设置页新增「系统减负」卡片，Switch 默认开，
保存在 `q07plugin` SharedPreferences 的 `perf_stop_diag`。开=后台 `ctl.stop` 三个诊断服务；
关=后台 `ctl.start` 恢复原厂状态（`edcdiagnoseserver` 会恢复每 5 s 崩溃重启的原始行为）；
每次插件启动按该开关状态自动应用。实测关：`logcollector/data-collect-center=running`、
`edcdiagnoseserver=restarting`；再开：三个均 `stopped`。

---

## 2026-12-20 深度减负第二轮（ADB + REA 静态/动态）

### 1. 本次落地（均不影响功能，实车右转已验证）

| 项 | 做法 | 实测/收益 |
|---|---|---|
| 隐藏预连窗口 640→**64×36** | `CameraOverlay.HIDDEN_W/H` 回到原设计的 64×36（alpha 0.004）；显示/抓帧时仍临时放大到 1642×923 / 640×360，`captureRelease` 回 64×36 | `dumpsys window` 确认 `(918,0)(64x36)`；我方线程 RenderThread 4.2→3.0%、JNISurfaceTexture 2.3→1.8%、mali 1.0→0.7%；`dumpsys SurfaceFlinger` 内部屏 5 层中该层走 **DEVICE (HWC)** 合成，不占 GPU/client；模拟右转 90 ms 出首帧、左转按需预热约 0.4 s；**实车右转（10:42 日志）** `camera shown`→`Lane SR first frame`→`HUD first composite frame sent` 正常 |
| 我方 UI 隐藏时停轮询/渲染 | `loop()` 仅在 `uiVisible || panel.isShown() || panel.isAuxShown() || presentation.isShowing()` 时做 SOA `poll()` / CA `caRead()` / `ui.post(render)`；背光闭锁检测和 `turnLoop`（25 Hz 转向灯）保持不变 | 空闲（桌面、无面板）时不再每 500 ms 读 10 个 SOA 信号 + 格式化/刷新几十个 TextView；做完下一项“隐藏不渲染”后我方进程空闲约 ~7.0% 单核（之前 ~13.1~13.5%，旧版 ~27%） |
| **隐藏预连不渲染（零功能损失大项）** | `Q07RtspPlayer.setRender(false)` 隐藏时走 `releaseOutputBuffer(idx,false)` 纯丢帧，不往 TextureView 合成；只保留 `hiddenPreviewEvery=15`（约 2fps）抽帧保活；打灯显示或 HUD 抓帧时才 `setRender(true)` 并等一张新的全分辨率首帧；`captureBoost` 临时把隐藏窗放大到 640×360 并按新分辨率等帧，`captureRelease` 缩回 64×36 并停止绘制 | 实测空闲线程：q07-rtp 2.7%、JNISurfaceTexture 1.0%、q07-turn 0.8%、HwBinder 0.8%、codec 1.0%，RenderThread/mali 约 0.1~0.2%；我方进程 CPU 从 ~13.5% 降到 **~7.0%**（纯 0fps 丢帧 5.4%）；打灯 camera 约 36 ms 显形、右转 HUD 合成首帧 ~164 ms（比纯丢帧的 269 ms 快约 100 ms）；左转冷 prewarm ~0.6 s 保持原状；HUD 手动测试隐藏抓帧临时 640×360、停止后恢复 64×36 正常 |
| 日志再压一档 | 新增/改 S：`DataCollectProxy`、`AdasServiceEHR-D20251121`、`SoaBridge_Basc_*_Client`（APA/HZPPark/HZPMpg/HZPMapMng/HZPRenderRS/VehSpd）；仍由插件启动自动重放 | 实测 4 s 日志 1098→847 行；随后顶部 E/W 刷屏（Basc 两路各 2 行×112/6s、DataCollect 112/6s、Adas 63/6s）被压掉；logd 约 1.1% 单核 |
| 动画缩放 | 已设 0.5/0.5/0.5 | 保持 |

### 2. 深层排查结论（为什么剩下的 CPU 动不了）

- **NaviService（REA 静态）**：`com.autonavi.gbl.map.model.RenderFpsConstants` 常量被编译进
  DEX：`NORMAL=15`、`NAVI=10`、`ANIMATION=30`、`ANIMATION_WATERWAVE=20`、`GESTURE_ACTION=40`；
  `MapPerformanceCost` = HIGH(1)/LOW(-1)；NaviHMI `PerformanceModeKt` 的 HIGH/LOW 只在
  `hmi.debug.constant` 调试包。没有可安全改的运行时帧率/间歇渲染开关——地图 10~15 fps
  是引擎上限，`MxRenderMain` 忙等自旋（10% 单核）是其 native 架构。
- **soabridge HAL（27% 单核）**：线程剖析 `recvMC 7.6%`、`soa_runInternal 3.8%`、
  `cm_thread1/3 2.4/2.1%`、4×`soa_pool ~7%`、`recvUC 1.7%`，是 DDS/SOA 车辆信号桥本身。
  `persist.soabridgenative.logprint` 1→0 A/B：CPU 27.2→27.2%，日志无变化；剩余属性
  `persist.soabridgenative.filter=2`、`persist.soabridgeservice.logger=0/memory.monitor=0/watchdog=0`
  已是低开销状态；**不动 filter**（车辆信号过滤，风险高）。S 级日志抑制后 CPU 也无变化，
  说明它不是在烧日志。
- **语音助手（0.44 核）**：线程只有 `recorder_thread 33%` + `VwWorkingThread 10.2%`
  （讯飞常驻唤醒引擎）；关闭即失去“你好小安”/语音控车，按用户“不影响功能点”原则不动。
- **sdkservice（13% 单核）**：主耗在 `HwBinder:1675_1 9.3%`，`dumpsys activity services`
  显示 CaSdkService 有 30+ 个系统/三方客户端绑定（桌面、语音、EVS、DMS、音乐、导航…），
  是整车 CA SDK 中枢；我方仅在界面/面板可见时每 2 s 读一次 CA，本次优化后隐藏时不调用。
- **EVS/DMS/相机链（合计 ~0.25 核）**：`caevsserver 7.9%`（DvrRenderThread/MuxerThread/
  EncodeThread）、`evs.appservice 5.3%`、`dms 5.6%`、`camera.provider 2.4%`、
  `cameraserver 1.8%`、`evs@1.1-hw 3%`，都是安全/环视/记录仪功能，不动。
- **音频 HAL（7.4~10.4% 内核态）**：`audio_hal_cap/ref` 仍 ~30k 次切换/秒；之前已证伪关语音
  无效，重启 HAL 后一旦开麦也会重建线程，且需惊动音频服务，不动。
- **HWC 合成**：内部屏 5 层中只有状态/导航栏 2 层走 CLIENT，我方 64×36 预连层走 DEVICE；
  不是它把整屏逼进 GPU 合成。
- **调度/绑核**：`/dev/cpuset`、`/sys/devices/system/cpu/...` 全部 root:root，shell 仅 2000
  组无写权限；SELinux=Permissive 只能让 App 写 `log.tag.*`/`ctl.*` 属性，绕不过 DAC，
  所以不能给语音/音频绑小核或改 nice。
- **data-collect-center 停止的副作用**：停掉后 sdalauncher/sdamedia 的 `DataCollectProxy`
  每 ~53 ms 打一条 `binder is null`（sdalauncher CPU 9.2% vs 运行时 7.1%，data-collect
  自身 3.6%）；已用 `log.tag.DataCollectProxy=S` 压掉日志，净 CPU 仍略降。设置页开关
  关掉可恢复原厂采集。
- **cached_apps_freezer/use_freezer=false**：缓存进程 ~十余个但 CPU 基本为 0，内存余量
  2~3 GB，开 freezer 收益不明且可能推迟后台消息，不做。

### 3. 结论

零功能损失范围内能榨的已基本榨完：我方从 ~27% 降到 ~13% 单核（其中约 8% 是打灯秒开必须的
实时解码/渲染），系统日志/诊断零散负载已清，动画已减半。剩余 >1.5 核的 CPU 全部对应
导航引擎、语音唤醒、SOA 信号桥、EVS/DMS、音频 HAL 等厂商功能本身，应用层无 root/无 OTA
无法再砍；下一步要再快只能从厂商 OTA 或用户接受关掉某项功能（如语音助手省 ~0.44 核）。

---

## 2026-12-20 系统调度 / 内核深挖

### 1. 内核与拓扑事实

- 内核 `5.10.110-SE-SDK2P3-gbac1c33d980e-ab8`，`CONFIG_PREEMPT=y`、`HZ=250`、
  `NO_HZ_IDLE`、`UCLAMP_TASK=y`、`CGROUP_SCHED` + `RT_GROUP_SCHED`、`PSI`、`SCHED_DEBUG`、
  `SCHEDSTATS`；`/proc/config.gz` 可读。
- CPU 6 核 = **4×Cortex-A76 @2.3GHz（cpu0-3，capacity 1024，大核）+ 2×Cortex-A55
  @1.8GHz（cpu4-5，capacity 399，小核）**，`/proc/cpuinfo` 的 CPU part 0xd0b / 0xd05 可证。
  init 在 boot 时把 6 个 policy 全部写 `scaling_governor=performance`；GPU `e5000000.gpu`
  固定 `performance` + `min_freq=800MHz`；温度 23-26℃ 无降频；其余 devfreq（g2d/nano2d/
  vpu/cisp/aipu）simple_ondemand。
- **cpuset 布局（发现但不改）**：`foreground/top-app = 0-5`，`background/system-background
  = 0-3`（即把后台/系统后台限制在了 4 个大核上，而非常规的“小核 0-3”）；`system-background`
  里有 SurfaceFlinger(453)、composer(433)、g2d(447)、logd(276) 等，等于显示合成固定在
  大核跑（对显示延迟有利）；缓存应用也在 `background` 0-3 上，会与大核任务竞争。
  `/dev/cpuset/*/cpus` 为 root:root 644，shell/App 不可改写（SELinux Permissive 不绕 DAC）。
- 调度器参数：`sched_latency_ns=10ms`、`min_granularity=2.25ms`、`wakeup_granularity=2ms`、
  `migration_cost=0.5ms`、`nr_migrate=32`、`autogroup=1`、`rt_runtime_us=950000/1000000`；
  `sched_features` 含 `UTIL_EST/UTIL_EST_FASTUP/WA_WEIGHT/WA_BIAS/NO_HRTICK/RT_PUSH_IPI`，
  `uclamp min=0/max=1024`（未锁死）。`/proc/sys/kernel/*`、`/sys/kernel/debug/sched_features`
  全是 root 可写 644，`dmesg -n 1` 返回 EPERM；`simpleperf` 也因无 CAP_SYS_PTRACE/CAP_PERFMON
  被拒（`perf_event_paranoid=1` 也没用），无法采样内核 profile。
- 内核控制台：`ttyS2` 是活动 console，`console_loglevel=7`；dmesg 实测仅 **~12 行/秒**
  （`[ivi]`/`[deputy]` mailbox、`se-cif frame_cnt`、背光、adbd `udc-core` 重试），
  115200 串口约 ~0.7KB/s，不是瓶颈，且 printk 不可写。

### 2. 调度实测（/proc/<pid>/task/<tid>/sched 窗口差分，8s）

关键线程运行队列等待（wakeup→上核平均等待）：

| 线程 | 唤醒/秒 | 平均 wait | 窗口内 CPU | 备注 |
|---|---|---|---|---|
| navi `MxRenderMain` | 775 | 0.29 ms | ~18% | nice 0 |
| navi `Map-Logical-0` | 193 | 0.66 ms | ~17% | nice 0 |
| speech `recorder_thread` | 730 | 0.39 ms | ~52% | **nice -2（厂商设）** |
| our `RenderThread` | 595 | 0.08 ms | ~13% | 后台 nice -4 / 前台可被提到 -10 |
| sdk `HwBinder:1675_1` | 619 | 0.36 ms | ~16% | nice 0 |
| sdk `HeapTaskDaemon` | 195 | 0.58 ms | ~16% | GC/堆任务 |
| soabridge `recvMC` | 1230 | 0.21 ms | ~15% | nice 0 |
| SurfaceFlinger `main` | 392 switches/s | 0 | ~11% | nice -8 |
| composer `main` | 213 switches/s | 0 | ~19% | nice -3 |

- 结论：**调度器本身没有明显不公平/优先级反转**，关键线程平均 runqueue 等待都在 1ms 内；
  高 PSI（负载重时 avg10 30~65%、load 12~20）来自**总 CPU 需求超过 6 核**，而不是唤醒延迟。
  重载时各核心 87~91% 忙，大量 involuntary preempt（per-slice 4~28ms）。
- 优先级版图：audio reader RT FIFO（prio 1 / nice -19）、SF -8、composer/g2d -3~-8、
  语音 `recorder_thread` nice -2、我们 RenderThread 后台 -4（前台 -10）、其余大进程 nice 0。
  不可用 root 改厂商线程 nice/绑核。

### 3. 本轮唯一可落地的系统级调度项：缓存应用冻结（下次重启生效）

- 框架反编译（REA/JADX，`services.jar` → `com.android.server.am.CachedAppOptimizer`）：
  `updateUseFreezer()` 读取 `Settings.Global["cached_apps_freezer"]`（`enabled` 即启用，
  前提 `isFreezerSupported()` 读到 `/sys/fs/cgroup/freezer/cgroup.freeze` 为 0/1）；
  **只在 `init()`（system_server 启动）时执行一次**，无 ContentObserver，所以必须重启生效。
- 本机该文件内容 `0`（支持 freezer），原先 `use_freezer=false`、`cached_apps_freezer=null`。
  已执行 `settings put global cached_apps_freezer enabled`（并删掉误设的
  `device_config activity_manager use_freezer`）。**下次车机重启后** `dumpsys activity
  settings | grep use_freezer` 应变为 `true`；会把 `cached=true` 的 ~10 个后台缓存进程冻结，
  前台/可感知/前台服务进程不受影响（我方 `ShellService` 是 foreground service，不会被冻）。
  回退：`settings put global cached_apps_freezer disabled` 后再重启。
- 这是标准 Android 缓存冻结，不改任何应用功能；由于冻结只在 `cached` 状态生效，对导航/语音/
  摄像头等前台功能无影响，只减少缓存应用被广播/定时任务唤醒时抢大核的概率。

### 4. 无法落地的项（需 root/OTA）

- 无法改 `NO_HRTICK`、HZ=250 tick、`sched_migration_cost_ns`、`sched_schedstats=1`；
  无法启用 hrtick 降低 CFS 抢占粒度（4ms tick 粒度在重载时给小核/大核调度增加抖动）；
  无法把 `background` cpuset 从大核 0-3 改到小核 4-5（vendor init 配错/沿用默认）；
  无法给 `recorder_thread` 降级或给我们的隐藏预连 RenderThread 单独降 nice（降到 0 后不可
  再恢复到 -4，故未做，避免打灯摄像头画面在重载时失去显示优先级）。
- 内核 console 日志、audio HAL 轮询、EVS/DMS、语音唤醒引擎等仍属厂商层；应用层调度/内核
  能碰的都到边界了。真要再提升只能靠厂商 OTA（修 cpuset/调度参数/navi fdsan 崩溃）或
  用户接受关闭某项功能。

### 5. 原则与建议

1. **用户 2026-12-20 明确：只做不影响现有功能点的优化**。语音助手**不长期停用**
   （保持 enabled，语音唤醒/控车照常）；不关导航/DMS/EVS 等功能项。
2. 能量中心页面别在行车导航时长期前台（按 HOME 即回桌面/导航，忙核 5.55→2.29）。
3. 我方 App 预连目前仅右侧（`dumpsys` 只有一个 overlay 窗口），左转按需预热 ~1.4 s；
   如想左右都秒开，可改设置 `preconnect=both`，代价约多一路 640×360 预连（~0.05 核）。
4. 应用层能做的零功能损失优化已到边界：导航 fps 封顶/高德 native、语音录音线程、
   audio HAL 空转、EVS/DMS 等属厂商功能；要根治 navi fdsan 崩溃需厂商 OTA。
