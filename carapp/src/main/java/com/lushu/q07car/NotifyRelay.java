package com.lushu.q07car;

import android.content.Intent;
import android.os.Build;
import android.service.notification.NotificationListenerService;
import android.util.Log;

/**
 * 通知监听复活口（3.4+）。
 *
 * 车机在关屏时会 force-stop 第三方应用，之后开机广播、静态接收器、START_STICKY、
 * Alarm/Job 全部失效；唯一还会被系统重新绑定的系统服务是通知监听。
 *
 * 所以监听一连接就把 OverlayService（悬浮窗/摄像头预连）拉起来，
 * 锁车解锁后不用手动打开 carapp。
 */
public class NotifyRelay extends NotificationListenerService {

    private static final String TAG = "Q07Car";

    @Override
    public void onListenerConnected() {
        Log.i(TAG, "notification listener connected");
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
