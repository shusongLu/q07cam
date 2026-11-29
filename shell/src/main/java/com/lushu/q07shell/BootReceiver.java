package com.lushu.q07shell;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 开机拉起常驻服务，让打灯弹窗随时可用。 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i("Q07Shell", "boot: " + (intent == null ? "?" : intent.getAction()));
        ShellService.start(context);
    }
}
