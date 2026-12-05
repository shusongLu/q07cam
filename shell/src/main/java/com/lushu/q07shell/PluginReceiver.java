package com.lushu.q07shell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 通用插件事件入口（1.1+）。
 *
 * 插件/外部可以用显式广播叫醒进程并把事件转给插件，不必打开界面：
 *   adb shell am broadcast -a com.lushu.q07shell.PLUGIN_EVENT --es op xxx
 *
 * 收到后会先 ensureLoaded()，再调 Plugin.onHostEvent(action, intent)。
 */
public class PluginReceiver extends BroadcastReceiver {

    public static final String ACTION = "com.lushu.q07shell.PLUGIN_EVENT";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        Log.i("Q07Shell", "plugin event: " + action);
        try {
            PluginManager.get(context).deliverEvent(action, intent);
        } catch (Throwable t) {
            Log.w("Q07Shell", "plugin event: " + t);
        }
    }
}
