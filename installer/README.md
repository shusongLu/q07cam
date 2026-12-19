# Q07 carapp 一键安装助手（安卓手机端）

给只有安卓手机的车友用：手机开热点 → 车机连热点 → 打开本 App 点一下 → 通过车机已开启的网络 ADB（5555）把 carapp 推进去安装并自动打开。

## 使用步骤

1. 手机打开热点，车机连接这个热点。
2. 车机已开启 ADB 网络调试（端口 5555，常见于开发者选项或已有 ADB 开关）。
3. 打开本 App，点「一键搜索并安装 carapp」。
4. 首次连接车机会弹出调试授权窗口，在车机屏幕上点「允许」/「始终允许」。
> 注意：Q07 车机通过 `persist.adb.tcp.port=5555` 开机监听 5555 时，如果 `service.adb.tcp.port` 为空，
> 系统 `UsbDebuggingActivity` 收到粘性 `USB_STATE=disconnected` 广播会自动拒绝新 key（授权框一闪而过）。
> 实测车机执行 `setprop service.adb.tcp.port 5555` 后，首次授权弹窗会正常停留等待点“允许”。
> 因此车友车机“已开 ADB”需要是真正可授权新手机的状态（或此前已有授权 key）。

5. App 会自动：
   - 扫描局域网/热点网段找到开放 5555 的车机（也可手动填车机 IP，如 `192.168.43.100`）
   - 用内置的 `carapp.apk` 通过 ADB sync 推送到 `/data/local/tmp/q07_carapp.apk`
   - 执行 `pm install -r` 安装 `com.changan.acscenter`
   - 自动授予 `WRITE_SECURE_SETTINGS`、悬浮窗 `SYSTEM_ALERT_WINDOW`，并尝试授予通知监听权限
   - 启动 `com.changan.acscenter/com.lushu.q07shell.MainActivity`

## 构建

```powershell
.\gradlew.bat :installer:assembleRelease
```

输出：`installer/build/outputs/apk/release/installer-release.apk`

`copyCarAppApk` 任务会先构建 `:carapp:assembleRelease`，再把 `carapp-release.apk` 作为 `assets/carapp.apk` 打进安装器。

## 实现备忘

- 纯 Java ADB over TCP 客户端：`installer/src/main/java/com/lushu/q07installer/AdbClient.java`，不依赖 adb 可执行文件/root。
- ADB AUTH 签名注意：车机下发的 20 字节 token 本身就是 SHA1 摘要，需要构造
  `3021300906052b0e03021a05000414 || token` 后直接做 RSA PKCS#1 v1.5 签名（`NONEwithRSA` 或 `RSA/ECB/PKCS1Padding` 私钥加密）。
  不能用 Java 的 `SHA1withRSA`（会二次哈希导致被拒）。
- adb 公钥格式第一个 uint32 是 `modulus_size_words`（2048 位为 64），不是结构长度。
- 不支持 root，只做应用层；车机端安装校验白名单包名为 `com.changan.acscenter`（carapp）。
