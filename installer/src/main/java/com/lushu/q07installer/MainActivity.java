package com.lushu.q07installer;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Vector;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class MainActivity extends Activity {
    private static final String TAG = "Q07Installer";
    private static final String CARAPP_PKG = "com.changan.acscenter";
    private static final String CARAPP_ACTIVITY =
            "com.changan.acscenter/com.lushu.q07shell.MainActivity";
    private static final int ADB_PORT = 5555;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private EditText ipInput;
    private Button installBtn;
    private ProgressBar progressBar;
    private TextView statusView;
    private TextView logView;
    private boolean busy;
    private int lastProgress = -1;
    private long lastProgressUiAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        appendLog("本机地址: " + localAddressText());
        SharedPreferences sp = getSharedPreferences("q07installer", MODE_PRIVATE);
        String lastIp = sp.getString("last_ip", "");
        if (!lastIp.isEmpty() && lastIp.length() <= 64) {
            ipInput.setHint("车机 IP（留空自动扫描，上次 " + lastIp + "）");
        }
    }

    private View buildUi() {
        int pad = dp(18);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.rgb(244, 247, 251));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, dp(22), pad, dp(26));

        TextView title = new TextView(this);
        title.setText("Q07 carapp 一键安装");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.rgb(17, 24, 39));
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("v1.2 · 内置 carapp v3.13 · 手机开热点 → 车机连上热点 → 点一下安装，无需电脑");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setTextColor(Color.rgb(107, 114, 128));
        sub.setPadding(0, dp(4), 0, dp(14));
        root.addView(sub);

        LinearLayout stepsCard = card();
        TextView steps = new TextView(this);
        steps.setText("1. 打开手机热点，让车机连接该热点。\n"
                + "2. 确认车机已开启 ADB 网络调试（端口 5555）。\n"
                + "3. 点下方按钮；首次连接请在车机屏幕上点“允许”/“始终允许”。\n"
                + "   若车机没弹授权框或一闪而过，通常是车机网络 ADB 未真正开启。\n"
                + "4. 等待自动推送安装；装好后会自动授予必要权限并打开 carapp。");
        steps.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        steps.setTextColor(Color.rgb(55, 65, 81));
        steps.setLineSpacing(dp(2), 1f);
        stepsCard.addView(steps);
        root.addView(stepsCard);

        ipInput = new EditText(this);
        ipInput.setSingleLine(true);
        ipInput.setHint("车机 IP（留空自动扫描，如 192.168.43.100）");
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        ipInput.setTextColor(Color.rgb(17, 24, 39));
        ipInput.setHintTextColor(Color.rgb(156, 163, 175));
        ipInput.setPadding(dp(14), dp(11), dp(14), dp(11));
        ipInput.setBackground(rounded(Color.WHITE, Color.rgb(209, 213, 219), 1, 12));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = dp(12);
        root.addView(ipInput, ilp);

        installBtn = new Button(this);
        installBtn.setText("一键搜索并安装 carapp");
        installBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        installBtn.setTypeface(Typeface.DEFAULT_BOLD);
        installBtn.setAllCaps(false);
        installBtn.setTextColor(Color.WHITE);
        installBtn.setBackground(rounded(Color.rgb(25, 118, 210), Color.rgb(25, 118, 210), 0, 14));
        installBtn.setOnClickListener(v -> startInstall());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54));
        blp.topMargin = dp(12);
        root.addView(installBtn, blp);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(10);
        root.addView(progressBar, plp);

        statusView = new TextView(this);
        statusView.setText("等待开始");
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setTextColor(Color.rgb(31, 41, 55));
        statusView.setPadding(0, dp(8), 0, dp(8));
        root.addView(statusView);

        LinearLayout logCard = card();
        TextView logTitle = new TextView(this);
        logTitle.setText("运行日志");
        logTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        logTitle.setTypeface(Typeface.DEFAULT_BOLD);
        logTitle.setTextColor(Color.rgb(107, 114, 128));
        logCard.addView(logTitle);

        ScrollView logScroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextColor(Color.rgb(75, 85, 99));
        logView.setLineSpacing(dp(1), 1f);
        logScroll.addView(logView);
        LinearLayout.LayoutParams lslp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170));
        lslp.topMargin = dp(6);
        logCard.addView(logScroll, lslp);
        root.addView(logCard);

        scroll.addView(root);
        return scroll;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        c.setBackground(rounded(Color.WHITE, Color.rgb(229, 231, 235), 1, 16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        c.setLayoutParams(lp);
        // 让 root.addView 保留 margin
        return c;
    }

    private GradientDrawable rounded(int fill, int stroke, int strokeDp, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), stroke);
        return g;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private void startInstall() {
        if (busy) return;
        busy = true;
        installBtn.setEnabled(false);
        installBtn.setAlpha(0.55f);
        progressBar.setProgress(0);
        lastProgress = -1;
        logView.setText("");
        setStatus("准备中…");
        String manual = ipInput.getText().toString().trim();
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(ipInput.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
        new Thread(() -> runInstall(manual), "q07-installer").start();
    }

    private void runInstall(String manual) {
        AdbClient client = null;
        try {
            KeyPair kp = loadKeyPair();
            client = new AdbClient(kp);
            final AtomicInteger authPrompted = new AtomicInteger(0);
            AdbClient.Listener listener = new AdbClient.Listener() {
                @Override public void onAuthRequired() {
                    authPrompted.set(1);
                    setStatus("车机要求调试授权：请在车机上点“允许”/“始终允许”…");
                    appendLog("车机弹出 ADB 授权窗口，等待车机上确认…");
                }
                @Override public void onStatus(String msg) {
                    setStatus(msg);
                }
            };

            List<String> targets;
            String directHost = null;
            int directPort = ADB_PORT;
            if (!manual.isEmpty()) {
                int colon = manual.lastIndexOf(':');
                if (colon > 0 && colon < manual.length() - 1) {
                    directHost = manual.substring(0, colon).trim();
                    try {
                        directPort = Integer.parseInt(manual.substring(colon + 1).trim());
                    } catch (Throwable e) {
                        throw new Exception("端口格式不对: " + manual);
                    }
                } else {
                    directHost = manual;
                }
                if (directHost.isEmpty() || directHost.contains(" ")) {
                    throw new Exception("IP 格式不对: " + manual);
                }
                targets = Collections.singletonList(directHost + ":" + directPort);
                appendLog("使用手动地址: " + directHost + ":" + directPort);
            } else {
                targets = findTargets(client, listener);
            }
            if (targets.isEmpty()) {
                throw new Exception("没找到开启 5555 端口的车机，请确认车机已连上手机热点并开启 ADB 网络调试");
            }
            appendLog("发现候选 ADB 地址: " + targets);

            boolean connected = false;
            String connectedHost = null;
            int connectedPort = ADB_PORT;
            for (String t : targets) {
                String host = t;
                int port = ADB_PORT;
                int colon = t.lastIndexOf(':');
                if (colon > 0) {
                    host = t.substring(0, colon);
                    try { port = Integer.parseInt(t.substring(colon + 1)); } catch (Throwable ignored) {}
                }
                setStatus("正在连接 " + host + ":" + port + " …");
                if (client.connect(host, port, 2500, 45000, listener)) {
                    connected = true;
                    connectedHost = host;
                    connectedPort = port;
                    break;
                }
                appendLog("连接 " + host + ":" + port + " 失败: " + client.lastError());
                if (authPrompted.get() == 1) {
                    throw new Exception(client.lastError().isEmpty()
                            ? "等待车机授权超时，请在车机上点“允许”后重试" : client.lastError());
                }
            }
            if (!connected) {
                throw new Exception("没有连上车机 ADB：" + client.lastError());
            }
            String banner = client.deviceInfo();
            String model = "";
            int mi = banner.indexOf("ro.product.model=");
            if (mi >= 0) {
                int end = banner.indexOf(';', mi);
                model = end > mi ? banner.substring(mi + 17, end) : banner.substring(mi + 17);
            }
            appendLog("ADB 已连接 " + connectedHost + ":" + connectedPort
                    + (model.isEmpty() ? "" : " (" + model + ")"));
            getSharedPreferences("q07installer", MODE_PRIVATE).edit()
                    .putString("last_ip", connectedHost).apply();

            long total = -1;
            try (AssetFileDescriptor afd = getAssets().openFd("carapp.apk")) {
                total = afd.getLength();
            } catch (Throwable ignored) {
            }
            if (total > 0) {
                appendLog(String.format("开始推送 carapp.apk (%.1f MB)…", total / 1048576f));
            } else {
                appendLog("开始推送 carapp.apk…");
            }
            final long totalBytes = total;
            try (InputStream is = getAssets().open("carapp.apk")) {
                client.syncSend("/data/local/tmp/q07_carapp.apk", is, totalBytes, (sent, all) -> {
                    if (all <= 0) return;
                    int pct = 5 + (int) Math.min(68, sent * 68 / all);
                    reportPushProgress(pct, sent, all);
                });
            }
            setStatus("推送完成，正在安装 carapp…");
            appendLog("推送完成，执行 pm install -r …");
            String out = client.exec("pm install -r /data/local/tmp/q07_carapp.apk", 120000).trim();
            appendLog("pm install: " + (out.isEmpty() ? "(无输出)" : out));
            if (!out.contains("Success")) {
                throw new Exception("安装失败: " + out);
            }
            String ver = client.exec("dumpsys package " + CARAPP_PKG
                    + " | grep -E 'versionName|versionCode|lastUpdateTime' | head -3", 15000).trim();
            if (!ver.isEmpty()) appendLog("车机已装版本: " + ver.replace('\n', ' '));
            setProgress(82, "正在授予权限（悬浮窗 / WRITE_SECURE_SETTINGS）…");
            try {
                long nhTotal = -1;
                try (AssetFileDescriptor afd = getAssets().openFd("nethelper.apk")) {
                    nhTotal = afd.getLength();
                } catch (Throwable ignored) {
                }
                try (InputStream nh = getAssets().open("nethelper.apk")) {
                    client.syncSend("/data/local/tmp/q07_nethelper.apk", nh, nhTotal, (sent, all) -> {});
                }
                appendLog("Installing HUD bridge helper nethelper.apk ...");
                String nhOut = client.exec("pm install -r /data/local/tmp/q07_nethelper.apk", 60000).trim();
                appendLog("pm install nethelper: " + (nhOut.isEmpty() ? "(no output)" : nhOut));
                safeExec(client, "rm -f /data/local/tmp/q07_nethelper.apk");
                if (!nhOut.contains("Success")) {
                    appendLog("WARN: nethelper install failed; HUD composite display will not work");
                }
            } catch (Throwable t) {
                appendLog("WARN: nethelper install error: " + t.getMessage());
            }
            safeExec(client, "pm grant " + CARAPP_PKG + " android.permission.WRITE_SECURE_SETTINGS");
            safeExec(client, "appops set " + CARAPP_PKG + " SYSTEM_ALERT_WINDOW allow");
            // 通知监听最好也顺手打开；老系统不支持该命令就忽略
            safeExec(client, "cmd notification allow_listener "
                    + CARAPP_PKG + "/com.lushu.q07shell.NotificationRelay", true);
            safeExec(client, "rm -f /data/local/tmp/q07_carapp.apk");
            setProgress(93, "正在启动 carapp…");
            String start = client.exec("am start -n " + CARAPP_ACTIVITY, 30000).trim();
            if (!start.isEmpty()) appendLog("am start: " + start.replace('\n', ' '));
            setProgress(100, "安装完成！已自动打开 carapp");
            appendLog("全部完成。若悬浮窗/通知监听未生效，可在 carapp 的“设置/悬浮窗”页按提示授权。");
            finishUi(true, null);
        } catch (Throwable t) {
            String msg = t.getMessage();
            if (msg == null || msg.isEmpty()) msg = t.toString();
            appendLog("失败: " + msg);
            setStatus("失败：" + msg);
            finishUi(false, msg);
        } finally {
            if (client != null) client.close();
            busy = false;
            ui.post(() -> {
                installBtn.setEnabled(true);
                installBtn.setAlpha(1f);
            });
        }
    }

    private void safeExec(AdbClient client, String command) {
        safeExec(client, command, false);
    }

    private void safeExec(AdbClient client, String command, boolean quietFailure) {
        try {
            String out = client.exec(command, 30000).trim();
            if (!out.isEmpty()) appendLog("$ " + command + "\n  " + out.replace('\n', ' '));
        } catch (Throwable t) {
            if (!quietFailure) appendLog("$ " + command + " 失败: " + t.getMessage());
        }
    }

    private KeyPair loadKeyPair() throws Exception {
        SharedPreferences sp = getSharedPreferences("q07installer", MODE_PRIVATE);
        String priv = sp.getString("adb_priv", null);
        String pub = sp.getString("adb_pub", null);
        if (priv != null && pub != null) {
            try {
                return AdbClient.decodeKeyPair(priv, pub);
            } catch (Throwable ignored) {
            }
        }
        KeyPair kp = AdbClient.generateKeyPair();
        sp.edit()
                .putString("adb_priv", AdbClient.encodePrivate(kp.getPrivate()))
                .putString("adb_pub", AdbClient.encodePublic(kp.getPublic()))
                .apply();
        return kp;
    }

    private List<String> findTargets(AdbClient client, AdbClient.Listener listener) {
        Set<String> localIps = new LinkedHashSet<>();
        Set<String> subnets = new LinkedHashSet<>();
        List<String> priority = new ArrayList<>();
        SharedPreferences sp = getSharedPreferences("q07installer", MODE_PRIVATE);
        String lastIp = sp.getString("last_ip", "");
        if (!lastIp.isEmpty()) priority.add(lastIp);
        priority.addAll(readArpIps());

        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                boolean cellular = name.startsWith("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("pdp") || name.startsWith("wwan")
                        || name.startsWith("ppp") || name.startsWith("tun");
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address)) continue;
                    if (a.isLoopbackAddress() || !a.isSiteLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    localIps.add(ip);
                    if (!cellular) {
                        int dot = ip.lastIndexOf('.');
                        if (dot > 0) subnets.add(ip.substring(0, dot));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // 常见安卓热点网段兜底（即使系统不暴露热点网卡也可以扫到）
        subnets.add("192.168.43");
        subnets.add("192.168.137");
        subnets.add("192.168.0");
        subnets.add("192.168.1");

        // 先快速探测 ARP/上次 IP
        List<String> open = new ArrayList<>();
        for (String ip : priority) {
            if (localIps.contains(ip)) continue;
            if (!isPrivateIpv4(ip)) continue;
            if (portOpen(ip, ADB_PORT, 400)) {
                appendLog("发现开放 5555 的地址: " + ip);
                open.add(ip);
            }
        }
        if (!open.isEmpty()) return open;

        appendLog("扫描网段: " + subnets);
        setStatus("正在扫描局域网，请稍候…");
        List<String> ips = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String prefix : subnets) {
            for (int i = 1; i <= 254; i++) {
                String ip = prefix + "." + i;
                if (localIps.contains(ip) || !seen.add(ip)) continue;
                ips.add(ip);
            }
        }
        ExecutorService pool = Executors.newFixedThreadPool(64);
        Vector<String> found = new Vector<>();
        AtomicInteger done = new AtomicInteger();
        AtomicInteger lastShown = new AtomicInteger(-1);
        for (String ip : ips) {
            pool.execute(() -> {
                if (!found.isEmpty()) return;
                if (portOpen(ip, ADB_PORT, 260)) {
                    found.add(ip);
                    appendLog("发现开放 5555 的地址: " + ip);
                }
                int d = done.incrementAndGet();
                int pct = d * 100 / Math.max(1, ips.size());
                if (pct / 5 != lastShown.get()) {
                    lastShown.set(pct / 5);
                    setStatus("正在扫描局域网 " + pct + "% …");
                }
            });
        }
        pool.shutdown();
        try {
            pool.awaitTermination(30, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        pool.shutdownNow();
        return found;
    }

    private List<String> readArpIps() {
        List<String> list = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/net/arp"))) {
            String line;
            br.readLine(); // header
            while ((line = br.readLine()) != null) {
                String[] p = line.trim().split("\\s+");
                if (p.length >= 4 && !"0x0".equalsIgnoreCase(p[3])) {
                    if (isPrivateIpv4(p[0])) list.add(p[0]);
                }
            }
        } catch (Throwable ignored) {
        }
        return list;
    }

    private static boolean isPrivateIpv4(String ip) {
        if (ip == null) return false;
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31);
        } catch (Throwable e) {
            return false;
        }
    }

    private static boolean portOpen(String ip, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Throwable ignored) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    private String localAddressText() {
        StringBuilder sb = new StringBuilder();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                if (ni == null || !ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        if (sb.length() > 0) sb.append("  ");
                        sb.append(ni.getName()).append("=").append(a.getHostAddress());
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.length() == 0 ? "(未检测到局域网地址)" : sb.toString();
    }

    private void reportPushProgress(int pct, long sent, long total) {
        long now = System.currentTimeMillis();
        if (pct == lastProgress && now - lastProgressUiAt < 150) return;
        lastProgress = pct;
        lastProgressUiAt = now;
        int pushPct = total > 0 ? (int) Math.min(100, sent * 100 / total) : 0;
        final String msg = String.format("正在推送 carapp.apk  %.1f / %.1f MB（%d%%）",
                sent / 1048576f, total / 1048576f, pushPct);
        setStatus(msg);
        ui.post(() -> progressBar.setProgress(pct));
    }

    private void setStatus(String s) {
        ui.post(() -> statusView.setText(s));
    }

    private void setProgress(int pct, String status) {
        lastProgress = pct;
        ui.post(() -> {
            progressBar.setProgress(pct);
            statusView.setText(status);
        });
    }

    private void finishUi(boolean ok, String msg) {
        // 已在各自线程里更新完成状态，这里只保留按钮恢复
    }

    private void appendLog(String line) {
        ui.post(() -> {
            if (logView == null) return;
            String old = logView.getText() == null ? "" : logView.getText().toString();
            if (old.length() > 12000) old = old.substring(old.length() - 8000);
            logView.setText(old + (old.isEmpty() ? "" : "\n") + line);
        });
    }
}
