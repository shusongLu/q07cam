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
        // 先通知已打开的界面；界面不在前台时，把它拉起来并让它自己重载
        MainActivity.reloadNow();
        try {
            Intent i = new Intent(context, MainActivity.class);
            i.putExtra("reload", true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(i);
        } catch (Throwable t) {
            Log.w("Q07Shell", "startActivity: " + t);
        }
    }
}
