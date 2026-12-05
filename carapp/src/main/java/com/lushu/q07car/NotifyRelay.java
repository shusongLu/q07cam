package com.lushu.q07car;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.service.notification.NotificationListenerService;
import android.util.Log;

/**
 * 通知监听复活口（3.4+）。
 *
 * 车机在关屏时会 force-stop 第三方应用，之后开机广播、静态接收器、START_STICKY、
 * Alarm/Job 全部失效；唯一还会被系统重新绑定的系统服务是通知监听。
 *
 * 两种锁车情况都要覆盖：
 *   1. 进程被杀：系统重绑通知监听 → onListenerConnected → 拉起 OverlayService
 *   2. 进程还活着：OverlayService 自己在 SCREEN_OFF 时 stopSelf() 了 →
 *      监听服务里注册的运行时接收器收到 SCREEN_ON / USER_PRESENT → 重新拉起
 *
 * 注意：SCREEN_ON / USER_PRESENT 是隐式广播，manifest 接收器在 Android 8+ 收不到；
 * 必须用运行时注册（本类），只要监听服务在，进程就在。
 */
public class NotifyRelay extends NotificationListenerService {

    private static final String TAG = "Q07Car";

    private BroadcastReceiver screenReceiver;

    @Override
    public void onCreate() {
        super.onCreate();
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                String a = i == null ? null : i.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(a)
                        || Intent.ACTION_USER_PRESENT.equals(a)
                        || "com.lushu.q07car.WAKE".equals(a)) {
                    Log.i(TAG, "listener: " + a + " → ensure OverlayService");
                    ensureOverlay();
                } else if ("com.lushu.q07car.TEST_OFF".equals(a)) {
                    OverlayService svc = OverlayService.instance;
                    Log.i(TAG, "listener: TEST_OFF svc=" + (svc != null));
                    if (svc != null) svc.debugScreenOff();
                } else if ("com.lushu.q07car.TEST_ON".equals(a)) {
                    OverlayService svc = OverlayService.instance;
                    Log.i(TAG, "listener: TEST_ON svc=" + (svc != null));
                    if (svc != null) svc.debugScreenOn();
                }
            }
        };
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            // 调试/远程唤醒：锁车后不想等亮屏广播时，可以手动发这个 action
            f.addAction("com.lushu.q07car.WAKE");
            f.addAction("com.lushu.q07car.TEST_OFF");
            f.addAction("com.lushu.q07car.TEST_ON");
            registerReceiver(screenReceiver, f);
        } catch (Throwable t) {
            Log.w(TAG, "listener: register screen receiver failed: " + t);
        }
    }

    @Override
    public void onDestroy() {
        try {
            if (screenReceiver != null) unregisterReceiver(screenReceiver);
        } catch (Throwable ignored) {
        }
        screenReceiver = null;
        super.onDestroy();
    }

    @Override
    public void onListenerConnected() {
        Log.i(TAG, "notification listener connected");
        ensureOverlay();
    }

    private void ensureOverlay() {
        if (!Prefs.getBool(this, Prefs.KEY_BOOT, true)) {
            Log.i(TAG, "listener: boot 自启已关闭，跳过");
            return;
        }
        if (OverlayService.running) {
            Log.i(TAG, "listener: OverlayService 已在运行");
            return;
        }
        try {
            Intent i = new Intent(this, OverlayService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i);
            } else {
                startService(i);
            }
            Log.i(TAG, "listener: 已拉起 OverlayService");
        } catch (Throwable t) {
            Log.e(TAG, "listener: 拉起 OverlayService 失败", t);
        }
    }
}
