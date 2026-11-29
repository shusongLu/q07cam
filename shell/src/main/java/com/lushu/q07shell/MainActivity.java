package com.lushu.q07shell;

import android.app.Activity;
import android.os.Bundle;
import android.widget.FrameLayout;

/**
 * 宿主页面：只做容器 + 插件生命周期转发。
 *
 * 所有界面和业务都在插件里，这里保持最小、稳定，尽量不再改。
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
        plugins = new PluginManager(this, container);
        plugins.ensureLoaded();
        if (getIntent() != null && getIntent().getBooleanExtra("reload", false)) {
            plugins.reload();
            getIntent().removeExtra("reload");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        current = this;
        if (plugins != null) {
            plugins.ensureLoaded();
            if (plugins.plugin() != null) {
                try {
                    plugins.plugin().onResume();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    @Override
    protected void onPause() {
        if (plugins != null && plugins.plugin() != null) {
            try {
                plugins.plugin().onPause();
            } catch (Throwable ignored) {
            }
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        if (plugins != null) plugins.destroy();
        super.onDestroy();
    }
}
