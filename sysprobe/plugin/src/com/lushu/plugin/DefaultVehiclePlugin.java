package com.lushu.plugin;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.lushu.q07battery.core.Gear;
import com.lushu.q07battery.core.PluginHost;
import com.lushu.q07battery.core.TurnSignal;
import com.lushu.q07battery.core.VehiclePlugin;
import com.lushu.q07battery.core.VehicleSignals;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 鱼蛋壳（com.lushu.q07battery）的插件。
 *
 * 壳通过 DexClassLoader 加载本文件，接口版本必须为 2。
 * 运行在壳的进程里，因此继承壳被平台授予的 android.car.permission.* 权限。
 */
public class DefaultVehiclePlugin implements VehiclePlugin {

    private static final String TAG = "Q07PLUGIN";
    private static final long PERIOD_MS = 1000L;

    private volatile boolean running = false;
    private Thread worker;
    private PluginHost host;
    private Object car;
    private Object propMgr;

    @Override
    public int interfaceVersion() {
        return 2;
    }

    @Override
    public String version() {
        return "1.0-carprop";
    }

    @Override
    public void start(PluginHost host) {
        this.host = host;
        running = true;
        worker = new Thread(this::loop, "q07-plugin");
        worker.start();
        Log.i(TAG, "plugin started");
        // 打开我们自己的 App（壳只做数据桥）
        new Thread(() -> {
            try {
                Thread.sleep(1200);
                android.content.Intent i = new android.content.Intent();
                i.setClassName("com.changan.acscenter", "com.lushu.q07car.MainActivity");
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                host.getAppContext().startActivity(i);
                Log.i(TAG, "launched com.changan.acscenter");
            } catch (Throwable t) {
                Log.e(TAG, "launch carapp failed", t);
            }
        }, "q07-launch").start();
    }

    @Override
    public void stop() {
        running = false;
        if (worker != null) {
            worker.interrupt();
            worker = null;
        }
        Log.i(TAG, "plugin stopped");
    }

    private void loop() {
        int tick = 0;
        while (running) {
            try {
                tick++;
                Map<String, Object> props = readAll();
                VehicleSignals s = build(props);
                host.emit(s);
                if (tick == 1 || tick % 10 == 0) {
                    host.status("插件v" + version() + " 读到 " + props.size() + " 个属性");
                }
            } catch (Throwable t) {
                Log.e(TAG, "loop error", t);
                try {
                    host.status("插件异常: " + t.getClass().getSimpleName() + ": " + t.getMessage());
                } catch (Throwable ignored) {
                }
            }
            try {
                Thread.sleep(PERIOD_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // ---------------------------------------------------------------- 车属性

    private Object ensureCar() throws Exception {
        if (propMgr != null) return propMgr;
        Class<?> carCls = Class.forName("android.car.Car");
        Object c;
        try {
            c = carCls.getMethod("createCar", Context.class).invoke(null, host.getAppContext());
        } catch (NoSuchMethodException e) {
            Handler h = new Handler(Looper.getMainLooper());
            c = carCls.getMethod("createCar", Context.class, Handler.class, long.class)
                    .invoke(null, host.getAppContext(), h, 0L);
        }
        car = c;
        propMgr = carCls.getMethod("getCarManager", String.class).invoke(car, "property");
        Log.i(TAG, "car connected: " + propMgr);
        return propMgr;
    }

    private Map<String, Object> readAll() throws Exception {
        Object mgr = ensureCar();
        Map<String, Object> out = new LinkedHashMap<>();
        List<?> configs = null;
        try {
            configs = (List<?>) mgr.getClass().getMethod("getPropertyList").invoke(mgr);
        } catch (Throwable t) {
            Log.e(TAG, "getPropertyList failed", t);
        }
        if (configs == null) return out;
        StringBuilder sb = new StringBuilder();
        for (Object cfg : configs) {
            try {
                int id = (int) cfg.getClass().getMethod("getPropertyId").invoke(cfg);
                int[] areas = (int[]) cfg.getClass().getMethod("getAreaIds").invoke(cfg);
                int area = (areas != null && areas.length > 0) ? areas[0] : 0;
                Object v = readProp(mgr, id, area);
                if (v == null) continue;
                Object val;
                try {
                    val = v.getClass().getMethod("getValue").invoke(v);
                } catch (Throwable t) {
                    val = v;
                }
                String key = String.format("0x%08X", id);
                out.put(key, val);
                sb.append(key).append('=').append(val).append("  ");
            } catch (Throwable t) {
                Log.w(TAG, "read prop failed: " + t);
            }
        }
        Log.i(TAG, "dump(" + out.size() + "): " + sb);
        return out;
    }

    private Object readProp(Object mgr, int id, int area) {
        try {
            return mgr.getClass().getMethod("getProperty", int.class, int.class).invoke(mgr, id, area);
        } catch (NoSuchMethodException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, String.format("getProperty 0x%08X: %s", id, t));
            return null;
        }
        try {
            return mgr.getClass().getMethod("getCarPropertyValue", int.class, int.class).invoke(mgr, id, area);
        } catch (Throwable t) {
            Log.w(TAG, String.format("getCarPropertyValue 0x%08X: %s", id, t));
            return null;
        }
    }

    // ---------------------------------------------------------------- 映射

    private VehicleSignals build(Map<String, Object> p) {
        float speed = numId(p, 0x11600207) * 3.6f;      // 厂商车速（m/s）
        float soc = numId(p, 0x1160030C);               // 待确认
        float range = numId(p, 0x11600309);             // 待确认（150000 一类量级）
        if (range > 5000f) range = range / 1000f;
        float fuel = 0f;
        float kW = 0f;
        int rpm = 0;
        Gear gear = gearOf((int) numId(p, 0x11400400)); // 4=PARK
        TurnSignal ts = TurnSignal.OFF;
        return new VehicleSignals(kW, soc, range, fuel, speed, gear, rpm, false, ts,
                System.currentTimeMillis(), dump(p));
    }

    private static float numId(Map<String, Object> p, int id) {
        return toFloat(p.get(String.format("0x%08X", id)));
    }

    private static Gear gearOf(int v) {
        switch (v) {
            case 4: return Gear.PARK;
            case 2: return Gear.REVERSE;
            case 1: return Gear.NEUTRAL;
            case 8: return Gear.DRIVE;
            case 16: return Gear.FIRST;
            case 32: return Gear.SECOND;
            case 64: return Gear.THIRD;
            case 128: return Gear.FOURTH;
            case 256: return Gear.FIFTH;
            case 512: return Gear.SIXTH;
            default: return Gear.UNKNOWN;
        }
    }

    private static TurnSignal turnOf(int v) {
        switch (v) {
            case 1: return TurnSignal.LEFT;
            case 2: return TurnSignal.RIGHT;
            case 3: return TurnSignal.HAZARD;
            default: return TurnSignal.OFF;
        }
    }

    private static float num(Map<String, Object> p, String key, float def) {
        Object v = p.get(key);
        return v == null ? def : toFloat(v);
    }

    private static float toFloat(Object v) {
        if (v == null) return 0f;
        if (v instanceof Number) return ((Number) v).floatValue();
        try {
            return Float.parseFloat(String.valueOf(v));
        } catch (Throwable t) {
            return 0f;
        }
    }

    private static String dump(Map<String, Object> p) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (Map.Entry<String, Object> e : p.entrySet()) {
            if (n++ > 40) {
                sb.append("...");
                break;
            }
            sb.append(e.getKey()).append('=').append(e.getValue()).append("  ");
        }
        return sb.toString();
    }
}
