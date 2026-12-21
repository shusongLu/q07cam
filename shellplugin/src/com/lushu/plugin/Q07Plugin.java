package com.lushu.plugin;


import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import com.lushu.q07shell.api.Host;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.lushu.q07shell.api.Plugin;

import java.io.File;
import java.io.FileInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Q07 助手插件：界面与 carapp 完全对齐（数据 / 悬浮窗 / 摄像头 / 副驾屏 / 设置）。
 *
 * 壳不动，插件随 plugin.dex 热更。
 */
public class Q07Plugin implements Plugin {

    private static final String TAG = "Q07Plugin";

    private static final int ID_VEH_SPD = 0x00418006;
    private static final int ID_GEAR_POSN = 0x00418037;
    private static final int ID_POWER_SHIFT = 0x00408004;
    private static final int ID_PT_LAMP = 0x00419788;
    private static final int ID_BCU_OPER = 0x00419307;
    private static final int ID_PDU_OPER = 0x00419309;
    private static final int ID_RESI_MILG = 0x00412055;
    private static final int ID_TOTAL_MILG = 0x00501000;
    private static final int ID_REEV_OPER = 0x00413072;
    private static final int ID_ENG_THML = 0x0041317B;
    private static final int ID_VCU_STS = 0x00419310;
    private static final int ID_TURN_LI = 0x00415244;

    private static final String[] TABS = {"数据", "接口", "悬浮窗", "摄像头", "副驾屏", "HUD", "自定义音效", "设置"};
    private static final String THEME_SYSTEM = "system", THEME_DARK = "dark", THEME_LIGHT = "light";

    private Host host;
    private Context ctx;
    private SharedPreferences sp;
    private ViewGroup container;

    /** 按屏宽整体放大，和 carapp 的 attachBaseContext 一个效果。 */
    private float SCALE = 1.7f;

    private Object soa;
    private Method mGet, mVal;
    private boolean soaReady;

    private CameraOverlay camera;
    private FloatingPanel panel;
    private android.app.Presentation presentation;
    private int presentationDisplayId = -1;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean running;
    private Thread worker;
    private Thread turnWorker;
    private BroadcastReceiver simReceiver;
    private BroadcastReceiver screenReceiver;
    private volatile boolean screenOn = true;
    private volatile boolean uiVisible;
    private static final String BL_PATH = "/sys/class/backlight/panel0/bl_power";

    // ---------------- 数据 ----------------
    private volatile float speed;
    private volatile int gear, gearInvalid, powerShift, soc, range, odo;
    private volatile float packVolt;          // BCU[0] * 0.1 V
    private volatile float bcuCurrent;        // (10000 - BCU[1]) * 0.1 A，显示语义 正=充电，负=放电
    private volatile float bcuPowerW;         // packVolt * bcuCurrent（有符号 W，正=充电，负=放电）
    private volatile int bcuRemainMin = -1;   // BCU[9] 预计放电时间（分钟）
    private volatile int bcuEnergyX10 = -1;   // BCU[4] 剩余可用能量（0.1 kWh）
    private volatile int vcuSts0 = -1, vcuSts21 = -1;
    private volatile int busX10, rpm, rpmTarget;
    private final int[] reev = new int[8];
    private volatile boolean charging;
    private volatile int turn;
    private volatile long camFrames;

    // ---------------- CA SDK：电池总电流/总压（直连 sdkservice） ----------------
    /** 服务端只校验 caller 包名字符串：借 carapp 已授权的包名（壳自己的包名会 -1001）。 */
    private static final String CA_CALLER = "com.changan.acscenter";
    private static final String CA_IFACE = "com.incall.apps.sdkservice.ICaSdkService";
    private static final String CA_ACTION = "com.incall.app.start.CaSdkService";
    private static final String CA_ACTION2 = "com.incall.app.start.CaSdkService2";
    private static final String CA_ACTION3 = "com.incall.app.start.CaSdkService3";
    private static final String CA_PKG = "com.incall.apps.sdkservice";

    /** 行驶服务接口清单（能读的 key）。 */
    private static final class DK {
        final String section, key, label, unit;
        DK(String section, String key, String label, String unit) {
            this.section = section; this.key = key; this.label = label; this.unit = unit;
        }
    }

    private static final DK[] DRIVE_KEYS = {
            new DK("电池", "vehicle.drive.totalVoltage", "电池总电压", "V"),
            new DK("电池", "vehicle.drive.totalCurrent", "总电流(充电侧)", "A"),
            new DK("电池", "vehicle.drive.realTimeVoltage", "实时充电电压", "V"),
            new DK("电池", "vehicle.drive.realTimeCurrent", "实时充电电流", "A"),
            new DK("电池", "vehicle.drive.remainingElectric", "剩余电量", "%"),
            new DK("电池", "vehicle.drive.batteryLevel", "电池显示电量", "%"),
            new DK("电池", "vehicle.drive.disChargeAvailablePower", "放电可用电量", "%"),
            new DK("电池", "vehicle.drive.batDisChargeMaxShortTime", "最大放电功率(短时)", "kW"),
            new DK("电池", "vehicle.drive.batDisChargeMaxLongTime", "最大放电功率(长时)", "kW"),
            new DK("电池", "vehicle.drive.maxTemperature", "电池最高温度", "℃"),
            new DK("电池", "vehicle.drive.minTemperature", "电池最低温度", "℃"),
            new DK("电池", "vehicle.drive.averageTemperature", "电池平均温度", "℃"),
            new DK("电池", "vehicle.drive.batChargeStatus", "充电状态", ""),
            new DK("电池", "vehicle.drive.batDisChargeStatus", "放电状态", ""),
            new DK("电池", "vehicle.drive.batChargeMode", "充电模式", ""),
            new DK("电池", "vehicle.drive.dcdcSts", "DCDC状态", ""),
            new DK("电池", "vehicle.drive.loBattU", "低压电池电压", "V"),
            new DK("电机", "vehicle.drive.frntMotPower", "前电机功率", "W"),
            new DK("电机", "vehicle.drive.rearMotPower", "后电机功率", "W"),
            new DK("电机", "vehicle.drive.frntMotTq", "前电机扭矩", "Nm"),
            new DK("电机", "vehicle.drive.rearMotTq", "后电机扭矩", "Nm"),
            new DK("电机", "vehicle.drive.frontMotSpeed", "前电机转速", "rpm"),
            new DK("电机", "vehicle.drive.rearMotSpeed", "后电机转速", "rpm"),
            new DK("电机", "vehicle.drive.frontWhlTq", "前轴轮端扭矩", "Nm"),
            new DK("电机", "vehicle.drive.reWhlTq", "后轴轮端扭矩", "Nm"),
            new DK("电机", "vehicle.drive.espLatAccel", "ESP横向加速度", ""),
            new DK("电机", "vehicle.drive.espLongAccel", "ESP纵向加速度", ""),
            new DK("电机", "vehicle.drive.espYawRate", "ESP偏航率", ""),
            new DK("电机", "vehicle.drive.espWhlSpd", "ESP轮速", ""),
            new DK("驱动", "vehicle.drive.speedValue", "车速", "km/h"),
            new DK("驱动", "vehicle.drive.gearLevel", "档位", ""),
            new DK("驱动", "vehicle.drive.gearValidStatus", "档位有效", ""),
            new DK("驱动", "vehicle.drive.powerShiftStatus", "电源档位", ""),
            new DK("驱动", "vehicle.drive.brakePedalStatus", "制动踏板", ""),
            new DK("驱动", "vehicle.drive.totalMileage", "总里程", "km"),
            new DK("驱动", "vehicle.drive.resetMileage", "复位里程", "km"),
            new DK("驱动", "vehicle.drive.carSpeedLimit", "车辆限速", ""),
            new DK("驱动", "vehicle.drive.carSpeedLimitStatus", "限速状态", ""),
            new DK("驱动", "vehicle.drive.centerControlGear", "中控目标档位", ""),
            new DK("驱动", "vehicle.drive.dcAcStatus", "DCAC状态", ""),
            new DK("能量", "vehicle.energyRecycle.energyIndicate", "驾驶能量指示", "%"),
            new DK("能量", "vehicle.energyRecycle.sysEnergyFlow", "系统能量流", ""),
            new DK("能量", "vehicle.energyRecycle.reevVcuBatEgyFlwDisp", "电池能量流(REEV)", ""),
            new DK("能量", "vehicle.energyRecycle.tenKmInstantUse", "10km瞬时能耗", "kWh/100km"),
            new DK("能量", "vehicle.energyRecycle.reevOperInfo", "增程器信息", ""),
            new DK("发动机", "vehicle.drive.engThmlInfo", "发动机热管理", ""),
    };

    /** 能量电池服务接口清单。 */
    private static final DK[] ENERGY_KEYS = {
            new DK("充电", "vehicle.energyRecycle.ibsInfo", "小电池信息", ""),
            new DK("续航", "vehicle.energyRecycle.restMileInfo", "总续航里程", "km"),
            new DK("续航", "vehicle.energyRecycle.reevOperPrmInfo", "增程续航信息", ""),
            new DK("能量流", "vehicle.energyRecycle.energyIndicate", "驾驶能量指示", "%"),
            new DK("温度", "vehicle.energyRecycle.dcDCTemperature", "DCDC温度", "℃"),
            new DK("能量流", "vehicle.energyRecycle.VCUVehEgyFlow", "整车能量流", ""),
            new DK("能量流", "vehicle.energyRecycle.sysEnergyFlow", "系统能量流", ""),
            new DK("能量流", "vehicle.energyRecycle.reevVcuRngExtnEgyFlwDisp", "增程器能量流", ""),
            new DK("能量流", "vehicle.energyRecycle.reevVcuBatEgyFlwDisp", "电池能量流", ""),
            new DK("能量流", "vehicle.energyRecycle.reevVcuFrontMotEgyFlwDisp", "前电机能量流", ""),
            new DK("能量流", "vehicle.energyRecycle.reevVcuRearMotEgyFlwDisp", "后电机能量流", ""),
            new DK("能量流", "vehicle.energyRecycle.reevVcuPlugChrgEgyFlwDisp", "外接充放电能量流", ""),
            new DK("放电", "vehicle.energyRecycle.outPutCurrent", "DCAC输出电流", "A"),
            new DK("放电", "vehicle.energyRecycle.dcAcOutPutU", "DCAC输出电压", "V"),
            new DK("能耗", "vehicle.energyRecycle.tenKmInstantUse", "10km瞬时能耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.twFifKmInstantUse", "25km瞬时能耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.fiftyKmInstantUse", "50km瞬时能耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.hundredKmInstantUse", "100km瞬时能耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.tenKmAvgUse", "10km平均电耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.twFifKmAvgUse", "25km平均电耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.fiftyKmAvgUse", "50km平均电耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.hundredKmAvgUse", "100km平均电耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.VcuVehAvrgTotCnseIn10km", "10km综合能耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.VcuVehAvrgTotCnseIn25km", "25km综合能耗", "kWh/100km"),
            new DK("能耗", "vehicle.energyRecycle.VcuVehAvrgTotCnseIn50km", "50km综合能耗", "kWh/100km"),
            new DK("续航", "vehicle.energyRecycle.tenKmAvgRemain", "10km平均剩余里程", "km"),
            new DK("续航", "vehicle.energyRecycle.tfKmAvgRemain", "25km平均剩余里程", "km"),
            new DK("续航", "vehicle.energyRecycle.fiftyKmAvgRemain", "50km平均剩余里程", "km"),
            new DK("续航", "vehicle.energyRecycle.chargeAddKm", "充电增加里程", "km"),
            new DK("续航", "vehicle.energyRecycle.disChargeReduceKm", "放电减少里程", "km"),
            new DK("能耗", "vehicle.energyRecycle.vehicleEgyCnsInfo", "能耗信息(总)", ""),
            new DK("状态", "vehicle.energyRecycle.batChargeStatus", "充电状态", ""),
            new DK("状态", "vehicle.energyRecycle.batDisChargeStatus", "放电状态", ""),
            new DK("状态", "vehicle.energyRecycle.reevOperInfo", "增程器信息", ""),
            new DK("状态", "vehicle.energyRecycle.energyRecycleMode", "能量回收模式", ""),
            new DK("状态", "vehicle.energyRecycle.chargeConnectStatus", "充电锁状态", ""),
            new DK("状态", "vehicle.energyRecycle.energyCnSelect", "能量工况模式", ""),
            new DK("状态", "vehicle.energyRecycle.energyUiOption", "能耗选项", ""),
            new DK("状态", "vehicle.energyRecycle.energyUiStyle", "能量显示方式", ""),
            new DK("状态", "vehicle.energyRecycle.reChargeInfo", "预约充电", ""),
            new DK("状态", "vehicle.energyRecycle.batteryHvMode", "高压激活状态", ""),
            new DK("状态", "vehicle.energyRecycle.alterChargeLimit", "交流充电限流", "A"),
            new DK("状态", "vehicle.energyRecycle.batteryHeatMode", "电池加热模式", ""),
            new DK("状态", "vehicle.energyRecycle.acDisChargeCabSts", "放电座舱状态", ""),
            new DK("状态", "vehicle.energyRecycle.parkChargeMode", "驻车充电模式", ""),
            new DK("充电", "vehicle.energyRecycle.chargeRemainTime", "剩余充电时间", "min"),
            new DK("充电", "vehicle.energyRecycle.socChargeTarget", "充电SOC目标", "%"),
    };

    private static String caParams() {
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        for (DK dk : DRIVE_KEYS) keys.add(dk.key);
        for (DK dk : ENERGY_KEYS) keys.add(dk.key);
        return caParams(keys);
    }

    private static String caParams(java.util.Collection<String> list) {
        StringBuilder sb = new StringBuilder("{\"pkeys\":[");
        boolean first = true;
        for (String k : list) {
            if (k == null || k.isEmpty()) continue;
            if (!first) sb.append(',');
            sb.append('"').append(k).append('"');
            first = false;
        }
        return sb.append("]}").toString();
    }

    // ================================================================ 接口浏览模型
    // 模块 -> 服务 -> 详细数据；数据来自 shellplugin/api-model.json（tools/build-api-model.py 生成）

    private static final class ApiKey {
        String k, label, desc, unit, section;
        int set = -1, param = -1;
    }

    private static final class ApiParam {
        String key, label, type, desc, kind, unit, keyName;
        boolean required;
        double min, max, step = 1;
        boolean hasRange;
        Object example;
        final List<String[]> options = new ArrayList<>();

        boolean isSlider() { return "slider".equals(kind) && hasRange && max > min; }
    }

    private static final class ApiSet {
        String label, module, service, method, json, paramsText;
        final List<String> keys = new ArrayList<>();
        final List<ApiParam> params = new ArrayList<>();
    }

    private static final class SheetWidget {
        ApiParam p;
        int index;
        String selectedOption;
        EditText input;
        SeekBar slider;
        TextView valueLabel;
        Switch sw;
        double sliderValue;
        final List<String[]> options = new ArrayList<>();
        final List<TextView> chips = new ArrayList<>();
    }

    private static final class ApiService {
        String name, summary;
        final List<ApiKey> keys = new ArrayList<>();
        final List<ApiSet> sets = new ArrayList<>();
    }

    private static final class ApiModule {
        String name;
        final List<ApiService> services = new ArrayList<>();
    }

    private static final int TAB_API = 1;
    private final List<ApiModule> apiModules = new ArrayList<>();
    private volatile String apiModelError = "";
    private int apiLevel;               // 0=模块 1=服务 2=详细数据
    private ApiModule apiModule;
    private ApiService apiService;
    private LinearLayout apiPage;
    private TextView apiStatusTv;
    private boolean apiSetsOpen;
    private final java.util.concurrent.ConcurrentHashMap<String, TextView> apiValViews =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, String> apiVals =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** null = 不取车辆数据；只有详细数据页可见时才非 null。 */
    private volatile List<String> apiPoll;
    private long apiLastLog;
    /** 接口页各层滚动位置：key 形如 "0" / "1|模块" / "2|模块|服务"。 */
    private String apiLastCtx;
    private int apiRenderSeq;
    private final LinkedHashMap<String, Integer> apiScroll = new LinkedHashMap<>();

    // 控制弹层状态
    private View apiSheet;
    private ApiSet sheetSet;
    private boolean sheetJsonMode;
    private boolean sheetHasForm;
    private EditText sheetJsonEt;
    private LinearLayout sheetForm;
    private TextView sheetStatus;
    private final List<SheetWidget> sheetWidgets = new ArrayList<>();
    private final long[] sheetSendArmedAt = new long[]{0};

    private final java.util.concurrent.ConcurrentHashMap<String, String> caDrive =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile IBinder caBinder;
    private volatile boolean caOk;
    private volatile IBinder caBinder2;
    private volatile boolean caOk2;
    private volatile IBinder caBinder3;
    private volatile boolean caOk3;
    private volatile float caCurrent, caVoltage;
    private ServiceConnection caConn, caConn2, caConn3;
    private long caLastTry, caLastTry2, caLastTry3, caLastRead, caLastLog;
    private boolean caBinding, caBinding2, caBinding3;
    private volatile android.os.Binder caPendingCallback;
    private volatile String caAsyncLast = "";
    private volatile String caLastRaw = "";

    // ---------------- UI 状态 ----------------
    private int curTab;
    private LinearLayout[] pages = new LinearLayout[TABS.length];
    private TextView[] tabViews = new TextView[TABS.length];

    private final LinkedHashMap<String, TextView> liveVals = new LinkedHashMap<>();
    private final LinkedHashMap<String, TextView> driveVals = new LinkedHashMap<>();
    private final LinkedHashMap<String, TextView> energyVals = new LinkedHashMap<>();
    private LinearLayout tabBarRef, contentRef;
    private ScrollView driveScroll, energyScroll;
    private LinearLayout drivePage, energyPage;
    /** 二级页打开时的透明按键层：接住系统返回键，避免直接退出壳 Activity。 */
    private View backCatcher;
    private WindowManager backWm;
    private TextView tvStatus, tvCamStatus, tvPanelStatus, tvAdbState, tvKeepState;
    private EditText hudW, hudH, hudFps, hudBright;
    private RadioGroup rgHudSrc;
    private TextView tvHudStatus;
    private HudPreviewView hudPreview;
    private TextView hudPreviewHint;
    private Switch swHudSniff;
    private TextView tvHudSniff;
    private TextView tvHudNav;
    private volatile boolean syncingSniffSwitch;
    private String hudStatusText = "未开始";
    private boolean hudDebugAuto;
    private boolean hudDebugManual;
    private boolean hudAutoPaused;
    private volatile int hudAutoSide;
    private volatile boolean hudAutoViaBridge;
    private volatile boolean hudAutoSuppressed;
    private volatile boolean hudAutoPlainFallback;
    private long hudAutoOffAt;
    private final LaneSrCapture.Listener laneListener = new LaneSrCapture.Listener() {
        @Override public void onFirstFrame(LaneSrCapture self, int w, int h) {
            Log.i(TAG, "Lane SR first frame " + w + "x" + h);
        }

        @Override public void onTimeout(LaneSrCapture self) {
            ui.post(() -> onLaneUnavailable(self, "timeout"));
        }

        @Override public void onError(LaneSrCapture self, String msg) {
            ui.post(() -> onLaneUnavailable(self, "error: " + msg));
        }
    };
    private int hudRunW = 753, hudRunH = 254, hudRunFps = 30;
    private float hudRunBright = 1.5f;
    private static final int CAM_HUD_W = 452, CAM_HUD_H = 254, CAM_HUD_FPS = 30;
    private TextView tvPackPowerLabel;
    private TextView tvMusic;
    private String musicText = "♪ --";
    private Switch swPanel, swEdit, swCamera, swCameraScreen, swCameraHud, swHudSr, swBoot;
    private RadioGroup rgPre;
    private String preconnect = "both";
    private volatile int delayMs;

    private String themeMode = THEME_SYSTEM;
    private boolean darkNow;
    private long lastKeepAt;
    private boolean panelHiddenForUi;

    // ---------------- 主题色 ----------------
    private int cBg, cCard, cBorder, cText, cSub, cAccent, cOff, cRipple, cTabBg;

    @Override
    public int apiVersion() {
        return 1;
    }

    @Override
    public String version() {
        return "3.23-bundled-enc";
    }

    private String appVersionName() {
        try {
            String v = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
            if (v != null && !v.isEmpty()) return v;
        } catch (Throwable ignored) {
        }
        return version();
    }

    // ================================================================ 生命周期

    @Override
    public void onCreate(Context ctx, Host host, ViewGroup container) {
        this.ctx = ctx;
        this.host = host;
        this.container = container;
        this.sp = ctx.getSharedPreferences("q07plugin", Context.MODE_PRIVATE);

        try {
            android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int wDp = (int) (dm.widthPixels / Math.max(1f, dm.density));
            SCALE = Math.max(1f, Math.min(2.4f, wDp / 1200f));
        } catch (Throwable ignored) {
        }

        migratePrefs();
        resolveTheme();
        applyPalette();
        try { cleanupOrphanSoundAssets(); } catch (Throwable t) { Log.w(TAG, "sound orphan cleanup: " + t); }

        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            screenOn = pm == null || pm.isInteractive();
        } catch (Throwable ignored) {
        }

        camera = new CameraOverlay(ctx, sp);
        panel = new FloatingPanel(ctx, sp);
        panel.setEditMode(sp.getBoolean("edit", false));
        panel.setAlpha(sp.getInt("alpha", 90) / 100f);
        preconnect = sp.getString("preconnect", "both");
        delayMs = sp.getInt("delay", 0);

        loadApiModel();
        buildUi(container);
        applyPerfTuningOnce();
        applyDiagServiceSetting(sp.getBoolean("perf_stop_diag", true));

        // 调试：模拟打灯 / 模拟转向灯状态（后台线程调用，和真实路径一致）
        try {
            simReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    String action = i == null ? "" : String.valueOf(i.getAction());
                    if (action.endsWith(".QNX_EVENT")) {
                        String module = i.getStringExtra("module");
                        String ev = i.getStringExtra("event");
                        String data = i.getStringExtra("data");
                        String b64 = i.getStringExtra("data_b64");
                        if (b64 != null && !b64.isEmpty()) {
                            try {
                                data = new String(android.util.Base64.decode(b64,
                                        android.util.Base64.NO_WRAP), "UTF-8");
                            } catch (Throwable ignored) {
                            }
                        }
                        try {
                            Intent si = new Intent();
                            si.setComponent(new ComponentName("com.incall.apps.sdkservice",
                                    "com.incall.apps.sdkservice.CaSdkService2"));
                            si.putExtra("cmd", "post_event");
                            si.putExtra("module", module == null ? "event_module" : module);
                            si.putExtra("event", ev == null ? "qnx_0x8010" : ev);
                            si.putExtra("data", data == null ? "" : data);
                            ctx.startService(si);
                            Log.i(TAG, "QNX_EVENT posted " + ev + " data=" + data);
                        } catch (Throwable t) {
                            Log.w(TAG, "QNX_EVENT: " + t);
                        }
                        return;
                    }
                    if (action.endsWith(".NAVI_HUD")) {
                        final int code = i.getIntExtra("code", 62);
                        final int mapId = i.getIntExtra("mapId", 2);
                        new Thread(() -> NaviHudControl.callMapBinder(ctx, code, mapId),
                                "q07-navihud").start();
                        return;
                    }
                    if (action.endsWith(".HUD_TEST")) {
                        int w = i.getIntExtra("w", 753);
                        int h = i.getIntExtra("h", 254);
                        int fps = i.getIntExtra("fps", 30);
                        int src = Math.max(0, Math.min(3, i.getIntExtra("source", 0)));
                        float bright = i.getFloatExtra("bright", sp.getFloat("hud_bright", 1.5f));
                        bright = Math.max(0.5f, Math.min(3.0f, bright));
                        w = Math.max(64, Math.min(1920, w));
                        h = Math.max(64, Math.min(1200, h));
                        fps = Math.max(1, Math.min(1000, fps));
                        // 摄像头/转向灯联动固定 16:9 原比例，高度撑满，宽度按比例自动算（254 -> 452）
                        if (src != 0) w = Math.round(h * 16f / 9f);
                        boolean composite = i.getIntExtra("composite", 0) == 1 && src != 0 && src != 3;
                        if (src == 3) {
                            hudRunW = w; hudRunH = h; hudRunFps = fps; hudRunBright = bright;
                            hudDebugAuto = true;
                            hudDebugManual = false;
                            hudAutoPaused = false;
                            hudAutoSide = 0;
                            hudAutoSuppressed = false;
                            hudAutoPlainFallback = false;
                            hudAutoOffAt = 0;
                            HudTestPush.stop();
                            suppressNaviHud(false);
                            handleHudTurn();
                            if (turn == 0 || hudAutoSide == 0) {
                                hudStatusAsync("转向灯联动（调试）已开启：等待打灯（当前不压制系统 SR）");
                            }
                            return;
                        }
                        hudDebugAuto = false;
                        hudDebugManual = true;
                        hudAutoPaused = false;
                        hudAutoSide = 0;
                        hudAutoSuppressed = false;
                        hudAutoPlainFallback = false;
                        hudAutoOffAt = 0;
                        boolean mh = true;
                        if (src == 1) {
                            String m = sp.getString("mirror_left", "h");
                            mh = m != null && m.contains("h");
                        } else if (src == 2) {
                            String m = sp.getString("mirror_right", "h");
                            mh = m != null && m.contains("h");
                        }
                        LaneSrCapture.stop();
                        if (composite) {
                            HudTestPush.setMaskOnly(i.getIntExtra("mask", 0) == 1);
                            try { HudProxyVpnService.start(ctx); } catch (Throwable ignored) {}
                            LaneSrCapture lane = LaneSrCapture.ensure(ctx,
                                    sp.getInt("lane_view", LaneSrCapture.VIEW_HUD),
                                    250, 220, laneListener);
                            if (lane != null) {
                                Log.i(TAG, "HUD_TEST composite src=" + src + " laneView=" + lane.getViewId());
                                HudTestPush.start(camera, src, 753, 254, fps, mh, bright, () -> {
                                    Log.i(TAG, "HUD_TEST first composite frame sent");
                                }, lane);
                                return;
                            }
                        }
                        suppressNaviHud(true);
                        HudTestPush.start(camera, src, w, h, fps, mh, bright);
                        return;
                    }
                    if (action.endsWith(".HUD_TEST_STOP")) {
                        hudDebugAuto = false;
                        hudDebugManual = false;
                        hudAutoPaused = true;
                        hudAutoSide = 0;
                        hudAutoSuppressed = false;
                        hudAutoPlainFallback = false;
                        hudAutoOffAt = 0;
                        hudAutoViaBridge = false;
                        HudTestPush.stop();
                        suppressNaviHud(false);
                        hudStatusAsync("已停止（系统 SR 推流已恢复）");
                        return;
                    }
                    if (action.endsWith(".LANE_TEST")) {
                        String op = i.getStringExtra("op");
                        if (op == null) op = "start";
                        if ("stop".equals(op)) {
                            LaneSrCapture.stop();
                            Log.i(TAG, "LANE_TEST stop");
                        } else if ("snap".equals(op)) {
                            LaneSrCapture.saveSnapshot(ctx, "lane_sr_manual.png");
                            Log.i(TAG, "LANE_TEST snap frames=" + LaneSrCapture.frameCount());
                        } else if ("enter".equals(op)) {
                            int r = LaneSrCapture.enterHd();
                            Log.i(TAG, "LANE_TEST enter ret=" + r);
                        } else if ("exit".equals(op)) {
                            int r = LaneSrCapture.exitHd();
                            Log.i(TAG, "LANE_TEST exit ret=" + r);
                        } else if ("attach".equals(op)) {
                            Log.i(TAG, "LANE_TEST attach -> " + LaneSrCapture.attachNow());
                        } else if ("reset1".equals(op)) {
                            LaneSrCapture.resetNativeSurface(ctx, 1, 250, 220);
                            Log.i(TAG, "LANE_TEST reset1");
                        } else if ("call".equals(op)) {
                            int code = i.getIntExtra("code", 33);
                            int[] a = new int[]{
                                    i.getIntExtra("a", 0), i.getIntExtra("b", 0),
                                    i.getIntExtra("c", 0), i.getIntExtra("d", 0), i.getIntExtra("e", 0)};
                            int argc = i.getIntExtra("argc", 0);
                            int[] use = argc == 0 ? new int[0] : java.util.Arrays.copyOf(a, Math.min(5, argc));
                            int ret = LaneSrCapture.callLane(code, use);
                            Log.i(TAG, "LANE_TEST call code=" + code + " argc=" + argc + " ret=" + ret);
                        } else if ("drive".equals(op)) {
                            final int code = i.getIntExtra("code", 33);
                            final int argc = i.getIntExtra("argc", 0);
                            final int[] a = new int[]{
                                    i.getIntExtra("a", 0), i.getIntExtra("b", 0),
                                    i.getIntExtra("c", 0), i.getIntExtra("d", 0), i.getIntExtra("e", 0)};
                            final int ms = Math.max(10, i.getIntExtra("ms", 50));
                            final int count = Math.max(1, i.getIntExtra("count", 20));
                            new Thread(() -> {
                                int[] use = argc == 0 ? new int[0] : java.util.Arrays.copyOf(a, Math.min(5, argc));
                                for (int k = 0; k < count; k++) {
                                    int ret = LaneSrCapture.callLane(code, use);
                                    if (k == 0 || k == count - 1) {
                                        Log.i(TAG, "LANE_TEST drive code=" + code + " k=" + k + " ret=" + ret);
                                    }
                                    try { Thread.sleep(ms); } catch (Throwable ignored) {}
                                }
                            }, "q07-lane-drive").start();
                        } else {
                            int view = i.getIntExtra("view",
                                    sp.getInt("lane_view", LaneSrCapture.VIEW_HUD));
                            int lw = i.getIntExtra("w", 250);
                            int lh = i.getIntExtra("h", 220);
                            sp.edit().putInt("lane_view", view).apply();
                            LaneSrCapture.stop();
                            LaneSrCapture lane = LaneSrCapture.ensure(ctx, view, lw, lh, laneListener);
                            Log.i(TAG, "LANE_TEST start view=" + view + " " + lw + "x" + lh
                                    + " lane=" + lane);
                            LaneSrCapture.attachNow();
                        }
                        return;
                    }
                    if (action.endsWith(".HUD_CAM")) {
                        String side = i.getStringExtra("side");
                        boolean right = side == null || !"l".equalsIgnoreCase(side);
                        int size = i.getIntExtra("size", 1);
                        int seconds = i.getIntExtra("seconds", 0);
                        boolean fit = i.getIntExtra("fit", 0) == 1;
                        String me = i.getStringExtra("mirror");
                        String m = me != null ? me
                                : sp.getString(right ? "mirror_right" : "mirror_left", "h");
                        boolean mirrorH = m != null && m.contains("h");
                        HudCameraPush.start(ctx, camera, right, size, mirrorH, fit, seconds);
                        return;
                    }
                    if (action.endsWith(".HUD_CAM_STOP")) {
                        HudCameraPush.stop();
                        return;
                    }
                    if (action.endsWith(".WS_HUD")) {
                        final String host = i.getStringExtra("ip") == null
                                ? "172.16.119.2" : i.getStringExtra("ip");
                        final int port = i.getIntExtra("port", 10002);
                        final int seconds = i.getIntExtra("seconds", 15);
                        final int variant = i.getIntExtra("variant", 0);
                        new Thread(() -> HudWsTest.run(host, port, seconds, variant),
                                "q07-wshud").start();
                        return;
                    }
                    if (action.endsWith(".TEST_CA")) {
                        String pkg = i == null ? null : i.getStringExtra("pkg");
                        String keys = i == null ? null : i.getStringExtra("keys");
                        testCa(pkg == null || pkg.isEmpty() ? ctx.getPackageName() : pkg,
                                keys == null || keys.trim().isEmpty() ? null : keys);
                        return;
                    }
                    if (action.endsWith(".API_RELOAD")) {
                        ui.post(() -> {
                            loadApiModel();
                            apiLevel = 0;
                            apiModule = null;
                            apiService = null;
                            syncApiPolling();
                            renderApi();
                            toast("接口模型已重载");
                        });
                        return;
                    }
                    if (action.endsWith(".API_OPEN")) {
                        final String module = i.getStringExtra("module");
                        final String service = i.getStringExtra("service");
                        ui.post(() -> openApiByName(module, service));
                        return;
                    }
                    if (action.endsWith(".API_SETS")) {
                        final String module = i.getStringExtra("module");
                        final String service = i.getStringExtra("service");
                        ui.post(() -> {
                            openApiByName(module, service);
                            apiSetsOpen = true;
                            renderApi();
                        });
                        return;
                    }
                    if (action.endsWith(".API_SEND")) {
                        final String module = i.getStringExtra("module");
                        final String service = i.getStringExtra("service");
                        final String method = i.getStringExtra("method");
                        String json = i.getStringExtra("json");
                        String b64 = i.getStringExtra("json_b64");
                        if (b64 != null && !b64.isEmpty()) {
                            try {
                                json = new String(android.util.Base64.decode(b64,
                                        android.util.Base64.NO_WRAP), "UTF-8");
                            } catch (Throwable ignored) {
                            }
                        }
                        final String body = json == null || json.trim().isEmpty() ? "{}" : json;
                        new Thread(() -> {
                            if ("local_shell".equals(module)) {
                                String out = host.shell().exec(body);
                                Log.i(TAG, "SHELL_OUT " + out);
                                ui.post(() -> toast(out == null ? "null" : out.trim()));
                                return;
                            }
                            boolean async = "cloud_service".equals(module)
                                    && "single_alarm_service".equals(service)
                                    && ("apply_single_alarm".equals(method)
                                        || "download_single_alarm".equals(method)
                                        || "pause_download_single_alarm".equals(method)
                                        || "cancel_download_single_alarm".equals(method)
                                        || "delete_already_download_single_alarm".equals(method));
                            String err = async ? caCallAsync(module, service, method, body)
                                    : caControl(module, service, method, body);
                            final String ret = err == null ? "ok" : err;
                            Log.i(TAG, "API SEND " + module + "/" + service + "/" + method
                                    + " " + body + " -> " + ret);
                            ui.post(() -> toast(err == null
                                    ? "已发送 " + method
                                    : "失败：" + err));
                        }, "q07-set").start();
                        return;
                    }
                    if (action.endsWith(".API_BACK")) {
                        ui.post(() -> apiBack());
                        return;
                    }
                    if (action.endsWith(".SIMTURN")) {
                        final int t = i.getIntExtra("turn", 2);
                        Log.i(TAG, "SIMTURN turn=" + t);
                        new Thread(() -> {
                            long now = System.currentTimeMillis();
                            if (t == 0) {
                                lastOnAt = now - 6000;
                            } else {
                                lastOnAt = now;
                                lastOnTurn = t;
                            }
                            turn = t;
                            lastTurn = -1;
                            handleTurn();
                        }, "q07-simturn").start();
                        return;
                    }
                    final int side = i.getIntExtra("side", CameraOverlay.SIDE_RIGHT);
                    Log.i(TAG, "SIMCAM side=" + side);
                    new Thread(() -> camera.show(side), "q07-simcam").start();
                }
            };
            IntentFilter simf = new IntentFilter();
            simf.addAction("com.lushu.q07shell.SIMCAM");
            simf.addAction("com.lushu.q07shell.SIMTURN");
            simf.addAction("com.lushu.q07shell.TEST_CA");
            simf.addAction("com.lushu.q07shell.WS_HUD");
            simf.addAction("com.lushu.q07shell.HUD_CAM");
            simf.addAction("com.lushu.q07shell.HUD_CAM_STOP");
            simf.addAction("com.lushu.q07shell.HUD_TEST");
            simf.addAction("com.lushu.q07shell.HUD_TEST_STOP");
            simf.addAction("com.lushu.q07shell.LANE_TEST");
            simf.addAction("com.lushu.q07shell.NAVI_HUD");
            simf.addAction("com.lushu.q07shell.QNX_EVENT");
            simf.addAction("com.lushu.q07shell.API_RELOAD");
            simf.addAction("com.lushu.q07shell.API_OPEN");
            simf.addAction("com.lushu.q07shell.API_SETS");
            simf.addAction("com.lushu.q07shell.API_SEND");
            simf.addAction("com.lushu.q07shell.API_BACK");
            ctx.registerReceiver(simReceiver, simf);
        } catch (Throwable ignored) {
        }

        // 闭锁/解锁：灭屏释放摄像头，亮屏自动重连预连
        try {
            screenReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    String a = i == null ? null : i.getAction();
                    if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                        screenOn = false;
                        Log.i(TAG, "screen off: release cameras");
                        camera.hide();
                        camera.release();
                    } else if (Intent.ACTION_SCREEN_ON.equals(a)
                            || Intent.ACTION_USER_PRESENT.equals(a)) {
                        if (!screenOn) {
                            screenOn = true;
                            Log.i(TAG, "screen on: preconnect cameras");
                            camera.clearDismiss();
                            camera.reloadLayout();
                            camera.preconnect(preconnectMask());
                        }
                    }
                }
            };
            IntentFilter sf = new IntentFilter();
            sf.addAction(Intent.ACTION_SCREEN_OFF);
            sf.addAction(Intent.ACTION_SCREEN_ON);
            sf.addAction(Intent.ACTION_USER_PRESENT);
            ctx.registerReceiver(screenReceiver, sf);
        } catch (Throwable ignored) {
        }

        if (sp.getBoolean("panel", true)) panel.show();
        restoreAux();
        if (sp.getBoolean("boot", true) && screenOn) camera.preconnect(preconnectMask());

        // 媒体回调
        try {
            host.notifications().setListener((pkg, nTitle, nText, nBig, nSub,
                                              mTitle, artist, album, lyric,
                                              playing, pos, dur) -> {
                String line;
                if (mTitle != null) line = (playing ? "▶ " : "⏸ ") + mTitle + (artist != null ? " - " + artist : "");
                else if (nBig != null || nText != null) line = (nTitle != null ? nTitle + " · " : "") + (nBig != null ? nBig : nText);
                else return;
                final String s = line.length() > 80 ? line.substring(0, 80) + "…" : line;
                musicText = "♪ " + s;
            });
        } catch (Throwable ignored) {
        }

        running = true;
        worker = new Thread(this::loop, "q07-data");
        worker.start();
        startTurnWorker();
        Log.i(TAG, "plugin created v" + version());
    }

    @Override
    public void onResume() {
        running = true;
        uiVisible = true;
        // 主界面在前台时不显示悬浮面板，免得盖住页面（离开后恢复）
        if (panel != null && panel.isShown()) {
            panel.hide();
            panelHiddenForUi = true;
        }
        if (worker == null || !worker.isAlive()) {
            worker = new Thread(this::loop, "q07-data");
            worker.start();
        }
        startTurnWorker();
        syncApiPolling();
        syncBackCatcher();
    }

    @Override
    public void onPause() {
        stopSound();
        uiVisible = false;
        syncApiPolling();
        closeApiSheet();
        hideBackCatcher();
        if (panelHiddenForUi && sp.getBoolean("panel", true) && panel != null) {
            panelHiddenForUi = false;
            panel.show();
        }
    }

    @Override
    public void onDestroy() {
        stopSound(); stopUploadServer(); soundList = null;
        running = false;
        if (worker != null) worker.interrupt();
        worker = null;
        if (turnWorker != null) turnWorker.interrupt();
        turnWorker = null;
        soa = null;
        if (simReceiver != null) {
            try { ctx.unregisterReceiver(simReceiver); } catch (Throwable ignored) {}
            simReceiver = null;
        }
        if (screenReceiver != null) {
            try { ctx.unregisterReceiver(screenReceiver); } catch (Throwable ignored) {}
            screenReceiver = null;
        }
        hideBackCatcher();
        if (caConn != null) {
            try { ctx.unbindService(caConn); } catch (Throwable ignored) {}
            caConn = null;
        }
        if (caConn2 != null) {
            try { ctx.unbindService(caConn2); } catch (Throwable ignored) {}
            caConn2 = null;
        }
        if (caConn3 != null) {
            try { ctx.unbindService(caConn3); } catch (Throwable ignored) {}
            caConn3 = null;
        }
        caBinder = null;
        caOk = false;
        caBinder2 = null;
        caOk2 = false;
        caBinder3 = null;
        caOk3 = false;
        hudDebugAuto = false;
        hudDebugManual = false;
        hudAutoPaused = false;
        hudAutoSide = 0;
        hudAutoSuppressed = false;
        hudAutoPlainFallback = false;
        hudAutoOffAt = 0;
        HudCameraPush.stop();
        HudTestPush.stop();
        HudProxyVpnService.setSniffListener(null);
        suppressNaviHud(false);
        if (camera != null) camera.release();
        if (panel != null) panel.release();
        dismissPresentation();
    }

    private void migratePrefs() {
        if (!sp.contains("mirror_left") && !sp.contains("mirror_right")) {
            boolean m = sp.getBoolean("mirror", true);
            sp.edit().putString("mirror_left", m ? "h" : "none")
                    .putString("mirror_right", m ? "h" : "none").apply();
        }
        if (!sp.contains("panel")) sp.edit().putBoolean("panel", true).apply();
        int d = sp.getInt("delay", 0);
        if (d != 0 && d != 500 && d != 1000 && d != 2000 && d != 3000) {
            sp.edit().putInt("delay", 1000).apply();
        }
        // 旧版默认宽高迁移为摄像头 16:9 比例（高 254 撑满 -> 宽 452）
        int hw = sp.getInt("hud_w", 0), hh = sp.getInt("hud_h", 0);
        if (hw > 0 && hh > 0 && (hw == 753 || hw == 250 || hw == 660 || hw == 730 || hw == 243
                || hh == 220 || hh == 200 || (hh == 254 && hw != 452))) {
            sp.edit().putInt("hud_w", 452).putInt("hud_h", 254).apply();
        }
    }

    // ================================================================ 主题 / 样式

    private void resolveTheme() {
        themeMode = sp.getString("theme", THEME_SYSTEM);
        if (THEME_DARK.equals(themeMode)) {
            darkNow = true;
        } else if (THEME_LIGHT.equals(themeMode)) {
            darkNow = false;
        } else {
            int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
            darkNow = mode == Configuration.UI_MODE_NIGHT_YES;
        }
    }

    private void applyPalette() {
        if (darkNow) {
            cBg = 0xFF0B0E13; cCard = 0xFF151A21; cBorder = 0xFF232C38; cTabBg = 0xFF12171E;
            cText = 0xFFE8EDF3; cSub = 0xFF93A1B2; cAccent = 0xFF4C8DFF;
            cOff = 0xFF6B7684; cRipple = 0x33FFFFFF;
        } else {
            cBg = 0xFFF3F5F9; cCard = 0xFFFFFFFF; cBorder = 0xFFE3E8EF; cTabBg = 0xFFE9EDF4;
            cText = 0xFF111827; cSub = 0xFF6B7280; cAccent = 0xFF2563EB;
            cOff = 0xFF9CA3AF; cRipple = 0x22000000;
        }
    }

    private ColorStateList tint() {
        return new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{cAccent, cOff});
    }

    private int dp(float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density * SCALE + 0.5f);
    }

    private TextView tv(String text, float size, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(size * SCALE);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(2), 0, dp(2));
        return t;
    }

    private GradientDrawable round(int fill, int stroke, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private LinearLayout card(String title) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(cCard, cBorder, 16));
        int pad = dp(16);
        box.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(14);
        box.setLayoutParams(lp);
        box.addView(tv(title, 17, cText, true));
        return box;
    }

    private void note(LinearLayout parent, String s) {
        TextView t = tv(s, 13, cSub, false);
        t.setLineSpacing(dp(3), 1f);
        t.setPadding(0, dp(8), 0, dp(8));
        parent.addView(t);
    }

    private LinearLayout hrow(LinearLayout parent) {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(10), 0, 0);
        parent.addView(r);
        return r;
    }

    private void styleSwitch(Switch sw, String text) {
        sw.setText(text);
        sw.setTextSize(15 * SCALE);
        sw.setTextColor(cText);
        sw.setPadding(0, dp(8), 0, dp(8));
        sw.setThumbTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{cAccent, cOff}));
        sw.setTrackTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{darkNow ? 0x664C8DFF : 0x552563EB, darkNow ? 0x33000000 : 0x22000000}));
    }

    private Button mkButton(String text, boolean primary) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14 * SCALE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(primary ? Color.WHITE : cAccent);
        b.setBackground(new RippleDrawable(
                ColorStateList.valueOf(cRipple),
                round(primary ? cAccent : Color.TRANSPARENT,
                        primary ? 0 : (darkNow ? 0x664C8DFF : 0x552563EB), 22),
                null));
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setStateListAnimator(null);
        return b;
    }

    private Button primary(String text, View.OnClickListener l) {
        Button b = mkButton(text, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private Button ghost(String text, View.OnClickListener l) {
        Button b = mkButton(text, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private void addWide(LinearLayout row, View v, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        lp.rightMargin = dp(8);
        v.setLayoutParams(lp);
        row.addView(v);
    }

    private RadioButton radio(String text, int id, boolean checked) {
        RadioButton rb = new RadioButton(ctx);
        rb.setText(text);
        rb.setTextSize(15 * SCALE);
        rb.setTextColor(cText);
        rb.setButtonTintList(tint());
        rb.setId(id);
        rb.setChecked(checked);
        return rb;
    }

    // ================================================================ 界面骨架

    private void buildUi(ViewGroup host) {
        hideBackCatcher();
        host.setBackgroundColor(cBg);
        LinearLayout rootAll = new LinearLayout(ctx);
        rootAll.setOrientation(LinearLayout.VERTICAL);
        host.addView(rootAll, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(18), dp(24), dp(18), dp(10));
        head.addView(tv("Q07 实时数据", 26, cText, true));
        tvStatus = tv("  ·  v" + appVersionName(), 14, cSub, false);
        head.addView(tvStatus);
        rootAll.addView(head);

        LinearLayout tabBar = new LinearLayout(ctx);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackground(round(cTabBg, cBorder, 14));
        LinearLayout.LayoutParams tblp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tblp.leftMargin = dp(18);
        tblp.rightMargin = dp(18);
        tabBar.setLayoutParams(tblp);
        tabBar.setPadding(dp(4), dp(4), dp(4), dp(4));
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            TextView t = tv(TABS[i], 15, cSub, true);
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, dp(10), 0, dp(10));
            t.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, i == 6 ? 1.65f : 1f));
            t.setOnClickListener(v -> switchTab(idx));
            tabBar.addView(t);
            tabViews[i] = t;
        }
        rootAll.addView(tabBar);
        tabBarRef = tabBar;

        LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        rootAll.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        contentRef = content;

        for (int i = 0; i < TABS.length; i++) {
            ScrollView sc = new ScrollView(ctx);
            LinearLayout page = new LinearLayout(ctx);
            page.setOrientation(LinearLayout.VERTICAL);
            page.setPadding(dp(18), 0, dp(18), dp(28));
            sc.addView(page);
            sc.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            content.addView(sc, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
            pages[i] = page;
        }

        // 二级页：行驶服务（数据页里点按钮进入）
        driveScroll = new ScrollView(ctx);
        drivePage = new LinearLayout(ctx);
        drivePage.setOrientation(LinearLayout.VERTICAL);
        drivePage.setPadding(dp(18), 0, dp(18), dp(28));
        driveScroll.addView(drivePage);
        driveScroll.setVisibility(View.GONE);
        rootAll.addView(driveScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        energyScroll = new ScrollView(ctx);
        energyPage = new LinearLayout(ctx);
        energyPage.setOrientation(LinearLayout.VERTICAL);
        energyPage.setPadding(dp(18), 0, dp(18), dp(28));
        energyScroll.addView(energyPage);
        energyScroll.setVisibility(View.GONE);
        rootAll.addView(energyScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        liveVals.clear();
        buildDataPage(pages[0]);
        buildApiPage(pages[1]);
        buildPanelPage(pages[2]);
        buildCameraPage(pages[3]);
        buildDisplayPage(pages[4]);
        buildHudPage(pages[5]);
        buildSoundSettings(pages[6]);
        buildSettingsPage(pages[7]);
        buildDrivePage(drivePage);
        buildEnergyPage(energyPage);
        switchTab(Math.max(0, Math.min(curTab, TABS.length - 1)));
    }

    private void switchTab(int idx) {
        stopSound();
        curTab = idx;
        for (int i = 0; i < TABS.length; i++) {
            ScrollView sc = (ScrollView) pages[i].getParent();
            sc.setVisibility(i == idx ? View.VISIBLE : View.GONE);
            boolean on = i == idx;
            tabViews[i].setTextColor(on ? Color.WHITE : cSub);
            tabViews[i].setBackground(on ? round(cAccent, 0, 11) : round(Color.TRANSPARENT, 0, 11));
        }
        if (idx == 5) {
            try { HudProxyVpnService.replaySniff(); } catch (Throwable ignored) {}
        }
        syncApiPolling();
        syncBackCatcher();
    }

    private void rebuildUi() {
        if (container == null) return;
        apiSheet = null;
        sheetSet = null;
        sheetJsonEt = null;
        sheetForm = null;
        sheetStatus = null;
        sheetWidgets.clear();
        container.removeAllViews();
        pages = new LinearLayout[TABS.length];
        tabViews = new TextView[TABS.length];
        buildUi(container);
    }

    // ================================================================ 数据页

    private void buildDataPage(LinearLayout page) {
        TextView head = tv("实时数据", 16, cText, true);
        head.setPadding(0, dp(12), 0, dp(2));
        page.addView(head);
        note(page, "SOA 0.5 秒刷新   ·   CA 充电功率 2 秒刷新");

        // 英雄卡：充电功率。CA 的 totalCurrent 实际是充电侧电流（见 recon/power-calibration.md §8），
        // 行驶/放电时车端直接返回 0；实时放电功率改用 BCU[0] 总压 × BCU[1] 总电流。
        LinearLayout hero = new LinearLayout(ctx);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setBackground(round(cCard, cBorder, 18));
        hero.setPadding(dp(22), dp(16), dp(22), dp(16));
        tvPackPowerLabel = tv("电池功率", 14, cSub, false);
        hero.addView(tvPackPowerLabel);
        TextView heroVal = tv("—", 40, cAccent, true);
        heroVal.setPadding(0, dp(4), 0, 0);
        hero.addView(heroVal);
        liveVals.put("电池功率", heroVal);
        hero.addView(tv("电池功率 = 电池总压 × 总电流（BCU 实时，0.5 秒刷新）；正=充电，负=放电，充电侧功率见下方「充电功率」", 12, cSub, false));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = dp(8);
        page.addView(hero, hlp);

        LinearLayout buttons = new LinearLayout(ctx);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(12);
        TextView driveB = serviceBtn("行驶服务", this::openDrivePage);
        TextView energyB = serviceBtn("能量电池", this::openEnergyPage);
        buttons.addView(driveB, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        elp.leftMargin = dp(10);
        buttons.addView(energyB, elp);
        page.addView(buttons, blp);

        addTileRow(page, "电量", "剩余里程", "总里程");
        addTileRow(page, "电池电压", "电池电流", "充电电流");
        addTileRow(page, "充电功率", "充放电方向", "预计放电时间");
        addTileRow(page, "充电状态", "母线电压", "剩余可用能量");
        addTileRow(page, "挡位", "车速", "电源");
        addTileRow(page, "发动机转速", "目标转速", "转向灯");
        addFullTile(page, "增程器");
        addFullTile(page, "媒体");

        LinearLayout st = card("运行状态");
        tvCamStatus = tv("摄像头 --", 15, cText, false);
        st.addView(tvCamStatus);
        page.addView(st);
    }

    // ---------------------------------------------------------------- 二级页：行驶服务

    private void showBackCatcher() {
        if (backCatcher != null) return;
        try {
            if (backWm == null) {
                backWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            }
            backCatcher = new View(ctx) {
                @Override public boolean dispatchKeyEvent(KeyEvent event) {
                    if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                        if (event.getAction() == KeyEvent.ACTION_UP) {
                            if (apiSheet != null) {
                                closeApiSheet();
                            } else if (driveScroll != null && driveScroll.getVisibility() == View.VISIBLE) {
                                closeDrivePage();
                            } else if (energyScroll != null && energyScroll.getVisibility() == View.VISIBLE) {
                                closeEnergyPage();
                            } else if (curTab == TAB_API && apiLevel > 0) {
                                apiBack();
                            }
                        }
                        return true;
                    }
                    return super.dispatchKeyEvent(event);
                }
            };
            backCatcher.setFocusable(true);
            backCatcher.setFocusableInTouchMode(true);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            backWm.addView(backCatcher, lp);
            backCatcher.requestFocus();
        } catch (Throwable t) {
            Log.w(TAG, "back catcher: " + t);
            backCatcher = null;
        }
    }

    private void hideBackCatcher() {
        if (backCatcher == null) return;
        try { if (backWm != null) backWm.removeView(backCatcher); } catch (Throwable ignored) {}
        backCatcher = null;
    }

    /**
     * 按当前页面决定要不要接住系统返回键：
     * 行驶/能量全屏页、接口页的服务列表/详细数据页都需要；接口页第一层（模块列表）交给系统退出。
     */
    private void syncBackCatcher() {
        boolean drive = driveScroll != null && driveScroll.getVisibility() == View.VISIBLE;
        boolean energy = energyScroll != null && energyScroll.getVisibility() == View.VISIBLE;
        boolean api = curTab == TAB_API && apiLevel > 0 && uiVisible;
        if (drive || energy || api || apiSheet != null) {
            showBackCatcher();
            if (backCatcher != null) {
                try { backCatcher.requestFocus(); } catch (Throwable ignored) {}
            }
        } else {
            hideBackCatcher();
        }
    }

    private void openDrivePage() {
        if (driveScroll == null) return;
        if (energyScroll != null) energyScroll.setVisibility(View.GONE);
        if (contentRef != null) contentRef.setVisibility(View.GONE);
        if (tabBarRef != null) tabBarRef.setVisibility(View.GONE);
        driveScroll.setVisibility(View.VISIBLE);
        caLastRead = 0;
        renderDrive();
        syncBackCatcher();
    }

    private void closeDrivePage() {
        if (driveScroll != null) driveScroll.setVisibility(View.GONE);
        if (contentRef != null) contentRef.setVisibility(View.VISIBLE);
        if (tabBarRef != null) tabBarRef.setVisibility(View.VISIBLE);
        syncBackCatcher();
    }

    private void openEnergyPage() {
        if (energyScroll == null) return;
        if (driveScroll != null) driveScroll.setVisibility(View.GONE);
        if (contentRef != null) contentRef.setVisibility(View.GONE);
        if (tabBarRef != null) tabBarRef.setVisibility(View.GONE);
        energyScroll.setVisibility(View.VISIBLE);
        caLastRead = 0;
        renderEnergy();
        syncBackCatcher();
    }

    private void closeEnergyPage() {
        if (energyScroll != null) energyScroll.setVisibility(View.GONE);
        if (contentRef != null) contentRef.setVisibility(View.VISIBLE);
        if (tabBarRef != null) tabBarRef.setVisibility(View.VISIBLE);
        syncBackCatcher();
    }

    private void buildDrivePage(LinearLayout page) {
        TextView back = tv("← 返回", 16, cAccent, true);
        back.setPadding(0, dp(12), 0, dp(4));
        back.setOnClickListener(v -> closeDrivePage());
        page.addView(back);
        page.addView(tv("行驶服务", 24, cText, true));
        note(page, "CA SDK 直连 · 2 秒刷新 · 六列卡片 · 驻车/未充电时部分信号是无效或默认值；totalCurrent 是充电侧电流，行驶放电时为 0");
        buildKeyGrid(page, DRIVE_KEYS, driveVals);
    }

    private void buildEnergyPage(LinearLayout page) {
        TextView back = tv("← 返回", 16, cAccent, true);
        back.setPadding(0, dp(12), 0, dp(4));
        back.setOnClickListener(v -> closeEnergyPage());
        page.addView(back);
        page.addView(tv("能量电池服务", 24, cText, true));
        note(page, "CA SDK 直连 · 2 秒刷新 · 六列卡片 · 部分信号在驻车/未充电时是无效值");
        buildKeyGrid(page, ENERGY_KEYS, energyVals);
    }

    /** 六列卡片网格。 */
    private void buildKeyGrid(LinearLayout page, DK[] keys, LinkedHashMap<String, TextView> vals) {
        vals.clear();
        final int COLS = 6;
        for (int start = 0; start < keys.length; start += COLS) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(8);
            page.addView(row, rlp);

            for (int j = 0; j < COLS; j++) {
                int idx = start + j;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (j > 0) lp.leftMargin = dp(8);
                if (idx >= keys.length) {
                    row.addView(new View(ctx), lp);
                    continue;
                }
                DK dk = keys[idx];
                LinearLayout box = new LinearLayout(ctx);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setBackground(round(cCard, cBorder, 12));
                box.setPadding(dp(12), dp(9), dp(12), dp(9));
                TextView k = tv(dk.label, 10, cSub, false);
                k.setMaxLines(2);
                box.addView(k);
                TextView v = tv("—", 14, cText, true);
                v.setSingleLine(false);
                v.setMaxLines(3);
                v.setEllipsize(android.text.TextUtils.TruncateAt.END);
                v.setPadding(0, dp(2), 0, 0);
                box.addView(v);
                row.addView(box, lp);
                vals.put(dk.key, v);
            }
        }
    }

    private void renderDrive() {
        renderKeyGrid(DRIVE_KEYS, driveVals);
    }

    private void renderEnergy() {
        renderKeyGrid(ENERGY_KEYS, energyVals);
    }

    private void renderKeyGrid(DK[] keys, LinkedHashMap<String, TextView> vals) {
        if (vals.isEmpty()) return;
        for (DK dk : keys) {
            TextView v = vals.get(dk.key);
            if (v == null) continue;
            String val = caDrive.get(dk.key);
            String text = (val == null || val.isEmpty()) ? "—"
                    : (dk.unit.isEmpty() ? val : val + " " + dk.unit);
            if (!text.contentEquals(v.getText())) v.setText(text);
        }
    }

    private TextView serviceBtn(String label, Runnable action) {
        TextView b = tv(label + "  →", 16, Color.WHITE, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(round(cAccent, 0, 14));
        b.setPadding(dp(10), dp(14), dp(10), dp(14));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    /** 一个数据小卡片：标签 + 大号数值。 */
    private LinearLayout tile(String label, String initial, float valueSize) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(cCard, cBorder, 16));
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.addView(tv(label, 12, cSub, false));
        TextView v = tv(initial, valueSize, cText, true);
        v.setSingleLine(false);
        v.setPadding(0, dp(4), 0, 0);
        box.addView(v);
        liveVals.put(label, v);
        return box;
    }

    /** 三列 / 两列卡片行，等宽。 */
    private void addTileRow(LinearLayout page, String... labels) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < labels.length; i++) {
            LinearLayout box = tile(labels[i], "--", 22);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = dp(12);
            row.addView(box, lp);
        }
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(12);
        page.addView(row, rlp);
    }

    /** 占满一行的小卡片（长文本用）。 */
    private void addFullTile(LinearLayout page, String label) {
        LinearLayout box = tile(label, "--", 20);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        page.addView(box, lp);
    }

    private void setVal(String label, String text) {
        TextView t = liveVals.get(label);
        if (t != null && !text.contentEquals(t.getText())) t.setText(text);
    }

    // ================================================================ 接口页：模块 -> 服务 -> 详细数据

    private File apiModelFile() {
        File dir = new File(host.pluginDir());
        return new File(dir, "api-model.json");
    }

    private void loadApiModel() {
        apiModules.clear();
        apiModelError = "";
        apiScroll.clear();
        apiLastCtx = null;
        apiRenderSeq++;
        File f = apiModelFile();
        if (!f.isFile()) {
            apiModelError = "缺少 " + f.getAbsolutePath()
                    + "\n把 api-model.json 推到该目录后发广播 com.lushu.q07shell.API_RELOAD";
            Log.w(TAG, "api model missing: " + f);
            return;
        }
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) Math.max(1024, f.length()));
            byte[] buf = new byte[1 << 15];
            int r;
            while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            in.close();
            JSONObject root = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
            JSONArray mods = root.optJSONArray("modules");
            if (mods == null) {
                apiModelError = "api-model.json 格式不对：没有 modules";
                return;
            }
            for (int i = 0; i < mods.length(); i++) {
                JSONObject mo = mods.optJSONObject(i);
                if (mo == null) continue;
                ApiModule m = new ApiModule();
                m.name = mo.optString("name");
                JSONArray svcs = mo.optJSONArray("services");
                for (int j = 0; svcs != null && j < svcs.length(); j++) {
                    JSONObject so = svcs.optJSONObject(j);
                    if (so == null) continue;
                    ApiService svc = new ApiService();
                    svc.name = so.optString("name");
                    svc.summary = so.optString("summary");
                    JSONArray ks = so.optJSONArray("keys");
                    for (int k = 0; ks != null && k < ks.length(); k++) {
                        JSONObject ko = ks.optJSONObject(k);
                        if (ko == null) continue;
                        ApiKey ak = new ApiKey();
                        String rawKey = ko.optString("k");
                        // 车端 key 大小写敏感：只把开头的 Vehicle. 改成 vehicle.，其余 camelCase 原样保留
                        if (rawKey.startsWith("Vehicle.")) rawKey = "vehicle." + rawKey.substring(8);
                        ak.k = rawKey;
                        ak.label = ko.optString("label", ak.k);
                        ak.desc = ko.optString("desc");
                        ak.unit = ko.optString("unit");
                        ak.section = ko.optString("section");
                        ak.set = ko.optInt("set", -1);
                        ak.param = ko.optInt("param", -1);
                        if (ak.k.isEmpty()) continue;
                        boolean dup = false;
                        for (ApiKey old : svc.keys) {
                            if (old.k.equals(ak.k)) { dup = true; break; }
                        }
                        if (!dup) svc.keys.add(ak);
                    }
                    JSONArray ss = so.optJSONArray("sets");
                    for (int k = 0; ss != null && k < ss.length(); k++) {
                        JSONObject o = ss.optJSONObject(k);
                        if (o == null) continue;
                        ApiSet as = new ApiSet();
                        as.label = o.optString("label", o.optString("method"));
                        as.module = o.optString("module");
                        as.service = o.optString("service");
                        as.method = o.optString("method");
                        as.json = o.optString("json");
                        as.paramsText = o.optString("params_text");
                        Object rawParams = o.opt("params");
                        if (rawParams instanceof JSONArray) {
                            JSONArray ps = (JSONArray) rawParams;
                            for (int pi = 0; pi < ps.length(); pi++) {
                                JSONObject po = ps.optJSONObject(pi);
                                if (po == null) continue;
                                ApiParam ap = new ApiParam();
                                ap.key = po.optString("key");
                                if (ap.key.isEmpty()) continue;
                                ap.label = po.optString("label", ap.key);
                                ap.type = po.optString("type", "string");
                                ap.desc = po.optString("desc");
                                ap.kind = po.optString("kind", "text");
                                ap.unit = po.optString("unit");
                                ap.keyName = po.optString("key_name");
                                if (ap.keyName.startsWith("Vehicle.")) {
                                    ap.keyName = "vehicle." + ap.keyName.substring(8);
                                }
                                ap.required = po.optBoolean("required", false);
                                if (po.has("min") && !po.isNull("min")) {
                                    ap.min = po.optDouble("min");
                                    ap.hasRange = true;
                                }
                                if (po.has("max") && !po.isNull("max")) {
                                    ap.max = po.optDouble("max");
                                    ap.hasRange = true;
                                }
                                ap.step = po.optDouble("step", 1);
                                if (!(ap.step > 0)) ap.step = 1;
                                Object ex = po.opt("example");
                                ap.example = ex == JSONObject.NULL ? null : ex;
                                JSONArray os = po.optJSONArray("options");
                                for (int oi = 0; os != null && oi < os.length(); oi++) {
                                    JSONArray pair = os.optJSONArray(oi);
                                    if (pair != null && pair.length() >= 2) {
                                        ap.options.add(new String[]{pair.optString(0), pair.optString(1)});
                                    }
                                }
                                if ("bool".equals(ap.type) && ap.options.isEmpty()) {
                                    ap.options.add(new String[]{"true", "开"});
                                    ap.options.add(new String[]{"false", "关"});
                                }
                                as.params.add(ap);
                            }
                        } else if (rawParams instanceof String) {
                            as.paramsText = (String) rawParams;
                        }
                        JSONArray sk = o.optJSONArray("keys");
                        for (int ki = 0; sk != null && ki < sk.length(); ki++) {
                            as.keys.add(sk.optString(ki));
                        }
                        if (!as.method.isEmpty()) svc.sets.add(as);
                    }
                    m.services.add(svc);
                }
                apiModules.add(m);
            }
            Log.i(TAG, "api model loaded: " + apiModules.size() + " modules, "
                    + f.length() + " bytes");
        } catch (Throwable t) {
            apiModelError = "解析失败：" + t.getClass().getSimpleName() + ": " + t.getMessage();
            Log.w(TAG, "api model parse", t);
        }
    }

    private void buildApiPage(LinearLayout page) {
        apiPage = page;
        renderApi();
    }

    private String apiCtxKey() {
        if (apiLevel == 2 && apiModule != null && apiService != null) {
            return "2|" + apiModule.name + "|" + apiService.name;
        }
        if (apiLevel == 1 && apiModule != null) {
            return "1|" + apiModule.name;
        }
        return "0";
    }

    private void renderApi() {
        if (apiPage == null) return;
        ScrollView sv = null;
        try {
            sv = (ScrollView) apiPage.getParent();
        } catch (Throwable ignored) {
        }
        // 先记下当前页面的滚动位置，再重建内容
        if (sv != null && apiLastCtx != null) {
            int y = sv.getScrollY();
            apiScroll.put(apiLastCtx, y);
            if (y > 0) Log.i(TAG, "API scroll save " + apiLastCtx + "=" + y);
        }
        apiPage.removeAllViews();
        apiValViews.clear();
        if (apiLevel == 2 && apiService != null) {
            buildApiDetail();
        } else if (apiLevel == 1 && apiModule != null) {
            buildApiServices();
        } else {
            buildApiModules();
        }
        final String newKey = apiCtxKey();
        Integer saved = apiScroll.get(newKey);
        final int target = saved == null ? 0 : Math.max(0, saved);
        apiLastCtx = newKey;
        if (target > 0) Log.i(TAG, "API scroll restore " + newKey + "=" + target);
        final ScrollView fsv = sv;
        if (fsv != null) {
            final int seq = ++apiRenderSeq;
            if (target == 0) {
                fsv.scrollTo(0, 0);
            } else {
                fsv.scrollTo(0, 0);
                fsv.getViewTreeObserver().addOnGlobalLayoutListener(
                        new ViewTreeObserver.OnGlobalLayoutListener() {
                            @Override public void onGlobalLayout() {
                                try {
                                    if (fsv.getViewTreeObserver().isAlive()) {
                                        fsv.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                                    }
                                } catch (Throwable ignored) {
                                }
                                if (seq != apiRenderSeq || !newKey.equals(apiLastCtx)) return;
                                fsv.scrollTo(0, target);
                            }
                        });
            }
        }
        syncBackCatcher();
    }

    private TextView apiBackRow(String text, Runnable action) {
        TextView back = tv("← " + text, 16, cAccent, true);
        back.setPadding(0, dp(14), 0, dp(6));
        back.setOnClickListener(v -> action.run());
        return back;
    }

    private void apiRow(String title, String sub, Runnable action) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(cCard, cBorder, 14));
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        box.setLayoutParams(lp);
        box.addView(tv(title, 17, cText, true));
        if (sub != null && !sub.isEmpty()) box.addView(tv(sub, 12, cSub, false));
        box.setOnClickListener(v -> action.run());
        apiPage.addView(box);
    }

    private int apiKeyCount(ApiModule m) {
        int n = 0;
        for (ApiService s : m.services) n += s.keys.size();
        return n;
    }

    private int apiSetCount(ApiModule m) {
        int n = 0;
        for (ApiService s : m.services) n += s.sets.size();
        return n;
    }

    private int apiSetCount(ApiService s) {
        return s == null ? 0 : s.sets.size();
    }

    private void buildApiModules() {
        apiPage.addView(tv("车控接口", 24, cText, true));
        note(apiPage, "按 模块 → 服务 → 详细数据 浏览。只有打开详细数据页才读取车辆信号，返回后立即停止。");
        if (!apiModelError.isEmpty()) {
            TextView err = tv(apiModelError, 13, 0xFFE57373, false);
            err.setPadding(0, dp(10), 0, dp(10));
            apiPage.addView(err);
            TextView reload = serviceBtn("重新加载模型", () -> {
                loadApiModel();
                apiLevel = 0;
                syncApiPolling();
                renderApi();
            });
            apiPage.addView(reload);
            return;
        }
        for (final ApiModule m : apiModules) {
            String sub = m.services.size() + " 个服务";
            if (apiKeyCount(m) > 0) sub += " · " + apiKeyCount(m) + " 项数据";
            if (apiSetCount(m) > 0) sub += " · " + apiSetCount(m) + " 个控制";
            apiRow(m.name, sub, () -> {
                apiModule = m;
                apiService = null;
                apiLevel = 1;
                syncApiPolling();
                renderApi();
            });
        }
    }

    private void buildApiServices() {
        apiPage.addView(apiBackRow("模块", () -> {
            apiLevel = 0;
            apiModule = null;
            syncApiPolling();
            renderApi();
        }));
        apiPage.addView(tv(apiModule.name, 24, cText, true));
        for (final ApiService s : apiModule.services) {
            String sub = s.keys.size() + " 项数据 · " + s.sets.size() + " 个控制";
            if (s.keys.isEmpty() && s.sets.isEmpty()) {
                if (s.summary != null && !s.summary.isEmpty()) {
                    sub = s.summary.length() > 40 ? s.summary.substring(0, 40) + "…" : s.summary;
                } else {
                    sub = "接口说明 · 点击查看";
                }
            }
            apiRow(s.name, sub, () -> {
                apiScroll.remove("2|" + apiModule.name + "|" + s.name);
                apiService = s;
                apiLevel = 2;
                apiSetsOpen = false;
                syncApiPolling();
                renderApi();
            });
        }
    }

    private void buildApiDetail() {
        apiPage.addView(apiBackRow("服务", () -> {
            apiLevel = 1;
            apiService = null;
            syncApiPolling();
            renderApi();
        }));
        apiPage.addView(tv(apiService.name, 24, cText, true));
        apiStatusTv = tv("", 12, cAccent, false);
        apiStatusTv.setPadding(0, dp(2), 0, dp(2));
        apiPage.addView(apiStatusTv);
        if (!apiService.keys.isEmpty()) {
            note(apiPage, "本页可见时才读取（2 秒一次）；返回/切走/退到后台立即停止取数。");
        }

        final int setCount = apiService.sets.size();
        if (setCount > 0) {
            TextView toggle = tv("控制接口（" + setCount + "）  " + (apiSetsOpen ? "收起 ▲" : "展开 ▼"),
                    16, cAccent, true);
            toggle.setPadding(0, dp(14), 0, dp(6));
            toggle.setOnClickListener(v -> {
                apiSetsOpen = !apiSetsOpen;
                renderApi();
            });
            apiPage.addView(toggle);
            if (apiSetsOpen) {
                note(apiPage, "点开控制项可用表单（滑动条/选项）或 JSON 发送；发送需再点一次确认。");
                for (ApiSet s : apiService.sets) buildApiSetCard(s);
            }
        }

        if (apiService.keys.isEmpty()) {
            String s = apiService.summary;
            note(apiPage, s != null && !s.isEmpty() ? s
                    : "该服务没有可读的虚拟车 key（文档只提供独立回调/事件接口）。");
        } else {
            apiPage.addView(tv("实时数据（" + apiService.keys.size() + " 项）", 16, cText, true));
            buildApiKeyGrid(apiService.keys);
        }
    }

    private void buildApiKeyGrid(List<ApiKey> keys) {
        final int COLS = 3;
        for (int start = 0; start < keys.size(); start += COLS) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(8);
            apiPage.addView(row, rlp);
            for (int j = 0; j < COLS; j++) {
                int idx = start + j;
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                if (j > 0) lp.leftMargin = dp(8);
                if (idx >= keys.size()) {
                    row.addView(new View(ctx), lp);
                    continue;
                }
                ApiKey ak = keys.get(idx);
                final ApiSet ctrlSet = (apiService != null && ak.set >= 0
                        && ak.set < apiService.sets.size()) ? apiService.sets.get(ak.set) : null;
                LinearLayout box = new LinearLayout(ctx);
                box.setOrientation(LinearLayout.VERTICAL);
                box.setBackground(round(cCard, ctrlSet != null ? cAccent : cBorder, 12));
                box.setPadding(dp(12), dp(9), dp(12), dp(9));
                TextView label = tv(ak.label, 10, cSub, false);
                label.setMaxLines(2);
                box.addView(label);
                TextView value = tv("—", 14, cText, true);
                value.setSingleLine(false);
                value.setMaxLines(3);
                value.setEllipsize(android.text.TextUtils.TruncateAt.END);
                value.setPadding(0, dp(2), 0, 0);
                box.addView(value);
                if (ak.desc != null && !ak.desc.isEmpty()) {
                    TextView d = tv(ak.desc, 9, cOff, false);
                    d.setMaxLines(1);
                    d.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    box.addView(d);
                }
                if (ctrlSet != null) {
                    box.addView(tv("可调 ▸", 9, cAccent, true));
                    final int pidx = ak.param;
                    box.setOnClickListener(v -> showApiSheet(ctrlSet, pidx, ak));
                }
                row.addView(box, lp);
                apiValViews.put(ak.k, value);
            }
        }
    }

    private void buildApiSetCard(final ApiSet s) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(cCard, cBorder, 14));
        box.setPadding(dp(16), dp(12), dp(16), dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        box.setLayoutParams(lp);
        box.addView(tv(s.label, 16, cText, true));
        box.addView(tv(s.module + " / " + s.service + " / " + s.method, 10, cSub, false));
        String hint;
        if (s.params.isEmpty()) hint = "JSON 方式  ▸";
        else if (s.params.size() == 1 && "options".equals(s.params.get(0).kind)) hint = "选项 / JSON  ▸";
        else if (s.params.size() == 1 && s.params.get(0).isSlider()) hint = "滑动条 / JSON  ▸";
        else hint = "表单 / JSON  ▸";
        TextView h = tv(hint, 11, cAccent, true);
        h.setPadding(0, dp(6), 0, 0);
        box.addView(h);
        box.setOnClickListener(v -> showApiSheet(s, -1, null));
        apiPage.addView(box);
    }

    // ---------------------------------------------------------------- 控制弹层（表单 / JSON）

    private void closeApiSheet() {
        if (apiSheet == null) return;
        try {
            ViewGroup p = (ViewGroup) apiSheet.getParent();
            if (p != null) p.removeView(apiSheet);
        } catch (Throwable ignored) {
        }
        apiSheet = null;
        sheetSet = null;
        sheetJsonEt = null;
        sheetForm = null;
        sheetStatus = null;
        sheetWidgets.clear();
        syncBackCatcher();
    }

    private void setSheetTabStyle(TextView active, TextView inactive) {
        active.setBackground(round(cAccent, 0, 10));
        active.setTextColor(Color.WHITE);
        inactive.setBackground(round(cTabBg, cBorder, 10));
        inactive.setTextColor(cText);
    }

    private void showApiSheet(final ApiSet set, int focusParam, final ApiKey key) {
        if (set == null) return;
        closeApiSheet();
        sheetSet = set;
        sheetWidgets.clear();
        sheetSendArmedAt[0] = 0;
        sheetHasForm = !set.params.isEmpty()
                && (focusParam < 0 || focusParam < set.params.size());

        final FrameLayout overlay = new FrameLayout(ctx);
        overlay.setBackgroundColor(0x99000000);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> closeApiSheet());

        ScrollView sv = new ScrollView(ctx);
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(cCard, cBorder, 18));
        card.setPadding(dp(20), dp(16), dp(20), dp(16));
        card.setClickable(true);
        sv.addView(card, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        slp.setMargins(dp(45), dp(36), dp(45), dp(36));
        overlay.addView(sv, slp);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = tv(key != null ? key.label : set.label, 20, cText, true);
        head.addView(title, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView x = tv("✕", 22, cSub, false);
        x.setPadding(dp(14), dp(2), dp(4), dp(2));
        x.setOnClickListener(v -> closeApiSheet());
        head.addView(x);
        card.addView(head);
        card.addView(tv(set.module + " / " + set.service + " / " + set.method, 10, cSub, false));
        if (key != null) {
            String cur = apiVals.get(key.k);
            String ct = (cur == null || cur.isEmpty() || isInvalidSignal(cur)) ? "—"
                    : (key.unit != null && !key.unit.isEmpty() ? cur + " " + key.unit : cur);
            TextView cv = tv("当前值：" + ct, 13, cAccent, true);
            cv.setPadding(0, dp(6), 0, 0);
            card.addView(cv);
        }

        final TextView tabForm = tv("表单", 13, Color.WHITE, true);
        final TextView tabJson = tv("JSON", 13, Color.WHITE, true);
        if (sheetHasForm) {
            LinearLayout tabs = new LinearLayout(ctx);
            tabs.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            tl.topMargin = dp(10);
            tabs.setLayoutParams(tl);
            tabForm.setGravity(Gravity.CENTER);
            tabJson.setGravity(Gravity.CENTER);
            tabForm.setPadding(0, dp(8), 0, dp(8));
            tabJson.setPadding(0, dp(8), 0, dp(8));
            tabs.addView(tabForm, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            tabs.addView(tabJson, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            card.addView(tabs);
        }

        sheetForm = new LinearLayout(ctx);
        sheetForm.setOrientation(LinearLayout.VERTICAL);
        card.addView(sheetForm);

        sheetJsonEt = new EditText(ctx);
        sheetJsonEt.setTextSize(12 * SCALE);
        sheetJsonEt.setTextColor(cText);
        sheetJsonEt.setHintTextColor(cOff);
        sheetJsonEt.setBackground(round(cBg, cBorder, 10));
        sheetJsonEt.setPadding(dp(10), dp(8), dp(10), dp(8));
        sheetJsonEt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        sheetJsonEt.setMinLines(2);
        sheetJsonEt.setMaxLines(5);
        sheetJsonEt.setOnTouchListener((v, ev) -> { hideBackCatcher(); return false; });
        sheetJsonEt.setOnFocusChangeListener((v, has) -> {
            if (has) hideBackCatcher(); else syncBackCatcher();
        });
        LinearLayout.LayoutParams jlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        jlp.topMargin = dp(10);
        card.addView(sheetJsonEt, jlp);

        if (set.paramsText != null && !set.paramsText.isEmpty()) {
            TextView info = tv("文档参数：" + set.paramsText, 9, cOff, false);
            info.setPadding(0, dp(6), 0, 0);
            info.setMaxLines(4);
            card.addView(info);
        }

        sheetStatus = tv("", 12, cSub, false);
        sheetStatus.setPadding(0, dp(8), 0, dp(2));
        card.addView(sheetStatus);

        final Button send = mkButton("发送", true);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(8);
        card.addView(send, blp);

        if (sheetHasForm) {
            List<ApiParam> show = new ArrayList<>();
            if (focusParam >= 0 && focusParam < set.params.size()) {
                show.add(set.params.get(focusParam));
            } else {
                show.addAll(set.params);
            }
            for (int idx = 0; idx < show.size(); idx++) {
                int pIndex = (focusParam >= 0 && focusParam < set.params.size()) ? focusParam : idx;
                buildSheetWidget(sheetForm, show.get(idx), pIndex);
            }
            sheetJsonMode = false;
            sheetJsonEt.setVisibility(View.GONE);
            setSheetTabStyle(tabForm, tabJson);
            sheetJsonEt.setText(previewJsonFromForm());
            tabForm.setOnClickListener(v -> {
                sheetJsonMode = false;
                sheetJsonEt.setVisibility(View.GONE);
                sheetForm.setVisibility(View.VISIBLE);
                setSheetTabStyle(tabForm, tabJson);
            });
            tabJson.setOnClickListener(v -> {
                sheetJsonMode = true;
                sheetJsonEt.setText(previewJsonFromForm());
                sheetForm.setVisibility(View.GONE);
                sheetJsonEt.setVisibility(View.VISIBLE);
                setSheetTabStyle(tabJson, tabForm);
            });
        } else {
            sheetJsonMode = true;
            sheetForm.setVisibility(View.GONE);
            sheetJsonEt.setText((set.json != null && !set.json.isEmpty()) ? set.json : "{}");
        }

        send.setOnClickListener(v -> {
            String payload;
            if (sheetJsonMode) {
                payload = sheetJsonEt.getText().toString().trim();
                if (payload.isEmpty()) payload = "{}";
                try {
                    if (!"null".equals(payload)) new JSONObject(payload);
                } catch (Throwable t) {
                    sheetStatus.setText("JSON 格式不对：" + t.getMessage());
                    toast("JSON 格式不对");
                    return;
                }
            } else {
                try {
                    payload = buildJsonFromForm(false);
                } catch (Throwable t) {
                    sheetStatus.setText(String.valueOf(t.getMessage()));
                    toast(String.valueOf(t.getMessage()));
                    return;
                }
            }
            long now = System.currentTimeMillis();
            if (now - sheetSendArmedAt[0] > 5000) {
                sheetSendArmedAt[0] = now;
                send.setText("再点一次确认下发");
                sheetStatus.setText("将发送：" + payload);
                ui.postDelayed(() -> {
                    if (System.currentTimeMillis() - sheetSendArmedAt[0] >= 5000) send.setText("发送");
                }, 5200);
                return;
            }
            sheetSendArmedAt[0] = 0;
            send.setText("发送");
            sendApiSet(set, payload, sheetStatus);
        });

        container.addView(overlay, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        apiSheet = overlay;
        if (backCatcher != null) {
            try { backCatcher.requestFocus(); } catch (Throwable ignored) {}
        }
    }

    private void buildSheetWidget(LinearLayout parent, final ApiParam p, int pIndex) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(round(cBg, cBorder, 12));
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(8);
        parent.addView(box, blp);

        String headText = p.label;
        if (p.unit != null && !p.unit.isEmpty()) headText += "（" + p.unit + "）";
        box.addView(tv(headText, 14, cText, true));
        if (p.desc != null && !p.desc.isEmpty()) {
            TextView d = tv(p.desc, 10, cSub, false);
            d.setMaxLines(2);
            d.setEllipsize(android.text.TextUtils.TruncateAt.END);
            box.addView(d);
        }

        final SheetWidget w = new SheetWidget();
        w.p = p;
        w.index = pIndex;
        sheetWidgets.add(w);

        String raw = (p.keyName != null && !p.keyName.isEmpty()) ? apiVals.get(p.keyName) : null;
        if (raw != null && (raw.isEmpty() || isInvalidSignal(raw))) raw = null;
        String ex = p.example == null ? null : String.valueOf(p.example);

        String kind = p.kind == null ? "text" : p.kind;
        if ("bool".equals(p.type) || "bool".equals(kind)) {
            final Switch sw = new Switch(ctx);
            sw.setTextColor(cText);
            sw.setTextSize(12 * SCALE);
            boolean init = parseBool(raw != null ? raw : ex);
            sw.setChecked(init);
            sw.setText(init ? "下发：开" : "下发：关");
            sw.setOnCheckedChangeListener((b, checked) -> b.setText(checked ? "下发：开" : "下发：关"));
            box.addView(sw);
            w.sw = sw;
            return;
        }
        if (p.isSlider()) {
            final double init = pickNumber(raw, ex, p);
            w.sliderValue = init;
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            final TextView val = tv(formatNumber(init, p.step)
                    + (p.unit == null ? "" : " " + p.unit), 16, cAccent, true);
            val.setMinWidth(dp(80));
            val.setGravity(Gravity.END);
            final SeekBar sb = new SeekBar(ctx);
            sb.setMax(1000);
            double span = p.max - p.min;
            int prog = span > 0
                    ? (int) Math.round((clamp(init, p.min, p.max) - p.min) / span * 1000.0) : 0;
            sb.setProgress(Math.max(0, Math.min(1000, prog)));
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    double v = p.min + (p.max - p.min) * (progress / 1000.0);
                    if (p.step > 0) v = Math.round((v - p.min) / p.step) * p.step + p.min;
                    v = clamp(v, p.min, p.max);
                    w.sliderValue = v;
                    val.setText(formatNumber(v, p.step) + (p.unit == null ? "" : " " + p.unit));
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) {}
                @Override public void onStopTrackingTouch(SeekBar seekBar) {}
            });
            row.addView(sb, new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            vlp.leftMargin = dp(10);
            row.addView(val, vlp);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(6);
            box.addView(row, rlp);
            box.addView(tv("范围 " + formatNumber(p.min, p.step) + " ~ "
                    + formatNumber(p.max, p.step)
                    + (p.unit == null ? "" : " " + p.unit), 9, cOff, false));
            w.slider = sb;
            w.valueLabel = val;
            return;
        }
        if ("options".equals(kind) && !p.options.isEmpty()) {
            w.options.addAll(p.options);
            if (raw != null) {
                boolean found = false;
                for (String[] o : w.options) {
                    if (sameOption(o[0], raw)) { found = true; break; }
                }
                if (!found) {
                    String lab = raw;
                    try { lab = String.valueOf((long) Double.parseDouble(raw)); } catch (Throwable ignored) {}
                    w.options.add(0, new String[]{raw, lab + "（当前）"});
                }
            }
            w.selectedOption = pickOption(raw, ex, w.options);
            addOptionChips(box, w);
            return;
        }

        final EditText et = new EditText(ctx);
        et.setTextSize(12 * SCALE);
        et.setTextColor(cText);
        et.setHintTextColor(cOff);
        et.setBackground(round(cBg, cBorder, 10));
        et.setPadding(dp(10), dp(8), dp(10), dp(8));
        et.setText(raw != null ? raw : (ex != null ? ex : ""));
        boolean numeric = "number".equals(kind) || "int".equals(p.type) || "number".equals(p.type);
        et.setHint(numeric ? "0" : "文本");
        if (numeric) {
            int it = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_SIGNED;
            if ("number".equals(p.type) || "number".equals(kind)) it |= InputType.TYPE_NUMBER_FLAG_DECIMAL;
            et.setInputType(it);
        } else {
            et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        }
        et.setSingleLine(numeric);
        et.setMaxLines(numeric ? 1 : 3);
        et.setOnTouchListener((v, ev) -> { hideBackCatcher(); return false; });
        et.setOnFocusChangeListener((v, has) -> {
            if (has) hideBackCatcher(); else syncBackCatcher();
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.topMargin = dp(6);
        box.addView(et, elp);
        w.input = et;
    }

    private void addOptionChips(LinearLayout parent, final SheetWidget w) {
        final List<String[]> options = w.options;
        final int COLS = 3;
        LinearLayout row = null;
        for (int i = 0; i < options.size(); i++) {
            if (i % COLS == 0) {
                row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(6);
                parent.addView(row, rlp);
            }
            final String[] opt = options.get(i);
            final TextView chip = tv(opt[1], 12, cText, false);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(6), dp(8), dp(6), dp(8));
            chip.setMaxLines(2);
            chip.setSingleLine(false);
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i % COLS > 0) clp.leftMargin = dp(6);
            row.addView(chip, clp);
            w.chips.add(chip);
            chip.setOnClickListener(v -> {
                w.selectedOption = opt[0];
                for (int ci = 0; ci < w.chips.size(); ci++) {
                    styleChip(w.chips.get(ci), options.get(ci)[0].equals(w.selectedOption));
                }
            });
            if (i % COLS == COLS - 1 || i == options.size() - 1) {
                int fill = COLS - (i % COLS) - 1;
                for (int f = 0; f < fill; f++) {
                    LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    plp.leftMargin = dp(6);
                    row.addView(new View(ctx), plp);
                }
            }
        }
        for (int ci = 0; ci < w.chips.size(); ci++) {
            styleChip(w.chips.get(ci), options.get(ci)[0].equals(w.selectedOption));
        }
    }

    private void styleChip(TextView chip, boolean selected) {
        chip.setBackground(round(selected ? cAccent : cTabBg, selected ? 0 : cBorder, 10));
        chip.setTextColor(selected ? Color.WHITE : cText);
        chip.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    private static double clamp(double v, double a, double b) {
        return Math.max(a, Math.min(b, v));
    }

    private static boolean parseBool(String s) {
        if (s == null) return false;
        s = s.trim();
        if (s.equalsIgnoreCase("true") || s.equals("1") || s.equals("开") || s.equals("开启")) return true;
        try {
            return Double.parseDouble(s) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String formatNumber(double v, double step) {
        if (Math.abs(step - Math.rint(step)) < 1e-9) return String.valueOf((long) Math.rint(v));
        String s = String.format(Locale.US, "%.2f", v);
        if (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static double pickNumber(String raw, String ex, ApiParam p) {
        for (String s : new String[]{raw, ex}) {
            if (s == null) continue;
            try {
                return clamp(Double.parseDouble(s.trim()), p.min, p.max);
            } catch (Throwable ignored) {
            }
        }
        if (p.example instanceof Number) {
            return clamp(((Number) p.example).doubleValue(), p.min, p.max);
        }
        return p.min;
    }

    private static boolean sameOption(String optValue, String val) {
        if (optValue == null || val == null) return false;
        String a = optValue.trim(), b = val.trim();
        if (a.equalsIgnoreCase(b)) return true;
        try {
            return Long.decode(a) == Long.decode(b);
        } catch (Throwable ignored) {
        }
        try {
            return Double.parseDouble(a) == Double.parseDouble(b);
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String pickOption(String raw, String ex, List<String[]> options) {
        for (String s : new String[]{raw, ex}) {
            if (s == null) continue;
            for (String[] o : options) {
                if (sameOption(o[0], s)) return o[0];
            }
        }
        return options.isEmpty() ? null : options.get(0)[0];
    }

    private static Object optionValue(ApiParam p, String raw) {
        if ("bool".equals(p.type)) return parseBool(raw);
        if ("int".equals(p.type)) {
            try {
                return Long.decode(raw);
            } catch (Throwable t) {
                try {
                    return (long) Double.parseDouble(raw);
                } catch (Throwable t2) {
                    return raw;
                }
            }
        }
        if ("number".equals(p.type)) {
            try {
                return Double.parseDouble(raw);
            } catch (Throwable t) {
                try {
                    return (double) Long.decode(raw);
                } catch (Throwable t2) {
                    return raw;
                }
            }
        }
        return raw;
    }

    private String previewJsonFromForm() {
        try {
            return buildJsonFromForm(true);
        } catch (Throwable t) {
            if (sheetSet != null && sheetSet.json != null && !sheetSet.json.isEmpty()) return sheetSet.json;
            return "{}";
        }
    }

    /** 表单 -> JSON。lenient=true 时跳过空值/非法值（用于 JSON 页预览）。 */
    private String buildJsonFromForm(boolean lenient) throws Exception {
        JSONObject obj = new JSONObject();
        for (SheetWidget w : sheetWidgets) {
            ApiParam p = w.p;
            Object val = null;
            String kind = p.kind == null ? "text" : p.kind;
            if ("bool".equals(p.type) || "bool".equals(kind)) {
                val = w.sw != null && w.sw.isChecked();
            } else if (p.isSlider()) {
                double v = w.sliderValue;
                val = "int".equals(p.type) ? (Object) (long) Math.rint(v) : (Object) v;
            } else if ("options".equals(kind) && !p.options.isEmpty()) {
                if (w.selectedOption == null) {
                    if (lenient) continue;
                    throw new Exception(p.label + " 未选择");
                }
                val = optionValue(p, w.selectedOption);
            } else if (w.input != null) {
                String s = w.input.getText().toString().trim();
                if (s.isEmpty()) {
                    if (lenient) continue;
                    if (p.required) throw new Exception(p.label + " 不能为空");
                    continue;
                }
                if ("json".equals(kind)) {
                    try {
                        val = new JSONArray(s);
                    } catch (Throwable t1) {
                        try {
                            val = new JSONObject(s);
                        } catch (Throwable t2) {
                            val = s;
                        }
                    }
                } else if ("number".equals(kind) || "int".equals(p.type) || "number".equals(p.type)) {
                    try {
                        if ("int".equals(p.type)) val = Long.parseLong(s);
                        else val = Double.parseDouble(s);
                    } catch (Throwable t) {
                        if (lenient) continue;
                        throw new Exception(p.label + " 不是有效数字");
                    }
                } else {
                    val = s;
                }
            }
            if (val != null) obj.put(p.key, val);
        }
        if (obj.length() == 0 && sheetSet != null && sheetSet.json != null && !sheetSet.json.isEmpty()) {
            try {
                return new JSONObject(sheetSet.json).toString();
            } catch (Throwable ignored) {
            }
        }
        return obj.toString();
    }

    private void syncApiPolling() {
        boolean on = apiLevel == 2 && apiService != null && curTab == TAB_API && uiVisible;
        List<String> keys = null;
        if (on && !apiService.keys.isEmpty()) {
            keys = new ArrayList<>(apiService.keys.size());
            for (ApiKey k : apiService.keys) keys.add(k.k);
            caLastRead = 0;   // 进入详细页立即读一次
            apiVals.clear();
        }
        List<String> old = apiPoll;
        apiPoll = keys;
        boolean changed = (old == null) != (keys == null)
                || (keys != null && old != null && keys.size() != old.size());
        if (changed) {
            Log.i(TAG, keys == null ? "API poll stop"
                    : ("API poll start " + apiService.name + " keys=" + keys.size()));
        }
    }

    private void apiBack() {
        if (apiSheet != null) {
            closeApiSheet();
            return;
        }
        if (apiLevel == 2) {
            apiLevel = 1;
            apiService = null;
            syncApiPolling();
            renderApi();
        } else if (apiLevel == 1) {
            apiLevel = 0;
            apiModule = null;
            syncApiPolling();
            renderApi();
        }
    }

    private void openApiByName(String module, String service) {
        if (module == null || service == null) return;
        closeApiSheet();
        for (ApiModule m : apiModules) {
            if (!m.name.equals(module)) continue;
            for (ApiService s : m.services) {
                if (!s.name.equals(service)) continue;
                apiScroll.remove("2|" + m.name + "|" + s.name);
                apiModule = m;
                apiService = s;
                apiLevel = 2;
                apiSetsOpen = false;
                switchTab(TAB_API);
                renderApi();
                syncApiPolling();
                Log.i(TAG, "API open " + module + " / " + service);
                return;
            }
        }
        Log.w(TAG, "API open not found: " + module + " / " + service);
    }

    private void refreshApiValues() {
        if (apiLevel != 2 || apiService == null || apiValViews.isEmpty()) {
            if (apiStatusTv != null && apiLevel == 2 && apiService != null) {
                String s = apiService.keys.isEmpty()
                        ? "○ 无实时数据（该服务只提供控制接口）"
                        : (apiPoll == null ? "○ 已暂停（离开本页即停止取数）" : "");
                if (!s.isEmpty() && !s.contentEquals(apiStatusTv.getText())) apiStatusTv.setText(s);
            }
            return;
        }
        for (ApiKey k : apiService.keys) {
            TextView v = apiValViews.get(k.k);
            if (v == null) continue;
            String raw = apiVals.get(k.k);
            String text;
            if (raw == null || raw.isEmpty()) {
                text = "—";
            } else if (isInvalidSignal(raw)) {
                text = "无效";
            } else if (k.unit != null && !k.unit.isEmpty() && !raw.contains(k.unit)) {
                text = raw + " " + k.unit;
            } else {
                text = raw;
            }
            if (!text.contentEquals(v.getText())) v.setText(text);
        }
        if (apiStatusTv != null) {
            List<String> keys = apiPoll;
            String s = keys == null
                    ? "○ 已暂停（离开本页即停止取数）"
                    : ("● 每 2 秒读取 " + keys.size() + " 项");
            if (!s.contentEquals(apiStatusTv.getText())) apiStatusTv.setText(s);
        }
    }

    private static boolean isInvalidSignal(String raw) {
        try {
            return Double.parseDouble(raw) <= -200d;
        } catch (Throwable t) {
            return false;
        }
    }

    private void sendApiSet(final ApiSet s, String json) {
        sendApiSet(s, json, null);
    }

    private void sendApiSet(final ApiSet s, String json, final TextView status) {
        String body = json == null ? "" : json.trim();
        if (body.isEmpty()) body = "{}";
        final String payload = body;
        new Thread(() -> {
            String err = caControl(s.module, s.service, s.method, payload);
            final boolean ok = err == null;
            final String msg = ok ? "已发送 " + s.method : "失败：" + err;
            Log.i(TAG, "SET " + s.module + "/" + s.service + "/" + s.method
                    + " body=" + payload + " -> " + msg);
            ui.post(() -> {
                toast(msg);
                if (status != null) {
                    status.setText(msg + "  " + payload);
                    status.setTextColor(ok ? 0xFF4CAF50 : 0xFFE53935);
                }
            });
        }, "q07-set").start();
    }

    private static boolean isService2Module(String m) {
        if (m == null) return false;
        switch (m) {
            case "event_module":
            case "net_setting":
            case "audio_module":
            case "phone_service":
            case "phone_setting_service":
            case "business_forward":
            case "gesture_module":
            case "sub_state_module":
            case "easter_egg_module":
            case "assist_service":
            case "personalized_module":
                return true;
        }
        return false;
    }

    private String caControl(String module, String service, String method, String json) {
        IBinder b = caBinder;
        if (isService2Module(module)) {
            IBinder b2 = caBinder2;
            if (b2 != null && b2.isBinderAlive()) b = b2;
        }
        // 云服务/单项迎宾闭锁音效由第三个 sdkservice 进程承载。
        if ("cloud_service".equals(module)) {
            IBinder b3 = caBinder3;
            if (b3 != null && b3.isBinderAlive()) b = b3;
        }
        if (b == null || !b.isBinderAlive()) return "CA 未连接";
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CA_IFACE);
            data.writeString(CA_CALLER);
            data.writeString(module);
            data.writeString(service);
            data.writeString(method);
            data.writeString(json);
            if (!b.transact(2, data, reply, 0)) return "transact=false";
            reply.readException();
            if (reply.readInt() == 0) return "服务端返回 null";
            reply.readString();
            String s = reply.readString();
            if (s == null) return null;
            s = s.trim();
            caLastRaw = s;
            Log.i(TAG, "SET raw " + module + "/" + service + "/" + method + " -> " + s);
            if (s.startsWith("{")) {
                JSONObject o = new JSONObject(s);
                int code = o.optInt("code", 0);
                if (code != 0) {
                    String m = o.optString("msg");
                    String cm = o.optString("codeMsg");
                    return "code=" + code + (m.isEmpty() ? "" : " " + m) + (cm.isEmpty() ? "" : " " + cm);
                }
                return null;
            }
            try {
                int code = Integer.parseInt(s);
                return code == 0 ? null : "code=" + code;
            } catch (Throwable ignored) {
                return null;   // 非 JSON、非数字：按成功处理，原文已写日志
            }
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /**
     * ICaSdkService.callServiceAsyn（transaction=1，oneway）：音效的 apply/download 等方法只在异步
     * 分发里实现，callServiceSync 对它们直接返回 0 而不执行。第六个参数必须是 ICASdkCallback Binder。
     */
    private String caCallAsync(String module, String service, String method, final String json) {
        IBinder b = caBinder;
        if (isService2Module(module)) {
            IBinder b2 = caBinder2;
            if (b2 != null && b2.isBinderAlive()) b = b2;
        }
        if ("cloud_service".equals(module)) {
            IBinder b3 = caBinder3;
            if (b3 != null && b3.isBinderAlive()) b = b3;
        }
        if (b == null || !b.isBinderAlive()) return "CA 未连接";
        final String tag = module + "/" + service + "/" + method + " " + json;
        android.os.Binder cb = new android.os.Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                    throws android.os.RemoteException {
                if (code == 1 || code == 2) {
                    data.enforceInterface("com.incall.apps.sdkservice.ICASdkCallback");
                    String msg = data.readString();
                    String line = (code == 1 ? "success " : "failed ") + msg;
                    caAsyncLast = tag + " -> " + line;
                    Log.i(TAG, "CA_ASYNC " + caAsyncLast);
                    if (tag.contains("single_alarm_service/apply_single_alarm")) {
                        int sc = soundBusyScene;
                        if (code == 1) {
                            final String okMsg = sc == 0
                                    ? (soundRestoring ? "车外迎宾已恢复原车「" + builtinSoundLabel(0, getOriginalSoundCode(0)) + "」" : "已应用到车外迎宾")
                                    : sc == 1
                                    ? (soundRestoring ? "闭锁已恢复原车「" + builtinSoundLabel(1, getOriginalSoundCode(1)) + "」" : "已应用到闭锁")
                                    : "音效设置完成";
                            ui.post(() -> toast(okMsg));
                        } else {
                            final String failMsg = (soundRestoring ? "恢复失败：" : "应用失败：") + msg;
                            ui.post(() -> toast(failMsg));
                        }
                        soundNotice = code == 1
                                ? (soundRestoring ? "车机设置恢复成功，正在回读并清空选择…" : "车辆返回成功，正在回读实际状态…")
                                : (soundRestoring ? "恢复车机设置失败：" + msg : "车辆应用失败：" + msg);
                        if (sc == 0 || sc == 1) setSoundStatus(sc, soundNotice);
                        if (code == 1) refreshVehicleSoundState();
                        else {
                            soundBusy = false;
                            soundBusyScene = -1;
                            soundRestoring = false;
                            refreshSoundUiSoon();
                        }
                    }
                    return true;
                }
                return super.onTransact(code, data, reply, flags);
            }
        };
        caPendingCallback = cb;
        caAsyncLast = tag + " -> 已发送，等待回调";
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(CA_IFACE);
            data.writeString(CA_CALLER);
            data.writeString(module);
            data.writeString(service);
            data.writeString(method);
            data.writeString(json);
            data.writeStrongBinder(cb);
            boolean sent = b.transact(1, data, null, 1);
            Log.i(TAG, "CA_ASYNC sent=" + sent + " " + tag);
            return sent ? null : "asyn transact=false";
        } catch (Throwable t) {
            return t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            data.recycle();
        }
    }

    // ================================================================ 悬浮窗页

    private void buildPanelPage(LinearLayout page) {
        LinearLayout st = card("运行状态");
        tvPanelStatus = tv("", 15, cText, false);
        tvPanelStatus.setLineSpacing(dp(4), 1f);
        st.addView(tvPanelStatus);
        page.addView(st);

        LinearLayout btnRow = hrow(st);
        addWide(btnRow, mkButton("显示面板", true), 1f);
        btnRow.getChildAt(btnRow.getChildCount() - 1).setOnClickListener(v -> {
            sp.edit().putBoolean("panel", true).apply();
            panel.show();
            syncPanelSwitch();
            toast("数据面板已显示");
        });
        addWide(btnRow, mkButton("隐藏", false), 1f);
        btnRow.getChildAt(btnRow.getChildCount() - 1).setOnClickListener(v -> {
            sp.edit().putBoolean("panel", false).apply();
            panel.hide();
            syncPanelSwitch();
            toast("数据面板已隐藏");
        });
        addWide(btnRow, mkButton("授权", false), 1f);
        btnRow.getChildAt(btnRow.getChildCount() - 1).setOnClickListener(v -> {
            try {
                ctx.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + ctx.getPackageName())));
            } catch (Throwable t) {
                toast("打不开悬浮窗设置：" + t.getClass().getSimpleName());
            }
        });

        LinearLayout lay = card("布局");
        swPanel = new Switch(ctx);
        styleSwitch(swPanel, "显示数据面板");
        swPanel.setChecked(sp.getBoolean("panel", true));
        swPanel.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean("panel", checked).apply();
            if (checked) panel.show(); else panel.hide();
        });
        lay.addView(swPanel);
        note(lay, "关掉后屏幕上不再显示数据面板（实时数据照常刷新）。");

        swEdit = new Switch(ctx);
        styleSwitch(swEdit, "编辑布局（可拖动面板）");
        swEdit.setChecked(sp.getBoolean("edit", false));
        swEdit.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean("edit", checked).apply();
            panel.setEditMode(checked);
            if (!panel.isShown() && sp.getBoolean("panel", true)) panel.show();
        });
        lay.addView(swEdit);
        note(lay, "打开编辑后：拖动面板可移动位置（蓝框提示）。\n摄像头窗口本身随时可拖，右下角方块缩放。位置和大小会自动保存。");

        lay.addView(ghost("恢复默认位置和大小", v -> {
            sp.edit().remove("panelX").remove("panelY").remove("panelW").remove("panelH")
                    .remove("camX").remove("camY").remove("camW").apply();
            panel.hide();
            panel.reloadLayout();
            if (sp.getBoolean("panel", true)) panel.show();
            panel.setAlpha(sp.getInt("alpha", 90) / 100f);
            camera.hide();
            camera.reloadLayout();
            camera.preconnect(preconnectMask());
            toast("已恢复默认布局");
        }));
        page.addView(lay);
    }

    private void syncPanelSwitch() {
        if (swPanel != null) {
            boolean on = sp.getBoolean("panel", true);
            if (swPanel.isChecked() != on) swPanel.setChecked(on);
        }
    }

    // ================================================================ 摄像头页

    private void buildCameraPage(LinearLayout page) {
        LinearLayout sw = card("开关");
        swCamera = new Switch(ctx);
        styleSwitch(swCamera, "总开关（启用侧摄像头）");
        swCamera.setChecked(cameraMasterOn());
        swCamera.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean("camera", checked).apply();
            if (!checked) {
                camera.hide();
                lastTurn = 0;
                turnOffAt = 0;
                handleHudTurn();
                if (!HudTestPush.isRunning()) camera.preconnect(0);
            } else {
                if (!HudTestPush.isRunning()) camera.preconnect(preconnectMask());
                handleTurn();
            }
        });
        sw.addView(swCamera);

        swCameraScreen = new Switch(ctx);
        styleSwitch(swCameraScreen, "车机画面显示（打转向灯时在中控屏显示）");
        swCameraScreen.setChecked(cameraScreenOn());
        swCameraScreen.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean("camera_screen", checked).apply();
            if (!checked) {
                camera.hide();
                lastTurn = 0;
                turnOffAt = 0;
            } else {
                handleTurn();
            }
            if (!HudTestPush.isRunning()) camera.preconnect(preconnectMask());
        });
        sw.addView(swCameraScreen);

        swCameraHud = new Switch(ctx);
        styleSwitch(swCameraHud, "HUD画面显示（打转向灯时投到 HUD）");
        swCameraHud.setChecked(cameraHudOn());
        swCameraHud.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean("camera_hud", checked).apply();
            if (checked) hudAutoPaused = false;
            handleHudTurn();
            if (!HudTestPush.isRunning()) camera.preconnect(preconnectMask());
        });
        sw.addView(swCameraHud);

        swHudSr = new Switch(ctx);
        styleSwitch(swHudSr, "HUD 同屏显示原车 SR（摄像头叠加在右侧）");
        swHudSr.setChecked(hudSrCoexist());
        swHudSr.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean("hud_sr_coexist", checked).apply();
            if (checked) hudAutoPaused = false;
            if (hudAutoSide != 0) {
                stopHudAutoStream(false);
                handleHudTurn();
            }
        });
        sw.addView(swHudSr);
        note(sw, "总开关关闭后下面两个都不生效，并释放侧摄像头 RTSP 预连。\n"
                + "车机画面显示 = 打转向灯时在中控屏弹出摄像头窗口。\n"
                + "HUD画面显示 = 打转向灯时自动把对应侧摄像头推到 HUD。\n"
                + "HUD 同屏显示原车 SR = 保留 HUD 原车 SR 画面，把摄像头缩小叠加在右侧区域；"
                + "关闭则维持旧版全屏摄像头画面（16:9、H=254 撑满、W=452）。"
                + "亮度只作用于摄像头画面。");

        LinearLayout pv = hrow(sw);
        addWide(pv, mkButton("预览左侧", false), 1f);
        pv.getChildAt(pv.getChildCount() - 1).setOnClickListener(
                v -> camera.show(CameraOverlay.SIDE_LEFT));
        addWide(pv, mkButton("预览右侧", false), 1f);
        pv.getChildAt(pv.getChildCount() - 1).setOnClickListener(
                v -> camera.show(CameraOverlay.SIDE_RIGHT));
        addWide(pv, mkButton("关闭", false), 0.7f);
        pv.getChildAt(pv.getChildCount() - 1).setOnClickListener(v -> camera.hide());
        page.addView(sw);

        LinearLayout mir = card("画面镜像");
        note(mir, "左右两侧各自设置。水平镜像 = 像后视镜；改完点下面的按钮生效。");

        final String[] modes = {"h", "none", "v", "hv"};
        final String[] modeLabels = {"水平镜像（像后视镜）— 默认", "不镜像（原样）", "垂直翻转", "水平 + 垂直（180°）"};
        final RadioGroup[] groups = new RadioGroup[2];
        String[] titles = {"左侧摄像头", "右侧摄像头"};
        final String[] mirKeys = {"mirror_left", "mirror_right"};
        for (int g = 0; g < 2; g++) {
            TextView lb = tv(titles[g], 15, cSub, false);
            mir.addView(lb);
            RadioGroup rg = new RadioGroup(ctx);
            rg.setOrientation(RadioGroup.VERTICAL);
            String curMode = sp.getString(mirKeys[g], "h");
            for (int i = 0; i < modes.length; i++) {
                RadioButton rb = radio(modeLabels[i], i, modes[i].equals(curMode));
                rb.setTag(modes[i]);
                rg.addView(rb);
            }
            mir.addView(rg);
            groups[g] = rg;
        }
        mir.addView(primary("应用镜像设置", v -> {
            String l = "h", r = "h";
            int i0 = groups[0].getCheckedRadioButtonId();
            if (i0 >= 0 && i0 < modes.length) l = modes[i0];
            int i1 = groups[1].getCheckedRadioButtonId();
            if (i1 >= 0 && i1 < modes.length) r = modes[i1];
            camera.setMirrorModes(l, r);
            toast("镜像设置已应用");
        }));
        page.addView(mir);

        LinearLayout cam = card("侧摄像头预连");
        note(cam, "预连 = 提前收流，打灯瞬间出画面。\n双路预连切换秒出；只预连一侧时另一侧要重连，会黑一下。");
        final String[] keys = {"both", "none", "left", "right"};
        final String[] labels = {"双路预连（推荐：切换秒出、不黑）",
                "不预连（切换要重连、会黑一下）", "只预连左侧", "只预连右侧"};
        rgPre = new RadioGroup(ctx);
        rgPre.setOrientation(RadioGroup.VERTICAL);
        for (int i = 0; i < keys.length; i++) {
            RadioButton rb = radio(labels[i], i, keys[i].equals(preconnect));
            rb.setTag(keys[i]);
            rgPre.addView(rb);
        }
        rgPre.setOnCheckedChangeListener((g, id) -> {
            RadioButton rb = g.findViewById(id);
            if (rb == null) return;
            preconnect = String.valueOf(rb.getTag());
            sp.edit().putString("preconnect", preconnect).apply();
            camera.hide();
            camera.preconnect(preconnectMask());
        });
        cam.addView(rgPre);
        page.addView(cam);

        LinearLayout offd = card("转向灯灭后延迟关闭");
        note(offd, "转向灯是闪的，程序本身有闪烁去抖。这里配的是灭灯后再额外保留多久，避免连续变道时窗口来回闪。");
        final int[] delayVals = {0, 500, 1000, 2000, 3000};
        final String[] delayLabels = {"立即关闭（默认）", "0.5 秒", "1 秒", "2 秒", "3 秒"};
        RadioGroup og = new RadioGroup(ctx);
        og.setOrientation(RadioGroup.VERTICAL);
        for (int i = 0; i < delayVals.length; i++) {
            og.addView(radio(delayLabels[i], i, delayVals[i] == delayMs));
        }
        og.setOnCheckedChangeListener((g, id) -> {
            if (id >= 0 && id < delayVals.length) {
                delayMs = delayVals[id];
                sp.edit().putInt("delay", delayMs).apply();
            }
        });
        offd.addView(og);
        page.addView(offd);
    }

    // ================================================================ 副驾屏页

    private RadioGroup castGroup;
    private final List<Display> castTargets = new ArrayList<>();

    private String displayLabel(Display d) {
        if (d.getDisplayId() == Display.DEFAULT_DISPLAY) return "中控屏（主屏）";
        String n = d.getName();
        if (n == null || n.trim().isEmpty()) n = "副驾屏";
        return n + "（id " + d.getDisplayId() + "）";
    }

    private void buildDisplayPage(LinearLayout page) {
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Display[] all = dm == null ? new Display[0] : dm.getDisplays();

        castTargets.clear();
        Display def = null;
        for (Display d : all) {
            if (d.getDisplayId() == Display.DEFAULT_DISPLAY) def = d;
            else castTargets.add(d);
        }
        // 中控屏也作为一个可选目标放在第一个；有其他屏时默认仍选副驾屏
        if (def != null) castTargets.add(0, def);

        if (castTargets.isEmpty()) {
            LinearLayout card = card("副驾屏");
            note(card, "没有检测到可用的屏幕。\n下面仍会列出应用图标 —— 点图标会尝试在主屏打开。");
            page.addView(card);
        } else {
            LinearLayout top = card("投到哪块屏");
            castGroup = new RadioGroup(ctx);
            castGroup.setOrientation(RadioGroup.VERTICAL);
            int checkedIdx = 0;
            for (int i = 0; i < castTargets.size(); i++) {
                if (castTargets.get(i).getDisplayId() != Display.DEFAULT_DISPLAY) {
                    checkedIdx = i;
                    break;
                }
            }
            for (int i = 0; i < castTargets.size(); i++) {
                castGroup.addView(radio(displayLabel(castTargets.get(i)), i, i == checkedIdx));
            }
            top.addView(castGroup);
            if (castTargets.size() <= 1) {
                note(top, "没有检测到副驾屏。选「中控屏」后点下面图标，会把应用直接打开到中控屏。");
            } else {
                note(top, "选好屏幕后，点下面的图标即可把那个应用打开到这块屏（也可以选「中控屏」在本屏打开）。");
            }
            page.addView(top);
        }

        LinearLayout grid = card("点图标投屏");
        PackageManager pm = ctx.getPackageManager();
        List<ResolveInfo> apps = pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        Collections.sort(apps, (x, y) -> {
            boolean ux = isUserApp(x), uy = isUserApp(y);
            if (ux != uy) return ux ? -1 : 1;
            return String.valueOf(x.loadLabel(pm)).compareToIgnoreCase(String.valueOf(y.loadLabel(pm)));
        });

        final int COLS = 6;
        LinearLayout row = null;
        int shown = 0;
        boolean sysHeaderAdded = false;
        for (final ResolveInfo ri : apps) {
            if (ri.activityInfo == null) continue;
            if (ctx.getPackageName().equals(ri.activityInfo.packageName)) continue;
            if (shown >= 60) break;
            if (!isUserApp(ri) && !sysHeaderAdded) {
                sysHeaderAdded = true;
                row = null;
                note(grid, "以下为系统应用");
            }
            if (row == null) {
                row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(0, dp(10), 0, 0);
                grid.addView(row);
            }
            row.addView(iconCell(ri, pm));
            shown++;
            if (shown % COLS == 0) row = null;
        }
        if (shown == 0) note(grid, "没查到可启动的应用。");
        page.addView(grid);
    }

    private boolean isUserApp(ResolveInfo ri) {
        try {
            android.content.pm.ApplicationInfo ai = ri.activityInfo.applicationInfo;
            if (ai == null) return false;
            int sys = android.content.pm.ApplicationInfo.FLAG_SYSTEM
                    | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
            return (ai.flags & sys) == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private LinearLayout iconCell(final ResolveInfo ri, PackageManager pm) {
        LinearLayout cell = new LinearLayout(ctx);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(dp(6), dp(6), dp(6), dp(6));
        cell.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ImageView iv = new ImageView(ctx);
        int sz = dp(52);
        iv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        try {
            iv.setImageDrawable(ri.loadIcon(pm));
        } catch (Throwable ignored) {
        }
        cell.addView(iv);

        TextView tv = new TextView(ctx);
        tv.setText(String.valueOf(ri.loadLabel(pm)));
        tv.setTextSize(11 * SCALE);
        tv.setTextColor(cText);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        cell.addView(tv);

        cell.setBackground(round(Color.TRANSPARENT, 0, 12));
        cell.setClickable(true);
        cell.setOnClickListener(v -> {
            int did = Display.DEFAULT_DISPLAY;
            if (!castTargets.isEmpty()) {
                int id = castGroup != null ? castGroup.getCheckedRadioButtonId() : -1;
                did = (id >= 0 && id < castTargets.size())
                        ? castTargets.get(id).getDisplayId() : castTargets.get(0).getDisplayId();
            }
            launchAppOnDisplay(ri.activityInfo, did);
        });
        return cell;
    }

    private void launchAppOnDisplay(ActivityInfo ai, int displayId) {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setComponent(new ComponentName(ai.packageName, ai.name))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            Bundle opts = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle();
            ctx.startActivity(i, opts);
            toast(displayId == Display.DEFAULT_DISPLAY ? "已在中控屏打开" : "已投到屏幕 " + displayId);
        } catch (Throwable t) {
            Log.e(TAG, "投屏失败", t);
            toast("投屏失败：" + t.getClass().getSimpleName() + "（该屏可能是私有的）");
        }
    }

    private void launchShellOnDisplay(Display d) {
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(ctx.getPackageName(), "com.lushu.q07shell.MainActivity"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            Bundle opts = ActivityOptions.makeBasic().setLaunchDisplayId(d.getDisplayId()).toBundle();
            ctx.startActivity(i, opts);
            toast("已在该屏打开");
        } catch (Throwable t) {
            toast("该屏打不开：" + t.getClass().getSimpleName());
        }
    }

    // ================================================================ 设置页

    // ================================================================ HUD 测试页

    private EditText hudNumEt(String value, boolean decimal) {
        EditText et = new EditText(ctx);
        et.setText(value);
        et.setInputType(decimal
                ? (InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL)
                : InputType.TYPE_CLASS_NUMBER);
        et.setSingleLine(true);
        et.setTextSize(15 * SCALE);
        et.setTextColor(cText);
        et.setHintTextColor(cSub);
        et.setBackground(round(cTabBg, cBorder, 10));
        et.setPadding(dp(10), dp(8), dp(10), dp(8));
        return et;
    }

    private static int parseIntOr(String s, int def) {
        try {
            if (s != null) {
                s = s.trim();
                if (!s.isEmpty()) return Integer.parseInt(s);
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    private static float parseFloatOr(String s, float def) {
        try {
            if (s != null) {
                s = s.trim();
                if (!s.isEmpty()) return Float.parseFloat(s);
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    /**
     * 压制/恢复系统导航服务的 HUD 推流（不杀导航服务）：
     * 注入 qnx_0x8010 事件让 navi.service 的 BizLaneServiceImpl 调
     * CanNative.SetHUDStatusInfo(resSwitch, resMode, resTopic)，hudDisplay=0 时原生地图停止往 10002 推 SR 画面。
     * 需要带上 res_lyrics_switch / res_hud_memory_switch，否则 sdkservice 的 PersonalizedModel 会因缺 key 崩溃。
     */
    private void suppressNaviHud(boolean suppress) {
        try {
            // qnx_0x8010 注入：res_topic=2 让 native CMapService 暂停渲染并停发 10002 的 cmd=3 SR 流；
            // 我们的 cmd=3 RGB565 流保持推送，实测 HUD 图像区仍由我们的帧驱动且流畅。
            // 停止时恢复 res_topic=0，native 重新推流。必须带 res_lyrics_switch / res_hud_memory_switch。
            String data = suppress
                    ? "{\"res_switch\":1,\"res_mode\":0,\"res_topic\":2,"
                    + "\"res_lyrics_switch\":0,\"res_hud_memory_switch\":0}"
                    : "{\"res_switch\":1,\"res_mode\":0,\"res_topic\":0,"
                    + "\"res_lyrics_switch\":0,\"res_hud_memory_switch\":0}";
            Intent si = new Intent();
            si.setComponent(new ComponentName("com.incall.apps.sdkservice",
                    "com.incall.apps.sdkservice.CaSdkService2"));
            si.putExtra("cmd", "post_event");
            si.putExtra("module", "event_module");
            si.putExtra("event", "qnx_0x8010");
            si.putExtra("data", data);
            ctx.startService(si);
            Log.i(TAG, "NaviHUD " + (suppress ? "suppress" : "restore") + " posted");
        } catch (Throwable t) {
            Log.w(TAG, "NaviHUD post: " + t);
        }
    }

    private void hudStatus(String s) {
        hudStatusText = s;
        if (tvHudStatus != null) tvHudStatus.setText(s);
    }

    private void hudStatusAsync(String s) {
        ui.post(() -> hudStatus(s));
    }

    private boolean hudMirrorH(int side) {
        String m = sp.getString(side == CameraOverlay.SIDE_LEFT ? "mirror_left" : "mirror_right", "h");
        return m != null && m.contains("h");
    }

    private boolean cameraMasterOn() {
        return sp.getBoolean("camera", true);
    }

    private boolean cameraScreenOn() {
        return sp.getBoolean("camera_screen", true);
    }

    private boolean cameraHudOn() {
        return sp.getBoolean("camera_hud", true);
    }

    private boolean hudSrCoexist() {
        return sp.getBoolean("hud_sr_coexist", true);
    }

    private void onLaneUnavailable(LaneSrCapture self, String why) {
        if (LaneSrCapture.get() != self) return;
        if (hudAutoSide == 0 || hudAutoSuppressed) return;
        int side = hudAutoSide;
        Log.w(TAG, "Lane SR unavailable (" + why + ") -> fallback camera-only side=" + side);
        hudAutoPlainFallback = true;
        HudTestPush.stop();
        hudAutoSide = 0;
        hudAutoSuppressed = false;
        hudAutoOffAt = 0;
        startHudAutoSide(side);
    }

    private void stopHudAutoStream(boolean updateStatus) {
        if (hudAutoSide == 0) return;
        int old = hudAutoSide;
        boolean wasSuppressed = hudAutoSuppressed;
        hudAutoSide = 0;
        hudAutoSuppressed = false;
        hudAutoPlainFallback = false;
        hudAutoOffAt = 0;
        Log.i(TAG, "HUD auto turn hide side=" + old + " suppressed=" + wasSuppressed);
        boolean viaBridge = hudAutoViaBridge;
        hudAutoViaBridge = false;
        if (viaBridge && !wasSuppressed) {
            HudTestPush.stopToPassthrough();
        } else {
            HudTestPush.stop();
        }
        if (camera != null) {
            try { camera.captureRelease(old); } catch (Throwable ignored) {}
        }
        if (wasSuppressed) suppressNaviHud(false);
        if (updateStatus) {
            hudStatusAsync(wasSuppressed
                    ? "HUD 画面显示已停止（系统 SR 推流已恢复）"
                    : "HUD 画面显示已停止");
        }
    }

    private boolean startHudAutoCompositeNow(int side, int fps, float bright) {
        try { HudProxyVpnService.start(ctx); } catch (Throwable ignored) {}
        int lv = sp.getInt("lane_view", LaneSrCapture.VIEW_HUD);
        LaneSrCapture lane = LaneSrCapture.ensure(ctx, lv, 250, 220, laneListener);
        if (lane == null) {
            try { HudProxyVpnService.stop(); } catch (Throwable ignored) {}
            return false;
        }
        int w = 753, h = 254;
        Log.i(TAG, "HUD auto turn composite side=" + side + " laneView=" + lane.getViewId()
                + " " + w + "x" + h + "@" + fps + " bright=" + bright);
        final int wantedSide = side;
        HudTestPush.setMaskOnly(false);
        hudAutoViaBridge = true;
        int src = side == CameraOverlay.SIDE_LEFT ? HudTestPush.SRC_CAM_LEFT : HudTestPush.SRC_CAM_RIGHT;
        HudTestPush.start(camera, src, w, h, fps, hudMirrorH(side), bright, () -> {
            if (hudAutoSide == wantedSide) {
                Log.i(TAG, "HUD first composite frame sent side=" + wantedSide);
            }
        }, lane);
        if (!hudDebugAuto) {
                    hudStatusAsync("摄像头页 HUD画面显示：原车SR + "
                            + (side == CameraOverlay.SIDE_LEFT ? "左侧" : "右侧") + "摄像头");
        }
        return true;
    }

    private void startHudAutoSide(int side) {
        boolean first = hudAutoSide == 0;
        hudAutoSide = side;
        if (first) hudAutoSuppressed = false;
        int src = side == CameraOverlay.SIDE_LEFT ? HudTestPush.SRC_CAM_LEFT : HudTestPush.SRC_CAM_RIGHT;
        int w, h, fps;
        float bright;
        if (hudDebugAuto) {
            w = hudRunW; h = hudRunH; fps = hudRunFps; bright = hudRunBright;
        } else {
            w = CAM_HUD_W; h = CAM_HUD_H; fps = CAM_HUD_FPS;
            bright = sp.getFloat("hud_bright", 1.5f);
        }
        // 正式转向灯联动：默认启用「原车 SR 同屏 + 摄像头叠加在右侧」。
        // 调试模式（HUD_TEST source=3）和车道捕获失败回退时保留旧的全屏摄像头逻辑。
        boolean composite = !hudDebugAuto && hudSrCoexist() && !hudAutoPlainFallback;
        if (composite) {
            final int preSide = side;
            if (camera != null && !camera.hasRenderedFrame(preSide)) {
                camera.warmCapture(preSide);
                if (!camera.hasRenderedFrame(preSide)) {
                    Log.i(TAG, "HUD auto turn prewarm camera side=" + preSide);
                    new Thread(() -> {
                        long end = System.currentTimeMillis() + 6000;
                        while (hudAutoSide == preSide && !hudAutoPaused
                                && System.currentTimeMillis() < end) {
                            if (camera.hasRenderedFrame(preSide)) break;
                            try { Thread.sleep(20); } catch (InterruptedException ie) { return; }
                        }
                        if (hudAutoSide != preSide || hudAutoPaused) return;
                        final boolean ready = camera.hasRenderedFrame(preSide);
                        ui.post(() -> {
                            if (hudAutoSide != preSide || hudAutoPaused) return;
                            Log.i(TAG, "HUD auto turn prewarm done side=" + preSide + " ready=" + ready);
                            if (startHudAutoCompositeNow(preSide, fps, bright)) return;
                            Log.w(TAG, "LaneSrCapture.ensure failed -> fallback camera-only");
                            hudAutoPlainFallback = true;
                            startHudAutoSide(preSide);
                        });
                    }, "q07-hud-prewarm").start();
                    return;
                }
            }
            if (startHudAutoCompositeNow(side, fps, bright)) return;
            Log.w(TAG, "LaneSrCapture.ensure failed -> fallback camera-only");
            hudAutoViaBridge = false;
            hudAutoPlainFallback = true;
        }

        Log.i(TAG, "HUD auto turn show side=" + side + " " + w + "x" + h
                + "@" + fps + " bright=" + bright + " debugAuto=" + hudDebugAuto);
        final int wantedSide = side;
        // 左摄像头通常没预连，启动要等 RTSP/解码出首帧；等首帧真正发出后再压制原车 SR，
        // 避免打灯后 HUD 先黑屏几秒。右侧预连也统一走这个时序（首帧 ~50ms）。
        HudTestPush.start(camera, src, w, h, fps, hudMirrorH(side), bright, () -> {
            if (hudAutoSide == wantedSide && !hudAutoSuppressed) {
                hudAutoSuppressed = true;
                Log.i(TAG, "HUD first frame sent -> suppress SR side=" + wantedSide);
                suppressNaviHud(true);
            }
        });
        if (!hudDebugAuto) {
            hudStatusAsync("摄像头页 HUD画面显示：正在推送" + (side == CameraOverlay.SIDE_LEFT ? "左侧" : "右侧") + "摄像头");
        }
    }

    /** 转向灯联动 HUD：摄像头页开关或 HUD 页调试联动任一开启时生效，灯灭（含延时）后停止并恢复 SR。 */
    private void handleHudTurn() {
        if (turn == 0) hudAutoPaused = false;
        boolean armed;
        if (hudDebugManual) {
            armed = false;
        } else if (hudDebugAuto) {
            armed = true;
        } else {
            armed = cameraMasterOn() && cameraHudOn();
        }
        if (!armed) {
            if (hudAutoSide != 0) stopHudAutoStream(false);
            return;
        }
        if (hudAutoPaused) return;
        int desired = turn == 1 ? CameraOverlay.SIDE_LEFT
                : turn == 2 ? CameraOverlay.SIDE_RIGHT : 0;
        if (desired != 0) {
            hudAutoOffAt = 0;
            if (hudAutoSide != desired) {
                startHudAutoSide(desired);
            }
        } else if (hudAutoSide != 0) {
            long now = System.currentTimeMillis();
            if (hudAutoOffAt == 0) {
                hudAutoOffAt = now + Math.max(0, delayMs);
                Log.i(TAG, "HUD auto turn off scheduled in " + delayMs + "ms side=" + hudAutoSide);
            } else if (now >= hudAutoOffAt) {
                stopHudAutoStream(true);
            }
        }
    }

    private void hudApplyAndStart() {
        int w = parseIntOr(hudW == null ? "" : hudW.getText().toString(), 452);
        int h = parseIntOr(hudH == null ? "" : hudH.getText().toString(), 254);
        int fps = parseIntOr(hudFps == null ? "" : hudFps.getText().toString(), 30);
        w = Math.max(64, Math.min(1920, w));
        h = Math.max(64, Math.min(1200, h));
        fps = Math.max(1, Math.min(1000, fps));
        float bright = parseFloatOr(hudBright == null ? "" : hudBright.getText().toString(), 1.5f);
        bright = Math.max(0.5f, Math.min(3.0f, bright));
        int src = 0;
        if (rgHudSrc != null) {
            int id = rgHudSrc.getCheckedRadioButtonId();
            if (id >= 201 && id <= 204) src = id - 201;
        }
        // 摄像头/转向灯联动：16:9 原比例，H 撑满（建议 254），W 按比例算
        if (src != 0) w = Math.round(h * 16f / 9f);
        if (hudW != null) hudW.setText(String.valueOf(w));
        if (hudH != null) hudH.setText(String.valueOf(h));
        if (hudFps != null) hudFps.setText(String.valueOf(fps));
        if (hudBright != null) hudBright.setText(String.format(Locale.US, "%.2f", bright));
        sp.edit().putInt("hud_w", w).putInt("hud_h", h).putInt("hud_fps", fps)
                .putInt("hud_src", src).putFloat("hud_bright", bright).apply();
        hudRunW = w; hudRunH = h; hudRunFps = fps; hudRunBright = bright;
        if (src == 3) {
            hudDebugAuto = true;
            hudDebugManual = false;
            hudAutoPaused = false;
            hudAutoSide = 0;
            hudAutoSuppressed = false;
            hudAutoPlainFallback = false;
            hudAutoOffAt = 0;
            HudTestPush.stop();
            suppressNaviHud(false);
            handleHudTurn();
            if (turn == 0 || hudAutoSide == 0) {
                hudStatusAsync("转向灯联动（调试）已开启：等待打灯（当前不压制系统 SR）");
            }
            return;
        }
        hudDebugAuto = false;
        hudDebugManual = true;
        hudAutoPaused = false;
        hudAutoSide = 0;
        hudAutoSuppressed = false;
        hudAutoPlainFallback = false;
        hudAutoOffAt = 0;
        hudAutoViaBridge = false;
        boolean mirrorH = true;
        if (src == 1) {
            mirrorH = hudMirrorH(CameraOverlay.SIDE_LEFT);
        } else if (src == 2) {
            mirrorH = hudMirrorH(CameraOverlay.SIDE_RIGHT);
        }
        LaneSrCapture.stop();
        suppressNaviHud(true);
        HudTestPush.start(camera, src, w, h, fps, mirrorH, bright);
    }

    private static final class HudPreviewView extends View {
        private Bitmap bmp;
        private byte[] upright;
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private float aspect = 250f / 220f;
        private final float maxHeightPx;

        HudPreviewView(Context c) {
            super(c);
            setBackgroundColor(Color.BLACK);
            android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
            maxHeightPx = Math.max(180f,
                    Math.min(520f * dm.density, dm.heightPixels * 0.5f));
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int w = View.MeasureSpec.getSize(widthSpec);
            if (View.MeasureSpec.getMode(widthSpec) == View.MeasureSpec.UNSPECIFIED || w <= 0) w = 753;
            int h = Math.max(1, Math.round(w / aspect));
            int maxH = Math.max(1, Math.round(maxHeightPx));
            if (h > maxH) h = maxH;
            setMeasuredDimension(w, h);
        }

        private void updateAspect(float a) {
            if (a > 0.05f && a < 20f && Math.abs(a - aspect) > 0.001f) {
                aspect = a;
                requestLayout();
            }
        }

        void setFrame(byte[] data, int w, int h) {
            if (data == null || w <= 0 || h <= 0) return;
            int row = w * 2;
            if (data.length < 6 + row * h) return;
            try {
                if (bmp == null || bmp.getWidth() != w || bmp.getHeight() != h
                        || bmp.getConfig() != Bitmap.Config.RGB_565) {
                    if (bmp != null) bmp.recycle();
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
                }
                if (upright == null || upright.length != row * h) upright = new byte[row * h];
                for (int y = 0; y < h; y++) {
                    System.arraycopy(data, 6 + (h - 1 - y) * row, upright, y * row, row);
                }
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(upright));
                updateAspect(w / (float) h);
                invalidate();
            } catch (Throwable ignored) {
            }
        }

        void setBitmap(Bitmap b) {
            if (b == null) return;
            if (bmp != null && bmp != b) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
            }
            bmp = b;
            upright = null;
            updateAspect(b.getWidth() / (float) Math.max(1, b.getHeight()));
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            Bitmap b = bmp;
            if (b == null) return;
            float s = Math.min(getWidth() / (float) b.getWidth(), getHeight() / (float) b.getHeight());
            float dx = (getWidth() - b.getWidth() * s) / 2f;
            float dy = (getHeight() - b.getHeight() * s) / 2f;
            c.save();
            c.translate(dx, dy);
            c.scale(s, s);
            c.drawBitmap(b, 0, 0, paint);
            c.restore();
        }

        @Override protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (bmp != null) {
                try { bmp.recycle(); } catch (Throwable ignored) {}
                bmp = null;
            }
        }
    }

    private void updateHudNavInfo(String json) {
        if (tvHudNav == null || json == null) return;
        StringBuilder sb = new StringBuilder();
        try {
            JSONObject o = new JSONObject(json);
            boolean en = o.optInt("navigation_enable", 0) == 1;
            int icon = o.optInt("navigation_icon", 0);
            int dist = o.optInt("distance_intersection", 0);
            String road = o.optString("nextRouteName", "");
            int rm = o.optInt("remain_mileage", 0);
            int rt = o.optInt("remain_time", 0);
            sb.append("导航=").append(en ? "开启" : "关闭")
                    .append("  转向图标=").append(icon).append(icon == 3 ? "（右转）" : "")
                    .append("  距离=").append(dist).append(" m\n");
            if (!road.isEmpty()) sb.append("路名=").append(road).append("\n");
            sb.append(String.format(Locale.US, "剩余=%.1f km / %d 分\n", rm / 1000f, rt / 60));
            sb.append("front_lane=").append(o.optString("front_lane"))
                    .append("  back_lane=").append(o.optString("back_lane"))
                    .append("  formway=").append(o.optInt("formway"))
                    .append("  lane_show=").append(o.optInt("lane_show_hide")).append("\n");
            sb.append("原始 JSON: ").append(json);
        } catch (Throwable t) {
            sb.append("导航数据: ").append(json);
        }
        tvHudNav.setText(sb.toString());
    }

    private void buildHudPage(LinearLayout page) {
        LinearLayout hijack = card("原车 HUD 流劫持");
        note(hijack, "打开开关后，本地 VPN 把原车导航发往 HUD 图像区的数据流劫持到本机并原样转发给真实 HUD；下方显示抓到的原始帧（实测 10002 只有 cmd=3 RGB565 250×220 的 SR/车道画面，约 20fps）。HUD 右侧的转向箭头/距离不走 10002 图像流，是 HUD/QNX 用 10001 的导航 JSON 本地绘制的，本页也一并拦截 10001 并显示抓到的导航数据。关闭后恢复原车直连。");
        swHudSniff = new Switch(ctx);
        styleSwitch(swHudSniff, "劫持原车 HUD 流（查看原车画面）");
        swHudSniff.setChecked(HudProxyVpnService.isSniffRunning());
        swHudSniff.setOnCheckedChangeListener((b, checked) -> {
            if (syncingSniffSwitch) return;
            if (checked) {
                try { HudTestPush.stop(); } catch (Throwable ignored) {}
                HudProxyVpnService.startSniff(ctx);
                if (tvHudSniff != null) tvHudSniff.setText("状态：正在启动原车流劫持...");
            } else {
                HudProxyVpnService.stop();
                if (tvHudSniff != null) tvHudSniff.setText("状态：已关闭");
            }
        });
        hijack.addView(swHudSniff);
        FrameLayout pbox = new FrameLayout(ctx);
        pbox.setBackgroundColor(Color.BLACK);
        HudPreviewView pv = new HudPreviewView(ctx);
        hudPreview = pv;
        pbox.addView(pv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
        TextView hint = tv("暂无原车流画面\n打开上方开关后显示原始帧", 13, 0xFF9AA0A6, false);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(24), 0, dp(24));
        hudPreviewHint = hint;
        pbox.addView(hint, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        hijack.addView(pbox, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        tvHudSniff = tv(HudProxyVpnService.isSniffRunning() ? "状态：劫持中" : "状态：未开启", 13, cSub, false);
        tvHudSniff.setTypeface(Typeface.MONOSPACE);
        tvHudSniff.setPadding(0, dp(6), 0, 0);
        hijack.addView(tvHudSniff);
        TextView navTitle = tv("HUD 右侧导航提示（10001 数据）", 14, cText, true);
        navTitle.setPadding(0, dp(10), 0, 0);
        hijack.addView(navTitle);
        tvHudNav = tv("等待原车导航提示数据...\n（右侧箭头/距离不是图像帧，是 HUD/QNX 根据 10001 导航 JSON 自己绘制的；打开开关后抓到更新时显示）", 13, cSub, false);
        tvHudNav.setTypeface(Typeface.MONOSPACE);
        tvHudNav.setLineSpacing(dp(2), 1f);
        hijack.addView(tvHudNav);
        page.addView(hijack);


        LinearLayout test = card("HUD 测试推流");
        note(test, "按 VPN 抓包实测的系统导航同款协议向 ws://172.16.119.2:10002 推送 cmd=3 原始 RGB565 帧：\n"
                + "0x7F 03 + uint16 小端宽 W + uint16 小端高 H + RGB565 小端像素（行序上下翻转匹配 HUD）。\n"
                + "可调画面来源、宽 W、高 H、帧率 FPS，点「开始 / 应用」生效；参数会自动记住。");

        LinearLayout srcBox = new LinearLayout(ctx);
        srcBox.setOrientation(LinearLayout.VERTICAL);
        srcBox.setPadding(0, dp(10), 0, 0);
        srcBox.addView(tv("画面来源", 13, cSub, false));
        rgHudSrc = new RadioGroup(ctx);
        rgHudSrc.setOrientation(RadioGroup.HORIZONTAL);
        final String[] srcLabels = {"测试图", "左摄像头", "右摄像头", "转向灯联动"};
        int curSrc = Math.max(0, Math.min(3, sp.getInt("hud_src", 0)));
        for (int i = 0; i < srcLabels.length; i++) {
            RadioButton rb = radio(srcLabels[i], 201 + i, i == curSrc);
            rgHudSrc.addView(rb);
        }
        rgHudSrc.setOnCheckedChangeListener((g, id) -> {
            if (id >= 201 && id <= 204) {
                sp.edit().putInt("hud_src", id - 201).apply();
            }
        });
        srcBox.addView(rgHudSrc);
        test.addView(srcBox);
        note(test, "测试图 = 预生成 RGB565 帧序列，帧号每发送一帧 +1（0..99 循环，丢帧会跳号，可用来观察 HUD 实际刷新）；"
                + "左/右摄像头 = 复用摄像头页已预连的隐藏解码窗口，16:9 原比例完整显示并转 RGB565；"
                + "转向灯联动 = 本页调试用；正式使用请到摄像头页打开「HUD画面显示」。\n"
                + "亮度输入框对摄像头画面实时生效（1.0=原图，越大越亮）。");

        LinearLayout row = hrow(test);
        String[][] specs = {
                {"宽 W（px，摄像头自动按比例）", "hud_w", "452", "int"},
                {"高 H（px，摄像头=254撑满）", "hud_h", "254", "int"},
                {"帧率 FPS", "hud_fps", "30", "int"},
                {"亮度（1=原图，实时）", "hud_bright", "1.5", "dec"}
        };
        EditText[] ets = new EditText[4];
        for (int i = 0; i < specs.length; i++) {
            boolean dec = "dec".equals(specs[i][3]);
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.addView(tv(specs[i][0], 13, cSub, false));
            String value;
            if (dec) {
                value = String.format(Locale.US, "%.2f", sp.getFloat(specs[i][1], 1.5f));
            } else {
                int def = i == 0 ? 452 : i == 1 ? 254 : 30;
                value = String.valueOf(sp.getInt(specs[i][1], def));
            }
            EditText et = hudNumEt(value, dec);
            box.addView(et, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            addWide(row, box, 1f);
            ets[i] = et;
        }
        hudW = ets[0];
        hudH = ets[1];
        hudFps = ets[2];
        hudBright = ets[3];
        hudBright.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                float b = parseFloatOr(s == null ? "" : s.toString(), 1.5f);
                b = Math.max(0.5f, Math.min(3.0f, b));
                hudRunBright = b;
                sp.edit().putFloat("hud_bright", b).apply();
                HudTestPush.setBrightness(b);
            }
        });

        LinearLayout btnRow = hrow(test);
        addWide(btnRow, mkButton("开始 / 应用", true), 1f);
        btnRow.getChildAt(btnRow.getChildCount() - 1).setOnClickListener(v -> hudApplyAndStart());
        addWide(btnRow, mkButton("停止", false), 0.8f);
        btnRow.getChildAt(btnRow.getChildCount() - 1).setOnClickListener(v -> {
            hudDebugAuto = false;
            hudDebugManual = false;
            hudAutoPaused = true;
            hudAutoSide = 0;
            hudAutoSuppressed = false;
            hudAutoPlainFallback = false;
            hudAutoOffAt = 0;
            HudTestPush.stop();
            suppressNaviHud(false);
            hudStatus("已停止（系统 SR 推流已恢复）");
            toast("HUD 推流已停止，系统 SR 推流已恢复");
        });

        tvHudStatus = tv(hudStatusText, 14, cText, false);
        tvHudStatus.setTypeface(Typeface.MONOSPACE);
        tvHudStatus.setLineSpacing(dp(3), 1f);
        tvHudStatus.setPadding(0, dp(8), 0, 0);
        test.addView(tvHudStatus);
        page.addView(test);

        HudTestPush.setListener(s -> ui.post(() -> {
            hudStatusText = s;
            if (tvHudStatus != null) tvHudStatus.setText(s);
            if (s.startsWith("出错") || s.startsWith("握手失败")) {
                hudAutoSuppressed = false;
                suppressNaviHud(false);
            }
        }));

        HudProxyVpnService.setSniffListener(new HudProxyVpnService.SniffListener() {
            @Override public void onMessage(int cmd, int totalLen, byte[] payload, int w, int h) {
                final byte[] data = payload;
                ui.post(() -> {
                    if (cmd == 3 && w > 0 && h > 0 && data != null) {
                        if (tvHudSniff != null) {
                            tvHudSniff.setText(String.format(Locale.US,
                                    "状态：劫持中  cmd=3  %dx%d  %d B", w, h, totalLen));
                        }
                        if (curTab == 5 && hudPreview != null) {
                            hudPreview.setFrame(data, w, h);
                            if (hudPreviewHint != null) hudPreviewHint.setVisibility(View.GONE);
                        }
                    } else if (cmd == 2 && data != null && totalLen > 6) {
                        if (tvHudSniff != null) {
                            tvHudSniff.setText(String.format(Locale.US,
                                    "状态：劫持中  cmd=2 JPEG  %d B", totalLen));
                        }
                        if (curTab == 5 && hudPreview != null) {
                            try {
                                Bitmap bm = BitmapFactory.decodeByteArray(data, 6, totalLen - 6);
                                if (bm != null) {
                                    hudPreview.setBitmap(bm);
                                    if (hudPreviewHint != null) hudPreviewHint.setVisibility(View.GONE);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                });
            }

            @Override public void onNav(String json) {
                ui.post(() -> updateHudNavInfo(json));
            }

            @Override public void onState(boolean active, String msg) {
                ui.post(() -> {
                    syncingSniffSwitch = true;
                    if (swHudSniff != null) swHudSniff.setChecked(active);
                    syncingSniffSwitch = false;
                    if (tvHudSniff != null && msg != null) tvHudSniff.setText("状态：" + msg);
                });
            }
        });

        LinearLayout pre = card("快速预设");
        note(pre, "点一下直接按预设参数开始推流，并同步填入上面的输入框。");
        final String[][] presets = {
                {"452×254 @20", "452", "254", "20"},
                {"452×254 @30", "452", "254", "30"},
                {"400×225 @20", "400", "225", "20"},
                {"400×225 @30", "400", "225", "30"},
                {"320×180 @20", "320", "180", "20"},
                {"320×180 @30", "320", "180", "30"}
        };
        LinearLayout pr = null;
        for (int i = 0; i < presets.length; i++) {
            final String[] p = presets[i];
            if (i % 2 == 0) pr = hrow(pre);
            Button b = mkButton(p[0], false);
            b.setOnClickListener(v -> {
                if (hudW != null) hudW.setText(p[1]);
                if (hudH != null) hudH.setText(p[2]);
                if (hudFps != null) hudFps.setText(p[3]);
                hudApplyAndStart();
            });
            addWide(pr, b, 1f);
        }
        page.addView(pre);
        note(page, "提示：摄像头/转向灯联动固定按 16:9 原比例编码：高度 H=254 撑满 HUD 可见高度，宽度 W 自动按比例算为 452，"
                + "完整显示不裁剪、不拉伸，HUD 两侧留边。\n"
                + "测试图可用任意 W/H；摄像头建议保持 H=254、20~30fps，尺寸越大数据量越大、延迟越高。\n"
                + "开始推流会自动暂停系统导航的 HUD SR 推流，停止后自动恢复。离开本页推流不会自动停止，需要点「停止」。");
    }

    private android.media.MediaPlayer soundPlayer;
    private String soundPreviewPath;
    private LinearLayout soundList;
    private static final String[] SOUND_SCENES = {"车外迎宾", "闭锁"};

    private void stopSound() {
        android.media.MediaPlayer p = soundPlayer;
        soundPlayer = null;
        soundPreviewPath = null;
        if (p != null) {
            p.setOnPreparedListener(null);
            p.setOnCompletionListener(null);
            p.setOnErrorListener(null);
            p.release();
        }
    }

    private void previewSound(java.io.File f) {
        stopSound();
        try {
            android.media.MediaPlayer p = new android.media.MediaPlayer();
            soundPlayer = p;
            soundPreviewPath = f.getAbsolutePath();
            p.setAudioAttributes(new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            p.setOnCompletionListener(done -> { if (soundPlayer == done) stopSound(); });
            p.setOnErrorListener((bad, what, extra) -> {
                if (soundPlayer == bad) { stopSound(); host.toast("试听失败：文件损坏或格式不受支持"); }
                return true;
            });
            p.setOnPreparedListener(ready -> {
                if (soundPlayer == ready) {
                    try { ready.start(); } catch (IllegalStateException e) { stopSound(); host.toast("无法开始试听"); }
                }
            });
            p.setDataSource(f.getAbsolutePath());
            p.prepareAsync();
            host.toast("正在试听上传原声（车外播放使用转换后的 WEM）");
        } catch (Exception e) { stopSound(); host.toast("试听失败：文件损坏、格式不受支持或已被移动"); }
    }

    private void togglePreview(java.io.File f) {
        if (f == null) return;
        android.media.MediaPlayer p = soundPlayer;
        if (p != null && f.getAbsolutePath().equals(soundPreviewPath)) {
            stopSound();
            host.toast("已停止试听");
            return;
        }
        previewSound(f);
    }

    private volatile String soundAppliedGuest = "读取中…";
    private volatile String soundAppliedLock = "读取中…";
    private volatile boolean soundBusy;
    private volatile String soundNotice = "";
    private volatile Runnable soundUiRefresh;
    private volatile int soundBusyScene = -1;
    private volatile String soundStatus0 = "";
    private volatile String soundStatus1 = "";
    private static final String SOUND_FALLBACK_GUEST = "210001-kongling";
    private static final String SOUND_FALLBACK_LOCK = "210002-yuanmu";
    private static final String SP_ORIGINAL_GUEST = "sound_original_guest_code";
    private static final String SP_ORIGINAL_LOCK = "sound_original_lock_code";
    private static final String[] SOUND_BUILTIN_SUFFIX = {"kongling", "jixie", "youya", "lingli", "yuanmu"};
    private static final String[] SOUND_BUILTIN_LABEL = {"空灵", "机械", "优雅", "灵力", "原木"};
    private volatile boolean soundRestoring;

    // 自定义上传音效库：WAV 存在 custom/wav/<id>.wav，车机内转换出的 Wwise Vorbis 存在 custom/wem/<id>.wem。
    private static final File VEHICLE_SOUND_RES_DIR =
            new File("/resources/custormer/ivi/sounds/alarm_sounds/laotietiaoyin");
    private static final String ANDROID_ENCODER_DIR = "/data/local/tmp/q07enc";
    private static final class CustomSound {
        final String id;
        final String name;
        final File wavFile;
        final File wemFile;
        CustomSound(String id, String name, File wavFile, File wemFile) {
            this.id = id; this.name = name; this.wavFile = wavFile; this.wemFile = wemFile;
        }
    }
    private final List<CustomSound> customSounds = new ArrayList<>();
    private final Object soundConvertLock = new Object();
    private volatile boolean showUploadPanel;
    private volatile String uploadNotice = "";
    private volatile String uploadAddress = "";
    private volatile java.net.ServerSocket uploadServer;
    private volatile boolean uploadServerRunning;
    private final Object soundBatchLock = new Object();
    private String soundUploadBatch = "";
    private int soundBatchTotal = 0;
    private int soundBatchDone = 0;
    private int soundBatchOk = 0;
    private int soundBatchFailed = 0;
    private int soundBatchRequests = 0;

    private String caReadLocalSp(String key) {
        String req = "{\"STR_KEY\":\"" + key + "\"}";
        String err = caControl("net_setting", "local_sp_service", "get_local_sp_string", req);
        if (err != null) return "读取失败（" + err + "）";
        String v = caLastRaw;
        return v == null || v.trim().isEmpty() ? "未设置" : v.trim();
    }

    private static String soundScenePrefix(int scene) {
        return scene == 0 ? "210001-" : "210002-";
    }

    private static boolean isBuiltinSoundCode(int scene, String code) {
        if (code == null) return false;
        String prefix = soundScenePrefix(scene);
        if (!code.startsWith(prefix)) return false;
        String suffix = code.substring(prefix.length());
        for (String s : SOUND_BUILTIN_SUFFIX) if (s.equals(suffix)) return true;
        return false;
    }

    private static String builtinSoundLabel(int scene, String code) {
        String prefix = soundScenePrefix(scene);
        if (code != null && code.startsWith(prefix)) {
            String suffix = code.substring(prefix.length());
            for (int i = 0; i < SOUND_BUILTIN_SUFFIX.length; i++) {
                if (SOUND_BUILTIN_SUFFIX[i].equals(suffix)) return SOUND_BUILTIN_LABEL[i];
            }
        }
        return code == null || code.isEmpty() ? "原车音效" : code;
    }

    private String originalSoundKey(int scene) {
        return scene == 0 ? SP_ORIGINAL_GUEST : SP_ORIGINAL_LOCK;
    }

    /** 每辆车、每个场景第一次看到非自定义的原车内置音效时保存下来；以后恢复就用它，而不是写死出厂值。 */
    private void rememberOriginalIfBuiltin(int scene, String code) {
        if (!isBuiltinSoundCode(scene, code)) return;
        String key = originalSoundKey(scene);
        String old = sp.getString(key, "");
        if (!code.equals(old)) {
            sp.edit().putString(key, code).apply();
            Log.i(TAG, "sound original snapshot scene=" + scene + " code=" + code + " (" + builtinSoundLabel(scene, code) + ")");
        }
    }

    private String getOriginalSoundCode(int scene) {
        String key = originalSoundKey(scene);
        String saved = sp.getString(key, "");
        if (isBuiltinSoundCode(scene, saved)) return saved;
        return scene == 0 ? SOUND_FALLBACK_GUEST : SOUND_FALLBACK_LOCK;
    }

    private void refreshVehicleSoundState() {
        new Thread(() -> {
            String guests = caReadLocalSp("KEY_SP_APPLIED_GUESTS_CODE");
            String lock = caReadLocalSp("KEY_SP_APPLIED_LOCK_CODE");
            soundAppliedGuest = guests;
            soundAppliedLock = lock;
            boolean failed = guests.contains("失败") || lock.contains("失败");
            if (!failed) {
                rememberOriginalIfBuiltin(0, guests);
                rememberOriginalIfBuiltin(1, lock);
            }
            soundNotice = failed ? "车辆回读失败，请点击刷新重试。" : "车辆回读完成。";
            if (failed) {
                soundBusy = false;
                soundBusyScene = -1;
                soundRestoring = false;
            } else if (soundBusyScene == 0) {
                soundBusy = false;
                soundBusyScene = -1;
                if (soundRestoring) {
                    soundRestoring = false;
                    soundStatus0 = "已恢复原车设置（" + builtinSoundLabel(0, getOriginalSoundCode(0)) + "），自定义音效选择已清空。";
                    uploadNotice = "迎宾已恢复车机设置；未被其他场景使用的音效都可以删除。";
                } else {
                    soundStatus0 = "应用成功，车辆回读：" + guests;
                }
            } else if (soundBusyScene == 1) {
                soundBusy = false;
                soundBusyScene = -1;
                if (soundRestoring) {
                    soundRestoring = false;
                    soundStatus1 = "已恢复原车设置（" + builtinSoundLabel(1, getOriginalSoundCode(1)) + "），自定义音效选择已清空。";
                    uploadNotice = "闭锁已恢复车机设置；未被其他场景使用的音效都可以删除。";
                } else {
                    soundStatus1 = "应用成功，车辆回读：" + lock;
                }
            } else if (!soundBusy) {
                soundStatus0 = "已回读车辆当前值。";
                soundStatus1 = "已回读车辆当前值。";
            }
            Runnable r = soundUiRefresh;
            if (r != null) ui.post(r);
        }, "q07-sound-read").start();
    }

    private void setSoundStatus(int scene, String text) {
        if (scene == 0) soundStatus0 = text; else soundStatus1 = text;
    }

    private void refreshSoundUiSoon() {
        Runnable r = soundUiRefresh;
        if (r != null) ui.post(r);
    }

    private void applyVehicleSound(int scene, String code) {
        if (soundBusy) return;
        soundBusy = true;
        soundBusyScene = scene;
        soundNotice = soundRestoring
                ? "正在恢复" + SOUND_SCENES[scene] + "车机设置…"
                : "正在应用到" + SOUND_SCENES[scene] + "：" + code + " …";
        setSoundStatus(scene, soundNotice);
        refreshSoundUiSoon();
        String err = caCallAsync("cloud_service", "single_alarm_service", "apply_single_alarm",
                "{\"spu_code\":\"" + code + "\"}");
        if (err != null) {
            soundBusy = false;
            soundBusyScene = -1;
            soundRestoring = false;
            soundNotice = "发送失败：" + err;
            setSoundStatus(scene, soundNotice);
            refreshSoundUiSoon();
        }
    }

    /** 真正把该场景恢复为本车之前记录的原车内置音效；没有历史快照时才回退到已知出厂值。成功后清空自定义选择。 */
    private void restoreVehicleSound(int scene) {
        if (soundBusy) return;
        String original = getOriginalSoundCode(scene);
        soundRestoring = true;
        applyVehicleSound(scene, original);
    }

    // ================================================================ 自定义上传音效库

    private File soundWavDir() {
        File d = new File(host.pluginDir(), "custom/wav");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private File soundWemDir() {
        File d = new File(host.pluginDir(), "custom/wem");
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private static void copyLocalFile(File src, File dst) throws java.io.IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        java.io.FileInputStream in = new java.io.FileInputStream(src);
        java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
        try {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            try { in.close(); } catch (Throwable ignored) {}
            try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private static void deleteLocalTree(File f) {
        if (f == null || !f.exists()) return;
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) deleteLocalTree(c);
        f.delete();
    }

    private void loadCustomLibrary() {
        synchronized (customSounds) {
            customSounds.clear();
            File wemDir = soundWemDir();
            File wavDir = soundWavDir();
            File[] fs = wemDir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String fn = f.getName();
                    if (!f.isFile() || !fn.endsWith(".wem")) continue;
                    String id = fn.substring(0, fn.length() - 4);
                    String name = sp.getString("custom_sound_name_" + id, id);
                    if ("xiaoxin".equals(id) && "xiaoxin".equals(name)) name = "蜡笔小新 呱呱呱";
                    File source = new File(wavDir, id + ".wav");
                    if (!source.isFile()) source = new File(wavDir, id + ".mp3");
                    customSounds.add(new CustomSound(id, name, source, f));
                }
                Collections.sort(customSounds, (a, b) -> {
                    long ta = sp.getLong("custom_sound_time_" + a.id, 0);
                    long tb = sp.getLong("custom_sound_time_" + b.id, 0);
                    if (ta != tb) return Long.compare(tb, ta);
                    return a.name.compareToIgnoreCase(b.name);
                });
            }
        }
    }

    /** 启动时清理没有对应 WEM 的孤儿源文件/偏好记录，以及旧“本地试听”遗留选择键；不动当前音效库。 */
    private void cleanupOrphanSoundAssets() {
        File wemDir = soundWemDir();
        File wavDir = soundWavDir();
        java.util.HashSet<String> keep = new java.util.HashSet<>();
        File[] wems = wemDir.listFiles();
        if (wems != null) {
            for (File f : wems) {
                String fn = f.getName();
                if (f.isFile() && fn.endsWith(".wem") && fn.length() > 4) keep.add(fn.substring(0, fn.length() - 4));
            }
        }
        int removedSources = 0, removedPrefs = 0;
        File[] sources = wavDir.listFiles();
        if (sources != null) {
            for (File f : sources) {
                String fn = f.getName();
                String lower = fn.toLowerCase(Locale.ROOT);
                if (!f.isFile() || (!lower.endsWith(".wav") && !lower.endsWith(".mp3")) || fn.length() <= 4) continue;
                String id = fn.substring(0, fn.length() - 4);
                if (!keep.contains(id) && f.delete()) removedSources++;
            }
        }
        SharedPreferences.Editor editor = sp.edit();
        boolean prefChanged = false;
        for (String key : new ArrayList<>(sp.getAll().keySet())) {
            if (key.startsWith("custom_sound_name_")) {
                if (!keep.contains(key.substring("custom_sound_name_".length()))) {
                    editor.remove(key); removedPrefs++; prefChanged = true;
                }
            } else if (key.startsWith("custom_sound_time_")) {
                if (!keep.contains(key.substring("custom_sound_time_".length()))) {
                    editor.remove(key); removedPrefs++; prefChanged = true;
                }
            } else if ("local_sound_0".equals(key) || "local_sound_1".equals(key)) {
                editor.remove(key); removedPrefs++; prefChanged = true;
            }
        }
        if (prefChanged) editor.commit();
        if (removedSources > 0 || removedPrefs > 0) {
            Log.i(TAG, "sound orphan cleanup sources=" + removedSources + " prefs=" + removedPrefs);
        }
    }

    private String runAndroidEncoder(String[] cmd, File workDir) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        try (java.io.InputStream in = p.getInputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.length() < 6000) out.append(new String(buf, 0, n, "UTF-8"));
            }
        }
        if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new Exception("编码超时");
        }
        if (p.exitValue() != 0) throw new Exception(out.toString().trim());
        return out.toString();
    }

    private static byte[] pcm16WavHeader(int rate, int channels, long dataLength) {
        int blockAlign = channels * 2;
        int byteRate = rate * blockAlign;
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put((byte)'R').put((byte)'I').put((byte)'F').put((byte)'F');
        b.putInt((int)Math.min(0xFFFFFFFFL, dataLength + 36));
        b.put((byte)'W').put((byte)'A').put((byte)'V').put((byte)'E');
        b.put((byte)'f').put((byte)'m').put((byte)'t').put((byte)' ');
        b.putInt(16);
        b.putShort((short)1);
        b.putShort((short)channels);
        b.putInt(rate);
        b.putInt(byteRate);
        b.putShort((short)blockAlign);
        b.putShort((short)16);
        b.put((byte)'d').put((byte)'a').put((byte)'t').put((byte)'a');
        b.putInt((int)Math.min(0xFFFFFFFFL, dataLength));
        return b.array();
    }

    private String probeMp3(File file) throws Exception {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    long durUs = f.containsKey(android.media.MediaFormat.KEY_DURATION)
                            ? f.getLong(android.media.MediaFormat.KEY_DURATION) : 0;
                    return String.format(Locale.ROOT, "%.2f 秒 · MP3", durUs / 1000000.0);
                }
            }
            throw new Exception("MP3 中没有音频轨");
        } finally {
            try { ex.release(); } catch (Throwable ignored) {}
        }
    }

    /** 用 Android MediaExtractor + MediaCodec 将 MP3 解码为临时 PCM16 WAV，供车机本地 aoTuV 编码。 */
    private void decodeMp3ToWav(File mp3, File wav) throws Exception {
        android.media.MediaExtractor extractor = new android.media.MediaExtractor();
        android.media.MediaCodec codec = null;
        java.io.FileOutputStream out = null;
        boolean started = false;
        try {
            extractor.setDataSource(mp3.getAbsolutePath());
            int track = -1;
            android.media.MediaFormat fmt = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                android.media.MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(android.media.MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0) throw new Exception("MP3 中没有音频轨");
            extractor.selectTrack(track);
            String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
            codec = android.media.MediaCodec.createDecoderByType(mime);
            codec.configure(fmt, null, null, 0);
            codec.start();
            started = true;
            out = new java.io.FileOutputStream(wav);
            out.write(new byte[44]);
            int rate = fmt.containsKey(android.media.MediaFormat.KEY_SAMPLE_RATE)
                    ? fmt.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE) : 44100;
            int channels = fmt.containsKey(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                    ? fmt.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT) : 2;
            int pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT;
            long total = 0;
            boolean inputDone = false, outputDone = false;
            android.media.MediaCodec.BufferInfo info = new android.media.MediaCodec.BufferInfo();
            while (!outputDone) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10000);
                    if (inIdx >= 0) {
                        java.nio.ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                        int size = extractor.readSampleData(inBuf, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10000);
                if (outIdx == android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    android.media.MediaFormat of = codec.getOutputFormat();
                    if (of.containsKey(android.media.MediaFormat.KEY_SAMPLE_RATE))
                        rate = of.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(android.media.MediaFormat.KEY_CHANNEL_COUNT))
                        channels = of.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT);
                    if (of.containsKey(android.media.MediaFormat.KEY_PCM_ENCODING))
                        pcmEncoding = of.getInteger(android.media.MediaFormat.KEY_PCM_ENCODING);
                } else if (outIdx >= 0) {
                    java.nio.ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && (info.flags & android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
                            java.nio.FloatBuffer fb = outBuf.order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                            byte[] pcm = new byte[fb.remaining() * 2];
                            for (int i = 0; fb.hasRemaining(); i++) {
                                float v = Math.max(-1f, Math.min(1f, fb.get()));
                                int s = (int)(v * 32767f);
                                pcm[i * 2] = (byte)(s & 0xFF);
                                pcm[i * 2 + 1] = (byte)((s >> 8) & 0xFF);
                            }
                            out.write(pcm);
                            total += pcm.length;
                        } else if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_16BIT) {
                            byte[] pcm = new byte[info.size];
                            outBuf.get(pcm);
                            out.write(pcm);
                            total += pcm.length;
                        } else {
                            throw new Exception("不支持的 MP3 解码输出编码: " + pcmEncoding);
                        }
                        if (total > 16L * 1024 * 1024) throw new Exception("MP3 解码后音频过长（PCM 上限 16 MiB）");
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                }
            }
            out.close();
            out = null;
            if (total <= 0) throw new Exception("MP3 解码没有产生音频数据");
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(wav, "rw");
            try {
                raf.seek(0);
                raf.write(pcm16WavHeader(rate, channels, total));
            } finally { raf.close(); }
            Log.i(TAG, "MP3 decoded on device: rate=" + rate + " ch=" + channels + " pcmBytes=" + total);
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
            if (codec != null) {
                try { if (started) codec.stop(); } catch (Throwable ignored) {}
                try { codec.release(); } catch (Throwable ignored) {}
            }
            try { extractor.release(); } catch (Throwable ignored) {}
        }
    }

    private boolean beginSoundBatchItem(String batch, int count) {
        if (batch == null || batch.isEmpty()) return true;
        synchronized (soundBatchLock) {
            if (!batch.equals(soundUploadBatch)) {
                soundUploadBatch = batch;
                soundBatchTotal = Math.max(0, Math.min(5, count));
                soundBatchDone = 0;
                soundBatchOk = 0;
                soundBatchFailed = 0;
                soundBatchRequests = 0;
            }
            if (soundBatchRequests >= 5) return false;
            soundBatchRequests++;
            if (count > 0) soundBatchTotal = Math.min(5, count);
            return true;
        }
    }

    /** 多选上传时汇总整批转换结果；单文件上传保持原有简洁提示。 */
    private void finishSoundBatchItem(String batch, String name, boolean ok, String error) {
        boolean batchMode = batch != null && !batch.isEmpty();
        synchronized (soundBatchLock) {
            if (batchMode && batch.equals(soundUploadBatch)) {
                soundBatchDone++;
                if (ok) soundBatchOk++; else soundBatchFailed++;
                int total = Math.max(soundBatchTotal, soundBatchDone);
                StringBuilder sb = new StringBuilder();
                sb.append("批量处理 ").append(soundBatchDone).append("/").append(total)
                        .append("：成功 ").append(soundBatchOk);
                if (soundBatchFailed > 0) sb.append("，失败 ").append(soundBatchFailed);
                sb.append("。");
                if (soundBatchDone >= total) {
                    sb.append("批量转换完成，可在音效库中选择。");
                } else if (ok) {
                    sb.append("刚完成：“").append(name).append("”。");
                } else {
                    sb.append("“").append(name).append("”失败：").append(error == null ? "未知错误" : error);
                }
                uploadNotice = sb.toString();
            } else {
                uploadNotice = ok
                        ? "已添加“" + name + "”（WEM 转换完成）。在下方迎宾或闭锁的下拉列表选择即可应用。"
                        : "转换失败：" + (error == null ? "未知错误" : error);
            }
        }
        refreshSoundUiSoon();
    }

    /**
     * 获取车机本地转换程序。完整 carapp APK 把两个 arm64 ELF 作为 native libs 打包，
     * 安装时解压到 applicationInfo.nativeLibraryDir，可直接执行；旧动态宿主调试环境才回退 adb 推送目录。
     */
    private File findAndroidEncoder(String name) {
        try {
            String nativeDir = ctx.getApplicationInfo().nativeLibraryDir;
            if (nativeDir != null && !nativeDir.isEmpty()) {
                File bundled = new File(nativeDir, "lib" + name + ".so");
                if (bundled.isFile()) {
                    if (!bundled.canExecute()) bundled.setExecutable(true, false);
                    if (bundled.canExecute()) return bundled;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "find bundled encoder " + name + ": " + t);
        }
        File legacy = new File(ANDROID_ENCODER_DIR + "/bin/" + name);
        return legacy.isFile() && legacy.canExecute() ? legacy : null;
    }

    private void convertAndRegister(final String id, final String name, final File sourceFile, final String batch) {
        new Thread(() -> {
            synchronized (soundConvertLock) {
                uploadNotice = "正在车机本地转换（aoTuV-6.03）：“" + name + "” …";
                refreshSoundUiSoon();
                File tmpDir = new File(ctx.getCacheDir(), "sound-enc-" + id + "-" + System.nanoTime());
                try {
                    if (!tmpDir.mkdirs()) throw new Exception("无法创建临时目录");
                    File aotuv = findAndroidEncoder("aotuv_enc");
                    File wav2wem = findAndroidEncoder("wav2wem");
                    if (aotuv == null || wav2wem == null) {
                        throw new Exception("车机本地转换器缺失：完整 APK 应内置 nativeLibraryDir/libaotuv_enc.so 与 libwav2wem.so；旧动态宿主调试包才需要运行 tools/q07-enc-setup.ps1");
                    }
                    Log.i(TAG, "sound encoder paths: aotuv=" + aotuv.getAbsolutePath() + " wav2wem=" + wav2wem.getAbsolutePath());
                    File inputWav = sourceFile;
                    if (sourceFile.getName().toLowerCase(Locale.ROOT).endsWith(".mp3")) {
                        uploadNotice = "正在车机本地解码 MP3：“" + name + "” …";
                        refreshSoundUiSoon();
                        File decoded = new File(tmpDir, "decoded.wav");
                        decodeMp3ToWav(sourceFile, decoded);
                        inputWav = decoded;
                        uploadNotice = "MP3 已解码，正在车机本地转换（aoTuV-6.03）：“" + name + "” …";
                        refreshSoundUiSoon();
                    }
                    File ogg = new File(tmpDir, "voice.ogg");
                    File wem = new File(tmpDir, "voice.wem");
                    String out1 = runAndroidEncoder(new String[]{
                            aotuv.getAbsolutePath(), inputWav.getAbsolutePath(),
                            "-o", ogg.getAbsolutePath(), "-q", "0.5"}, tmpDir);
                    if (!ogg.isFile() || ogg.length() < 200) throw new Exception("aoTuV 编码失败 " + out1);
                    String out2 = runAndroidEncoder(new String[]{
                            wav2wem.getAbsolutePath(), ogg.getAbsolutePath(),
                            "-o", wem.getAbsolutePath()}, tmpDir);
                    if (!wem.isFile() || wem.length() < 200) throw new Exception("WEM 封装失败 " + out2);
                    File dst = new File(soundWemDir(), id + ".wem");
                    copyLocalFile(wem, dst);
                    sp.edit().putString("custom_sound_name_" + id, name)
                            .putLong("custom_sound_time_" + id, System.currentTimeMillis()).apply();
                    Log.i(TAG, "sound converted on-device aoTuV id=" + id + " name=" + name + " wem=" + dst.length());
                    finishSoundBatchItem(batch, name, true, null);
                } catch (Throwable t) {
                    Log.w(TAG, "sound convert failed: " + t);
                    // 失败时不留半成品：没有 WEM 的条目不会出现在音效库，源文件/偏好/可能的 WEM 都清掉。
                    try { if (sourceFile != null && sourceFile.exists()) sourceFile.delete(); } catch (Throwable ignored) {}
                    try {
                        File partial = new File(soundWemDir(), id + ".wem");
                        if (partial.exists()) partial.delete();
                    } catch (Throwable ignored) {}
                    try {
                        sp.edit().remove("custom_sound_name_" + id)
                                .remove("custom_sound_time_" + id).commit();
                    } catch (Throwable ignored) {}
                    finishSoundBatchItem(batch, name, false, t.getMessage());
                } finally {
                    deleteLocalTree(tmpDir);
                }
            }
        }, "q07-sound-convert-" + id).start();
    }

    private void deployAndApplyCustom(final int scene, final CustomSound cs) {
        if (soundBusy) return;
        if (cs == null || cs.wemFile == null || !cs.wemFile.isFile()) {
            setSoundStatus(scene, "找不到 WEM 文件，请重新上传。");
            refreshSoundUiSoon();
            return;
        }
        soundBusy = true;
        soundBusyScene = scene;
        setSoundStatus(scene, "已选择“" + cs.name + "”，正在部署到车辆…");
        refreshSoundUiSoon();
        new Thread(() -> {
            try {
                // 应用自定义前再确认一次车辆当前值：若当前仍是原车内置音效，刷新本车“原车快照”。
                try {
                    String current = caReadLocalSp(scene == 0 ? "KEY_SP_APPLIED_GUESTS_CODE" : "KEY_SP_APPLIED_LOCK_CODE");
                    rememberOriginalIfBuiltin(scene, current);
                } catch (Throwable ignored) {}
                if (!VEHICLE_SOUND_RES_DIR.isDirectory()) throw new Exception("厂商音效目录不可访问");
                String code = (scene == 0 ? "210001-" : "210002-") + cs.id;
                File dst = new File(VEHICLE_SOUND_RES_DIR, code + ".wem");
                copyLocalFile(cs.wemFile, dst);
                dst.setReadable(true, false);
                dst.setWritable(true, false);
                soundNotice = "正在应用到" + SOUND_SCENES[scene] + "：" + cs.name + " …";
                setSoundStatus(scene, soundNotice);
                refreshSoundUiSoon();
                String err = caCallAsync("cloud_service", "single_alarm_service", "apply_single_alarm",
                        "{\"spu_code\":\"" + code + "\"}");
                if (err != null) {
                    soundBusy = false;
                    soundBusyScene = -1;
                    setSoundStatus(scene, "发送失败：" + err);
                    refreshSoundUiSoon();
                }
            } catch (Throwable t) {
                soundBusy = false;
                soundBusyScene = -1;
                setSoundStatus(scene, "应用失败：" + t.getMessage());
                refreshSoundUiSoon();
            }
        }, "q07-sound-deploy-" + cs.id).start();
    }

    private boolean isCustomInUse(CustomSound cs) {
        if (cs == null) return true;
        String code = cs.id;
        return ("210001-" + code).equals(soundAppliedGuest)
                || ("210002-" + code).equals(soundAppliedLock);
    }

    private void confirmDeleteCustom(final CustomSound cs) {
        if (soundBusy || cs == null) return;
        if (isCustomInUse(cs)) {
            host.toast("该音效正在用于迎宾或闭锁，不能删除");
            return;
        }
        android.app.Activity activity = host.activity();
        if (activity == null || activity.isFinishing()) {
            host.toast("界面不在前台，请重新打开后再删除");
            return;
        }
        new android.app.AlertDialog.Builder(activity)
                .setTitle("删除自定义音效")
                .setMessage("将彻底删除“" + cs.name + "”的源文件（MP3/WAV）、WEM、厂商资源副本和音效库记录。\n\n删除后无法恢复，确定继续吗？")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> deleteCustomSound(cs))
                .show();
    }

    private void deleteCustomSound(final CustomSound cs) {
        if (cs == null || soundBusy) return;
        soundBusy = true;
        soundBusyScene = -1;
        uploadNotice = "正在彻底删除“" + cs.name + "” …";
        refreshSoundUiSoon();
        new Thread(() -> {
            synchronized (soundConvertLock) {
                try {
                    // 删除前重新向车辆回读，杜绝刚切换为在用但界面尚未刷新时的误删。
                    String guests = caReadLocalSp("KEY_SP_APPLIED_GUESTS_CODE");
                    String lock = caReadLocalSp("KEY_SP_APPLIED_LOCK_CODE");
                    boolean inUse = ("210001-" + cs.id).equals(guests) || ("210002-" + cs.id).equals(lock);
                    if (inUse) {
                        uploadNotice = "“" + cs.name + "”正在被迎宾或闭锁使用，不能删除。请先切换到其他音效。";
                        refreshSoundUiSoon();
                        return;
                    }
                    stopSound();
                    // 1) 先删除厂商资源目录中该 id 的全部场景副本。若副本由 ADB/shell 创建，
                    //    app 在 sticky 目录里无权 unlink，此时立即中止，绝不先删本地造成半删除。
                    File[] resFiles = VEHICLE_SOUND_RES_DIR.listFiles();
                    if (resFiles != null) {
                        String suffix = "-" + cs.id + ".wem";
                        for (File f : resFiles) {
                            String fn = f.getName();
                            if (f.isFile() && (fn.equals(cs.id + ".wem") || fn.endsWith(suffix))) {
                                f.delete();
                            }
                        }
                    }
                    boolean resGone = true;
                    File[] resLeft = VEHICLE_SOUND_RES_DIR.listFiles();
                    if (resLeft != null) {
                        String suffixLeft = "-" + cs.id + ".wem";
                        for (File f : resLeft) {
                            if (f.isFile() && (f.getName().equals(cs.id + ".wem") || f.getName().endsWith(suffixLeft))) {
                                resGone = false;
                                break;
                            }
                        }
                    }
                    if (!resGone) {
                        throw new Exception("厂商资源副本无删除权限（可能是之前由 ADB 创建的文件），本次未删除本地文件；请用 ADB 清理 /resources/.../laotietiaoyin/*-" + cs.id + ".wem 后重试");
                    }
                    // 2) 音效库 WAV / WEM。
                    if (cs.wavFile != null && cs.wavFile.exists()) cs.wavFile.delete();
                    if (cs.wemFile != null && cs.wemFile.exists()) cs.wemFile.delete();
                    // 3) 转换临时目录（如有残留）。
                    File[] cacheFiles = ctx.getCacheDir().listFiles();
                    if (cacheFiles != null) {
                        for (File f : cacheFiles) {
                            if (f.getName().startsWith("sound-enc-" + cs.id + "-")) deleteLocalTree(f);
                        }
                    }
                    // 4) SharedPreferences 中该 id 的全部记录（名称、时间及其他可能字段）。
                    SharedPreferences.Editor editor = sp.edit();
                    for (String key : new ArrayList<>(sp.getAll().keySet())) {
                        if (key.contains(cs.id)) editor.remove(key);
                    }
                    editor.commit();
                    // 5) 内存列表立即移除并重新扫描，校验没有任何残留。
                    synchronized (customSounds) {
                        for (int i = customSounds.size() - 1; i >= 0; i--) {
                            if (customSounds.get(i).id.equals(cs.id)) customSounds.remove(i);
                        }
                    }
                    loadCustomLibrary();
                    boolean wavGone = cs.wavFile == null || !cs.wavFile.exists();
                    boolean wemGone = cs.wemFile == null || !cs.wemFile.exists();
                    boolean prefGone = true;
                    for (String key : sp.getAll().keySet()) if (key.contains(cs.id)) { prefGone = false; break; }
                    if (!wavGone || !wemGone || !prefGone) {
                        throw new Exception("部分本地文件或记录未能删除（WAV=" + wavGone + " WEM=" + wemGone + " 记录=" + prefGone + "）");
                    }
                    soundAppliedGuest = guests;
                    soundAppliedLock = lock;
                    uploadNotice = "已彻底删除“" + cs.name + "”：本地 WAV/WEM、厂商资源副本、临时目录与偏好记录均已清理。";
                    Log.i(TAG, "sound deleted id=" + cs.id + " name=" + cs.name);
                } catch (Throwable t) {
                    uploadNotice = "删除失败：" + t.getMessage();
                    Log.w(TAG, "sound delete failed id=" + cs.id + " " + t);
                } finally {
                    soundBusy = false;
                    soundBusyScene = -1;
                    refreshSoundUiSoon();
                }
            }
        }, "q07-sound-delete-" + cs.id).start();
    }

    private String pickCarIp() {
        String best = null;
        int bestScore = 99;
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis = java.net.NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (!(a instanceof java.net.Inet4Address) || a.isLoopbackAddress() || a.isLinkLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    int score = 9;
                    if (ip.startsWith("10.")) score = 0;
                    else if (ip.startsWith("192.168.")) score = 1;
                    else if (ip.startsWith("172.16.") || ip.startsWith("172.17.") || ip.startsWith("172.18.")
                            || ip.startsWith("172.19.") || ip.startsWith("172.2") || ip.startsWith("172.30.") || ip.startsWith("172.31.")) score = 5;
                    if (score < bestScore) { bestScore = score; best = ip; }
                }
            }
        } catch (Throwable ignored) {}
        return best == null ? "127.0.0.1" : best;
    }

    private String uploadPageHtml() {
        return UploadPage.html();
    }

    private static String readHttpLine(java.io.InputStream in) throws java.io.IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r' && b.size() < 16384) b.write(c);
            if (b.size() >= 16384) break;
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), "UTF-8");
    }

    /** 出错提前响应前把已声明的小请求体读掉，避免客户端看到 connection reset 而读不到错误文案。 */
    private static void drainHttpBody(java.io.InputStream in, long length) {
        if (length <= 0) return;
        byte[] skip = new byte[8192];
        long left = Math.min(length, SoundLibrary.LIMIT);
        try {
            while (left > 0) {
                int n = in.read(skip, 0, (int)Math.min(skip.length, left));
                if (n < 0) break;
                left -= n;
            }
        } catch (Throwable ignored) {}
    }

    private static void writeHttpResponse(java.io.OutputStream out, int code, String type, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes("UTF-8");
        String reason = code == 200 ? "OK" : code == 400 ? "Bad Request" : code == 404 ? "Not Found"
                : code == 405 ? "Method Not Allowed" : code == 413 ? "Payload Too Large"
                : code == 415 ? "Unsupported Media Type" : code == 500 ? "Internal Server Error" : "Error";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes("UTF-8"));
        out.write(bytes);
        out.flush();
    }

    private void handleUploadClient(java.net.Socket sock) {
        try (java.net.Socket s = sock) {
            s.setSoTimeout(15000);
            java.io.InputStream in = s.getInputStream();
            java.io.OutputStream out = s.getOutputStream();
            String first = readHttpLine(in);
            if (first == null) return;
            String[] req = first.split(" ");
            if (req.length < 2) return;
            String method = req[0], target = req[1];
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            String h;
            while ((h = readHttpLine(in)) != null && !h.isEmpty()) {
                int colon = h.indexOf(':');
                if (colon > 0) headers.put(h.substring(0, colon).trim().toLowerCase(Locale.ROOT), h.substring(colon + 1).trim());
            }
            if ("GET".equals(method)) {
                if ("/".equals(target) || target.startsWith("/?")) writeHttpResponse(out, 200, "text/html", uploadPageHtml());
                else writeHttpResponse(out, 404, "text/plain", "Not found");
                return;
            }
            if (!"POST".equals(method) || !target.startsWith("/upload")) {
                writeHttpResponse(out, 405, "text/plain", "Method Not Allowed");
                return;
            }
            long length;
            try { length = Long.parseLong(headers.getOrDefault("content-length", "0")); }
            catch (Throwable t) { length = 0; }
            if (length <= 0) {
                writeHttpResponse(out, 400, "text/plain", "失败：缺少 Content-Length 或请求体为空");
                return;
            }
            if (length > SoundLibrary.LIMIT) {
                writeHttpResponse(out, 413, "text/plain", "失败：音频文件应小于 8 MiB");
                return;
            }
            if (length < 16) {
                drainHttpBody(in, length);
                writeHttpResponse(out, 400, "text/plain", "失败：文件过小，不是有效的 MP3 / WAV");
                return;
            }
            String rawName = "自定义音效.wav";
            String batch = "";
            int batchCount = 0;
            int queryAt = target.indexOf('?');
            if (queryAt >= 0) {
                for (String part : target.substring(queryAt + 1).split("&")) {
                    int eq = part.indexOf('=');
                    if (eq <= 0) continue;
                    String key = part.substring(0, eq);
                    String value;
                    try { value = java.net.URLDecoder.decode(part.substring(eq + 1), "UTF-8"); }
                    catch (Throwable ignored) { continue; }
                    if ("name".equals(key)) rawName = value;
                    else if ("batch".equals(key)) batch = value;
                    else if ("count".equals(key)) {
                        try { batchCount = Integer.parseInt(value); } catch (Throwable ignored) { batchCount = 0; }
                    }
                }
            }
            if (batchCount > 5 || (!batch.isEmpty() && batchCount < 1)) {
                drainHttpBody(in, length);
                writeHttpResponse(out, 400, "text/plain", "失败：一次最多上传 5 个文件");
                return;
            }
            if (batchCount < 2) batch = "";
            if (!batch.isEmpty() && !beginSoundBatchItem(batch, batchCount)) {
                drainHttpBody(in, length);
                writeHttpResponse(out, 400, "text/plain", "失败：该批次超过 5 个文件");
                return;
            }
            rawName = rawName.replace('\\', '/');
            int slash = rawName.lastIndexOf('/');
            if (slash >= 0) rawName = rawName.substring(slash + 1);
            String display = rawName.trim();
            String lowerName = display.toLowerCase(Locale.ROOT);
            boolean isMp3 = lowerName.endsWith(".mp3");
            boolean isWav = lowerName.endsWith(".wav");
            if (!isMp3 && !isWav) {
                drainHttpBody(in, length);
                writeHttpResponse(out, 415, "text/plain", "失败：仅支持 MP3 和 WAV 两种格式");
                finishSoundBatchItem(batch, display, false, "仅支持 MP3 和 WAV 两种格式");
                return;
            }
            int extDot = display.lastIndexOf('.');
            if (extDot > 0) display = display.substring(0, extDot);
            if (display.isEmpty()) display = "自定义音效";
            if (display.length() > 48) display = display.substring(0, 48);
            String id = "u" + Long.toString(System.currentTimeMillis(), 36)
                    + Integer.toHexString((display + System.nanoTime()).hashCode());
            id = id.replaceAll("[^a-z0-9]", "");
            File source = new File(soundWavDir(), id + (isMp3 ? ".mp3" : ".wav"));
            byte[] buf = new byte[1 << 16];
            long left = length;
            java.io.FileOutputStream fo = new java.io.FileOutputStream(source);
            try {
                while (left > 0) {
                    int n = in.read(buf, 0, (int)Math.min(buf.length, left));
                    if (n < 0) break;
                    fo.write(buf, 0, n);
                    left -= n;
                }
                fo.flush();
            } finally { fo.close(); }
            if (left != 0) {
                source.delete();
                writeHttpResponse(out, 400, "text/plain", "失败：上传中断");
                finishSoundBatchItem(batch, display, false, "上传中断");
                return;
            }
            String desc;
            try {
                desc = isMp3 ? probeMp3(source) : SoundLibrary.describe(source);
            }
            catch (Exception e) {
                source.delete();
                writeHttpResponse(out, 400, "text/plain", "失败：不是可用的 " + (isMp3 ? "MP3" : "WAV") + "（" + e.getMessage() + "）");
                finishSoundBatchItem(batch, display, false, "不是可用的 " + (isMp3 ? "MP3" : "WAV") + "：" + e.getMessage());
                return;
            }
            Log.i(TAG, "sound upload received id=" + id + " name=" + display + " bytes=" + source.length() + " " + desc);
            sp.edit().putString("custom_sound_name_" + id, display).apply();
            writeHttpResponse(out, 200, "text/plain", "上传成功：" + display + "（" + desc + "）\n车机正在转换为 WEM，稍候在页面下方下拉选择。");
            convertAndRegister(id, display, source, batch);
        } catch (Throwable t) {
            Log.w(TAG, "sound upload client: " + t);
        }
    }

    private void startUploadServer() {
        if (uploadServerRunning) return;
        uploadServerRunning = true;
        uploadAddress = "http://" + pickCarIp() + ":8787/";
        uploadNotice = "上传服务已启动（仅展开上传面板时运行），等待上传 MP3/WAV，最多 5 个…";
        new Thread(() -> {
            try {
                java.net.ServerSocket ss = new java.net.ServerSocket(8787);
                uploadServer = ss;
                while (uploadServerRunning) {
                    java.net.Socket s = ss.accept();
                    new Thread(() -> handleUploadClient(s), "q07-sound-upload").start();
                }
            } catch (Throwable t) {
                if (uploadServerRunning) {
                    uploadNotice = "上传服务启动失败：" + t.getMessage();
                    refreshSoundUiSoon();
                }
            } finally {
                uploadServerRunning = false;
                uploadServer = null;
            }
        }, "q07-sound-upload-accept").start();
    }

    private void stopUploadServer() {
        uploadServerRunning = false;
        java.net.ServerSocket ss = uploadServer;
        uploadServer = null;
        if (ss != null) try { ss.close(); } catch (Throwable ignored) {}
    }

    private void renderSceneSoundCard(LinearLayout parent, final int scene) {
        final String prefix = scene == 0 ? "210001-" : "210002-";
        String applied = scene == 0 ? soundAppliedGuest : soundAppliedLock;
        final java.util.List<CustomSound> snapshot;
        synchronized (customSounds) { snapshot = new ArrayList<>(customSounds); }
        LinearLayout card = card(SOUND_SCENES[scene]);
        TextView heading = (TextView) card.getChildAt(0);
        card.removeView(heading);
        card.setPadding(dp(16), dp(6), dp(16), dp(14));
        LinearLayout header = hrow(card);
        header.setPadding(0, 0, 0, 0);
        addWide(header, heading, 1f);
        Button restore = ghost("恢复车机设置",
                v -> restoreVehicleSound(scene));
        restore.setTextSize(13 * SCALE);
        restore.setPadding(dp(8), 0, dp(8), 0);
        restore.setBackground(new RippleDrawable(ColorStateList.valueOf(cRipple),
                round(Color.TRANSPARENT, 0, 10), null));
        restore.setContentDescription(SOUND_SCENES[scene] + "，恢复车机设置");
        header.addView(restore, new LinearLayout.LayoutParams(-2, dp(46)));
        final java.util.List<String> labels = new ArrayList<>();
        labels.add("选择音效");
        for (CustomSound cs : snapshot) labels.add(cs.name);
        final android.widget.ArrayAdapter<String> adapter =
                new android.widget.ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, labels) {
                    @Override public View getView(int position, View convertView, ViewGroup parentView) {
                        View v = super.getView(position, convertView, parentView);
                        if (v instanceof TextView) {
                            TextView t = (TextView) v;
                            t.setText(labels.get(position));
                            t.setTextColor(cText);
                            t.setTextSize(16 * SCALE);
                            t.setTypeface(Typeface.DEFAULT_BOLD);
                            t.setSingleLine(true);
                            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
                            t.setPadding(dp(10), dp(10), dp(6), dp(10));
                        }
                        return v;
                    }
                    @Override public View getDropDownView(int position, View convertView, ViewGroup parentView) {
                        View v = super.getDropDownView(position, convertView, parentView);
                        if (v instanceof TextView) {
                            TextView t = (TextView) v;
                            t.setText(labels.get(position));
                            t.setTextColor(cText);
                            t.setTextSize(16 * SCALE);
                            t.setTypeface(Typeface.DEFAULT_BOLD);
                            t.setBackgroundColor(cCard);
                            t.setPadding(dp(16), dp(14), dp(16), dp(14));
                        }
                        return v;
                    }
                };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        final android.widget.Spinner spinner = new android.widget.Spinner(ctx);
        spinner.setAdapter(adapter);
        spinner.setMinimumHeight(dp(52));
        spinner.setBackgroundTintList(ColorStateList.valueOf(cAccent));
        int selected = 0;
        if (applied != null && applied.startsWith(prefix)) {
            String id = applied.substring(prefix.length());
            for (int i = 0; i < snapshot.size(); i++) {
                if (snapshot.get(i).id.equals(id)) { selected = i + 1; break; }
            }
        }
        spinner.setSelection(selected, false);
        spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> p, View view, int position, long rowId) {
                if (position <= 0 || position - 1 >= snapshot.size()) return;
                CustomSound cs = snapshot.get(position - 1);
                String targetCode = prefix + cs.id;
                String current = scene == 0 ? soundAppliedGuest : soundAppliedLock;
                if (targetCode.equals(current)) return;
                deployAndApplyCustom(scene, cs);
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> p) {}
        });
        LinearLayout selector = new LinearLayout(ctx);
        selector.setBackground(round(cBg, cBorder, 12));
        selector.setPadding(dp(6), 0, dp(6), 0);
        selector.addView(spinner, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout controls = hrow(card);
        controls.setPadding(0, dp(4), 0, 0);
        addWide(controls, selector, 1f);
        Button refresh = ghost("刷新", v -> refreshVehicleSoundState());
        refresh.setContentDescription("刷新" + SOUND_SCENES[scene]);
        refresh.setBackground(new RippleDrawable(ColorStateList.valueOf(cRipple),
                round(darkNow ? 0x244C8DFF : 0x112563EB, 0, 12), null));
        controls.addView(refresh, new LinearLayout.LayoutParams(dp(82), dp(52)));
        String status = scene == 0 ? soundStatus0 : soundStatus1;
        if (status != null && (status.contains("失败") || status.contains("找不到"))) {
            note(card, status.contains("找不到") ? "音效文件缺失，请重新上传" : "操作失败，请刷新后重试");
        } else if (soundBusy && soundBusyScene == scene) {
            note(card, "正在应用…");
        }
        parent.addView(card);
    }

    private void renderSoundHub() {
        final LinearLayout list = soundList;
        if (list == null) return;
        soundUiRefresh = () -> renderSoundHub();
        loadCustomLibrary();
        final java.util.List<CustomSound> snapshot;
        synchronized (customSounds) { snapshot = new ArrayList<>(customSounds); }
        list.removeAllViews();

        boolean wide = ctx.getResources().getDisplayMetrics().widthPixels >= dp(820);
        LinearLayout scenes = new LinearLayout(ctx);
        scenes.setOrientation(wide ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        list.addView(scenes, new LinearLayout.LayoutParams(-1, -2));
        renderSceneSoundCard(scenes, 0);
        renderSceneSoundCard(scenes, 1);
        if (wide) {
            for (int i = 0; i < 2; i++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1f);
                lp.topMargin = dp(12);
                if (i == 0) lp.rightMargin = dp(12);
                scenes.getChildAt(i).setLayoutParams(lp);
            }
        }

        LinearLayout upload = card("自定义音效库");
        TextView title = (TextView) upload.getChildAt(0);
        upload.removeView(title);
        LinearLayout upHead = hrow(upload);
        upHead.setPadding(0, 0, 0, 0);
        title.setText("音效库  ·  " + snapshot.size() + " 首");
        title.setTextSize(18 * SCALE);
        addWide(upHead, title, 1f);
        Button uploadButton = mkButton(showUploadPanel ? "收起上传" : "上传音效", !showUploadPanel);
        uploadButton.setOnClickListener(v -> {
            showUploadPanel = !showUploadPanel;
            if (showUploadPanel) startUploadServer(); else stopUploadServer();
            renderSoundHub();
        });
        upHead.addView(uploadButton, new LinearLayout.LayoutParams(-2, -2));
        if (showUploadPanel) {
            note(upload, "连接同一热点后，在浏览器打开");
            upload.addView(tv(uploadAddress.isEmpty() ? "正在启动…" : uploadAddress, 16, cAccent, true));
            note(upload, "支持 MP3、WAV · 可多选，最多 5 个 · 单个文件小于 8 MiB");
        }
        if (uploadNotice != null && !uploadNotice.isEmpty()) note(upload, uploadNotice);
        LinearLayout lib = upload;
        if (snapshot.isEmpty()) {
            note(lib, "暂无音效，请先上传");
        } else {
            for (final CustomSound cs : snapshot) {
                View divider = new View(ctx);
                divider.setBackgroundColor(cBorder);
                LinearLayout.LayoutParams sep = new LinearLayout.LayoutParams(-1, dp(1));
                sep.topMargin = dp(10);
                lib.addView(divider, sep);
                LinearLayout row = hrow(lib);
                addWide(row, tv(cs.name, 16, cText, true), 1f);
                row.addView(ghost("试听原声", v -> {
                    if (cs.wavFile != null && cs.wavFile.isFile()) togglePreview(cs.wavFile);
                    else host.toast("找不到源文件（MP3/WAV），仅可应用已转换的 WEM。");
                }), new LinearLayout.LayoutParams(dp(104), -2));
                final boolean inUse = isCustomInUse(cs);
                final boolean deleteEnabled = !inUse && !soundBusy;
                Button deleteButton = ghost("删除", v -> confirmDeleteCustom(cs));
                deleteButton.setEnabled(deleteEnabled);
                deleteButton.setAlpha(deleteEnabled ? 1f : 0.35f);
                deleteButton.setTextColor(deleteEnabled ? 0xFFEF4444 : 0xFF6B7280);
                LinearLayout.LayoutParams removeLp = new LinearLayout.LayoutParams(dp(86), -2);
                removeLp.leftMargin = dp(8);
                row.addView(deleteButton, removeLp);
            }
        }
        list.addView(lib);
    }

    private void buildSoundSettings(LinearLayout page) {
        stopSound();
        soundList = new LinearLayout(ctx);
        soundList.setOrientation(LinearLayout.VERTICAL);
        page.addView(soundList, new LinearLayout.LayoutParams(-1, -2));
        renderSoundHub();
        refreshVehicleSoundState();
    }

    private void buildSettingsPage(LinearLayout page) {
        // 外观
        LinearLayout theme = card("外观");
        final String[] tKeys = {THEME_SYSTEM, THEME_DARK, THEME_LIGHT};
        final String[] tLabels = {"跟随系统", "深色", "浅色"};
        final RadioGroup tg = new RadioGroup(ctx);
        tg.setOrientation(RadioGroup.HORIZONTAL);
        for (int i = 0; i < tKeys.length; i++) {
            tg.addView(radio(tLabels[i], i, tKeys[i].equals(themeMode)));
        }
        theme.addView(tg);
        theme.addView(ghost("应用主题", v -> {
            int id = tg.getCheckedRadioButtonId();
            String key = (id >= 0 && id < tKeys.length) ? tKeys[id] : THEME_SYSTEM;
            sp.edit().putString("theme", key).apply();
            themeMode = key;
            resolveTheme();
            applyPalette();
            rebuildUi();
        }));
        page.addView(theme);

        // 屏幕
        LinearLayout scr = card("屏幕");
        note(scr, "点「在此屏打开」把这个界面投到那块屏上；「悬浮窗」= 数据面板也投一份过去。");
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Display[] displays = dm == null ? new Display[0] : dm.getDisplays();
        for (final Display d : displays) {
            boolean isDefault = d.getDisplayId() == Display.DEFAULT_DISPLAY;
            LinearLayout row = hrow(scr);
            TextView name = tv(d.getName() + "  （id " + d.getDisplayId() + "）"
                    + (isDefault ? "  [主屏]" : ""), 14, cText, false);
            addWide(row, name, 1.4f);
            Button open = mkButton("在此屏打开", false);
            open.setOnClickListener(v -> launchShellOnDisplay(d));
            addWide(row, open, 1f);
            if (!isDefault) {
                boolean auxOn = sp.getInt("aux_display", -1) == d.getDisplayId();
                Button bAux = mkButton(auxOn ? "悬浮窗 ✓" : "悬浮窗", auxOn);
                bAux.setOnClickListener(v -> {
                    boolean on = sp.getInt("aux_display", -1) != d.getDisplayId();
                    setAuxOverlay(d, on);
                    bAux.setText(on ? "悬浮窗 ✓" : "悬浮窗");
                });
                addWide(row, bAux, 1f);
            }
        }
        if (displays.length <= 1) note(scr, "当前只检测到 1 块屏。");
        page.addView(scr);

        // 开机自启
        LinearLayout boot = card("开机自启");
        swBoot = new Switch(ctx);
        styleSwitch(swBoot, "开机后自动预连摄像头 / 显示面板");
        swBoot.setChecked(sp.getBoolean("boot", true));
        swBoot.setOnCheckedChangeListener((b, checked) -> sp.edit().putBoolean("boot", checked).apply());
        boot.addView(swBoot);
        note(boot, "应用已注册开机广播并会拉起常驻服务；这里控制开机后是否自动预连摄像头。");
        page.addView(boot);

        // 系统减负（诊断类服务开关）
        LinearLayout perf = card("系统减负");
        Switch swDiag = new Switch(ctx);
        styleSwitch(swDiag, "停用诊断类服务（edcdiagnoseserver / logcollector / data-collect-center）");
        swDiag.setChecked(sp.getBoolean("perf_stop_diag", true));
        swDiag.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean("perf_stop_diag", checked).apply();
            applyDiagServiceSetting(checked);
            toast(checked ? "已停用诊断类服务" : "已恢复诊断类服务");
        });
        perf.addView(swDiag);
        note(perf, "只停纯日志/诊断采集服务，不影响导航、语音、摄像头、HUD 等任何功能；"
                + "关闭开关即恢复原厂状态，开机后自动按开关状态应用。");
        page.addView(perf);

        // 调试（无线 ADB）
        LinearLayout dbg = card("调试（无线 ADB）");
        note(dbg, "临时开启/关闭车机的无线 ADB（连不上电脑时很实用）。\n"
                + "需要 WRITE_SECURE_SETTINGS；若显示未授予，用电脑 ADB 执行一次：\n"
                + "adb shell pm grant " + ctx.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS\n"
                + "然后点「刷新状态」即可。升级/重装后可能需要重新授权。");
        tvAdbState = tv("读取中…", 13, cSub, false);
        tvAdbState.setLineSpacing(dp(3), 1f);
        tvAdbState.setPadding(0, dp(6), 0, 0);
        tvAdbState.setTypeface(Typeface.MONOSPACE);
        dbg.addView(tvAdbState);

        LinearLayout adbRow = hrow(dbg);
        addWide(adbRow, mkButton("开启无线 ADB", true), 1f);
        adbRow.getChildAt(adbRow.getChildCount() - 1).setOnClickListener(v -> wirelessAdb(true));
        addWide(adbRow, mkButton("关闭", false), 0.7f);
        adbRow.getChildAt(adbRow.getChildCount() - 1).setOnClickListener(v -> wirelessAdb(false));
        dbg.addView(ghost("刷新状态", v -> adbProbe()));
        page.addView(dbg);

        // 保活
        LinearLayout keep = card("保活");
        note(keep, "车机会休眠、也会回收后台进程。加入电池优化白名单能显著降低被杀的几率。");
        tvKeepState = tv("读取中…", 13, cSub, false);
        tvKeepState.setPadding(0, dp(6), 0, 0);
        keep.addView(tvKeepState);
        keep.addView(ghost("加入电池优化白名单", v -> requestIgnoreBattery()));
        page.addView(keep);

        // 权限入口（干净安装后方便直接跳系统授权页）
        LinearLayout perm = card("权限");
        note(perm, "首次安装建议依次授权：悬浮窗（必需）、通知监听（保活/媒体）、无障碍（保活）。");
        perm.addView(ghost("悬浮窗权限（必需）", v -> {
            try {
                ctx.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + ctx.getPackageName()))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable t) {
                toast("打不开悬浮窗设置");
            }
        }));
        perm.addView(ghost("通知监听权限", v -> {
            try {
                ctx.startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable t) {
                toast("打不开通知监听设置");
            }
        }));
        perm.addView(ghost("无障碍服务", v -> {
            try {
                ctx.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable t) {
                toast("打不开无障碍设置");
            }
        }));
        page.addView(perm);

        // 关于
        LinearLayout about = card("关于");
        note(about, "包名  " + ctx.getPackageName()
                + "\n版本  v" + appVersionName()
                + "\n说明  数据来自厂商 SOA；侧摄像头为 H.265 RTSP，自研播放器解码。");
        page.addView(about);

        ui.post(() -> {
            adbProbe();
            updateKeepState();
        });
    }

    private void setAuxOverlay(Display d, boolean on) {
        sp.edit().putInt("aux_display", on ? d.getDisplayId() : -1).apply();
        if (on) {
            panel.showAux(d);
            toast("悬浮窗已设到 display " + d.getDisplayId());
        } else {
            panel.hideAux();
            toast("副驾屏悬浮窗已关闭");
        }
    }

    private void restoreAux() {
        int id = sp.getInt("aux_display", -1);
        if (id < 0) return;
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(id);
            if (d != null) panel.showAux(d);
        } catch (Throwable ignored) {
        }
    }

    private void toast(final String s) {
        ui.post(() -> {
            try { host.toast(s); } catch (Throwable ignored) {}
        });
    }

    // ================================================================ 无线 ADB / 保活

    private static final String P_WRITE_SECURE = "android.permission.WRITE_SECURE_SETTINGS";

    private boolean hasSecureWrite() {
        try {
            return ctx.checkSelfPermission(P_WRITE_SECURE)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private void adbProbe() {
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            boolean perm = hasSecureWrite();
            sb.append("WRITE_SECURE_SETTINGS : ").append(perm ? "已授予 ✅" : "未授予 ❌").append('\n');
            try {
                android.content.ContentResolver cr = ctx.getContentResolver();
                sb.append("adb_enabled          : ")
                        .append(Settings.Global.getInt(cr, "adb_enabled", -1)).append('\n');
                sb.append("adb_wifi_enabled     : ")
                        .append(Settings.Global.getInt(cr, "adb_wifi_enabled", -1)).append('\n');
            } catch (Throwable t) {
                sb.append("读取设置失败: ").append(t.getClass().getSimpleName()).append('\n');
            }
            sb.append("service.adb.tcp.port : ").append(prop("service.adb.tcp.port")).append('\n');
            sb.append("本机 IP              : ").append(localIp()).append('\n');
            sb.append("连接命令             : adb connect ").append(localIp()).append(":5555");
            if (!perm) sb.append("\n\n（未授予权限 → 目前只能看状态；\n电脑 ADB 执行：pm grant " + ctx.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS）");
            final String s = sb.toString();
            ui.post(() -> { if (tvAdbState != null) tvAdbState.setText(s); });
        }, "adb-status").start();
    }

    private void wirelessAdb(final boolean on) {
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            if (!hasSecureWrite()) {
                sb.append("❌ 没有 WRITE_SECURE_SETTINGS 权限，无法开启。\n")
                        .append("用电脑 ADB 执行一次：\n")
                        .append("adb shell pm grant " + ctx.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS\n")
                        .append("然后点「刷新状态」。");
                final String s = sb.toString();
                ui.post(() -> { if (tvAdbState != null) tvAdbState.setText(s); });
                return;
            }
            try {
                sysPropSet("service.adb.tcp.port", on ? "5555" : "-1");
                sb.append("service.adb.tcp.port = ").append(on ? "5555" : "-1").append("  ✅\n");
                android.content.ContentResolver cr = ctx.getContentResolver();
                Settings.Global.putInt(cr, "adb_enabled", 0);
                Thread.sleep(300);
                Settings.Global.putInt(cr, "adb_enabled", on ? 1 : 0);
                sb.append("adb_enabled = ").append(on ? 1 : 0).append("  ✅\n");
                Settings.Global.putInt(cr, "adb_wifi_enabled", on ? 1 : 0);
                sb.append("adb_wifi_enabled = ").append(on ? 1 : 0).append("  ✅\n");
                sb.append("\n").append(on ? "无线 ADB 已开启" : "无线 ADB 已关闭");
                if (on) sb.append("\nadb connect ").append(localIp()).append(":5555");
            } catch (Throwable t) {
                sb.append("失败: ").append(t).append('\n');
            }
            final String s = sb.toString();
            ui.post(() -> { if (tvAdbState != null) tvAdbState.setText(s); });
        }, "adb-set").start();
    }

    private String prop(String k) {
        try {
            Class<?> spc = Class.forName("android.os.SystemProperties");
            Object v = spc.getMethod("get", String.class, String.class).invoke(null, k, "");
            return String.valueOf(v);
        } catch (Throwable t) {
            return "?";
        }
    }

    private void sysPropSet(String k, String v) throws Exception {
        Class<?> spc = Class.forName("android.os.SystemProperties");
        spc.getMethod("set", String.class, String.class).invoke(null, k, v);
    }

    /**
     * 开机/进程重建后自动重放零功能损失的日志减负项（log.tag 不持久）：
     * 压掉厂商 Info/Debug 级刷屏日志，不改任何功能，只影响 logcat 输出。
     * 直接写系统属性（本机 SELinux=Permissive）；失败不影响任何功能。
     */
    private static volatile boolean perfTuneStarted;

    private void applyPerfTuningOnce() {
        if (perfTuneStarted) return;
        perfTuneStarted = true;
        Thread t = new Thread(() -> {
            try {
                String[][] kv = {
                        {"log.tag.SoaBridgeAPI", "S"},
                        {"log.tag.Navigation", "S"},
                        {"log.tag.BC", "S"},
                        {"log.tag.SYS", "S"},
                        {"log.tag.MXNavi", "S"},
                        {"log.tag.automotive.soa@1.0-utils-impl", "W"},
                        {"log.tag.android.hardware.automotive.soabridge@1.0-service", "W"},
                        {"log.tag.newImssdklibrary", "W"},
                        {"log.tag.CaEvs", "W"},
                        {"log.tag.DataCollectProxy", "S"},
                        {"log.tag.AdasServiceEHR-D20251121", "S"},
                        {"log.tag.SoaBridge_Basc_APAAddlObj_Client", "S"},
                        {"log.tag.SoaBridge_Basc_HZPParkInteract_Client", "S"},
                        {"log.tag.SoaBridge_Basc_HZPMpgInteract_Client", "S"},
                        {"log.tag.SoaBridge_Basc_HZPMapMng_Client", "S"},
                        {"log.tag.SoaBridge_Basc_HZPRenderRS_Client", "S"},
                        {"log.tag.SoaBridge_Basc_VehSpd_Client", "S"},
                };
                int ok = 0;
                for (String[] p : kv) {
                    try {
                        sysPropSet(p[0], p[1]);
                        ok++;
                    } catch (Throwable ignored) {
                    }
                }
                Log.i(TAG, "perf tuning reapplied " + ok + "/" + kv.length);
            } catch (Throwable e) {
                Log.w(TAG, "perf tuning failed: " + e);
            }
        }, "q07-perf-tune");
        t.setDaemon(true);
        t.start();
    }

    private static final String[] DIAG_SERVICES = {
            "edcdiagnoseserver", "logcollector", "data-collect-center"
    };

    /** 按设置里的开关停用/恢复诊断类服务。任何线程可调用。 */
    private void applyDiagServiceSetting(final boolean stop) {
        Thread t = new Thread(() -> {
            String key = stop ? "ctl.stop" : "ctl.start";
            for (String svc : DIAG_SERVICES) {
                try {
                    sysPropSet(key, svc);
                } catch (Throwable ignored) {
                }
            }
            Log.i(TAG, "diag services " + (stop ? "stop" : "start"));
        }, "q07-diag-toggle");
        t.setDaemon(true);
        t.start();
    }

    private String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> nis =
                    java.net.NetworkInterface.getNetworkInterfaces();
            String fallback = "?";
            while (nis != null && nis.hasMoreElements()) {
                java.net.NetworkInterface ni = nis.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a.isLoopbackAddress() || a instanceof java.net.Inet6Address) continue;
                    String ip = a.getHostAddress();
                    if (ip == null) continue;
                    if (ip.startsWith("192.168.") || ip.startsWith("10.")) return ip;
                    fallback = ip;
                }
            }
            return fallback;
        } catch (Throwable t) {
            return "?";
        }
    }

    private void requestIgnoreBattery() {
        try {
            ctx.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + ctx.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable t) {
            toast("打开失败，请手动在 系统设置→电池 里设置");
        }
    }

    private void updateKeepState() {
        if (tvKeepState == null) return;
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            boolean ok = pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
            tvKeepState.setText("当前状态：" + (ok ? "● 已在白名单（不易被杀）" : "○ 未加入（可能被系统回收）"));
        } catch (Throwable t) {
            tvKeepState.setText("当前状态：读取失败 " + t.getClass().getSimpleName());
        }
    }

    // ================================================================ 数据循环

    private void loop() {
        while (running) {
            try {
                // 这台车闭锁是关背光，不走 Android 的 SCREEN_OFF 广播，
                // 所以直接用 sysfs 判断；闭锁释放摄像头，亮屏自动重连。
                boolean off = backlightOff();
                if (off) {
                    if (screenOn) {
                        screenOn = false;
                        onLocked();
                    }
                    Thread.sleep(500);
                    continue;
                } else if (!screenOn) {
                    screenOn = true;
                    onUnlocked();
                }
                if (soa == null) initSoa();
                // 只有帮我方页面/悬浮面板/副驾投屏真正显示时才轮询数据和刷新 UI；
                // 否则既省 SOA/CA 调用，也省主线程格式化与 TextView 更新（转向灯线程独立运行不受影响）。
                boolean uiActive = uiVisible
                        || (panel != null && (panel.isShown() || panel.isAuxShown()))
                        || (presentation != null && presentation.isShowing());
                if (uiActive) {
                    if (soaReady) poll();
                    caMaybeBind();
                    caRead();
                    camFrames = camera == null ? -1 : camera.frames();
                    ui.post(this::render);
                }
            } catch (Throwable t) {
                Log.w(TAG, "loop: " + t);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private boolean backlightOff() {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(BL_PATH));
            String l = r.readLine();
            r.close();
            if (l == null) return false;
            l = l.trim();
            // 读不到/解析失败一律当“亮着”，避免误释放
            return !l.isEmpty() && Integer.parseInt(l) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private void onLocked() {
        Log.i(TAG, "lock (backlight off): release cameras");
        try { camera.hide(); } catch (Throwable ignored) {}
        try { camera.release(); } catch (Throwable ignored) {}
        finishHostUi();
    }

    private void onUnlocked() {
        Log.i(TAG, "unlock (backlight on): preconnect cameras");
        try {
            camera.reloadLayout();
            camera.preconnect(preconnectMask());
        } catch (Throwable ignored) {}
        if (!uiVisible && sp.getBoolean("panel", true) && panel != null) panel.show();
    }

    /** 1.1 壳才有 Host.invoke("finishUi")；1.0 壳上没有，反射失败就忽略。 */
    private void finishHostUi() {
        try {
            Class<?> api = Class.forName("com.lushu.q07shell.api.Host");
            Object v = api.getMethod("hostApi").invoke(host);
            int ver = v instanceof Number ? ((Number) v).intValue() : 0;
            if (ver >= 1) {
                api.getMethod("invoke", String.class, Object.class)
                        .invoke(host, "finishUi", null);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 转向灯高频线程

    private long lastOnAt, lastTurnOnAt;
    private int lastOnTurn;
    private long flashInterval = 800L;
    private int lastRawTurn = -1;

    private void startTurnWorker() {
        if (turnWorker != null && turnWorker.isAlive()) return;
        turnWorker = new Thread(this::turnLoop, "q07-turn");
        turnWorker.start();
    }

    /**
     * 转向灯单独用高频线程读（只读 1 个属性，约 20ms 一次 HIDL 往返），
     * 把发现延迟从 500ms 压到约 90ms；数据轮询继续 500ms 跑其他属性。
     */
    private void turnLoop() {
        while (running) {
            try {
                if (!screenOn) {
                    Thread.sleep(500);
                    continue;
                }
                if (soa != null && soaReady) {
                    int[] a = read(ID_TURN_LI);
                    if (a != null) {
                        int raw = (a.length > 0 && a[0] == 1) ? 1
                                : ((a.length > 1 && a[1] == 1) ? 2 : 0);
                        long now = System.currentTimeMillis();
                        if (raw != 0) {
                            long gap = lastTurnOnAt > 0 ? now - lastTurnOnAt : -1;
                            if (gap > 1200) {
                                // 上一次打灯已经过去一段时间：算新的一次，解除 ✕ 的"本周期不弹"
                                camera.clearDismiss();
                                lastTurn = -1;
                            }
                            if (gap > 200 && gap < 1200) flashInterval = gap;
                            lastTurnOnAt = now;
                            lastOnAt = now;
                            lastOnTurn = raw;
                        }
                        // 闪烁去抖：灭灯后保持 0.9~2.5 秒，避免跟着双闪一开一关
                        long hold = Math.max(900L, Math.min(2500L, (long) (flashInterval * 1.7)));
                        turn = (now - lastOnAt < hold) ? lastOnTurn : 0;
                        if (raw != lastRawTurn) {
                            lastRawTurn = raw;
                            Log.i(TAG, "turn raw=" + raw + " eff=" + turn + " flash=" + flashInterval);
                        }
                        handleTurn();
                    }
                }
            } catch (Throwable ignored) {
            }
            try {
                Thread.sleep(40L);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void poll() {
        int[] a;
        if ((a = read(ID_GEAR_POSN)) != null && a.length >= 1) {
            gear = a[0];
            gearInvalid = a.length > 1 ? a[1] : 0;
        }
        if ((a = read(ID_VEH_SPD)) != null && a.length >= 1) speed = a[0] * 0.1f;
        if ((a = read(ID_POWER_SHIFT)) != null && a.length >= 1) powerShift = a[0];
        if ((a = read(ID_RESI_MILG)) != null && a.length >= 1) range = a[0];
        if ((a = read(ID_TOTAL_MILG)) != null && a.length >= 1) odo = a[0];
        if ((a = read(ID_BCU_OPER)) != null && a.length > 9) {
            // BCU_OPER_PRM 字段含义来自 sdkservice DriveModel/EnergyRecycleModel：
            // [0]=总压(0.1V) [1]=总电流(0.1A，偏置 10000，原始值 <10000=充电、>10000=放电)
            // [3]/[4]=剩余可用能量(0.1kWh) [9]=预计放电时间(min) [12]/[13]=最大放电功率
            packVolt = a[0] / 10f;
            // 原始 BCU[1] 偏置 10000：<10000 为充电、>10000 为放电；显示上翻转成 正=充电 / 负=放电
            bcuCurrent = (10000 - a[1]) / 10f;
            bcuPowerW = packVolt * bcuCurrent;
            bcuRemainMin = a[9];
            if (a.length > 4) bcuEnergyX10 = a[4];
        }
        if ((a = read(ID_PT_LAMP)) != null && a.length > 25) soc = a[25];
        if ((a = read(ID_VCU_STS)) != null && a.length > 21) {
            vcuSts0 = a[0];
            vcuSts21 = a[21];
            charging = (vcuSts0 == 2) || (vcuSts21 == 9);
        }
        if ((a = read(ID_PDU_OPER)) != null && a.length > 15) {
            busX10 = a[8];   // [8]/[13] = 母线电压 ×0.1V（与 BCU[0] 一致）
        }
        if ((a = read(ID_ENG_THML)) != null && a.length > 8) {
            rpm = a[8];
            rpmTarget = a[4];
        }
        if ((a = read(ID_REEV_OPER)) != null) {
            for (int i = 0; i < reev.length && i < a.length; i++) reev[i] = a[i];
        }
    }

    private int lastTurn;
    private long turnOffAt;

    private void handleTurn() {
        handleHudTurn();
        if (!cameraMasterOn() || !cameraScreenOn()) {
            if (lastTurn != 0 || turnOffAt != 0) {
                lastTurn = 0;
                turnOffAt = 0;
                camera.hide();
            }
            return;
        }
        if (turn == lastTurn) {
            if (turn == 0) {
                camera.clearDismiss();
                if (turnOffAt > 0 && System.currentTimeMillis() >= turnOffAt) {
                    turnOffAt = 0;
                    camera.hide();
                }
            }
            return;
        }
        lastTurn = turn;
        if (turn == 0) {
            camera.clearDismiss();
            turnOffAt = System.currentTimeMillis() + delayMs;
        } else {
            turnOffAt = 0;
            boolean dis = camera.isDismissed();
            Log.i(TAG, "handleTurn show side=" + turn + " dismissed=" + dis);
            if (!dis) {
                camera.show(turn == 1 ? CameraOverlay.SIDE_LEFT : CameraOverlay.SIDE_RIGHT);
            }
        }
    }

    private int preconnectMask() {
        if (!cameraMasterOn()) return 0;
        if (!cameraScreenOn() && !cameraHudOn() && !hudDebugAuto && !hudDebugManual) return 0;
        if ("both".equals(preconnect)) return CameraOverlay.SIDE_LEFT | CameraOverlay.SIDE_RIGHT;
        if ("left".equals(preconnect)) return CameraOverlay.SIDE_LEFT;
        if ("right".equals(preconnect)) return CameraOverlay.SIDE_RIGHT;
        return 0;
    }

    private int[] read(int id) {
        if (soa == null) return null;
        try {
            Object p = mGet.invoke(soa, id);
            if (p == null) return null;
            Object v = mVal.invoke(p);
            if (v instanceof int[]) return (int[]) v;
            if (v instanceof Object[]) {
                Object[] a = (Object[]) v;
                int[] r = new int[a.length];
                for (int i = 0; i < a.length; i++)
                    r[i] = a[i] instanceof Number ? ((Number) a[i]).intValue() : 0;
                return r;
            }
            if (v instanceof Number) return new int[]{((Number) v).intValue()};
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 测试：用壳的 UID 直连 sdkservice 的 ICaSdkService.callServiceSync（transaction=2），
     * 读 CA SDK 的虚拟车 key。caller 参数由广播 extra 决定，用来验证服务端按 UID 还是按包名鉴权。
     */
    private void testCa(final String callerPkg, final String keysCsv) {
        new Thread(new Runnable() {
            @Override public void run() {
                final CountDownLatch latch = new CountDownLatch(1);
                final IBinder[] holder = new IBinder[1];
                ServiceConnection conn = new ServiceConnection() {
                    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                        holder[0] = binder;
                        latch.countDown();
                    }
                    @Override public void onServiceDisconnected(ComponentName name) {
                        holder[0] = null;
                    }
                };
                Intent it = new Intent("com.incall.app.start.CaSdkService");
                it.setPackage("com.incall.apps.sdkservice");
                boolean bound = ctx.bindService(it, conn, Context.BIND_AUTO_CREATE);
                boolean ok = false;
                try { ok = latch.await(6, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                Log.i(TAG, "TEST_CA bind=" + bound + " connected=" + ok
                        + " vuid=" + android.os.Process.myUid() + " caller=" + callerPkg);
                if (holder[0] == null) return;
                String params;
                if (keysCsv != null) {
                    StringBuilder sb = new StringBuilder("{\"pkeys\":[");
                    String[] ks = keysCsv.split(",");
                    for (int i = 0; i < ks.length; i++) {
                        String k = ks[i].trim();
                        if (k.isEmpty()) continue;
                        if (sb.charAt(sb.length() - 1) != '[') sb.append(',');
                        sb.append('"').append(k).append('"');
                    }
                    sb.append("]}");
                    params = sb.toString();
                } else {
                    params = caParams();
                }
                Log.i(TAG, "TEST_CA params=" + params);
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeInterfaceToken("com.incall.apps.sdkservice.ICaSdkService");
                    data.writeString(callerPkg);
                    data.writeString("virtual_vehicle");
                    data.writeString("vehicle_service");
                    data.writeString("getVirtualVehicle");
                    data.writeString(params);
                    boolean t = holder[0].transact(2, data, reply, 0);
                    reply.readException();
                    int present = reply.readInt();
                    if (present != 0) {
                        String type = reply.readString();
                        String json = reply.readString();
                        Log.i(TAG, "TEST_CA transact=" + t + " type=" + type + " data=" + json);
                    } else {
                        Log.w(TAG, "TEST_CA transact=" + t + " null result");
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "TEST_CA failed", e);
                } finally {
                    data.recycle();
                    reply.recycle();
                    try { ctx.unbindService(conn); } catch (Throwable ignored) {}
                }
            }
        }, "q07-testca").start();
    }

    /** 连接 CA SDK 的 sdkservice：主服务（virtual_vehicle/vehicle_control）+ 2 号服务（event_module/net_setting/business_forward 等）。 */
    private void caMaybeBind() {
        long now = System.currentTimeMillis();
        if (caBinder == null && now - caLastTry >= 5000) {
            caLastTry = now;
            if (caConn == null) {
                caConn = new ServiceConnection() {
                    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                        caBinder = binder;
                        caBinding = false;
                        try {
                            binder.linkToDeath(new IBinder.DeathRecipient() {
                                @Override public void binderDied() {
                                    caBinder = null;
                                    caOk = false;
                                }
                            }, 0);
                        } catch (Throwable ignored) {}
                        Log.i(TAG, "CA connected");
                    }
                    @Override public void onServiceDisconnected(ComponentName name) {
                        caBinder = null;
                        caOk = false;
                        caBinding = false;
                        Log.w(TAG, "CA disconnected");
                    }
                };
            }
            try {
                caBinding = ctx.bindService(new Intent(CA_ACTION).setPackage(CA_PKG),
                        caConn, Context.BIND_AUTO_CREATE);
                if (!caBinding) Log.w(TAG, "CA bind returned false");
            } catch (Throwable t) {
                caBinding = false;
                Log.w(TAG, "CA bind: " + t);
            }
        }
        if (caBinder2 == null && now - caLastTry2 >= 5000) {
            caLastTry2 = now;
            if (caConn2 == null) {
                caConn2 = new ServiceConnection() {
                    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                        caBinder2 = binder;
                        caBinding2 = false;
                        try {
                            binder.linkToDeath(new IBinder.DeathRecipient() {
                                @Override public void binderDied() {
                                    caBinder2 = null;
                                    caOk2 = false;
                                }
                            }, 0);
                        } catch (Throwable ignored) {}
                        Log.i(TAG, "CA2 connected");
                        // 首个页面构建时服务可能尚未绑定完成，连接后自动补一次音效回读。
                        ui.post(() -> refreshVehicleSoundState());
                    }
                    @Override public void onServiceDisconnected(ComponentName name) {
                        caBinder2 = null;
                        caOk2 = false;
                        caBinding2 = false;
                        Log.w(TAG, "CA2 disconnected");
                    }
                };
            }
            try {
                caBinding2 = ctx.bindService(new Intent(CA_ACTION2).setPackage(CA_PKG),
                        caConn2, Context.BIND_AUTO_CREATE);
                if (!caBinding2) Log.w(TAG, "CA2 bind returned false");
            } catch (Throwable t) {
                caBinding2 = false;
                Log.w(TAG, "CA2 bind: " + t);
            }
        }
        if (caBinder3 == null && now - caLastTry3 >= 5000) {
            caLastTry3 = now;
            if (caConn3 == null) {
                caConn3 = new ServiceConnection() {
                    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                        caBinder3 = binder;
                        caBinding3 = false;
                        try {
                            binder.linkToDeath(new IBinder.DeathRecipient() {
                                @Override public void binderDied() {
                                    caBinder3 = null;
                                    caOk3 = false;
                                }
                            }, 0);
                        } catch (Throwable ignored) {}
                        Log.i(TAG, "CA3 connected");
                    }
                    @Override public void onServiceDisconnected(ComponentName name) {
                        caBinder3 = null;
                        caOk3 = false;
                        caBinding3 = false;
                        Log.w(TAG, "CA3 disconnected");
                    }
                };
            }
            try {
                caBinding3 = ctx.bindService(new Intent(CA_ACTION3).setPackage(CA_PKG),
                        caConn3, Context.BIND_AUTO_CREATE);
                if (!caBinding3) Log.w(TAG, "CA3 bind returned false");
            } catch (Throwable t) {
                caBinding3 = false;
                Log.w(TAG, "CA3 bind: " + t);
            }
        }
    }

    /** 每 2 秒读一次电池总电流/总压。binder 同步调用很轻（本地 ~20ms）。 */
    private void caRead() {
        IBinder b = caBinder;
        if (b == null || !b.isBinderAlive()) return;
        long now = System.currentTimeMillis();
        if (now - caLastRead < 2000) return;
        caLastRead = now;

        // 只有当前可见的页面才取数：悬浮面板/数据页取 2 个基础 key，
        // 行驶/能量全屏页取各自清单，接口详细页只取该服务的 key。
        java.util.LinkedHashSet<String> keys = new java.util.LinkedHashSet<>();
        boolean base = uiVisible || (panel != null && panel.isShown());
        if (base) {
            keys.add("vehicle.drive.totalCurrent");
            keys.add("vehicle.drive.totalVoltage");
        }
        if (driveScroll != null && driveScroll.getVisibility() == View.VISIBLE) {
            for (DK dk : DRIVE_KEYS) keys.add(dk.key);
        }
        if (energyScroll != null && energyScroll.getVisibility() == View.VISIBLE) {
            for (DK dk : ENERGY_KEYS) keys.add(dk.key);
        }
        List<String> detail = apiPoll;
        Set<String> detailSet = detail == null ? null : new HashSet<>(detail);
        if (detail != null) keys.addAll(detail);
        if (keys.isEmpty()) return;

        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(CA_IFACE);
            data.writeString(CA_CALLER);
            data.writeString("virtual_vehicle");
            data.writeString("vehicle_service");
            data.writeString("getVirtualVehicle");
            data.writeString(caParams(keys));
            if (!b.transact(2, data, reply, 0)) return;
            reply.readException();
            if (reply.readInt() == 0) return;   // 服务端返回 null
            reply.readString();                 // dataType
            String json = reply.readString();   // data（JSON 字符串）

            JSONObject root = new JSONObject(json);
            int code = root.optInt("code", -1);
            if (code != 0) {
                caOk = false;
                if (now - caLastLog > 10000) {
                    caLastLog = now;
                    Log.w(TAG, "CA code=" + code + " msg=" + root.optString("msg")
                            + " codeMsg=" + root.optString("codeMsg"));
                }
                return;
            }
            JSONObject d = root.optJSONObject("data");
            JSONArray arr = d == null ? null : d.optJSONArray("propertys");
            if (arr == null) return;

            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String k = o.optString("key");
                String v = o.optString("value");
                boolean ok = o.optInt("status", 1) == 0;
                if (ok && k != null && !k.isEmpty()) {
                    caDrive.put(k, v);
                }
                if (detailSet != null && k != null && detailSet.contains(k)) {
                    apiVals.put(k, ok ? v : "—");
                }
            }
            if (!base) return;
            float cur = Float.NaN, volt = Float.NaN;
            try {
                cur = Float.parseFloat(caDrive.get("vehicle.drive.totalCurrent"));
                volt = Float.parseFloat(caDrive.get("vehicle.drive.totalVoltage"));
            } catch (Throwable ignored) {}
            if (Float.isNaN(cur) || Float.isNaN(volt)) return;
            if (Math.abs(cur) < 0.05f) cur = 0f;
            caCurrent = cur;
            caVoltage = volt;
            caOk = true;
            if (now - caLastLog > 10000) {
                caLastLog = now;
                Log.i(TAG, "CA totalCurrent=" + caCurrent + "A totalVoltage=" + caVoltage + "V"
                        + " keys=" + keys.size());
            }
        } catch (Throwable t) {
            caOk = false;
            if (now - caLastLog > 10000) {
                caLastLog = now;
                Log.w(TAG, "CA read: " + t);
            }
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void initSoa() {
        try {
            File dir = new File(host.pluginDir());
            StringBuilder sb = new StringBuilder();
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String n = f.getName();
                    if (!n.endsWith(".dex") || n.equals("plugin.dex")) continue;
                    if (sb.length() > 0) sb.append(File.pathSeparator);
                    sb.append(f.getAbsolutePath());
                }
            }
            if (sb.length() == 0) {
                ui.post(() -> { if (tvStatus != null) tvStatus.setText("  ·  v" + appVersionName() + " · SOA 未加载"); });
                return;
            }
            dalvik.system.DexClassLoader l = new dalvik.system.DexClassLoader(
                    sb.toString(), ctx.getCodeCacheDir().getAbsolutePath(), null,
                    Q07Plugin.class.getClassLoader());
            Class<?> iface = Class.forName("android.hardware.automotive.soabridge.V1_0.ISoaBridgeNative", false, l);
            Object svc = iface.getMethod("getService").invoke(null);
            if (svc == null) return;
            Class<?> c = Class.forName("com.incall.soabridge.impl.SoaBridgeServiceManagement.SoaBridgeNativeClient", false, l);
            soa = c.getConstructor(iface).newInstance(svc);
            mGet = c.getMethod("getProperty", int.class);
            Class<?> pc = Class.forName("com.incall.soabridge.bean.SoaClientProperty", false, l);
            mVal = pc.getMethod("getPropertyValue");
            soaReady = mVal != null;
            ui.post(() -> {
                if (tvStatus != null) {
                    tvStatus.setText("  ·  v" + appVersionName() + (soaReady ? " · SOA 就绪" : ""));
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "SOA init: " + t);
        }
    }

    // ================================================================ 渲染

    private void render() {
        if (tvStatus == null) return;
        tvMusic = liveVals.get("媒体");

        // Vehicle.drive.totalCurrent 车端实际只反映充电侧电流（DriveModel: f<0 ? |f| : 0），
        // 行驶/放电时为 0；所以这里只显示“充电功率”，不再把它当电池包功率/放电功率。
        boolean isCharging = charging || (caOk && caCurrent > 0.5f);
        String dir = isCharging ? "充电中（发电/接桩）" : "未充电";
        if (caOk && caCurrent > 0.5f) {
            float kw = caVoltage * caCurrent / 1000f;
            setVal("充电功率", String.format(Locale.US, "%.2f kW", kw));
            setVal("充电电流", String.format(Locale.US, "%.1f A", caCurrent));
        } else if (isCharging) {
            setVal("充电功率", "充电中");
            setVal("充电电流", caOk ? String.format(Locale.US, "%.1f A", caCurrent) : "—");
        } else {
            setVal("充电功率", caOk ? "未充电" : "—");
            setVal("充电电流", caOk ? "未充电" : "—");
        }

        setVal("充电状态", dir);
        setVal("电池电压", packVolt > 0 ? String.format(Locale.US, "%.1f V", packVolt) : "—");
        setVal("电池电流", packVolt > 0 ? String.format(Locale.US, "%+.1f A", bcuCurrent) : "—");
        String bcuDir = packVolt <= 0 ? "—"
                : (bcuCurrent > 0.2f ? "充电" : (bcuCurrent < -0.2f ? "放电" : "静置"));
        if (tvPackPowerLabel != null) {
            String lbl = "电池功率" + (packVolt <= 0 || "—".equals(bcuDir) ? "" : " · " + bcuDir);
            if (!lbl.contentEquals(tvPackPowerLabel.getText())) tvPackPowerLabel.setText(lbl);
        }
        String bcuPowerText;
        if (packVolt <= 0) {
            bcuPowerText = "—";
        } else if (Math.abs(bcuPowerW) < 1f) {
            bcuPowerText = "0 W";
        } else if (Math.abs(bcuPowerW) >= 1000f) {
            // 带正负号：+ 放电，- 充电（与 BCU[1] 电流符号一致）
            bcuPowerText = String.format(Locale.US, "%+.2f kW", bcuPowerW / 1000f);
        } else {
            bcuPowerText = String.format(Locale.US, "%+d W", Math.round(bcuPowerW));
        }
        setVal("电池功率", bcuPowerText);
        setVal("充放电方向", bcuDir);
        if (bcuRemainMin < 0 || bcuRemainMin >= 8190) {
            setVal("预计放电时间", "—");
        } else {
            setVal("预计放电时间", String.format(Locale.US, "%d小时%02d分",
                    bcuRemainMin / 60, bcuRemainMin % 60));
        }
        setVal("剩余可用能量", bcuEnergyX10 >= 0
                ? String.format(Locale.US, "%.1f kWh", bcuEnergyX10 / 10f) : "—");
        setVal("母线电压", busX10 > 0 ? String.format(Locale.US, "%.1f V", busX10 / 10f) : "—");
        setVal("电量", String.format(Locale.US, "%d %%", soc));
        setVal("剩余里程", String.format(Locale.US, "%d km", range));
        setVal("总里程", String.format(Locale.US, "%d km", odo));
        setVal("挡位", gearName(gear, gearInvalid));
        setVal("车速", String.format(Locale.US, "%.1f km/h", speed));
        setVal("电源", powerShiftName(powerShift));
        setVal("转向灯", turnName(turn));
        setVal("发动机转速", rpm + " rpm");
        setVal("目标转速", rpmTarget + " rpm");
        setVal("增程器", reev[0] + " / " + reev[1] + " / " + reev[2] + " / " + reev[6]);
        setVal("媒体", musicText);
        if (driveScroll != null && driveScroll.getVisibility() == View.VISIBLE) renderDrive();
        if (energyScroll != null && energyScroll.getVisibility() == View.VISIBLE) renderEnergy();
        if (apiLevel == 2 && curTab == TAB_API && uiVisible) refreshApiValues();

        if (tvCamStatus != null) {
            String s = "摄像头 " + (camFrames >= 0 ? (camFrames + " 帧") : "未启动")
                    + "  ·  预连 " + preconnect
                    + "  ·  " + (camera.activeSide() == CameraOverlay.SIDE_LEFT ? "左侧显示中"
                    : camera.activeSide() == CameraOverlay.SIDE_RIGHT ? "右侧显示中" : "隐藏");
            if (!s.contentEquals(tvCamStatus.getText())) tvCamStatus.setText(s);
        }
        if (tvPanelStatus != null) {
            boolean p = panel.isShown();
            boolean e = sp.getBoolean("edit", false);
            boolean ov;
            try { ov = Settings.canDrawOverlays(ctx); } catch (Throwable t) { ov = false; }
            String s = "运行状态    " + (running ? "● 运行中" : "○ 已停止")
                    + "\nSOA         " + (soaReady ? "● 就绪" : "○ 未就绪")
                    + "\n数据面板    " + (p ? "● 显示中" : "○ 隐藏")
                    + "\n悬浮窗权限  " + (ov ? "● 已授予" : "● 未授予（不授予面板不显示）")
                    + "\n编辑模式    " + (e ? "● 开" : "○ 关")
                    + "\n包名        " + ctx.getPackageName();
            if (!s.contentEquals(tvPanelStatus.getText())) tvPanelStatus.setText(s);
        }
        if (tvStatus != null) {
            String st = "  ·  v" + appVersionName() + (soaReady ? " · SOA 就绪" : "");
            if (!st.contentEquals(tvStatus.getText())) tvStatus.setText(st);
        }
        long now = System.currentTimeMillis();
        if (now - lastKeepAt > 10000L) {
            lastKeepAt = now;
            updateKeepState();
        }

        // 悬浮面板：只显示充电功率；未充电时明确写“未充电”
        String l1;
        if (caOk && caCurrent > 0.5f) {
            l1 = String.format(Locale.US, "%.2f kW", caVoltage * caCurrent / 1000f);
        } else if (isCharging) {
            l1 = "充电中";
        } else {
            l1 = "未充电";
        }
        String l2 = String.format(Locale.US, "%s   ·   电池 %.1fV %+.1fA   ·   %s",
                isCharging ? "充电中" : "未充电", packVolt, bcuCurrent,
                Math.abs(bcuPowerW) >= 1000f
                        ? String.format(Locale.US, "%.2f kW", Math.abs(bcuPowerW) / 1000f)
                        : String.format(Locale.US, "%d W", Math.round(Math.abs(bcuPowerW))));
        String l3 = String.format(Locale.US, "电量 %d%%   ·   续航 %d km   ·   总里程 %d km",
                soc, range, odo);
        String l4 = String.format(Locale.US, "挡位 %s   ·   %.1f km/h   ·   电源 %s   ·   转向 %s",
                gearName(gear, gearInvalid), speed, powerShiftName(powerShift), turnName(turn));
        String l5 = String.format(Locale.US, "转速 %d rpm（目标 %d）   ·   %s",
                rpm, rpmTarget, rpm > 0 ? "增程器运行" : "增程器停止");
        String l6 = String.format(Locale.US, "REEV=%d/%d/%d/%d", reev[0], reev[1], reev[2], reev[6]);
        int c1 = isCharging ? 0xFF6EC6FF : 0xFF8AE234;
        panel.update(new String[]{l1, l2, l3, l4, l5, l6},
                new int[]{c1, 0xFF9ACD32, cText, cText, 0xFFFCE94F, 0x99FFFFFF});
    }

    private static String gearName(int g, int invalid) {
        if (invalid != 0) return "?";
        switch (g) {
            case 1: return "P";
            case 2: return "R";
            case 3: return "N";
            case 4: return "D";
            default: return String.valueOf(g);
        }
    }

    private static String powerShiftName(int p) {
        switch (p) {
            case 0: return "OFF";
            case 1: return "ACC";
            case 2: return "ON";
            case 3: return "START";
            default: return "--";
        }
    }

    private static String turnName(int t) {
        switch (t) {
            case 1: return "◀ 左";
            case 2: return "右 ▶";
            case 3: return "双闪";
            default: return "关";
        }
    }

    // ================================================================ 副驾屏 Presentation（保留）

    private void showPresentation(int displayId) {
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(displayId);
            if (d == null) {
                toast("找不到屏幕 " + displayId);
                return;
            }
            dismissPresentation();
            presentation = new android.app.Presentation(ctx, d);
            presentation.setContentView(buildBigDataView());
            presentation.show();
            presentationDisplayId = displayId;
            toast("已投到屏幕 " + displayId);
        } catch (Throwable t) {
            Log.e(TAG, "presentation", t);
            toast("投屏失败: " + t.getClass().getSimpleName());
        }
    }

    private void dismissPresentation() {
        try {
            if (presentation != null) presentation.dismiss();
        } catch (Throwable ignored) {
        }
        presentation = null;
        presentationDisplayId = -1;
    }

    private View buildBigDataView() {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.BLACK);
        box.setPadding(dp(24), dp(16), dp(24), dp(16));
        TextView a = tv("Q07", 30, Color.WHITE, true);
        TextView b = tv("0 km/h", 64, Color.WHITE, true);
        TextView c = tv("电量 --", 28, 0xFF4DA3FF, false);
        box.addView(a);
        box.addView(b);
        box.addView(c);
        final Runnable[] r = new Runnable[1];
        r[0] = () -> {
            if (b.getParent() == null) return;
            b.setText(String.format(Locale.US, "%.1f km/h", speed));
            c.setText(String.format(Locale.US, "电量 %d%%  %s", soc, gearName(gear, gearInvalid)));
            ui.postDelayed(r[0], 500);
        };
        ui.post(r[0]);
        return box;
    }
}
