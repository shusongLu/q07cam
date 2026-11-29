package com.lushu.q07shell;

import android.content.Context;
import android.util.Log;
import android.view.ViewGroup;

import com.lushu.q07shell.api.Host;
import com.lushu.q07shell.api.Plugin;

import java.io.File;

import dalvik.system.DexClassLoader;

/**
 * 插件加载器。
 *
 * 插件就是一个 dex 文件：<外部私有目录>/plugin.dex
 * 入口类固定 com.lushu.plugin.Q07Plugin，实现 com.lushu.q07shell.api.Plugin。
 *
 * 加载用 parent-first 的 DexClassLoader：插件里不需要带 API 类，
 * 运行时会用壳自己的那份，所以以后加字段不会出现两份类冲突。
 */
public final class PluginManager {

    private static final String TAG = "Q07Shell";
    private static final String PLUGIN_NAME = "plugin.dex";
    private static final String ENTRY = "com.lushu.plugin.Q07Plugin";
    private static final int API = 1;

    private final Context ctx;
    private final ViewGroup container;

    private Plugin plugin;
    private DexClassLoader loader;
    private String status = "未加载";
    private long loadedStamp = -1;

    public PluginManager(Context ctx, ViewGroup container) {
        this.ctx = ctx.getApplicationContext();
        this.container = container;
    }

    public String status() {
        return status;
    }

    public Plugin plugin() {
        return plugin;
    }

    private File pluginFile() {
        File dir = ctx.getExternalFilesDir(null);
        return dir == null ? null : new File(dir, PLUGIN_NAME);
    }

    /**
     * 把外部目录里的 plugin*.dex 全部同步到内部目录，返回可加载的完整 classpath。
     *
     * - 为什么复制：ART 直接 mmap 外部存储（FUSE）会被 EACCES 拒，复制到内部再加载最稳；
     * - 为什么支持多个 dex：以后插件超过 65535 个方法时需要 classes2.dex，
     *   只要命名成 plugin2.dex / plugin3.dex 就能一起加载，不用改壳。
     */
    private String syncAndBuildPath() {
        File extDir = ctx.getExternalFilesDir(null);
        File innerDir = ctx.getFilesDir();
        StringBuilder cp = new StringBuilder();

        java.util.List<File> sources = new java.util.ArrayList<>();
        if (extDir != null && extDir.isDirectory()) {
            File[] fs = extDir.listFiles((d, n) -> n.startsWith("plugin") && n.endsWith(".dex"));
            if (fs != null) {
                java.util.Arrays.sort(fs, java.util.Comparator.comparing(File::getName));
                java.util.Collections.addAll(sources, fs);
            }
        }
        // 主 dex 必须排第一
        sources.sort((a, b) -> {
            boolean pa = a.getName().equals(PLUGIN_NAME), pb = b.getName().equals(PLUGIN_NAME);
            return pa == pb ? a.getName().compareTo(b.getName()) : (pa ? -1 : 1);
        });

        for (File src : sources) {
            File dst = new File(innerDir, src.getName());
            try {
                if (!dst.exists() || src.length() != dst.length()
                        || src.lastModified() > dst.lastModified()) {
                    java.io.FileInputStream in = new java.io.FileInputStream(src);
                    java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
                    byte[] buf = new byte[1 << 16];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                    out.close();
                    in.close();
                    Log.i(TAG, "synced " + src.getName() + " (" + dst.length() + ")");
                }
                if (cp.length() > 0) cp.append(File.pathSeparator);
                cp.append(dst.getAbsolutePath());
            } catch (Throwable t) {
                Log.w(TAG, "sync " + src.getName() + " failed: " + t);
            }
        }

        // 外部没有时，退回内部已有的（重启后仍然可用）
        if (cp.length() == 0) {
            File[] inner = innerDir.listFiles((d, n) -> n.startsWith("plugin") && n.endsWith(".dex"));
            if (inner != null) {
                java.util.Arrays.sort(inner, java.util.Comparator.comparing(File::getName));
                for (File f : inner) {
                    if (cp.length() > 0) cp.append(File.pathSeparator);
                    cp.append(f.getAbsolutePath());
                }
            }
        }
        return cp.toString();
    }

    private static long stamp(File f) {
        return f == null || !f.exists() ? -1 : (f.length() * 31 + f.lastModified());
    }

    /** 文件变了才重新加载，避免每次回到前台都重建界面。 */
    public void ensureLoaded() {
        long s = stamp(pluginFile());
        if (plugin != null && s == loadedStamp) return;
        reload();
    }

    public void reload() {
        destroy();
        String cp = syncAndBuildPath();
        if (cp.isEmpty()) {
            status = "未找到 plugin.dex";
            showFallback();
            return;
        }
        File f = new File(cp.split(File.pathSeparator)[0]);
        if (!f.exists()) {
            status = "未找到 plugin.dex";
            showFallback();
            return;
        }
        try {
            File opt = new File(ctx.getCodeCacheDir(), "plugin-opt");
            if (!opt.exists()) opt.mkdirs();
            loader = new DexClassLoader(cp, opt.getAbsolutePath(), null,
                    ctx.getClassLoader());
            Object o = Class.forName(ENTRY, true, loader).getDeclaredConstructor().newInstance();
            if (!(o instanceof Plugin)) {
                status = "入口类未实现 Plugin 接口";
                showFallback();
                return;
            }
            Plugin p = (Plugin) o;
            int v = p.apiVersion();
            if (v != API) {
                status = "接口版本不符：插件=" + v + "，壳=" + API;
                loader = null;
                showFallback();
                return;
            }
            container.removeAllViews();
            p.onCreate(ctx, host, container);
            plugin = p;
            loadedStamp = stamp(f);
            status = "插件 v" + p.version();
            Log.i(TAG, "plugin loaded: " + p.version());
        } catch (Throwable t) {
            Log.e(TAG, "plugin load failed", t);
            status = "加载失败：" + t.getClass().getSimpleName() + ": " + t.getMessage();
            plugin = null;
            loader = null;
            showFallback();
        }
    }

    public void destroy() {
        if (plugin != null) {
            try {
                plugin.onDestroy();
            } catch (Throwable ignored) {
            }
            plugin = null;
        }
        container.removeAllViews();
    }

    // ---------------------------------------------------------------- fallback

    private void showFallback() {
        container.removeAllViews();
        android.widget.LinearLayout box = new android.widget.LinearLayout(ctx);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(48, 48, 48, 48);
        box.setBackgroundColor(0xFF0B0F14);

        android.widget.TextView t = new android.widget.TextView(ctx);
        t.setText("Q07 宿主\n\n" + status
                + "\n\n把 plugin.dex 推到：\n" + (pluginFile() == null ? "?" : pluginFile().getAbsolutePath())
                + "\n然后：\n  adb shell am broadcast -a com.lushu.q07shell.RELOAD");
        t.setTextColor(0xFFB8C2D0);
        t.setTextSize(18);
        box.addView(t);
        container.addView(box);
    }

    private final Host host = new Host() {
        @Override
        public Context getContext() {
            return ctx;
        }

        @Override
        public String pluginDir() {
            File d = ctx.getExternalFilesDir(null);
            return d == null ? ctx.getFilesDir().getAbsolutePath() : d.getAbsolutePath();
        }

        @Override
        public void log(String msg) {
            Log.i(TAG, msg);
        }

        @Override
        public void toast(String msg) {
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.post(() -> android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show());
        }

        @Override
        public void requestReload() {
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            h.post(PluginManager.this::reload);
        }
    };
}
