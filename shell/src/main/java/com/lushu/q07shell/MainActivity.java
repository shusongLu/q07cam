package com.lushu.q07shell;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.util.Log;
import android.widget.FrameLayout;

/**
 * 宿主页面：只负责把插件的界面挂上/摘下。
 * 插件本体由 ShellService 持有，Activity 退出后它继续在后台运行。
 */
public class MainActivity extends Activity {

    private static MainActivity current;

    private FrameLayout container;
    private PluginManager plugins;

    /** 闭锁/熄屏时自动收起界面，避免解锁被系统恢复出来（插件/服务不受影响）。 */
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i == null ? null : i.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                Log.i("Q07Shell", "screen off: finish UI");
                finish();
            }
        }
    };

    public static MainActivity current() {
        return current;
    }

    public static void reloadNow() {
        MainActivity a = current;
        if (a != null && a.plugins != null) {
            a.runOnUiThread(a.plugins::reload);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        container = new FrameLayout(this);
        setContentView(container);
        plugins = PluginManager.get(this);
        plugins.attach(container);
        ShellService.start(this);
        try {
            registerReceiver(screenReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        current = this;
        if (plugins != null) {
            plugins.ensureLoaded();
            plugins.resume();
        }
    }

    @Override
    protected void onPause() {
        if (plugins != null) plugins.pause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        try { unregisterReceiver(screenReceiver); } catch (Throwable ignored) {}
        if (plugins != null) plugins.detach();
        super.onDestroy();
    }
}
