package com.lushu.q07sysprobe;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * Q07 车辆属性探针。
 *
 * 目的：以 system UID 运行，把 car service 里所有可读的车辆属性全量列一遍，
 * 看看到底能拿到哪些数据（尤其是电池电流 / 瞬时功率）。
 *
 * 全部通过反射调用 android.car，避免编译期依赖 car-lib。
 */
public class MainActivity extends Activity {

    private static final String TAG = "Q07PROBE";
    private TextView out;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        Button btn = new Button(this);
        btn.setText("重新读取全部车辆属性");
        btn.setOnClickListener(v -> runProbe());
        root.addView(btn);

        out = new TextView(this);
        out.setTextSize(13);
        out.setGravity(Gravity.START);
        ScrollView sv = new ScrollView(this);
        sv.addView(out);
        root.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));

        setContentView(root);
        runProbe();
    }

    private void emit(String line) {
        Log.i(TAG, line);
        new Handler(Looper.getMainLooper()).post(() -> out.append(line + "\n"));
    }

    private void runProbe() {
        out.setText("");
        emit("=== uid=" + android.os.Process.myUid() + " pkg=" + getPackageName() + " ===");

        new Thread(() -> {
            try {
                Object car = createCar();
                if (car == null) {
                    emit("!! Car.createCar 失败");
                    return;
                }
                emit("Car 已连接: " + car);

                Object mgr = invoke(car, "getCarManager", new Class[]{String.class}, "property");
                if (mgr == null) {
                    emit("!! getCarManager(\"property\") 返回 null");
                    return;
                }
                emit("CarPropertyManager: " + mgr.getClass().getName());

                List<?> configs = (List<?>) invoke(mgr, "getPropertyList", new Class[]{});
                if (configs == null) {
                    emit("!! getPropertyList() 返回 null");
                    return;
                }
                emit("属性总数: " + configs.size());

                int readable = 0, denied = 0;
                for (Object cfg : configs) {
                    int id = (int) invoke(cfg, "getPropertyId", new Class[]{});
                    String name = String.valueOf(invoke(cfg, "getPropertyName", new Class[]{}));
                    int[] areas = (int[]) invoke(cfg, "getAreaIds", new Class[]{});
                    int area = (areas != null && areas.length > 0) ? areas[0] : 0;
                    String head = String.format("0x%08X %-42s", id, name);

                    try {
                        Object v = getValue(mgr, id, area);
                        Object val = v != null ? invoke(v, "getValue", new Class[]{}) : null;
                        emit("OK   " + head + " = " + val + "  (area=0x" + Integer.toHexString(area) + ")");
                        readable++;
                    } catch (SecurityException se) {
                        emit("DENY " + head + "  (SecurityException)");
                        denied++;
                    } catch (Throwable t) {
                        emit("ERR  " + head + "  " + t.getClass().getSimpleName() + ": " + t.getMessage());
                    }
                }
                emit("=== 结束：可读 " + readable + " 个，被拒 " + denied + " 个 ===");
            } catch (Throwable t) {
                emit("!! 整体失败: " + t);
            }
        }).start();
    }

    private Object getValue(Object mgr, int id, int area) throws Exception {
        // API 30: getCarPropertyValue(int, int)
        try {
            return invoke(mgr, "getCarPropertyValue", new Class[]{int.class, int.class}, id, area);
        } catch (NoSuchMethodException ignored) {
        }
        // 旧 API: getProperty(int, int)
        return invoke(mgr, "getProperty", new Class[]{int.class, int.class}, id, area);
    }

    private Object createCar() {
        try {
            Class<?> carCls = Class.forName("android.car.Car");
            Handler h = new Handler(Looper.getMainLooper());
            try {
                return carCls.getMethod("createCar", android.content.Context.class).invoke(null, this);
            } catch (NoSuchMethodException ignored) {
            }
            try {
                return carCls.getMethod("createCar", android.content.Context.class, Handler.class, long.class)
                        .invoke(null, this, h, 0L);
            } catch (NoSuchMethodException ignored) {
            }
            return carCls.getMethod("createCar", android.content.Context.class, Handler.class)
                    .invoke(null, this, h);
        } catch (Throwable t) {
            emit("createCar 异常: " + t);
            return null;
        }
    }

    private static Object invoke(Object target, String name, Class<?>[] sig, Object... args) throws Exception {
        Method m = target.getClass().getMethod(name, sig);
        m.setAccessible(true);
        return m.invoke(target, args);
    }
}
