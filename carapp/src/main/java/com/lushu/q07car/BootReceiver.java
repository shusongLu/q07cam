package com.lushu.q07car;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 开机自启。
 *
 * 注意：Android 8+ 在 BOOT_COMPLETED 里不能再 startService（后台启动限制），
 * 必须用 startForegroundService，否则会静默失败 —— 这是"开机自启没效果"的原因。
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "Q07Car";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : null;

        // 厂家的 init.se1000.rc 每次开机都会 setprop persist.log.start 1，
        // 把 logcollector 拉起来（持续写 /sdcard/log/AdayoLog 并压缩日志）。
        // 这里在开机后压回 0，logcollect.rc 里有对应的 stop 规则。
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            suppressVendorLogCollector();
        }

        if (!Prefs.getBool(context, Prefs.KEY_BOOT, true)) {
            Log.i(TAG, "boot(" + action + "): 已关闭开机自启");
            return;
        }
        // 亮屏/解锁这类广播会频繁到达，服务已在跑就不必重复拉
        if (OverlayService.running) {
            Log.i(TAG, "boot(" + action + "): 服务已在运行");
            return;
        }
        try {
            Intent i = new Intent(context, OverlayService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i);
            } else {
                context.startService(i);
            }
            Log.i(TAG, "boot(" + action + "): 已拉起 OverlayService");
        } catch (Throwable t) {
            Log.e(TAG, "boot 启动失败: " + t);
        }
    }

    /**
     * 把厂家日志采集压回关闭状态。
     *
     * init.se1000.rc 在开机时执行 setprop persist.log.start 1，
     * 而 logcollect.rc 里有 on property:persist.log.start=0 → stop logcollector，
     * 所以这里改成 0 即可让它在本次开机内停掉。
     */
    private static void suppressVendorLogCollector() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            sp.getMethod("set", String.class, String.class)
                    .invoke(null, "persist.log.start", "0");
            Log.i(TAG, "boot: persist.log.start=0（停掉厂家日志采集）");
        } catch (Throwable t) {
            Log.w(TAG, "boot: 压制 logcollector 失败: " + t);
        }
    }
}
