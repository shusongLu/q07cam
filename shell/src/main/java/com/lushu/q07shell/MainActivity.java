package com.lushu.q07shell;

import android.app.Activity;
import android.os.Bundle;
import android.widget.FrameLayout;

/**
 * 宿主页面：只负责把插件的界面挂上/摘下。
 * 插件本体由 ShellService 持有，Activity 退出后它继续在后台运行。
 */
public class MainActivity extends Activity {

    private static MainActivity current;

    private FrameLayout container;
    private PluginManager plugins;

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
        if (plugins != null) plugins.detach();
        super.onDestroy();
    }
}
