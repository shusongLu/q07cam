package com.lushu.q07shell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 热更入口：推好新的 plugin.dex 后，发一条广播就能让它生效，不用重启 App。
 *
 *   adb shell am broadcast -a com.lushu.q07shell.RELOAD
 */
public class ReloadReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i("Q07Shell", "reload broadcast");
        // 界面开着就刷新界面；没开就只在后台重载插件，不弹界面（开车时热更方便）
        if (MainActivity.current() != null) {
            MainActivity.reloadNow();
        } else {
            try {
                PluginManager.get(context).reload();
            } catch (Throwable t) {
                Log.w("Q07Shell", "reload: " + t);
            }
        }
    }
}
