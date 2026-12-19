package com.lushu.q07shell;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.lushu.q07shell.api.Host;
import com.lushu.q07shell.api.Plugin;

import java.io.File;
import java.security.KeyPair;
import java.security.KeyPairGenerator;


/**
 * 插件加载器（单例）。
 *
 * 生命周期由 ShellService 持有：进程常驻 → 插件常驻 → 打灯时能随时弹窗。
 * 界面只是把插件自己的容器"挂"到 Activity 上，Activity 退出不影响插件运行。
 */
public final class PluginManager {

    private static final String TAG = "Q07Shell";
    private static final int API = 1;

    private static volatile PluginManager instance;
    private static volatile KeyPair adbKeys;

    private final Context ctx;
    /** 插件往这里加 View，与 Activity 无关；attach 时整体挂到窗口上。 */
    private final FrameLayout canvas;

    private Plugin plugin;
    private String status = "未加载";

    private volatile com.lushu.q07shell.api.A11yListener a11yListener;
    private volatile boolean a11yEnabled;

    public static PluginManager get(Context ctx) {
        PluginManager m = instance;
        if (m == null) {
            synchronized (PluginManager.class) {
                m = instance;
                if (m == null) {
                    m = new PluginManager(ctx.getApplicationContext());
                    instance = m;
                }
            }
        }
        return m;
    }

    private PluginManager(Context ctx) {
        this.ctx = ctx;
        this.canvas = new FrameLayout(ctx);
        this.canvas.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    public String status() {
        return status;
    }

    public Plugin plugin() {
        return plugin;
    }

    public FrameLayout canvas() {
        return canvas;
    }

    /** 把插件界面挂到 Activity 上。 */
    public void attach(ViewGroup host) {
        ensureLoaded();
        if (canvas.getParent() instanceof ViewGroup) {
            ((ViewGroup) canvas.getParent()).removeView(canvas);
        }
        host.removeAllViews();
        host.addView(canvas, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** Activity 退出时把界面摘下来，插件继续在后台跑。 */
    public void detach() {
        if (canvas.getParent() instanceof ViewGroup) {
            ((ViewGroup) canvas.getParent()).removeView(canvas);
        }
    }

    // ---------------------------------------------------------------- 无障碍转发

    static void dispatchA11yEvent(int type, String pkg, String cls, String text) {
        com.lushu.q07shell.api.A11yListener l = instance == null ? null : instance.a11yListener;
        if (l == null) return;
        try {
            l.onAccessibilityEvent(type, pkg, cls, text);
        } catch (Throwable ignored) {
        }
    }

    static void dispatchA11yState(boolean enabled) {
        if (instance != null) instance.a11yEnabled = enabled;
    }

    // ---------------------------------------------------------------- 加载

    public void ensureLoaded() {
        ensureBundled();
        if (plugin != null) return;
        reload();
    }

    /**
     * 插件类已静态编译进 carapp（不再走 DexClassLoader / plugin.dex 热更）。
     * 这里只把 assets 里的 SOA dex 和 api-model.json 释放到内部 files 目录，
     * 供插件反射加载 SOA 和读取接口模型；首次启动复制一次，之后长度一致直接跳过。
     */
    private void ensureBundled() {
        File dir = ctx.getFilesDir();
        try {
            String[] names = ctx.getAssets().list("");
            if (names == null) return;
            for (String n : names) {
                if (n == null) continue;
                boolean isModel = "api-model.json".equals(n);
                if (!isModel) {
                    if (!n.endsWith(".dex") || !n.startsWith("soa")) continue;
                }
                File dst = new File(dir, n);
                if (dst.exists() && dst.length() > 0) {
                    long alen = -1;
                    try {
                        alen = ctx.getAssets().openFd(n).getLength();
                    } catch (Throwable ignored) {
                    }
                    if (alen > 0 && dst.length() == alen) continue;
                    if (alen <= 0) continue;
                }
                try (java.io.InputStream in = ctx.getAssets().open(n);
                     java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
                    byte[] buf = new byte[1 << 16];
                    int r;
                    while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
                }
                Log.i(TAG, "bundled asset copied: " + n + " (" + dst.length() + " bytes)");
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureBundled: " + t);
        }
    }

    public void reload() {
        destroy();
        try {
            ensureBundled();
            com.lushu.plugin.Q07Plugin p = new com.lushu.plugin.Q07Plugin();
            int v = p.apiVersion();
            if (v != API) {
                status = "接口版本不符：插件=" + v + "，宿主=" + API;
                showFallback();
                return;
            }
            canvas.removeAllViews();
            p.onCreate(ctx, host, canvas);
            plugin = p;
            status = "插件 v" + p.version();
            Log.i(TAG, "plugin loaded: " + p.version());
        } catch (Throwable t) {
            Log.e(TAG, "plugin load failed", t);
            status = "加载失败：" + t.getClass().getSimpleName() + ": " + t.getMessage();
            plugin = null;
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
        canvas.removeAllViews();
    }

    public void resume() {
        if (plugin != null) {
            try {
                plugin.onResume();
            } catch (Throwable ignored) {
            }
        }
    }

    public void pause() {
        if (plugin != null) {
            try {
                plugin.onPause();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 把外部事件转给插件（PluginReceiver / 1.1+）。会先把插件加载起来。 */
    public void deliverEvent(String action, Intent intent) {
        ensureLoaded();
        Plugin p = plugin;
        if (p == null) return;
        try {
            p.onHostEvent(action, intent);
        } catch (Throwable t) {
            Log.w(TAG, "onHostEvent " + action + ": " + t);
        }
    }

    // ---------------------------------------------------------------- fallback

    private void showFallback() {
        canvas.removeAllViews();
        android.widget.LinearLayout box = new android.widget.LinearLayout(ctx);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(48, 48, 48, 48);
        box.setBackgroundColor(0xFF0B0F14);

        android.widget.TextView t = new android.widget.TextView(ctx);
        t.setText("Q07 插件加载失败\n\n" + status);
        t.setTextColor(0xFFB8C2D0);
        t.setTextSize(18);
        box.addView(t);
        canvas.addView(box);
    }

    private final Host host = new Host() {
        @Override
        public Context getContext() {
            return ctx;
        }

        @Override
        public String pluginDir() {
            return ctx.getFilesDir().getAbsolutePath();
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

        @Override
        public com.lushu.q07shell.api.A11y a11y() {
            return a11y;
        }

        @Override
        public com.lushu.q07shell.api.Shell shell() {
            return shell;
        }

        @Override
        public com.lushu.q07shell.api.Notify notifications() {
            return notify;
        }

        @Override
        public int hostApi() {
            return 1;
        }

        @Override
        public Activity activity() {
            return MainActivity.current();
        }

        @Override
        public Object invoke(String op, Object arg) {
            if (op == null) return null;
            try {
                switch (op) {
                    case "activity":
                        return MainActivity.current();
                    case "finishUi": {
                        final Activity a = MainActivity.current();
                        if (a != null) a.runOnUiThread(a::finish);
                        return a != null;
                    }
                    case "startActivity": {
                        if (arg instanceof Intent) {
                            Intent i = (Intent) arg;
                            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            ctx.startActivity(i);
                            return true;
                        }
                        return false;
                    }
                    case "openOverlaySettings": {
                        ctx.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + ctx.getPackageName()))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        return true;
                    }
                    case "openNotificationSettings": {
                        ctx.startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        return true;
                    }
                    case "openAccessibilitySettings": {
                        ctx.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        return true;
                    }
                    case "openAppDetails": {
                        ctx.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + ctx.getPackageName()))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        return true;
                    }
                    case "canDrawOverlays":
                        return Settings.canDrawOverlays(ctx);
                    case "isInteractive": {
                        android.os.PowerManager pm =
                                (android.os.PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                        return pm != null && pm.isInteractive();
                    }
                    case "requestIgnoreBattery": {
                        ctx.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + ctx.getPackageName()))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        return true;
                    }
                    case "startService":
                        ShellService.start(ctx);
                        return true;
                    case "reload":
                        requestReload();
                        return true;
                    case "ensureLoaded":
                        ensureLoaded();
                        return true;
                    case "packageName":
                        return ctx.getPackageName();
                    case "pluginDir":
                        return pluginDir();
                    case "hostApi":
                        return 1;
                    case "toast":
                        if (arg != null) toast(String.valueOf(arg));
                        return true;
                    case "log":
                        if (arg != null) log(String.valueOf(arg));
                        return true;
                    default:
                        return null;
                }
            } catch (Throwable t) {
                Log.w(TAG, "invoke " + op + ": " + t);
                return null;
            }
        }
    };

    // ---------------------------------------------------------------- 通知转发

    private volatile com.lushu.q07shell.api.NotifyListener notifyListener;
    private volatile boolean notifyEnabled;

    static void dispatchNotification(String pkg, String title, String text, String big, String sub,
                                     String mediaTitle, String artist, String album, String lyric,
                                     boolean playing, long pos, long dur) {
        PluginManager m = instance;
        com.lushu.q07shell.api.NotifyListener l = m == null ? null : m.notifyListener;
        if (l == null) return;
        try {
            l.onNotification(pkg, title, text, big, sub, mediaTitle, artist, album, lyric,
                    playing, pos, dur);
        } catch (Throwable ignored) {
        }
    }

    static void dispatchNotifyState(boolean enabled) {
        if (instance != null) instance.notifyEnabled = enabled;
    }

    private final com.lushu.q07shell.api.Notify notify = new com.lushu.q07shell.api.Notify() {
        @Override
        public boolean isEnabled() {
            return notifyEnabled;
        }

        @Override
        public void setListener(com.lushu.q07shell.api.NotifyListener listener) {
            PluginManager.this.notifyListener = listener;
        }
    };

    // ---------------------------------------------------------------- 本地 ADB

    private LocalAdb localAdb;

    private LocalAdb adb() {
        if (localAdb == null) {
            java.util.List<Integer> ports = new java.util.ArrayList<>();
            ports.add(5555);
            ports.add(5556);
            ports.add(5557);
            localAdb = new LocalAdb(adbKeys(ctx), ports);
        }
        return localAdb;
    }

    /** 生成/复用本机的 adb 私钥，第一次连接时车机会弹"允许调试"。 */
    private static synchronized KeyPair adbKeys(Context ctx) {
        if (adbKeys != null) return adbKeys;
        java.io.File pubF = new java.io.File(ctx.getFilesDir(), "adbkey.pub");
        java.io.File privF = new java.io.File(ctx.getFilesDir(), "adbkey.pk8");
        try {
            if (privF.exists() && pubF.exists()) {
                byte[] priv = android.util.Base64.decode(readAll(privF), android.util.Base64.NO_WRAP);
                byte[] pub = android.util.Base64.decode(readAll(pubF), android.util.Base64.NO_WRAP);
                java.security.KeyFactory kf = java.security.KeyFactory.getInstance("RSA");
                java.security.PrivateKey pk = kf.generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(priv));
                java.security.PublicKey pu = kf.generatePublic(new java.security.spec.X509EncodedKeySpec(pub));
                adbKeys = new KeyPair(pu, pk);
                return adbKeys;
            }
        } catch (Throwable t) {
            Log.w(TAG, "load adb key failed: " + t);
        }
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            KeyPair kp = kpg.generateKeyPair();
            write(privF, android.util.Base64.encodeToString(kp.getPrivate().getEncoded(), android.util.Base64.NO_WRAP));
            write(pubF, android.util.Base64.encodeToString(kp.getPublic().getEncoded(), android.util.Base64.NO_WRAP));
            adbKeys = kp;
            Log.i(TAG, "adb key generated");
        } catch (Throwable t) {
            Log.e(TAG, "generate adb key failed", t);
        }
        return adbKeys;
    }

    private static String readAll(java.io.File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        byte[] b = new byte[(int) f.length()];
        int off = 0;
        while (off < b.length) {
            int r = in.read(b, off, b.length - off);
            if (r < 0) break;
            off += r;
        }
        in.close();
        return new String(b, "UTF-8");
    }

    private static void write(java.io.File f, String s) throws Exception {
        java.io.FileOutputStream out = new java.io.FileOutputStream(f);
        out.write(s.getBytes("UTF-8"));
        out.close();
    }

    private final com.lushu.q07shell.api.Shell shell = new com.lushu.q07shell.api.Shell() {
        @Override
        public boolean isReady() {
            return localAdb != null && localAdb.isConnected();
        }

        @Override
        public boolean connect() {
            return adb().connect();
        }

        @Override
        public String exec(String command) {
            return adb().exec(command);
        }

        @Override
        public String lastError() {
            return localAdb == null ? "未初始化" : localAdb.lastError();
        }
    };

    private final com.lushu.q07shell.api.A11y a11y = new com.lushu.q07shell.api.A11y() {
        @Override
        public boolean isEnabled() {
            return A11yService.get() != null;
        }

        @Override
        public void performGlobalAction(int action) {
            A11yService s = A11yService.get();
            if (s != null) s.performGlobalAction(action);
        }

        @Override
        public String describeWindows() {
            A11yService s = A11yService.get();
            return s == null ? "无障碍未启用" : s.windows();
        }

        @Override
        public void setListener(com.lushu.q07shell.api.A11yListener listener) {
            PluginManager.this.a11yListener = listener;
        }
    };
}
