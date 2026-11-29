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
adb shell "cp /data/local/tmp/plugin.dex /storage/emulated/0/Android/data/com.lushu.q07shell/files/'
adb shell "am broadcast -a com.lushu.q07shell.RELOAD"
```

发完广播界面立刻换新版本，**不用退出、不用重启**。
（壳在 `onResume` 时也会比对文件大小/时间戳，文件变了自动重载。）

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

数据来源：厂商 SOA HIDL（与 carapp 相同）+ car service 属性。
