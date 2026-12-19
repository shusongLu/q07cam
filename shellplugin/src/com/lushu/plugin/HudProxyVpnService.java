package com.lushu.plugin;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local HUD bridge:
 * 1. Claims 172.16.119.2/32 on tun0 so navi.service's HUD WebSocket connects to
 *    our local sink listener (port 10002) instead of the real HUD box.
 * 2. Relays our own composite WebSocket (127.0.0.1:10022) to the real HUD box
 *    through eth0 (SO_BINDTODEVICE + source 172.16.119.1).
 * 3. Uses the platform-signed helper app to toggle eth0 accept_local so the
 *    relay can talk to 172.16.119.2 while that address is also local on tun0.
 */
public final class HudProxyVpnService extends VpnService {
    private static final String TAG = "Q07HudBridge";
    public static final String HUD_IP = "172.16.119.2";
    public static final int HUD_PORT = 10002;
    public static final int PROXY_PORT = 10022;
    private static final String SRC_IP = "172.16.119.1";
    private static final String HELPER_PKG = "de.dsa.ford.otaflash";
    private static final String HELPER_CLS = "de.dsa.ford.otaflash.CmdReceiver";
    private static final String HELPER_ACTION = "com.lushu.q07nethelper.CMD";
    private static final String CH = "q07hudbridge";
    private static final int NID = 2;
    public static final int MODE_COMPOSITE = 0;
    public static final int MODE_SNIFF = 1;

    public interface SniffListener {
        void onMessage(int cmd, int totalLen, byte[] payload, int w, int h);
        void onState(boolean active, String msg);
    }

    private static volatile HudProxyVpnService instance;
    private static volatile SniffListener sniffListener;
    private static volatile byte[] lastSniffPayload;
    private static volatile int lastSniffCmd, lastSniffLen, lastSniffW, lastSniffH;
    private long lastSniffPublishNs;
    private volatile int mode = MODE_COMPOSITE;
    private final AtomicBoolean starting = new AtomicBoolean(false);
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private volatile boolean running;
    private volatile ParcelFileDescriptor tun;
    private volatile ServerSocket sinkServer;
    private volatile ServerSocket proxyServer;
    private volatile Thread bridgeThread;
    private volatile boolean stopRequested;

    public static boolean isRunning() {
        HudProxyVpnService s = instance;
        return s != null && s.running;
    }

    public static boolean isSniffRunning() {
        HudProxyVpnService s = instance;
        return s != null && s.running && s.mode == MODE_SNIFF;
    }

    public static void start(Context ctx) {
        start(ctx, MODE_COMPOSITE);
    }

    public static void startSniff(Context ctx) {
        start(ctx, MODE_SNIFF);
    }

    public static synchronized void start(Context ctx, int wantMode) {
        if (ctx == null) return;
        try {
            HudProxyVpnService cur = instance;
            if (cur != null && cur.running && cur.mode == wantMode) return;
            if (cur != null && (cur.running || cur.starting.get())) {
                cur.stopBridge("switch-mode");
            }
            Intent prep = VpnService.prepare(ctx);
            if (prep != null) {
                Intent ci = new Intent(ctx, HudVpnConsentActivity.class);
                ci.putExtra("mode", wantMode);
                ci.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                ctx.startActivity(ci);
                Log.i(TAG, "VPN consent requested mode=" + wantMode);
                return;
            }
            Intent i = new Intent(ctx, HudProxyVpnService.class);
            i.putExtra("mode", wantMode);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
            Log.i(TAG, "start requested mode=" + wantMode);
        } catch (Throwable t) {
            Log.w(TAG, "start failed: " + t);
        }
    }

    public static void stop() {
        HudProxyVpnService s = instance;
        if (s != null) s.stopBridge("static");
    }

    public static void setSniffListener(SniffListener l) {
        sniffListener = l;
        if (l != null) {
            if (isSniffRunning()) {
                try { l.onState(true, "劫持中"); } catch (Throwable ignored) {}
            }
            replaySniff();
        }
    }

    public static void replaySniff() {
        SniffListener l = sniffListener;
        byte[] p = lastSniffPayload;
        int cmd = lastSniffCmd, len = lastSniffLen, w = lastSniffW, h = lastSniffH;
        if (l != null && p != null) {
            try { l.onMessage(cmd, len, p, w, h); } catch (Throwable ignored) {}
        }
    }

    private static void notifySniffState(boolean active, String msg) {
        SniffListener l = sniffListener;
        if (l != null) {
            try { l.onState(active, msg); } catch (Throwable ignored) {}
        }
    }

    public static void resetAcceptLocal(Context ctx) {
        if (ctx == null || isRunning()) return;
        try {
            Intent i = new Intent(HELPER_ACTION);
            i.setClassName(HELPER_PKG, HELPER_CLS);
            i.putExtra("cmd", "sysctl");
            i.putExtra("family", 4);
            i.putExtra("which", 1);
            i.putExtra("ifname", "eth0");
            i.putExtra("param", "accept_local");
            i.putExtra("value", "0");
            ctx.sendBroadcast(i);
        } catch (Throwable ignored) {
        }
    }

    @Override public IBinder onBind(Intent intent) {
        return super.onBind(intent);
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        if (intent != null && "STOP".equals(intent.getAction())) {
            stopBridge("stop-action");
            return START_NOT_STICKY;
        }
        int wantMode = intent != null ? intent.getIntExtra("mode", MODE_COMPOSITE) : MODE_COMPOSITE;
        startForegroundNow();
        if (this.mode != wantMode && (running || starting.get())) {
            stopBridge("mode-change");
        }
        this.mode = wantMode;
        if (!running && starting.compareAndSet(false, true)) {
            stopRequested = false;
            Thread t = new Thread(this::startBridge, "q07-hudbridge-start");
            bridgeThread = t;
            t.start();
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        stopBridge("onDestroy");
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override public void onRevoke() {
        Log.w(TAG, "VPN revoked by system");
        stopBridge("revoked");
        stopSelf();
        super.onRevoke();
    }

    private void startForegroundNow() {
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CH, "Q07 HUD Bridge",
                        NotificationManager.IMPORTANCE_LOW);
                nm.createNotificationChannel(ch);
            }
            Notification n = new Notification.Builder(this, CH)
                    .setContentTitle("Q07 HUD bridge")
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .build();
            startForeground(NID, n);
        } catch (Throwable t) {
            Log.w(TAG, "startForeground: " + t);
        }
    }

    private synchronized void startBridge() {
        try {
            Intent prep = VpnService.prepare(this);
            if (prep != null) {
                Log.w(TAG, "VPN consent missing");
                throw new IllegalStateException("VPN not prepared");
            }
            if (stopRequested) return;
            if (!setAcceptLocal(true)) {
                Log.w(TAG, "accept_local did not become 1 (helper missing?)");
                throw new IllegalStateException("helper not available");
            }
            if (stopRequested) { setAcceptLocal(false); return; }
            // Bind listeners BEFORE setting the local address so navi's reconnect lands here.
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", HUD_PORT), 20);
            sinkServer = ss;
            running = true;
            Thread st = new Thread(() -> acceptSink(ss), "q07-hud-sink");
            st.setDaemon(true);
            st.start();
            if (mode == MODE_COMPOSITE) {
                ServerSocket ps = new ServerSocket();
                ps.setReuseAddress(true);
                ps.bind(new InetSocketAddress("127.0.0.1", PROXY_PORT), 20);
                proxyServer = ps;
                Thread pt = new Thread(() -> acceptProxy(ps), "q07-hud-proxy");
                pt.setDaemon(true);
                pt.start();
            }

            if (stopRequested) { stopBridge("cancelled"); return; }
            Builder b = new Builder();
            b.setSession("Q07HudBridge");
            b.addAddress(HUD_IP, 32);
            b.addRoute(HUD_IP, 32);
            b.setMtu(1500);
            ParcelFileDescriptor fd = b.establish();
            if (fd == null) throw new IllegalStateException("establish null");
            tun = fd;
            Log.i(TAG, "bridge up mode=" + (mode == MODE_SNIFF ? "sniff" : "composite")
                    + " sink=" + HUD_IP + ":" + HUD_PORT
                    + (mode == MODE_COMPOSITE ? " proxy=127.0.0.1:" + PROXY_PORT : ""));
            if (mode == MODE_SNIFF) notifySniffState(true, "劫持中：等待原车帧...");
        } catch (Throwable t) {
            Log.e(TAG, "startBridge failed: " + t, t);
            stopBridge("start-failed");
        } finally {
            starting.set(false);
        }
    }

    private synchronized void stopBridge(String why) {
        stopRequested = true;
        boolean was = running || tun != null || sinkServer != null || proxyServer != null;
        running = false;
        closeQuietly(sinkServer); sinkServer = null;
        closeQuietly(proxyServer); proxyServer = null;
        for (Socket s : sockets) closeQuietly(s);
        sockets.clear();
        ParcelFileDescriptor fd = tun; tun = null;
        if (fd != null) { try { fd.close(); } catch (Throwable ignored) {} }
        setAcceptLocal(false);
        int oldMode = mode;
        try { stopForeground(true); } catch (Throwable ignored) {}
        if (was) Log.i(TAG, "bridge stopped: " + why);
        if (oldMode == MODE_SNIFF) notifySniffState(false, "已关闭，原车 HUD 流已恢复直连");
        try { stopSelf(); } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------- helper + sysctl

    private boolean setAcceptLocal(boolean on) {
        try {
            Intent i = new Intent(HELPER_ACTION);
            i.setClassName(HELPER_PKG, HELPER_CLS);
            i.putExtra("cmd", "sysctl");
            i.putExtra("family", 4);
            i.putExtra("which", 1);
            i.putExtra("ifname", "eth0");
            i.putExtra("param", "accept_local");
            i.putExtra("value", on ? "1" : "0");
            sendBroadcast(i);
        } catch (Throwable t) {
            Log.w(TAG, "helper broadcast: " + t);
        }
        if (!on) return true;
        String want = "1";
        long end = System.currentTimeMillis() + 1200;
        while (System.currentTimeMillis() < end) {
            if (want.equals(readSysctl())) return true;
            try { Thread.sleep(25); } catch (Throwable ignored) {}
        }
        Log.w(TAG, "accept_local read=" + readSysctl());
        return false;
    }

    private static String readSysctl() {
        try (FileInputStream in = new FileInputStream(
                "/proc/sys/net/ipv4/conf/eth0/accept_local")) {
            int b = in.read();
            if (b < 0) return "";
            return String.valueOf((char) b).trim();
        } catch (Throwable t) {
            return "?";
        }
    }

    // ---------------------------------------------------------------- native sink

    private void acceptSink(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            try {
                Socket c = ss.accept();
                sockets.add(c);
                final int m = mode;
                Thread t = new Thread(() -> {
                    if (m == MODE_SNIFF) handleSniffSink(c);
                    else handleSink(c);
                }, "q07-hud-sink-io");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                if (running && !ss.isClosed() && !(t instanceof SocketException)) {
                    Log.w(TAG, "sink accept: " + t);
                }
            }
        }
    }

    private void handleSink(Socket c) {
        try {
            c.setTcpNoDelay(true);
            try { c.setReceiveBufferSize(1024 * 1024); } catch (Throwable ignored) {}
            InputStream in = c.getInputStream();
            OutputStream out = c.getOutputStream();
            ByteArrayOutputStream hs = new ByteArrayOutputStream();
            int match = 0;
            int b;
            while ((b = in.read()) >= 0 && hs.size() < 8192) {
                hs.write(b);
                if ((match == 0 && b == '\r') || (match == 1 && b == '\n')
                        || (match == 2 && b == '\r') || (match == 3 && b == '\n')) match++;
                else match = (b == '\r') ? 1 : 0;
                if (match == 4) break;
            }
            String req = hs.toString("ISO-8859-1");
            String key = null;
            for (String line : req.split("\r\n")) {
                if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                    key = line.substring(line.indexOf(':') + 1).trim();
                    break;
                }
            }
            if (key != null) {
                MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
                sha1.update((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes("UTF-8"));
                String accept = Base64.encodeToString(sha1.digest(), Base64.NO_WRAP);
                String resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                        + "Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(resp.getBytes("ISO-8859-1"));
                out.flush();
                Log.i(TAG, "native sink ws ok " + c.getRemoteSocketAddress());
            }
            byte[] buf = new byte[65536];
            long total = 0;
            int n;
            while (running && (n = in.read(buf)) >= 0) total += n;
            Log.i(TAG, "native sink closed bytes=" + total);
        } catch (Throwable t) {
            if (running) Log.w(TAG, "sink io: " + t);
        } finally {
            sockets.remove(c);
            closeQuietly(c);
        }
    }

    // ---------------------------------------------------------------- native stream sniff (forward + capture)

    private void handleSniffSink(Socket c) {
        Socket up = null;
        try {
            c.setTcpNoDelay(true);
            up = openUpstream();
            if (up == null) {
                closeQuietly(c);
                return;
            }
            sockets.add(up);
            final Socket fc = c, fu = up;
            Thread back = new Thread(() -> pump(fu, fc), "q07-sniff-back");
            back.setDaemon(true);
            back.start();

            InputStream in = c.getInputStream();
            OutputStream out = up.getOutputStream();
            WsSniffParser parser = new WsSniffParser(this::onSniffWsMessage);
            byte[] buf = new byte[65536];
            int n;
            long total = 0;
            while (running && mode == MODE_SNIFF && (n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
                parser.feed(buf, 0, n);
                total += n;
            }
            Log.i(TAG, "sniff sink closed bytes=" + total);
        } catch (Throwable t) {
            if (running) Log.w(TAG, "sniff sink: " + t);
        } finally {
            if (up != null) sockets.remove(up);
            sockets.remove(c);
            closeQuietly(up);
            closeQuietly(c);
        }
    }

    private void onSniffWsMessage(int opcode, int payloadLen, byte[] payload) {
        if (opcode != 2 || payload == null || payloadLen < 2) return;
        if ((payload[0] & 0xFF) != 0x7F) return;
        int cmd = payload[1] & 0xFF;
        int w = 0, h = 0;
        if (cmd == 3) {
            if (payloadLen < 6) return;
            w = (payload[2] & 0xFF) | ((payload[3] & 0xFF) << 8);
            h = (payload[4] & 0xFF) | ((payload[5] & 0xFF) << 8);
            if (w <= 0 || h <= 0 || payloadLen < 6 + 2L * w * h) return;
        } else if (cmd == 2) {
            if (payloadLen <= 6) return;
        } else {
            return;
        }
        long now = System.nanoTime();
        if (now - lastSniffPublishNs < 120_000_000L) return;
        lastSniffPublishNs = now;
        lastSniffPayload = payload;
        lastSniffCmd = cmd;
        lastSniffLen = payloadLen;
        lastSniffW = w;
        lastSniffH = h;
        SniffListener l = sniffListener;
        if (l != null) {
            try { l.onMessage(cmd, payloadLen, payload, w, h); } catch (Throwable ignored) {}
        }
    }

    private static final class WsSniffParser {
        interface Sink { void onMessage(int opcode, int payloadLen, byte[] payload); }
        private final Sink sink;
        private int httpState;
        private boolean ws;
        private int state;
        private final byte[] hdr = new byte[14];
        private int hdrPos, hdrNeed = 2;
        private int opcode;
        private boolean masked;
        private long payloadLen;
        private final byte[] mask = new byte[4];
        private byte[] payload;
        private int payloadPos;
        private long skipRemain;

        WsSniffParser(Sink sink) { this.sink = sink; }

        void feed(byte[] data, int off, int len) {
            int i = off, end = off + len;
            while (i < end) {
                if (!ws) {
                    int b = data[i++] & 0xFF;
                    if ((httpState == 0 || httpState == 2) && b == '\r') httpState++;
                    else if ((httpState == 1 || httpState == 3) && b == '\n') httpState++;
                    else httpState = (b == '\r') ? 1 : 0;
                    if (httpState == 4) { ws = true; resetFrame(); }
                    continue;
                }
                if (state == 0) {
                    hdr[hdrPos++] = data[i++];
                    if (hdrPos == 2) {
                        int b1 = hdr[1] & 0xFF;
                        opcode = (hdr[0] & 0xFF) & 0x0F;
                        masked = (b1 & 0x80) != 0;
                        int l = b1 & 0x7F;
                        if (l == 126) hdrNeed = 2 + 2 + (masked ? 4 : 0);
                        else if (l == 127) hdrNeed = 2 + 8 + (masked ? 4 : 0);
                        else { payloadLen = l; hdrNeed = 2 + (masked ? 4 : 0); }
                    }
                    if (hdrPos == hdrNeed) {
                        int len7 = hdr[1] & 0x7F;
                        if (len7 == 126) {
                            payloadLen = ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
                        } else if (len7 == 127) {
                            long v = 0;
                            for (int k = 0; k < 8; k++) v = (v << 8) | (hdr[2 + k] & 0xFF);
                            payloadLen = v;
                        }
                        if (masked) {
                            int mp = hdrNeed - 4;
                            System.arraycopy(hdr, mp, mask, 0, 4);
                        }
                        if (payloadLen < 0 || payloadLen > 8L * 1024 * 1024) {
                            skipRemain = payloadLen;
                            state = 2;
                        } else if (payloadLen == 0) {
                            finishMessage();
                            resetFrame();
                        } else {
                            payload = new byte[(int) payloadLen];
                            payloadPos = 0;
                            state = 1;
                        }
                    }
                    continue;
                }
                if (state == 1) {
                    int need = payload.length - payloadPos;
                    int n = Math.min(need, end - i);
                    if (masked) {
                        for (int k = 0; k < n; k++) {
                            payload[payloadPos + k] = (byte) (data[i + k] ^ mask[(payloadPos + k) & 3]);
                        }
                    } else {
                        System.arraycopy(data, i, payload, payloadPos, n);
                    }
                    i += n;
                    payloadPos += n;
                    if (payloadPos >= payload.length) {
                        finishMessage();
                        resetFrame();
                    }
                    continue;
                }
                if (state == 2) {
                    int n = (int) Math.min(skipRemain, end - i);
                    i += n;
                    skipRemain -= n;
                    if (skipRemain <= 0) resetFrame();
                }
            }
        }

        private void finishMessage() {
            if (sink != null && payload != null) {
                sink.onMessage(opcode, payloadPos, payload);
            }
        }

        private void resetFrame() {
            state = 0;
            hdrPos = 0;
            hdrNeed = 2;
            opcode = 0;
            masked = false;
            payloadLen = 0;
            payload = null;
            payloadPos = 0;
            skipRemain = 0;
        }
    }

    // ---------------------------------------------------------------- proxy to real HUD

    private void acceptProxy(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            try {
                Socket c = ss.accept();
                try { c.setTcpNoDelay(true); } catch (Throwable ignored) {}
                sockets.add(c);
                Thread t = new Thread(() -> handleProxy(c), "q07-hud-proxy-io");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                if (running && !ss.isClosed() && !(t instanceof SocketException)) {
                    Log.w(TAG, "proxy accept: " + t);
                }
            }
        }
    }

    private void handleProxy(Socket c) {
        Socket up = null;
        try {
            up = openUpstream();
            if (up == null) {
                c.close();
                return;
            }
            sockets.add(up);
            final Socket fc = c, fu = up;
            Thread uc = new Thread(() -> pump(fu, fc), "q07-hud-pump-uc");
            uc.setDaemon(true);
            uc.start();
            pump(fc, fu);
        } catch (Throwable t) {
            if (running) Log.w(TAG, "proxy io: " + t);
        } finally {
            if (up != null) sockets.remove(up);
            sockets.remove(c);
            closeQuietly(up);
            closeQuietly(c);
        }
    }

    private static void pump(Socket from, Socket to) {
        byte[] buf = new byte[65536];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(from);
            closeQuietly(to);
        }
    }

    private Socket openUpstream() {
        Socket s = new Socket();
        try {
            s.bind(new InetSocketAddress(SRC_IP, 0));
            try { s.setSendBufferSize(1024 * 1024); } catch (Throwable ignored) {}
            try { s.setTcpNoDelay(true); } catch (Throwable ignored) {}
            try { protect(s); } catch (Throwable t) { Log.w(TAG, "protect: " + t); }
            try {
                FileDescriptor fd = getSocketFd(s);
                setsockoptIfreq(fd, 1, 25, "eth0");
            } catch (Throwable t) {
                Log.w(TAG, "bindDevice: " + t);
            }
            long t0 = System.currentTimeMillis();
            s.connect(new InetSocketAddress(HUD_IP, HUD_PORT), 3000);
            Log.i(TAG, "upstream connected " + s.getLocalSocketAddress()
                    + " in " + (System.currentTimeMillis() - t0) + "ms");
            return s;
        } catch (Throwable t) {
            Log.w(TAG, "upstream failed: " + t);
            closeQuietly(s);
            return null;
        }
    }

    private static FileDescriptor getSocketFd(Socket s) throws Exception {
        Method m = Socket.class.getDeclaredMethod("getFileDescriptor$");
        m.setAccessible(true);
        return (FileDescriptor) m.invoke(s);
    }

    private static void setsockoptIfreq(FileDescriptor fd, int level, int opt, String ifname)
            throws Exception {
        Class<?> os = Class.forName("android.system.Os");
        Method m = os.getDeclaredMethod("setsockoptIfreq", FileDescriptor.class,
                int.class, int.class, String.class);
        m.setAccessible(true);
        m.invoke(null, fd, level, opt, ifname);
    }

    private static void closeQuietly(ServerSocket s) {
        if (s != null) { try { s.close(); } catch (Throwable ignored) {} }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) { try { s.close(); } catch (Throwable ignored) {} }
    }
}
