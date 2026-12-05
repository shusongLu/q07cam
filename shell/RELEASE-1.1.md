# Q07 助手 1.1（versionCode 2）发布说明

## 变更

- **修复闭锁/熄屏后被 force-stop 无法自恢复**：车机会在关屏时 `force-stop` 第三方应用，
  系统之后只会重新绑定 `NotificationRelay`（通知监听）/`A11yService`（无障碍），
  不会拉起 `ShellService`。现在这些组件连上时会调用 `PluginManager.ensureLoaded()`，
  插件（悬浮窗、摄像头预连）立即恢复，不需要打开界面。
- **闭锁自动收起界面**：`MainActivity` 监听 `ACTION_SCREEN_OFF`，熄屏时 `finish()`，
  避免解锁后系统把 Q07 助手界面恢复出来（插件/服务不受影响）。
- **更新包后自动启动**：`BootReceiver` 增加 `MY_PACKAGE_REPLACED` / `QUICKBOOT_POWERON`，
  市场更新安装完立即拉起服务和插件。
- **后台热更新**：`RELOAD` 广播在界面没开时只在后台重载插件，不再强行弹出界面。
- **宿主扩展 API（为以后插件功能预留，避免再改壳）**：
  - `Host.hostApi()`：壳能力版本（1.0 = 0，1.1 = 1）
  - `Host.activity()`：当前 Activity
  - `Host.invoke(op, arg)`：通用入口，已实现 `finishUi` / `startActivity` /
    `openOverlaySettings` / `openNotificationSettings` / `openAccessibilitySettings` /
    `openAppDetails` / `canDrawOverlays` / `isInteractive` / `requestIgnoreBattery` /
    `startService` / `reload` / `ensureLoaded` / `packageName` / `pluginDir` / `hostApi` /
    `toast` / `log`
- **通用插件事件入口**：新增 `PluginReceiver`（action `com.lushu.q07shell.PLUGIN_EVENT`），
  收到广播先 `ensureLoaded()`，再转给 `Plugin.onHostEvent(action, intent)`（默认空实现，
  旧插件不受影响）。以后插件要闹钟/广播唤醒，不用再改壳。
- **车控权限**：47 个 `android.car.permission.*` + 4 个 `zone.permission.*` 全部已声明
  （包含 `INTERNAL_SYSTEM_WINDOW`、`MEDIA_CONTENT_CONTROL`）。新增首次打开时运行时申请
  危险级车控权限 `CAR_SPEED` / `CAR_ENERGY`；其余车控权限是签名级，市场签名无法获得，
  只能平台签名安装。
- **市场版自带插件**：APK assets 里打包了 `plugin.dex`（3.4-bl）和 12 个 `soa*.dex`
  （约 19.4 MB）。首次启动会复制到 `Android/data/com.lushu.q07shell/files/`，
  其他车友从市场装完即可用，不需要 adb push。
- **权限无新增**，manifest 权限与 1.0 完全一致；仅版本号、组件回调和上述扩展。

## 打包信息

| 项 | 值 |
|---|---|
| 包名 | `com.lushu.q07shell` |
| versionCode | `2` |
| versionName | `1.1` |
| 签名 | `CN=q07battery`，SHA-256 `11d9e2c984074a23b3e085d2a97bb036d29e2004ba30e167c265191d9126b43e` |
| APK | `shell/build/outputs/apk/release/shell-release.apk` |
| APK 大小 | 22,715,180 字节（约 21.7 MB，含插件和 SOA dex） |
| SHA-256 | `24AC957EFB7DC327F271043E69F6094413DBBCBB195C5B88BBED5CD29E18E687` |

## 安装后验证

1. `adb shell dumpsys package com.lushu.q07shell | grep versionName` → `1.1`
2. `adb shell am force-stop com.lushu.q07shell`，等 5 秒（通知监听会重新拉起进程）
3. `adb shell logcat -d -s Q07Plugin | grep -E "plugin created|preconnect mask=3"`
   → 不打开任何界面就能看到插件创建、双路预连
4. 打一次转向灯，摄像头应正常弹出
5. 熄屏再亮屏：界面应收起、回到桌面；插件摄像头在亮屏后自动重连
