package com.lushu.plugin;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.lushu.q07battery.core.PluginHost;
import com.lushu.q07battery.core.VehiclePlugin;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Q07 数据页插件：把 carapp 的数据页搬进壳里。
 *
 * 数据来源：厂商 SOA HIDL（soa*.dex 由外部目录加载，和 carapp 用的同一套）。
 */
public class DefaultVehiclePlugin implements VehiclePlugin {

    private static final String TAG = "Q07PLUGIN";

    // ---- 信号 ID（与 carapp 一致）----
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

    private volatile boolean running = false;
    private Thread worker;
    private PluginHost host;

    private Object soaClient;
    private Method mGetProperty;
    private Method mGetValue;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private View overlay;
    private TextView tvTitle, tvSpeed, tvGear, tvSoc, tvRange, tvMileage, tvPowerState,
            tvBattery, tvMotor, tvTurn, tvRaw;

    @Override
    public int interfaceVersion() {
        return 2;
    }

    @Override
    public String version() {
        return "3.0-data";
    }

    @Override
    public void start(PluginHost host) {
        this.host = host;
        running = true;
        ui.postDelayed(this::showOverlay, 600);
        worker = new Thread(this::loop, "q07-plugin");
        worker.start();
        Log.i(TAG, "plugin started");
    }

    @Override
    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        ui.post(this::hideOverlay);
    }

    // ---------------------------------------------------------------- SOA

    private boolean initSoa() {
        try {
            File dir = new File("/storage/emulated/0/Android/data/com.lushu.q07battery/files");
            StringBuilder sb = new StringBuilder();
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    if (!f.getName().endsWith(".dex")) continue;
                    if (f.getName().equals("plugin.dex")) continue;
                    if (sb.length() > 0) sb.append(File.pathSeparator);
                    sb.append(f.getAbsolutePath());
                }
            }
            if (sb.length() == 0) {
                Log.e(TAG, "没找到 soa dex");
                return false;
            }
            ClassLoader parent = DefaultVehiclePlugin.class.getClassLoader();
            dalvik.system.DexClassLoader loader = new dalvik.system.DexClassLoader(
                    sb.toString(), host.getAppContext().getCodeCacheDir().getAbsolutePath(), null, parent);
            Class<?> iface = Class.forName("android.hardware.automotive.soabridge.V1_0.ISoaBridgeNative", false, loader);
            Object svc = iface.getMethod("getService").invoke(null);
            if (svc == null) { Log.e(TAG, "getService null"); return false; }
            Class<?> clientCls = Class.forName(
                    "com.incall.soabridge.impl.SoaBridgeServiceManagement.SoaBridgeNativeClient", false, loader);
            soaClient = clientCls.getConstructor(iface).newInstance(svc);
            mGetProperty = clientCls.getMethod("getProperty", int.class);
            Class<?> propCls = Class.forName("com.incall.soabridge.bean.SoaClientProperty", false, loader);
            mGetValue = propCls.getMethod("getPropertyValue");
            Log.i(TAG, "SOA ready");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "SOA init failed", t);
            return false;
        }
    }

    private int[] read(int id) {
        if (soaClient == null) return null;
        try {
            Object prop = mGetProperty.invoke(soaClient, id);
            if (prop == null) return null;
            Object v = mGetValue.invoke(prop);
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

    // ---------------------------------------------------------------- 主循环

    private void loop() {
        while (running) {
            try {
                if (soaClient == null) initSoa();
                Data d = readData();
                ui.post(() -> render(d));
            } catch (Throwable t) {
                Log.e(TAG, "loop: " + t);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static class Data {
        int speed;
        int gear = -1;
        int soc = -1;
        int range = -1;
        int totalKm = -1;
        int bcuVolt = -1;
        int busVolt = -1;
        int current = -1;
        int rpm = -1;
        int turn = 0;
        int vcu = -1;
        String raw = "";
    }

    private Data readData() {
        Data d = new Data();
        int[] a;
        if ((a = read(ID_GEAR_POSN)) != null && a.length >= 1) d.gear = a[0];
        if ((a = read(ID_VEH_SPD)) != null && a.length >= 1) d.speed = a[0] / 10;
        if ((a = read(ID_RESI_MILG)) != null && a.length >= 1) d.range = a[0];
        if ((a = read(ID_TOTAL_MILG)) != null && a.length >= 1) d.totalKm = a[0];
        if ((a = read(ID_PT_LAMP)) != null && a.length > 25) d.soc = a[25];
        if ((a = read(ID_BCU_OPER)) != null && a.length > 12) d.bcuVolt = a[12];
        if ((a = read(ID_PDU_OPER)) != null && a.length > 15) {
            d.busVolt = a[8];      // 0.1 V
            d.current = a[15];     // 整数安培
        }
        if ((a = read(ID_ENG_THML)) != null && a.length > 8) d.rpm = a[8];
        if ((a = read(ID_TURN_LI)) != null && a.length >= 2) d.turn = a[0] == 1 ? 1 : (a[1] == 1 ? 2 : 0);
        if ((a = read(ID_VCU_STS)) != null && a.length > 21) d.vcu = a[0];
        d.raw = String.format("挡位%d 车速%d 电量%d 续航%d 总里程%d 电压%d 母线%d 电流%d 转速%d",
                d.gear, d.speed, d.soc, d.range, d.totalKm, d.bcuVolt, d.busVolt, d.current, d.rpm);
        return d;
    }

    // ---------------------------------------------------------------- UI

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                host.getAppContext().getResources().getDisplayMetrics());
    }

    private TextView tv(String text, float size, int color) {
        TextView t = new TextView(host.getAppContext());
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setPadding(dp(18), dp(10), dp(18), dp(10));
        return t;
    }

    private void showOverlay() {
        try {
            if (overlay != null) return;
            Context ctx = host.getAppContext();
            LinearLayout root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(0xFF0B0F14);
            root.setPadding(dp(32), dp(26), dp(32), dp(20));

            tvTitle = tv("Q07 实时数据", 30, 0xFFFFFFFF);
            root.addView(tvTitle);

            LinearLayout big = new LinearLayout(ctx);
            big.setOrientation(LinearLayout.HORIZONTAL);
            tvSpeed = tv("0 km/h", 64, 0xFFFFFFFF);
            tvGear = tv("P", 64, 0xFF4DA3FF);
            big.addView(tvSpeed);
            big.addView(tvGear);
            root.addView(big);

            tvSoc = tv("电量 --", 24, 0xFFB8C2D0); root.addView(tvSoc);
            tvRange = tv("续航 -- km", 24, 0xFFB8C2D0); root.addView(tvRange);
            tvMileage = tv("总里程 -- km", 24, 0xFFB8C2D0); root.addView(tvMileage);
            tvPowerState = tv("充放电 --", 24, 0xFFB8C2D0); root.addView(tvPowerState);
            tvBattery = tv("电池 -- V", 24, 0xFFB8C2D0); root.addView(tvBattery);
            tvMotor = tv("增程器 -- rpm", 24, 0xFFB8C2D0); root.addView(tvMotor);
            tvTurn = tv("转向灯 --", 24, 0xFFB8C2D0); root.addView(tvTurn);

            tvRaw = tv("", 12, 0xFF5C6675);
            root.addView(tvRaw);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;

            wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            wm.addView(root, lp);
            overlay = root;
            Log.i(TAG, "overlay added v" + version());
        } catch (Throwable t) {
            Log.e(TAG, "showOverlay failed", t);
        }
    }

    private void hideOverlay() {
        try {
            if (wm != null && overlay != null) wm.removeView(overlay);
        } catch (Throwable ignored) {
        }
        overlay = null;
    }

    private void render(Data d) {
        if (overlay == null) return;
        tvSpeed.setText(d.speed + " km/h");
        tvGear.setText(gearText(d.gear));
        tvSoc.setText(d.soc >= 0 ? "电量 " + d.soc + "%" : "电量 --");
        tvRange.setText(d.range >= 0 ? "续航 " + d.range + " km" : "续航 --");
        tvMileage.setText(d.totalKm >= 0 ? "总里程 " + d.totalKm + " km" : "总里程 --");
        String ps = "--";
        if (d.vcu == 2) ps = "充电中";
        else if (d.vcu == 3) ps = "放电中";
        else if (d.vcu >= 0) ps = "状态 " + d.vcu;
        tvPowerState.setText("充放电 " + ps);
        tvBattery.setText("电池 " + d.bcuVolt + " V / 母线 " + String.format("%.1f", d.busVolt / 10f) + " V / 电流 " + d.current + " A");
        tvMotor.setText("增程器 " + d.rpm + " rpm");
        tvTurn.setText(d.turn == 1 ? "转向灯 左 ◀" : d.turn == 2 ? "转向灯 右 ▶" : "转向灯 --");
        tvRaw.setText(d.raw);
    }

    private static String gearText(int g) {
        switch (g) {
            case 1: return "P";
            case 2: return "R";
            case 3: return "N";
            case 4: return "D";
            default: return g < 0 ? "?" : String.valueOf(g);
        }
    }
}
