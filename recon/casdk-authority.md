# 长安官方 SDK（CaSdkManager）授权机制 —— 逆向到底

> 2026-10-16。结论：机制完全还原，但**无法绕过** —— 最后一道墙是厂商云端下发的白名单。
> **2026-12-12 更新（见文末）：直连 `ICaSdkService` 时服务端只校验 caller 包名字符串，
> 借用已授权的 `com.changan.acscenter` 可读 `virtual_vehicle`（电池总电流/总压），已实测。**

## 1. 直连是通的，卡在服务端授权

自己 bind `com.incall.apps.sdkservice`（`/system/app/IncallSdkService/IncapSdkService`）+
用官方 AAR 的 AIDL 桩 `ICaSdkService.callServiceSync(module, service, method, params, extra)`
直连调用，**完全绕开了客户端 APIManager 的接口拦截**，但服务端返回：

```json
{"code":-1001, "codeMsg":"app未授权, 请联系SDASdkService添加白名单", "module":"SDASDKSERVICE"}
```

日志证据：能成功调用的只有厂商自家应用（`com.incall.primateservice`、`com.incall.SoaBridgeTransit`）。

## 2. 服务端授权逻辑（dexdump 还原）

在 `classes4.dex` → `com.incall.apps.sdkservice.binder.CaSdkBinder`：

```java
if (!AuthorityManager.getInstance().checkAuthority(module, service, method)) {
    notifyFailed(cb, CtCommon$SdkResponse.NOT_AUTHORITY.toString());  // -1001
    return;
}
ModuleFactory.getModule(module)...
```

`com.incall.apps.sdkservice.authority.AuthorityManager`：

```java
private static final boolean IS_CONFIG = true;
public boolean checkAuthority(module, service, method) {
    if ("app_module".equals(module)) return true;      // ★ 唯一的无条件放行
    return mAuthorityModel.checkAuthority(service, method);
}
```

`AuthorityModel`：

```java
private static final String AUTHORITY_FILE = "authority.json";
Map mPackChannelEnMap;          // 包名 → channel
Map mPackChannelEnModulesMap;   // 包名+channel → 允许的模块
Map mPackPackEnMap;
```

**=> 白名单 = 「包名 + channel → 允许的模块列表」，由云端下发并缓存在 `authority.json`。**

## 3. 为什么绕不过

| 门 | 情况 |
|---|---|
| `module == "app_module"` | 无条件放行 ✓ —— 这也解释了为什么 SDK 的 `app_module/config_service/get_config_info` 能成功。但 `app_module` 下**只有 config_service**，拿不到车辆数据 ✗ |
| `authority.json` | 在 sdkservice **私有目录**（车机全盘搜不到，`/data/data/...` Permission denied，`adb root` 已失效）→ **写不进去** ✗ |
| 文件来源 | `IS_CONFIG=true` = 从配置读，而配置是**云端下发**的 ✗ → 回到"开发者平台要开通 API 列表" |

## 4. 结论

官方 SDK 这条路**只能由厂商打开**（要么平台开通 API 列表，要么把包名写进车端白名单），
第三方从外部无解。

而且没有损失：官方 SDK 的 `vehicle_service.drive` 只有车速/挡位/里程/轮胎，
**没有发动机转速** —— 我们的 HIDL 直读方案信号更全。

代码保留：`carapp/libs/CaSdkManager-0.5.52_developer_ca.aar`、`CaSdkTest`、`CaSdkDirect`
（均默认关闭，将来若拿到白名单，把 `ENABLED` 改 true 即可）。

---

## 2026-12-12 更新：直连 sdkservice 已能读 `virtual_vehicle`（电池总电流）

### 现象

- 官方 `CaSdkManager.init()` 能 bind、能拿到 `app_module/config_service/get_config_info`，
  但 `getVehicleInfoSync()` 一直 `null`。日志：
  `SDASDK-APIManager: 接口调用失败, 请确保用户登录且网络已连接`。
- 根因是客户端要先拉 `api_access_list`（`SDKPreferencesUtil` 缓存 key）：
  `POST https://huappDomain/tu-apigw/op-api/api/v1/hu/getServiceList` 需要车机登录长安账号的
  `X-VCS-Hu-Token`。本车未登录，直接 POST 预发域名返回 `40005 缺少 X-VCS-Hu-Token`。

### 绕开办法：直接 binder，不经过 api_access_list

AIDL：`com.incall.apps.sdkservice.ICaSdkService.callServiceSync`
（transaction = 2）。参数顺序来自 `SdkManagerImpl`：

```java
callServiceSync(callerPkg, module, service, method, paramsJson)
// virtual_vehicle / vehicle_service / getVirtualVehicle
// paramsJson = {"pkeys":["vehicle.drive.totalCurrent","vehicle.drive.totalVoltage"]}
```

- 服务端**只校验传进去的 caller 包名字符串，不校验 UID**。
- 在壳 `com.lushu.q07shell`（uid 10056）里实测：
  - `caller=com.lushu.q07shell` → `{"code":-1001,"codeMsg":"app未授权..."}`
  - `caller=com.changan.acscenter` → `{"code":0,...}` 成功
- 返回值（2026-12-12 15:36，驻车）：
  `vehicle.drive.totalCurrent=0.0 A`、`totalVoltage=377.9 V`、`remainingElectric=82 %`。
- 回报格式：`SdkDataBean` = `dataType`(String) + `data`(String, JSON) + `extraData`(value)；
  解析 `data.propertys[].key/value/status`（`status=0` 有效）。

### 限制

- 这不是任意包名通用：必须有一个**服务端已授权**的包名可借用。本车是
  `com.changan.acscenter`（我们的 carapp）。
- 壳侧已接入：`shellplugin` 的 `caMaybeBind()/caRead()` 每 2 秒读一次，
  面板“电池电流”/“实时功率”已改为真值；测试广播 `com.lushu.q07shell.TEST_CA`。

### 2026-12-13 实测：能量服务 key 与 QNX 透传

同一路 binder（caller=`com.changan.acscenter`）查能量 key，全部 `status=0`：

```
outPutCurrent   = 0      // DCAC 输出电流，0~127 A
dcAcOutPutU     = 0      // DCAC 输出电压，0~255 V
dcOutDischrgPwr = 0.0    // 直流放电功率，0~6553.5
dcOutDischrgSt  = 0      // 未放电
totalCurrent    = 36.9   // 电池包总电流 A
totalVoltage    = 388.7  // 电池包总压 V  → 功率≈14.3 kW
```

为 0 只是当时没在对外放电，不是取不到。`shellplugin` 的 `caParams()` 本来就每 2 秒把
`ENERGY_KEYS` 全查了，面板目前只渲染了 totalCurrent/totalVoltage。

QNX 透传（事件转发服务 4.5）是另一条路：`event_module` +
`addEventListener(CtEventServiceCpt.NAME, "qnx_0xXXXX", listener)`，再用
`sendToQnx(1, {"HuHmiRequest": id})` 触发；事件号来自《仪表和车机数据通信协议.xlsx》
（文档只举例 hud=0x8010、副驾屏=0x8014）。`event_module` 不免鉴权（只有 `app_module` 免），
仍需借已授权包名。因此电流/功率优先用能量服务具名 key，QNX 留给仪表独有的信号。

### 2026-12-13 关键坑：key 大小写

`getVirtualVehicle` 的 pkey **大小写敏感**，但只认“首字母小写的 Vehicle”：

```
vehicle.airCondition.frontFanSpeed  -> 3        ✅
Vehicle.airCondition.frontFanSpeed  -> -252     ❌
vehicle.aircondition.frontfanspeed  -> -252     ❌
```

也就是说只能把开头的 `Vehicle.` 替换成 `vehicle.`，后面的 `airCondition`、
`ADCuriseMode` 等 camelCase 必须原样保留。`-252` 是“不认识这个 key / 信号不可用”，
不是有效值；插件里统一显示“无效”。

### 2026-12-13 shellapp 接口浏览器

壳插件 v3.5-api 新增“接口”页：模块 → 服务 → 详细数据，数据模型由
`tools/build-api-model.py` 从 `recon/changan-docs-all.json` + CA AAR 生成
（`shellplugin/api-model.json`，666 个可读 key、333 个控制方法）。取数是懒加载：
只有停在服务详细页才把该服务的 key 放进 `getVirtualVehicle`；返回/切页/后台立即
`API poll stop`。控制走 `callServiceSync(caller, module, service, method, json)`，
成功返回 `0`。细节见 `shellplugin/README.md` 的“三·六”。

2026-12-17 模型升级 v2：从文档入参表解析出参数字段（`key/label/type/kind/min/max/
step/unit/options/key_name`），并把控制方法和它后面的可读 key 对上（参数顺序 ↔ key）。
实时数据卡片上有控制方法的会标“可调 ▸”，点卡片弹控制层：滑动条/选项/开关/数字表单 +
JSON 页签；复杂 `int[]` 嵌套表回退 JSON。系统返回键逐层返回：弹层 → 详细 → 服务 →
模块 → 再按才退出 APP。
