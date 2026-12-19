package com.lushu.q07shell;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

/**
 * 常驻服务：持有插件实例。
 *
 * 只要它在，插件就活着 —— 打灯弹窗这类"随时可能触发"的功能必须靠它，
 * 不能依赖 Activity 是否在前台。
 */
public class ShellService extends Service {

    private static final String CH = "q07shell";
    private static final int ID = 1;

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, ShellService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            Log.w("Q07Shell", "start service: " + t);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CH, "Q07", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Notification n = new Notification.Builder(this, CH)
                .setContentTitle("Q07 助手运行中")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .build();
        startForeground(ID, n);

        com.lushu.plugin.HudProxyVpnService.resetAcceptLocal(this);
        PluginManager.get(this).ensureLoaded();
        Log.i("Q07Shell", "service started");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        PluginManager.get(this).ensureLoaded();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
