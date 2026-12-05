package com.lushu.plugin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import com.lushu.q07shell.api.Host;
import com.lushu.q07shell.api.Plugin;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Q07 助手插件：界面结构与 carapp 一致（数据 / 悬浮窗 / 摄像头 / 副驾屏 / 设置）。
 */
public class Q07Plugin implements Plugin {

    private static final String TAG = "Q07Plugin";

    private static final int ID_VEH_SPD = 0x00418006;
    private static final int ID_GEAR_POSN = 0x00418037;
    private static final int ID_PT_LAMP = 0x00419788;
    private static final int ID_BCU_OPER = 0x00419307;
    private static final int ID_PDU_OPER = 0x00419309;
    private static final int ID_RESI_MILG = 0x00412055;
    private static final int ID_TOTAL_MILG = 0x00501000;
    private static final int ID_ENG_THML = 0x0041317B;
    private static final int ID_VCU_STS = 0x00419310;
    private static final int ID_TURN_LI = 0x00415244;

    private static final String[] TABS = {"数据", "悬浮窗", "摄像头", "副驾屏", "设置"};

    /** 这块屏 2560x1600 @160dpi（1dp=1px），整体放大一点才好看。 */
    private static final float SCALE = 1.7f;

    private Host host;
    private Context ctx;
    private SharedPreferences sp;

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
    private BroadcastReceiver simReceiver;

    // 数据
    private volatile int speed, gear, soc, range, odo, bcu, bus, cur, rpm, turn, vcu;
    private volatile long camFrames;

    // UI
    private LinearLayout[] pages = new LinearLayout[TABS.length];
    private TextView[] tabViews = new TextView[TABS.length];
    private TextView tvSpeed, tvGear, tvSoc, tvRange, tvOdo, tvBattery, tvMotor, tvTurn;
    private TextView tvStatus, tvCam, tvMusic;
    private TextView tvAdbState;
    private SeekBar sbDelay, sbAlpha;
    private Switch swPanel, swMirror, swCamera, swBoot;
    private RadioGroup rgPre;
    private String preconnect = "right";
    private int delayMs = 1500;
    private boolean mirror = true;

    @Override
    public int apiVersion() {
        return 1;
    }

    @Override
    public String version() {
        return "2.2-tex";
    }

    @Override
    public void onCreate(Context ctx, Host host, ViewGroup container) {
        this.ctx = ctx;
        this.host = host;
        this.sp = ctx.getSharedPreferences("q07plugin", Context.MODE_PRIVATE);
        preconnect = sp.getString("preconnect", "right");
        mirror = sp.getBoolean("mirror", true);
        delayMs = sp.getInt("delay", 1500);

        camera = new CameraOverlay(ctx, sp);
        camera.setMirror(mirror);
        panel = new FloatingPanel(ctx);

        // 调试：模拟打灯（后台线程调用，和真实转向灯走同一条路径）。
        // adb shell am broadcast -a com.lushu.q07shell.SIMCAM --ei side 2
        try {
            simReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    final int side = i.getIntExtra("side", CameraOverlay.SIDE_RIGHT);
                    Log.i(TAG, "SIMCAM side=" + side);
                    new Thread(() -> camera.show(side), "q07-simcam").start();
                }
            };
            ctx.registerReceiver(simReceiver, new IntentFilter("com.lushu.q07shell.SIMCAM"));
        } catch (Throwable ignored) {
        }

        buildUi(container);

        if (sp.getBoolean("panel", false)) panel.show();
        int pre = preconnectSide(); if (pre != 0) camera.preconnect(pre);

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
                ui.post(() -> { if (tvMusic != null) tvMusic.setText("♪ " + s); });
            });
        } catch (Throwable ignored) {
        }

        running = true;
        worker = new Thread(this::loop, "q07-data");
        worker.start();
        Log.i(TAG, "plugin created v" + version());
    }

    @Override
    public void onResume() {
        running = true;
        if (worker == null || !worker.isAlive()) {
            worker = new Thread(this::loop, "q07-data");
            worker.start();
        }
    }

    @Override
    public void onPause() {
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        worker = null;
        soa = null;
        if (simReceiver != null) {
            try { ctx.unregisterReceiver(simReceiver); } catch (Throwable ignored) {}
            simReceiver = null;
        }
        if (camera != null) camera.release();
        if (panel != null) panel.release();
        dismissPresentation();
    }

    // ---------------------------------------------------------------- UI 骨架

    private int dp(float v) {
        return (int) (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics()) * SCALE);
    }

    private TextView tv(String text, float size, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextSize(size * SCALE);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(3), 0, dp(3));
        return t;
    }

    private LinearLayout card(String title) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFF141A22);
        box.setPadding(dp(18), dp(12), dp(18), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        box.setLayoutParams(lp);
        TextView t = tv(title, 18, 0xFFFFFFFF, true);
        box.addView(t);
        return box;
    }

    private void buildUi(ViewGroup container) {
        container.setBackgroundColor(0xFF0A0E13);

        LinearLayout rootAll = new LinearLayout(ctx);
        rootAll.setOrientation(LinearLayout.VERTICAL);
        container.addView(rootAll, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(28), dp(16), dp(28), dp(8));
        head.addView(tv("Q07 实时数据", 26, 0xFFFFFFFF, true));
        tvStatus = tv("  ·  插件 v" + version(), 14, 0xFF6B7686, false);
        head.addView(tvStatus);
        rootAll.addView(head);

        LinearLayout tabBar = new LinearLayout(ctx);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setPadding(dp(20), dp(4), dp(20), dp(8));
        for (int i = 0; i < TABS.length; i++) {
            final int idx = i;
            TextView t = tv(TABS[i], 17, 0xFF8A94A6, false);
            t.setPadding(dp(20), dp(10), dp(20), dp(10));
            t.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            t.setLayoutParams(lp);
            t.setOnClickListener(v -> switchTab(idx));
            tabViews[i] = t;
            tabBar.addView(t);
        }
        rootAll.addView(tabBar);

        LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        rootAll.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        for (int i = 0; i < TABS.length; i++) {
            ScrollView sc = new ScrollView(ctx);
            LinearLayout page = new LinearLayout(ctx);
            page.setOrientation(LinearLayout.VERTICAL);
            page.setPadding(dp(24), 0, dp(24), dp(20));
            sc.addView(page);
            pages[i] = page;
            content.addView(sc, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
            sc.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
        }

        buildDataPage(pages[0]);
        buildPanelPage(pages[1]);
        buildCameraPage(pages[2]);
        buildDisplayPage(pages[3]);
        buildSettingsPage(pages[4]);
        switchTab(0);
    }

    private void switchTab(int idx) {
        for (int i = 0; i < TABS.length; i++) {
            ScrollView sc = (ScrollView) pages[i].getParent();
            sc.setVisibility(i == idx ? View.VISIBLE : View.GONE);
            tabViews[i].setTextColor(i == idx ? 0xFFFFFFFF : 0xFF8A94A6);
            tabViews[i].setBackgroundColor(i == idx ? 0xFF2563EB : 0x00000000);
        }
    }

    // ---------------------------------------------------------------- 数据页

    private void buildDataPage(LinearLayout page) {
        LinearLayout live = card("实时数据");
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.BOTTOM);
        tvSpeed = tv("0 km/h", 56, 0xFFFFFFFF, true);
        tvGear = tv("  P", 48, 0xFF4DA3FF, true);
        row.addView(tvSpeed);
        row.addView(tvGear);
        live.addView(row);

        tvSoc = tv("电量 --", 20, 0xFFB8C2D0, false); live.addView(tvSoc);
        tvRange = tv("续航 -- km", 20, 0xFFB8C2D0, false); live.addView(tvRange);
        tvOdo = tv("总里程 -- km", 20, 0xFFB8C2D0, false); live.addView(tvOdo);
        tvBattery = tv("电池 -- V", 20, 0xFFB8C2D0, false); live.addView(tvBattery);
        tvMotor = tv("增程器 -- rpm", 20, 0xFFB8C2D0, false); live.addView(tvMotor);
        tvTurn = tv("转向灯 --", 20, 0xFFB8C2D0, false); live.addView(tvTurn);
        tvMusic = tv("♪ --", 18, 0xFF7FD1A0, false); live.addView(tvMusic);
        page.addView(live);

        LinearLayout st = card("运行状态");
        tvCam = tv("摄像头 --", 16, 0xFFB8C2D0, false);
        st.addView(tvCam);
        page.addView(st);
    }

    // ---------------------------------------------------------------- 悬浮窗页

    private void buildPanelPage(LinearLayout page) {
        LinearLayout lay = card("数据面板");
        swPanel = new Switch(ctx);
        swPanel.setText("显示悬浮数据面板");
        swPanel.setTextColor(0xFFE6EDF3);
        swPanel.setChecked(sp.getBoolean("panel", false));
        swPanel.setOnCheckedChangeListener((v, on) -> {
            sp.edit().putBoolean("panel", on).apply();
            if (on) panel.show(); else panel.hide();
        });
        lay.addView(swPanel);

        lay.addView(tv("透明度", 16, 0xFF8A94A6, false));
        sbAlpha = new SeekBar(ctx);
        sbAlpha.setMax(100);
        sbAlpha.setProgress(sp.getInt("alpha", 80));
        sbAlpha.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                sp.edit().putInt("alpha", p).apply();
                panel.setAlpha(p / 100f);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        lay.addView(sbAlpha);
        page.addView(lay);

        LinearLayout tip = card("说明");
        tip.addView(tv("悬浮面板显示车速/挡位/电量，始终置顶，不挡触摸。\n位置固定在左上角，避免遮挡导航。", 15, 0xFF8A94A6, false));
        page.addView(tip);
    }

    // ---------------------------------------------------------------- 摄像头页

    private void buildCameraPage(LinearLayout page) {
        LinearLayout sw = card("开关");
        swCamera = new Switch(ctx);
        swCamera.setText("启用侧摄像头（打转向灯时弹窗）");
        swCamera.setTextColor(0xFFE6EDF3);
        swCamera.setChecked(sp.getBoolean("camera", true));
        swCamera.setOnCheckedChangeListener((v, on) -> {
            sp.edit().putBoolean("camera", on).apply();
            if (!on) camera.hide();
        });
        sw.addView(swCamera);
        LinearLayout pv = new LinearLayout(ctx);
        pv.setOrientation(LinearLayout.HORIZONTAL);
        Button bL = new Button(ctx);
        bL.setText("预览左侧");
        bL.setOnClickListener(v -> camera.show(CameraOverlay.SIDE_LEFT));
        Button bR = new Button(ctx);
        bR.setText("预览右侧");
        bR.setOnClickListener(v -> camera.show(CameraOverlay.SIDE_RIGHT));
        Button bC = new Button(ctx);
        bC.setText("关闭");
        bC.setOnClickListener(v -> camera.hide());
        pv.addView(bL);
        pv.addView(bR);
        pv.addView(bC);
        sw.addView(pv);
        page.addView(sw);

        LinearLayout cam = card("侧摄像头预连");
        cam.addView(tv("预连 = 提前收流，打灯瞬间出画面。", 15, 0xFF8A94A6, false));
        rgPre = new RadioGroup(ctx);
        String[] keys = {"both", "right", "left", "none"};
        String[] labels = {"双路预连（推荐）", "只预连右侧", "只预连左侧", "不预连"};
        for (int i = 0; i < keys.length; i++) {
            RadioButton rb = new RadioButton(ctx);
            rb.setId(i);
            rb.setText(labels[i]);
            rb.setTextColor(0xFFE6EDF3);
            rb.setTag(keys[i]);
            if (keys[i].equals(preconnect)) rb.setChecked(true);
            rgPre.addView(rb);
        }
        rgPre.setOnCheckedChangeListener((g, id) -> {
            RadioButton rb = g.findViewById(id);
            if (rb == null) return;
            preconnect = String.valueOf(rb.getTag());
            sp.edit().putString("preconnect", preconnect).apply();
            int ps = preconnectSide(); if (ps != 0) camera.preconnect(ps); else camera.hide();
        });
        cam.addView(rgPre);
        page.addView(cam);

        LinearLayout mir = card("画面镜像");
        swMirror = new Switch(ctx);
        swMirror.setText("镜像显示（左右翻转）");
        swMirror.setTextColor(0xFFE6EDF3);
        swMirror.setChecked(mirror);
        swMirror.setOnCheckedChangeListener((v, on) -> {
            mirror = on;
            sp.edit().putBoolean("mirror", on).apply();
            camera.setMirror(on);
        });
        mir.addView(swMirror);
        page.addView(mir);

        LinearLayout offd = card("灭灯后延迟关闭");
        offd.addView(tv("转向灯是闪的，留一点延迟避免闪烁。", 15, 0xFF8A94A6, false));
        sbDelay = new SeekBar(ctx);
        sbDelay.setMax(30);
        sbDelay.setProgress(Math.min(30, delayMs / 100));
        sbDelay.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) {
                delayMs = p * 100;
                sp.edit().putInt("delay", delayMs).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        offd.addView(sbDelay);
        page.addView(offd);
    }

    // ---------------------------------------------------------------- 副驾屏页

    private void buildDisplayPage(LinearLayout page) {
        LinearLayout top = card("投到哪块屏");
        top.addView(tv("点「在此屏打开」把数据页投到副屏 / HUD。", 15, 0xFF8A94A6, false));

        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Display[] displays = dm == null ? new Display[0] : dm.getDisplays();
        for (Display d : displays) {
            if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));

            TextView name = tv("屏幕 id " + d.getDisplayId() + "  "
                    + d.getMode().getPhysicalWidth() + "×" + d.getMode().getPhysicalHeight(), 16, 0xFFE6EDF3, false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            name.setLayoutParams(lp);
            row.addView(name);

            Button open = new Button(ctx);
            open.setText("在此屏打开");
            open.setOnClickListener(v -> showPresentation(d.getDisplayId()));
            row.addView(open);

            Button close = new Button(ctx);
            close.setText("关闭");
            close.setOnClickListener(v -> dismissPresentation());
            row.addView(close);

            top.addView(row);
        }
        page.addView(top);

        LinearLayout tip = card("说明");
        tip.addView(tv("HUD（id 10）如果被厂商占用，可能只显示黑屏。\n"
                + "副驾屏（id 1/2）一般可用。", 15, 0xFF8A94A6, false));
        page.addView(tip);
    }

    private void showPresentation(int displayId) {
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(displayId);
            if (d == null) {
                host.toast("找不到屏幕 " + displayId);
                return;
            }
            dismissPresentation();
            presentation = new android.app.Presentation(ctx, d);
            presentation.setContentView(buildBigDataView(d));
            presentation.show();
            presentationDisplayId = displayId;
            host.toast("已投到屏幕 " + displayId);
        } catch (Throwable t) {
            Log.e(TAG, "presentation", t);
            host.toast("投屏失败: " + t.getClass().getSimpleName());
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

    private View buildBigDataView(Display d) {
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xFF000000);
        box.setPadding(dp(24), dp(16), dp(24), dp(16));
        TextView a = tv("Q07", 30, 0xFFFFFFFF, true);
        TextView b = tv("0 km/h", 64, 0xFFFFFFFF, true);
        TextView c = tv("电量 --", 28, 0xFF4DA3FF, false);
        box.addView(a);
        box.addView(b);
        box.addView(c);
        // 每 500ms 刷新
        final Runnable[] r = new Runnable[1];
        r[0] = () -> {
            b.setText(speed + " km/h");
            c.setText("电量 " + soc + "%  " + gearText(gear));
            ui.postDelayed(r[0], 500);
        };
        ui.post(r[0]);
        return box;
    }

    // ---------------------------------------------------------------- 设置页

    private void buildSettingsPage(LinearLayout page) {
        LinearLayout boot = card("开机自启");
        swBoot = new Switch(ctx);
        swBoot.setText("开机后自动启动服务");
        swBoot.setTextColor(0xFFE6EDF3);
        swBoot.setChecked(sp.getBoolean("boot", true));
        swBoot.setOnCheckedChangeListener((v, on) -> sp.edit().putBoolean("boot", on).apply());
        boot.addView(swBoot);
        boot.addView(tv("壳本身已注册开机广播；关掉这里只是让插件不主动工作。", 14, 0xFF8A94A6, false));
        page.addView(boot);

        LinearLayout dbg = card("调试（无线 ADB）");
        tvAdbState = tv(adbStateText(), 16, 0xFFB8C2D0, false);
        dbg.addView(tvAdbState);
        LinearLayout btns = new LinearLayout(ctx);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        Button on = new Button(ctx);
        on.setText("开启无线 ADB");
        on.setOnClickListener(v -> { setAdb(true); refreshAdb(); });
        Button off = new Button(ctx);
        off.setText("关闭");
        off.setOnClickListener(v -> { setAdb(false); refreshAdb(); });
        Button ref = new Button(ctx);
        ref.setText("刷新");
        ref.setOnClickListener(v -> refreshAdb());
        btns.addView(on);
        btns.addView(off);
        btns.addView(ref);
        dbg.addView(btns);
        page.addView(dbg);

        LinearLayout about = card("关于");
        about.addView(tv("插件 v" + version() + "\n包名 " + ctx.getPackageName()
                + "\n接口 v" + apiVersion(), 15, 0xFF8A94A6, false));
        page.addView(about);
    }

    private String adbStateText() {
        try {
            int wifi = android.provider.Settings.Global.getInt(ctx.getContentResolver(), "adb_wifi_enabled", 0);
            int usb = android.provider.Settings.Global.getInt(ctx.getContentResolver(), "adb_enabled", 0);
            Object port = sysProp("service.adb.tcp.port");
            return "adb_enabled=" + usb + "  adb_wifi_enabled=" + wifi + "  port=" + port;
        } catch (Throwable t) {
            return "读取失败: " + t;
        }
    }

    private void refreshAdb() {
        if (tvAdbState != null) tvAdbState.setText(adbStateText());
    }

    private void setAdb(boolean on) {
        try {
            sysPropSet("service.adb.tcp.port", on ? "5555" : "");
            android.provider.Settings.Global.putInt(ctx.getContentResolver(), "adb_wifi_enabled", on ? 1 : 0);
            android.provider.Settings.Global.putInt(ctx.getContentResolver(), "adb_enabled", on ? 1 : 0);
            host.toast(on ? "无线 ADB 已开启" : "无线 ADB 已关闭");
        } catch (Throwable t) {
            host.toast("设置失败: " + t.getClass().getSimpleName());
        }
    }

    private static Object sysProp(String key) throws Exception {
        Class<?> c = Class.forName("android.os.SystemProperties");
        return c.getMethod("get", String.class).invoke(null, key);
    }

    private static void sysPropSet(String key, String val) throws Exception {
        Class<?> c = Class.forName("android.os.SystemProperties");
        c.getMethod("set", String.class, String.class).invoke(null, key, val);
    }

    // ---------------------------------------------------------------- 数据循环

    private void loop() {
        while (running) {
            try {
                if (soa == null) initSoa();
                if (soaReady) {
                    speed = val(ID_VEH_SPD, 0) / 10;
                    gear = val(ID_GEAR_POSN, 0);
                    soc = val(ID_PT_LAMP, 25);
                    range = val(ID_RESI_MILG, 0);
                    odo = val(ID_TOTAL_MILG, 0);
                    bcu = val(ID_BCU_OPER, 12);
                    bus = val(ID_PDU_OPER, 8);
                    cur = val(ID_PDU_OPER, 15);
                    rpm = val(ID_ENG_THML, 8);
                    turn = val(ID_TURN_LI, 0) == 1 ? 1 : (val(ID_TURN_LI, 1) == 1 ? 2 : 0);
                    vcu = val(ID_VCU_STS, 0);
                }
                camFrames = camera == null ? -1 : camera.frames();
                handleTurn();
                ui.post(this::render);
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

    private int lastTurn;
    private long turnOffAt;

    private void handleTurn() {
        if (!sp.getBoolean("camera", true)) return;
        if (turn == lastTurn) {
            // 灭灯延迟到点后只隐藏一次；不重置 turnOffAt 会导致之后每次循环都把画面关掉
            if (turn == 0 && turnOffAt > 0 && delayOk()) {
                turnOffAt = 0;
                camera.hide();
            }
            return;
        }
        lastTurn = turn;
        if (turn == 0) {
            turnOffAt = System.currentTimeMillis() + delayMs;
        } else {
            turnOffAt = 0;
            camera.show(turn == 1 ? CameraOverlay.SIDE_LEFT : CameraOverlay.SIDE_RIGHT);
        }
    }

    private boolean delayOk() {
        return turnOffAt > 0 && System.currentTimeMillis() >= turnOffAt;
    }

    private int preconnectMask() {
        if ("both".equals(preconnect)) return CameraOverlay.SIDE_LEFT | CameraOverlay.SIDE_RIGHT;
        if ("left".equals(preconnect)) return CameraOverlay.SIDE_LEFT;
        if ("right".equals(preconnect)) return CameraOverlay.SIDE_RIGHT;
        return 0;
    }

    /** 单 Surface 只能预连一路：双路时优先右侧。 */
    private int preconnectSide() {
        int mask = preconnectMask();
        if (mask == 0) return 0;
        if ((mask & CameraOverlay.SIDE_RIGHT) != 0) return CameraOverlay.SIDE_RIGHT;
        return CameraOverlay.SIDE_LEFT;
    }

    private boolean mirrorOk() {
        return true;
    }

    private int val(int id, int idx) {
        int[] a = read(id);
        return (a != null && idx < a.length) ? a[idx] : 0;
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
                ui.post(() -> { if (tvStatus != null) tvStatus.setText("  ·  插件 v" + version() + " · 无 SOA dex"); });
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
            ui.post(() -> { if (tvStatus != null) tvStatus.setText("  ·  插件 v" + version() + (soaReady ? " · SOA 就绪" : "")); });
        } catch (Throwable t) {
            Log.w(TAG, "SOA init: " + t);
        }
    }

    // ---------------------------------------------------------------- 渲染

    private void render() {
        if (tvSpeed == null) return;
        tvSpeed.setText(speed + " km/h");
        tvGear.setText("  " + gearText(gear));
        tvSoc.setText("电量 " + soc + "%");
        tvRange.setText("续航 " + range + " km");
        tvOdo.setText("总里程 " + odo + " km");
        tvBattery.setText("电池 " + bcu + " V · 母线 " + String.format("%.1f", bus / 10f)
                + " V · 电流 " + cur + " A · " + (vcu == 2 ? "充电中" : vcu == 3 ? "放电中" : "--"));
        tvMotor.setText("增程器 " + rpm + " rpm");
        tvTurn.setText(turn == 1 ? "转向灯 左 ◀" : turn == 2 ? "转向灯 右 ▶" : "转向灯 --");
        if (tvCam != null) {
            tvCam.setText("摄像头 " + (camFrames >= 0 ? (camFrames + " 帧 · 预连 " + preconnect) : "未启动"));
        }
        panel.update(speed, gear, soc);
    }

    private static String gearText(int g) {
        switch (g) {
            case 1: return "P";
            case 2: return "R";
            case 3: return "N";
            case 4: return "D";
            default: return "--";
        }
    }
}
