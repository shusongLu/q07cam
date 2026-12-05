package com.lushu.plugin;

import android.app.ActivityOptions;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import com.lushu.q07shell.api.Host;
import com.lushu.q07shell.api.Plugin;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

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

    private static final String[] TABS = {"数据", "悬浮窗", "摄像头", "副驾屏", "设置"};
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
    private volatile int hvVolt;
    private volatile float packVolt;
    private volatile int busX10, cur, rpm, rpmTarget;
    private final int[] reev = new int[8];
    private volatile boolean charging;
    private volatile int turn;
    private volatile long camFrames;

    // ---------------- UI 状态 ----------------
    private int curTab;
    private LinearLayout[] pages = new LinearLayout[TABS.length];
    private TextView[] tabViews = new TextView[TABS.length];

    private final LinkedHashMap<String, TextView> liveVals = new LinkedHashMap<>();
    private TextView tvStatus, tvCamStatus, tvPanelStatus, tvAdbState, tvKeepState;
    private TextView tvMusic;
    private String musicText = "♪ --";
    private Switch swPanel, swEdit, swCamera, swBoot;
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
        return "3.4-bl";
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

        buildUi(container);

        // 调试：模拟打灯 / 模拟转向灯状态（后台线程调用，和真实路径一致）
        try {
            simReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    String action = i == null ? "" : String.valueOf(i.getAction());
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
    }

    @Override
    public void onPause() {
        uiVisible = false;
        if (panelHiddenForUi && sp.getBoolean("panel", true) && panel != null) {
            panelHiddenForUi = false;
            panel.show();
        }
    }

    @Override
    public void onDestroy() {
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
        tvStatus = tv("  ·  插件 v" + version(), 14, cSub, false);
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
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            t.setOnClickListener(v -> switchTab(idx));
            tabBar.addView(t);
            tabViews[i] = t;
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
            page.setPadding(dp(18), 0, dp(18), dp(28));
            sc.addView(page);
            sc.setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            content.addView(sc, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
            pages[i] = page;
        }

        liveVals.clear();
        buildDataPage(pages[0]);
        buildPanelPage(pages[1]);
        buildCameraPage(pages[2]);
        buildDisplayPage(pages[3]);
        buildSettingsPage(pages[4]);
        switchTab(Math.max(0, Math.min(curTab, TABS.length - 1)));
    }

    private void switchTab(int idx) {
        curTab = idx;
        for (int i = 0; i < TABS.length; i++) {
            ScrollView sc = (ScrollView) pages[i].getParent();
            sc.setVisibility(i == idx ? View.VISIBLE : View.GONE);
            boolean on = i == idx;
            tabViews[i].setTextColor(on ? Color.WHITE : cSub);
            tabViews[i].setBackground(on ? round(cAccent, 0, 11) : round(Color.TRANSPARENT, 0, 11));
        }
    }

    private void rebuildUi() {
        if (container == null) return;
        container.removeAllViews();
        pages = new LinearLayout[TABS.length];
        tabViews = new TextView[TABS.length];
        buildUi(container);
    }

    // ================================================================ 数据页

    private void buildDataPage(LinearLayout page) {
        LinearLayout live = card("实时数据");
        note(live, "来自厂商 SOA");

        String[] labels = {"实时功率", "充放电", "高压电压", "电池电压", "电池电流",
                "母线电压", "母线电流", "电量", "剩余里程", "总里程", "挡位", "车速",
                "电源", "转向灯", "发动机转速", "目标转速", "增程器", "媒体"};
        for (String label : labels) {
            LinearLayout line = new LinearLayout(ctx);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setPadding(0, dp(5), 0, dp(5));
            TextView k = tv(label, 14, cSub, false);
            k.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            line.addView(k);
            TextView v = tv("--", 15, cAccent, true);
            line.addView(v);
            live.addView(line);
            liveVals.put(label, v);
        }
        page.addView(live);

        LinearLayout st = card("运行状态");
        tvCamStatus = tv("摄像头 --", 15, cText, false);
        st.addView(tvCamStatus);
        page.addView(st);
    }

    private void setVal(String label, String text) {
        TextView t = liveVals.get(label);
        if (t != null && !text.contentEquals(t.getText())) t.setText(text);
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
        styleSwitch(swCamera, "启用侧摄像头（打转向灯时显示）");
        swCamera.setChecked(sp.getBoolean("camera", true));
        swCamera.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean("camera", checked).apply();
            if (!checked) camera.hide();
        });
        sw.addView(swCamera);
        note(sw, "关掉后打转向灯不会弹摄像头窗口（也不会去连 RTSP，省资源）。");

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

    private void buildDisplayPage(LinearLayout page) {
        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Display[] all = dm == null ? new Display[0] : dm.getDisplays();

        castTargets.clear();
        for (Display d : all) {
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY) castTargets.add(d);
        }

        if (castTargets.isEmpty()) {
            LinearLayout card = card("副驾屏");
            note(card, "没有检测到第二块屏。\n下面仍会列出应用图标 —— 现在点只会开在主屏，仅供预览；上车后会自动投到副驾屏。");
            page.addView(card);
        } else {
            LinearLayout top = card("投到哪块屏");
            castGroup = new RadioGroup(ctx);
            castGroup.setOrientation(RadioGroup.VERTICAL);
            for (int i = 0; i < castTargets.size(); i++) {
                castGroup.addView(radio(castTargets.get(i).getName()
                        + "（id " + castTargets.get(i).getDisplayId() + "）", i, i == 0));
            }
            top.addView(castGroup);
            note(top, "选好屏幕后，点下面的图标即可把那个应用打开到这块屏。");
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
            toast("已投到屏幕 " + displayId);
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
        note(boot, "壳本身已注册开机广播并会拉起服务；这里控制插件开机后是否自动预连摄像头。");
        page.addView(boot);

        // 调试（无线 ADB）
        LinearLayout dbg = card("调试（无线 ADB）");
        note(dbg, "临时开启/关闭车机的无线 ADB（连不上电脑时很实用）。\n需要 WRITE_SECURE_SETTINGS；从长安应用商店安装的版本会自动获得。");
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

        // 关于
        LinearLayout about = card("关于");
        note(about, "包名  " + ctx.getPackageName()
                + "\n插件  v" + version() + "（接口 v" + apiVersion() + "）"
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
            if (!perm) sb.append("\n\n（未授予权限 → 目前只能看状态；\n从长安商店安装的版本会自动获得）");
            final String s = sb.toString();
            ui.post(() -> { if (tvAdbState != null) tvAdbState.setText(s); });
        }, "adb-status").start();
    }

    private void wirelessAdb(final boolean on) {
        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            if (!hasSecureWrite()) {
                sb.append("❌ 没有 WRITE_SECURE_SETTINGS 权限，无法开启。\n")
                        .append("这是签名级权限，只有从长安应用商店安装的版本才会被授予。");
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
                if (soaReady) poll();
                camFrames = camera == null ? -1 : camera.frames();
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
                Thread.sleep(90L);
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
        if ((a = read(ID_BCU_OPER)) != null && a.length > 12) {
            hvVolt = a[12];
            packVolt = a[0] / 10f;
        }
        if ((a = read(ID_PT_LAMP)) != null && a.length > 25) soc = a[25];
        if ((a = read(ID_VCU_STS)) != null && a.length > 21) {
            charging = (a[0] == 2) || (a[21] == 9);
        }
        if ((a = read(ID_PDU_OPER)) != null && a.length > 15) {
            busX10 = a[8];
            cur = a[15];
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
        if (!sp.getBoolean("camera", true)) return;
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
            ui.post(() -> {
                if (tvStatus != null) {
                    tvStatus.setText("  ·  插件 v" + version() + (soaReady ? " · SOA 就绪" : ""));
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

        setVal("实时功率", "—（需厂商授权）");
        setVal("充放电", charging ? "充电中（发电/接桩）" : "放电中");
        setVal("高压电压", String.format(Locale.US, "%d V", hvVolt));
        setVal("电池电压", String.format(Locale.US, "%.1f V", packVolt));
        setVal("电池电流", "—");
        setVal("母线电压", String.format(Locale.US, "%.1f V", busX10 / 10f));
        setVal("母线电流", cur + " A");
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
            String s = "插件状态    " + (running ? "● 运行中" : "○ 已停止")
                    + "\nSOA         " + (soaReady ? "● 就绪" : "○ 未就绪")
                    + "\n数据面板    " + (p ? "● 显示中" : "○ 隐藏")
                    + "\n悬浮窗权限  " + (ov ? "● 已授予" : "● 未授予（不授予面板不显示）")
                    + "\n编辑模式    " + (e ? "● 开" : "○ 关")
                    + "\n包名        " + ctx.getPackageName();
            if (!s.contentEquals(tvPanelStatus.getText())) tvPanelStatus.setText(s);
        }
        if (tvStatus != null) {
            String st = "  ·  插件 v" + version() + (soaReady ? " · SOA 就绪" : "");
            if (!st.contentEquals(tvStatus.getText())) tvStatus.setText(st);
        }
        long now = System.currentTimeMillis();
        if (now - lastKeepAt > 10000L) {
            lastKeepAt = now;
            updateKeepState();
        }

        // 悬浮面板
        String l1 = charging ? "充电中" : "放电中";
        String l2 = String.format(Locale.US, "%s   ·   电池 %.1fV   ·   高压 %d V",
                charging ? "充电中" : "放电中", packVolt, hvVolt);
        String l3 = String.format(Locale.US, "电量 %d%%   ·   续航 %d km   ·   总里程 %d km",
                soc, range, odo);
        String l4 = String.format(Locale.US, "挡位 %s   ·   %.1f km/h   ·   电源 %s   ·   转向 %s",
                gearName(gear, gearInvalid), speed, powerShiftName(powerShift), turnName(turn));
        String l5 = String.format(Locale.US, "转速 %d rpm（目标 %d）   ·   %s",
                rpm, rpmTarget, rpm > 0 ? "增程器运行" : "增程器停止");
        String l6 = String.format(Locale.US, "REEV=%d/%d/%d/%d", reev[0], reev[1], reev[2], reev[6]);
        int c1 = charging ? 0xFF6EC6FF : 0xFF8AE234;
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
