# Q07 壳 + 插件（热更架构）

把「本体」和「功能」彻底分开：

| 模块 | 作用 | 什么时候需要重新上架 |
|---|---|---|
| `shell/` | 宿主 APK（约 2.2 MB）：Activity 容器、插件加载器、权限声明 | **只有接口升级才需要**（几乎不用） |
| `shellplugin/` | `plugin.dex`：全部界面与业务逻辑 | 不需要，直接推文件 |

## 一、构建

```powershell
# 壳（上传开发者平台用这个）
.\gradlew.bat --offline :shell:assembleRelease
#   -> shell\build\outputs\apk\release\shell-release.apk

# 插件（以后改功能只构建这个）
powershell -ExecutionPolicy Bypass -File .\shellplugin\build-plugin.ps1
#   -> shellplugin\out\plugin.dex
```

## 二、首次上车

```bash
# 1) 装壳（平台审核通过后从应用市场装；开发期可 adb 装）
adb install -r -g shell\build\outputs\apk\release\shell-release.apk

# 2) 推插件和厂商 SOA dex（两个放同一个目录）
adb push shellplugin\out\plugin.dex /data/local/tmp/plugin.dex
adb push carapp\src\main\assets\. /data/local/tmp/soa
adb shell "mkdir -p /storage/emulated/0/Android/data/com.lushu.q07shell/files"
adb shell "cp /data/local/tmp/plugin.dex /storage/emulated/0/Android/data/com.lushu.q07shell/files/"
adb shell "cp /data/local/tmp/soa/*.dex /storage/emulated/0/Android/data/com.lushu.q07shell/files/"

# 3) 打开应用
adb shell "am start -n com.lushu.q07shell/.MainActivity"
```

> 注意：这台车机的 `/sdcard` 和 `/storage/emulated/0` 是**两个不同的卷**，
> 必须用 `/storage/emulated/0/...` 这个路径。

## 三、以后热更（不重装、不审核）

```bash
powershell -ExecutionPolicy Bypass -File .\shellplugin\build-plugin.ps1
adb push shellplugin\out\plugin.dex /data/local/tmp/plugin.dex
adb shell "cp /data/local/tmp/plugin.dex /storage/emulated/0/Android/data/com.lushu.q07shell/files/"
adb shell "chmod 644 /storage/emulated/0/Android/data/com.lushu.q07shell/files/plugin.dex"
```

然后**把应用切到后台再切回来**（或重新点图标）即可生效 —— 壳在 `onResume` 时比对文件
长度+修改时间，发现变化就自动重载，实测日志会打印 `plugin loaded: <新版本>`。

> 应用正在前台时，也可以直接发广播立即刷新：
> `adb shell am broadcast -a com.lushu.q07shell.RELOAD`
> （应用在后台时，Android 10+ 禁止广播拉起界面，所以这一步只在前台有效。）

> **必须 `chmod 644`**：adb push 出来的文件属主是 shell、权限 660，
> 应用通过 FUSE 读取会被 `EACCES` 拒绝（实测 Android 16 平板与车机一致）。
> 644 之后壳会把插件复制到自己的内部目录再加载，之后就不再依赖外部权限。

## 三·六、接口浏览器（v3.5-api）

插件里的“接口”页把抓取到的长安 API 文档做成了三层：

```
模块 → 服务 → 详细数据（实时值 + 控制接口）
```

数据模型由 `tools/build-api-model.py` 生成，来源是
`recon/changan-docs-all.json` 和 `carapp/libs/CaSdkManager-*.aar`：

```powershell
python tools\build-api-model.py
#   -> shellplugin\api-model.json（16 模块 / 51 服务 / 666 个可读 key / 333 个控制方法）
```

部署时和 `plugin.dex` 放同一目录：

```bash
adb push shellplugin\api-model.json /data/local/tmp/api-model.json
adb shell "cp /data/local/tmp/api-model.json /storage/emulated/0/Android/data/com.lushu.q07shell/files/"
adb shell "chmod 644 /storage/emulated/0/Android/data/com.lushu.q07shell/files/api-model.json"
# 插件已经在跑时，只重载模型：
adb shell am broadcast -a com.lushu.q07shell.API_RELOAD
```

**取数策略（重要）**：

- 只有停在“服务详细数据”页时才请求该服务的 key；返回、切走标签页、退到后台都立即把
  请求列表置空，日志打印 `API poll stop`；
- 悬浮面板/数据页只保留 2 个基础 key（总压、总流），行驶/能量全屏页各自按需取；
- 服务详细页里 0 个可读 key 时完全不发 `getVirtualVehicle` 请求，只保留控制接口。

**系统返回键**：接口页用透明 focusable overlay 接 Back，逐层返回
`详细数据 → 服务列表 → 模块列表`，只有在模块列表这一层再按返回才退出 APP；
切到别的标签页、退到后台时会收起这个 overlay。编辑控制 JSON 时触摸输入框会临时收起
overlay，避免抢焦点。

**滚动位置**：模块列表和每个模块的服务列表都会记住滚动位置，点进服务再返回时回到原来的
位置；重新点开某个服务详细页从顶部开始（在详细页里展开/收起控制接口不会跳回顶部）。
日志里会有 `API scroll save/restore`。

**控制弹层（v3.5-api 表单化）**：

- 有控制方法的实时数据卡片会显示蓝色描边和“可调 ▸”；点卡片直接弹出该参数的控制弹层
  （例如“左前车窗位置” → 0~100% 滑动条）；
- 弹层有“表单 / JSON”两个页签：
  - 滑动条：`min~max` + `step`（温度 17.5~32.5℃、步进 0.5；车窗开度 0~100%）；
  - 选项：把文档里的枚举做成大按钮（关/开、解锁/锁定、风量档位…），当前值没在枚举里时
    自动补一个“当前”选项，避免误改；
  - 开关 / 数字输入 / 文本 / JSON 字段兜底；
  - JSON 页签保留原始 JSON 下发方式，切过去时会把表单当前值序列化成 JSON 方便直接改；
- “控制接口”列表不再把 JSON 输入框铺在页面上，点控制项打开同一个弹层（显示全部参数）；
- 复杂嵌套表（`int[]` 数组、`下标/位数` 这类）自动回退成纯 JSON 弹层，并把文档参数表
  原文显示在下面；
- 表单发送仍需连点两次确认，发送结果（服务端返回 0 / 错误）显示在弹层里。

调试广播：

| action | extra | 作用 |
|---|---|---|
| `com.lushu.q07shell.API_RELOAD` | - | 重新读 `api-model.json` |
| `com.lushu.q07shell.API_OPEN` | `module`, `service` | 直接打开某个服务页 |
| `com.lushu.q07shell.API_SETS` | `module`, `service` | 打开并展开控制接口 |
| `com.lushu.q07shell.API_BACK` | - | 返回上一层（同时停止取数） |
| `com.lushu.q07shell.API_SEND` | `module`, `service`, `method`, `json` 或 `json_b64` | 不经界面直接下发一条控制 |

设置接口一律走 `ICaSdkService.callServiceSync`（transaction=2），
`caller=com.changan.acscenter`；控制方法返回 `0` 表示成功，其它值为失败原因。
界面上的“发送”需要连点两次确认，避免误触。

## 三·五、加载机制

```
外部目录 plugin.dex  ──复制──▶  内部 files/plugin-active.dex  ──DexClassLoader──▶  运行
```

- 复制发生在启动/重载时，比对 md5 量级（长度 + 修改时间），只在文件变化时复制；
- 因此 ART 永远不直接 mmap 外部存储的文件，规避 FUSE 权限问题；
- 插件坏了不影响壳：加载失败会显示错误原因和重推命令。

## 四、接口约定

```java
// com.lushu.q07shell.api.Plugin —— 插件唯一入口
int    apiVersion();                    // 必须等于壳的 PluginManager.API（当前 1）
String version();                       // 显示在界面，用来确认热更生效
void   onCreate(Context, Host, ViewGroup);
void   onResume(); void onPause(); void onDestroy();
```

入口类固定为 `com.lushu.plugin.Q07Plugin`。

`apiVersion()` 与壳不一致时，壳会拒绝加载并显示原因 —— 这是唯一的"接口升级"信号。
只要不动这个接口，壳就永远不用重新上架。

**性能约定**：

- 插件直接往壳给的 `ViewGroup` 里加 View，**不使用悬浮窗**（不会挡触摸、不会盖住系统栏）；
- 数据采集放独立线程，UI 更新只在主线程 post，500 ms 一帧；
- 反射只在初始化时解析一次方法句柄（`SoaClient` 的 `getProperty` 等），轮询路径没有反射查找开销。

## 五、当前插件功能

- 车速 / 挡位
- 电量 / 续航 / 总里程
- 电池电压 / 母线电压 / 电流 / 充放电状态
- 增程器转速
- 转向灯
- 右/左摄像头预连、打灯弹窗
- 副驾屏页：选目标屏后点应用图标直接打开；目标屏含「中控屏（主屏）」和副驾屏
- **接口浏览器**：16 个模块、51 个服务的实时数据与控制接口（按需取数）

数据来源：厂商 SOA HIDL（与 carapp 相同）+ car service 属性 + CA SDK 虚拟车接口。
