package com.lushu.plugin;


import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.TextureView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.locks.LockSupport;

/**
 * 可配置 HUD 推流：向 ws://172.16.119.2:10002 按 VPN 抓包实测的 native 同款协议
 * 推送 cmd=3 原始 RGB565 帧：
 *   7F 03 + uint16 LE 宽 + uint16 LE 高 + RGB565LE 像素（行序上下翻转以匹配 HUD）
 * 建连后先发 cmd=0 空包（7F 00 00 00 00 01 00 00 00 FF）。
 *
 * 画面来源可选：
 *   1/2 = 左/右摄像头（复用 CameraOverlay 隐藏解码窗口 getBitmap）
 *   0 = 测试图（预生成带帧号的 RGB565 帧）
 */
final class HudTestPush {
    private static final String TAG = "Q07HudTest";
    private static final String WS_HOST = "172.16.119.2";
    private static final int WS_PORT = 10002;
    private static final int CAP_W = 640, CAP_H = 360;
    private static final int CAM_CAPTURE_FPS = 60;
    private static final SecureRandom RND = new SecureRandom();

    static void setBrightness(float b) {
        HudTestPush p;
        synchronized (HudTestPush.class) { p = current; }
        if (p != null) p.brightness = Math.max(0.5f, Math.min(3.0f, b));
    }

    private static volatile boolean maskOnly;
    static void setMaskOnly(boolean v) { maskOnly = v; }

    static final int SRC_TEST = 0;
    static final int SRC_CAM_LEFT = 1;
    static final int SRC_CAM_RIGHT = 2;

    interface Listener { void onStatus(String text); }
    interface FrameListener { void onFrame(byte[] frame, int w, int h); }
    private static volatile Listener listener;
    private static volatile FrameListener frameListener;
    private static volatile byte[] lastPreviewFrame;
    private static volatile int lastPreviewW, lastPreviewH;
    private long lastPreviewAtNs;
    private static HudTestPush current;
    private static String lastStoppedStatus = "未开始";

    static void setListener(Listener l) {
        listener = l;
        HudTestPush p;
        synchronized (HudTestPush.class) { p = current; }
        if (l != null) {
            try { l.onStatus(p != null ? p.lastStatus : lastStoppedStatus); } catch (Throwable ignored) {}
        }
    }

    static void setFrameListener(FrameListener l) {
        frameListener = l;
        if (l != null) replayPreview();
    }

    static void replayPreview() {
        FrameListener l = frameListener;
        byte[] f = lastPreviewFrame;
        int w = lastPreviewW, h = lastPreviewH;
        if (l != null && f != null && w > 0 && h > 0) {
            try { l.onFrame(f, w, h); } catch (Throwable ignored) {}
        }
    }

    private void publishPreview(byte[] frame, int w, int h) {
        long now = System.nanoTime();
        if (now - lastPreviewAtNs < 120_000_000L) return;
        lastPreviewAtNs = now;
        try {
            byte[] copy = Arrays.copyOf(frame, frame.length);
            lastPreviewFrame = copy;
            lastPreviewW = w;
            lastPreviewH = h;
            FrameListener l = frameListener;
            if (l != null) l.onFrame(copy, w, h);
        } catch (Throwable ignored) {
        }
    }

    private static void emit(Listener l, String s) {
        if (l != null) {
            try { l.onStatus(s); } catch (Throwable ignored) {}
        }
    }

    static synchronized void start(CameraOverlay camera, int source, int w, int h,
                                   int fps, boolean mirrorH, float brightness) {
        start(camera, source, w, h, fps, mirrorH, brightness, null);
    }

    static synchronized void start(CameraOverlay camera, int source, int w, int h,
                                   int fps, boolean mirrorH, float brightness,
                                   Runnable onFirstFrameSent) {
        start(camera, source, w, h, fps, mirrorH, brightness, onFirstFrameSent, null);
    }

    static synchronized void start(CameraOverlay camera, int source, int w, int h,
                                   int fps, boolean mirrorH, float brightness,
                                   Runnable onFirstFrameSent, LaneSrCapture lane) {
        if (lane == null) {
            try { HudProxyVpnService.stop(); } catch (Throwable ignored) {}
        }
        if (current != null) {
            current.shutdown(true);
            current = null;
        }
        HudTestPush p = new HudTestPush(camera, source, w, h, fps, mirrorH, brightness,
                listener, onFirstFrameSent, lane);
        current = p;
        p.begin();
    }

    static synchronized void stop() {
        stopInternal(false);
    }

    /** Turn-signal stop: stop composite/camera but keep VPN relay alive in passthrough so nav WS#1 never reconnects (no cmd=0 flash). */
    static synchronized void stopToPassthrough() {
        stopInternal(true);
    }

    private static synchronized void stopInternal(boolean keepBridgePassthrough) {
        HudTestPush p = current;
        current = null;
        if (p != null) {
            p.shutdown(true);
            String st = String.format(java.util.Locale.US, "\u5df2\u505c\u6b62  [%s] %dx%d @%dfps",
                    p.srcName(), p.width, p.height, p.targetFps);
            lastStoppedStatus = st;
            emit(listener, st);
        }
        LaneSrCapture.stop();
        if (keepBridgePassthrough) {
            try { HudProxyVpnService.enterPassthrough(); } catch (Throwable ignored) {}
        } else {
            try { HudProxyVpnService.stop(); } catch (Throwable ignored) {}
        }
    }

    static synchronized boolean isRunning() {
        return current != null;
    }

    private final CameraOverlay camera;
    private final int source;
    private final int width, height, targetFps;
    private final boolean mirrorH;
    private final Runnable onFirstFrameSent;
    private final LaneSrCapture lane;
    private volatile boolean laneAttachRequested;
    private boolean savedCompositePng;
    private volatile float brightness;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayBlockingQueue<Bitmap> encQueue = new ArrayBlockingQueue<>(1);
    private static final ArrayBlockingQueue<Bitmap> CAPTURE_POOL = new ArrayBlockingQueue<>(3);
    private static final Object CAP_POOL_LOCK = new Object();

    private volatile Listener myListener;
    private volatile String lastStatus = "未开始";
    private volatile boolean running = true;
    private volatile boolean silent;
    private volatile Thread thread;
    private volatile Thread encThread;
    private volatile Socket socket;
    private volatile TextureView texture;
    private volatile byte[] camFrame;
    private volatile long camSeq;
    private volatile long capTsNs, camFrameCapNs, camFrameEncNs;
    private long latCap2EncNs, latEnc2SendNs, latWriteNs, latCount;
    private volatile long encFrames;
    private volatile long capFrames;
    private volatile long newFrames;
    private volatile long capMsSumNs;
    private volatile long capMsMaxNs;
    private volatile long lastEncLog;
    private volatile long lastCapLogCount;
    private volatile long lastCapLogNs;
    private volatile long lastNewLogCount;

    private HudTestPush(CameraOverlay camera, int source, int w, int h, int fps,
                        boolean mirrorH, float brightness, Listener l,
                        Runnable onFirstFrameSent, LaneSrCapture lane) {
        this.camera = camera;
        this.source = source;
        this.width = w;
        this.height = h;
        this.targetFps = fps;
        this.mirrorH = mirrorH;
        this.brightness = brightness;
        this.myListener = l;
        this.onFirstFrameSent = onFirstFrameSent;
        this.lane = lane;
    }

    private String srcName() {
        String p = lane != null ? "SR+" : "";
        if (source == SRC_CAM_LEFT) return p + "左摄像头";
        if (source == SRC_CAM_RIGHT) return p + "右摄像头";
        return p + "测试图";
    }

    private int sideId() {
        return source == SRC_CAM_LEFT ? CameraOverlay.SIDE_LEFT : CameraOverlay.SIDE_RIGHT;
    }

    private void status(String s) {
        lastStatus = s;
        if (silent) return;
        emit(myListener != null ? myListener : listener, s);
    }

    private void begin() {
        Log.i(TAG, "start src=" + srcName() + " " + width + "x" + height
                + " @" + targetFps + "fps mirrorH=" + mirrorH + " bright=" + brightness);
        status("准备中  [" + srcName() + "] " + width + "x" + height + " @" + targetFps + "fps");
        Thread t = new Thread(this::run, "q07-hudtest");
        thread = t;
        t.start();
    }

    private void shutdown(boolean silent) {
        if (silent) this.silent = true;
        running = false;
        main.removeCallbacksAndMessages(null);
        if (source != SRC_TEST && camera != null) {
            final int side = sideId();
            main.post(() -> {
                try { camera.captureRelease(side); } catch (Throwable ignored) {}
                Bitmap b;
                while ((b = encQueue.poll()) != null) releaseCaptureBitmap(b);
            });
        } else {
            main.post(() -> {
                Bitmap b;
                while ((b = encQueue.poll()) != null) releaseCaptureBitmap(b);
            });
        }
        Thread t = thread;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
        Thread et = encThread;
        if (et != null) {
            try { et.interrupt(); } catch (Throwable ignored) {}
        }
        Socket s = socket;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
    }

    // ---------------------------------------------------------------- 主流程

    private void run() {
        Socket s = null;
        try {
            int w = width, h = height, fps = targetFps;
            byte[][] testFrames = null;
            int maxLen = 0;
            if (source == SRC_TEST) {
                testFrames = buildFrames(w, h, fps);
                for (byte[] f : testFrames) maxLen = Math.max(maxLen, f.length);
                Log.i(TAG, "test frames ready n=" + testFrames.length + " rgb565=" + testFrames[0].length);
            } else {
                maxLen = 6 + w * h * 2;
            }

            if (!running) return;
            // 摄像头源：先启动抓帧/编码，与 WS 建连并行，尽量降低打灯到首帧的延迟
            if (source != SRC_TEST) startCameraCapture();
            // 合成帧 383KB：发送缓冲太小会 write 阻塞 ~30ms，导致原车 250×220 帧先到并覆盖摄像头；
            // 合成模式放大到 1MB 让整帧尽快交给内核/盒子。
            // composite mode uses the local HUD bridge; plain mode still goes direct.
            boolean viaBridge = lane != null;
            String connectHost = viaBridge ? "127.0.0.1" : WS_HOST;
            int connectPort = viaBridge ? HudProxyVpnService.PROXY_PORT : WS_PORT;
            int sndBuf = viaBridge ? 1024 * 1024 : 64 * 1024;
            if (viaBridge) {
                long deadline = System.currentTimeMillis() + 4000;
                while (running) {
                    Socket cand = new Socket();
                    socket = cand;
                    try { cand.setSendBufferSize(sndBuf); } catch (Throwable ignored) {}
                    try {
                        cand.connect(new InetSocketAddress(connectHost, connectPort), 800);
                        s = cand;
                        try { s.setTcpNoDelay(true); } catch (Throwable ignored) {}
                        try { s.setSendBufferSize(sndBuf); } catch (Throwable ignored) {}
                        break;
                    } catch (java.io.IOException ex) {
                        try { cand.close(); } catch (Throwable ignored) {}
                        if (socket == cand) socket = null;
                        if (!running) return;
                        if (System.currentTimeMillis() >= deadline) throw ex;
                        try { Thread.sleep(50); } catch (InterruptedException ie) {
                            if (!running) return;
                        }
                    }
                }
                if (s == null) return;
            } else {
                s = new Socket();
                socket = s;
                try { s.setSendBufferSize(sndBuf); } catch (Throwable ignored) {}
                s.connect(new InetSocketAddress(connectHost, connectPort), 5000);
                try { s.setTcpNoDelay(true); } catch (Throwable ignored) {}
                try { s.setSendBufferSize(sndBuf); } catch (Throwable ignored) {}
            }
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            if (!wsHandshake(out, in)) {
                status("握手失败（10002 未返回 101）");
                running = false;
                if (source != SRC_TEST && camera != null) {
                    try { camera.captureRelease(sideId()); } catch (Throwable ignored) {}
                }
                return;
            }
            // VPN 抓包实测：Java MapBusiness/HUDUtil 建连后发 cmd=0 空包（7F 00 00 00 00 01 00 00 00 FF）
            // 建立/打开 HUD 图像显示；native 停流时才发 6 字节 7F 00 00 00 00 00（清屏/关闭）。
            if (viaBridge) {
                final InputStream rxIn = in;
                Thread rx = new Thread(() -> {
                    long total = 0, lastLog = System.currentTimeMillis();
                    boolean first = true;
                    try {
                        byte[] b = new byte[65536];
                        int n;
                        while (running && (n = rxIn.read(b)) >= 0) {
                            total += n;
                            if (first) {
                                first = false;
                                Log.i(TAG, "ws rx first n=" + n);
                            }
                            long now = System.currentTimeMillis();
                            if (now - lastLog >= 5000) {
                                lastLog = now;
                                Log.i(TAG, "ws rx total=" + total);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }, "q07-hud-ws-rx");
                rx.setDaemon(true);
                rx.start();
            }
            sendSmall(out, new byte[]{0x7F, 0, 0, 0, 0, 1, 0, 0, 0, (byte) 0xFF});
            status("运行中  [" + srcName() + "] " + w + "x" + h + " @" + fps + "fps  （连接已建立）");

            if (lane != null) {
                compositeLoop(out);
                try {
                    sendSmall(out, new byte[]{0x7F, 0, 0, 0, 0, 0});
                } catch (Throwable ignored) {
                }
                if (lastStatus.startsWith("运行中") || lastStatus.startsWith("准备中")) {
                    status("已停止  [" + srcName() + "] " + w + "x" + h + " @" + fps + "fps");
                }
                return;
            }

            byte[] tx = new byte[16 + maxLen];
            long t0 = System.nanoTime();
            long tick = 0;
            long sent = 0;
            long winStart = t0;
            long winSent = 0;
            long winBytes = 0;
            long totalBytes = 0;
            long winEnc = 0;
            long winNew = newFrames;
            byte[] lastFrame = null;
            byte[] lastSentCam = null;
            long nextAllowedNs = 0;
            String statPrefix = "运行中  [" + srcName() + "] " + w + "x" + h + " @" + fps + "fps  ";

            while (running) {
                long now = System.nanoTime();
                byte[] payload;
                if (source == SRC_TEST) {
                    long dueNs = t0 + tick * 1_000_000_000L / fps;
                    long waitNs = dueNs - now;
                    if (waitNs > 400_000L) {
                        LockSupport.parkNanos(waitNs - 200_000L);
                        continue;
                    }
                    if (!running) break;
                    tick++;
                    // 每发一帧帧号 +1（0..n-1 循环）；HUD 丢帧时数字会跳号
                    int fi = (int) (sent % testFrames.length);
                    payload = testFrames[fi];
                } else {
                    // 摄像头源：有新帧就立刻发（不再按高 FPS 重复旧帧把发送队列堆满），
                    // 只按配置 FPS 做上限节流；有更新帧时直接取最新一帧，降低端到端延迟。
                    byte[] cand = camFrame;
                    if (cand == null || cand == lastSentCam) {
                        LockSupport.parkNanos(2_000_000L);
                        continue;
                    }
                    long waitNs = nextAllowedNs - now;
                    if (waitNs > 400_000L) {
                        LockSupport.parkNanos(Math.min(waitNs - 200_000L, 2_000_000L));
                        continue;
                    }
                    if (!running) break;
                    payload = cand;
                    lastSentCam = cand;
                    nextAllowedNs = now + 1_000_000_000L / Math.max(1, fps);
                }
                long sendStartNs = 0, fCapNs = 0, fEncNs = 0;
                if (source != SRC_TEST) {
                    sendStartNs = System.nanoTime();
                    fCapNs = camFrameCapNs;
                    fEncNs = camFrameEncNs;
                }
                totalBytes += sendRgb565(out, tx, payload);
                publishPreview(payload, w, h);
                if (source != SRC_TEST) {
                    long sendDoneNs = System.nanoTime();
                    if (fCapNs > 0 && fEncNs >= fCapNs) {
                        latCap2EncNs += fEncNs - fCapNs;
                        latEnc2SendNs += sendStartNs - fEncNs;
                        latWriteNs += sendDoneNs - sendStartNs;
                        latCount++;
                    }
                }
                if (source != SRC_TEST && sent == 0) {
                    Log.i(TAG, "first camera frame sent " + w + "x" + h + " bytes=" + payload.length);
                    if (onFirstFrameSent != null) {
                        try { onFirstFrameSent.run(); } catch (Throwable ignored) {}
                    }
                }
                sent++;
                lastFrame = payload;
                now = System.nanoTime();
                if (now - winStart >= 500_000_000L) {
                    double sec = (now - winStart) / 1_000_000_000.0;
                    long dSent = sent - winSent;
                    long dBytes = totalBytes - winBytes;
                    double actual = dSent / sec;
                    double kbps = dBytes / 1024.0 / sec;
                    long encNow = encFrames;
                    String st;
                    if (source == SRC_TEST) {
                        st = String.format(java.util.Locale.US,
                                "%s实际 %.1ffps   RGB565 %.1fKB   %.0f KB/s",
                                statPrefix, actual, (lastFrame == null ? 0 : lastFrame.length) / 1024.0, kbps);
                    } else {
                        double encFps = (encNow - winEnc) / sec;
                        long newNow = newFrames;
                        double newFps = (newNow - winNew) / sec;
                        st = String.format(java.util.Locale.US,
                                "%s实际 %.1ffps   新帧 %.0ffps   编码 %.0ffps   RGB565 %.1fKB   %.0f KB/s",
                                statPrefix, actual, newFps, encFps,
                                (lastFrame == null ? 0 : lastFrame.length) / 1024.0, kbps);
                    }
                    status(st);
                    if (Log.isLoggable(TAG, Log.INFO)) {
                        Log.i(TAG, "stat actualFps=" + Math.round(actual)
                                + " frame=" + (lastFrame == null ? 0 : lastFrame.length)
                                + " bytesPerSec=" + Math.round(dBytes / sec)
                                + (source == SRC_TEST ? "" : " encFrames=" + encNow
                                + " capFrames=" + capFrames));
                    }
                    winStart = now;
                    winSent = sent;
                    winBytes = totalBytes;
                    winEnc = encNow;
                    winNew = newFrames;
                }
            }
            try {
                // 复刻 native 停流时发的 6 字节清屏/关闭包
                sendSmall(out, new byte[]{0x7F, 0, 0, 0, 0, 0});
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "run exit src=" + srcName() + " sent=" + sent + " bytes=" + totalBytes);
            if (lastStatus.startsWith("运行中") || lastStatus.startsWith("准备中")) {
                status("已停止  [" + srcName() + "] " + w + "x" + h + " @" + fps + "fps");
            }
        } catch (Throwable t) {
            if (running) {
                Log.w(TAG, "run: " + t);
                status("出错：" + t.getMessage());
            }
        } finally {
            try { if (s != null) s.close(); } catch (Throwable ignored) {}
            if (socket == s) socket = null;
        }
    }

    // ---------------------------------------------------------------- 摄像头抓帧 + 编码

    private void releaseCaptureBitmap(Bitmap b) {
        if (b == null) return;
        if (!CAPTURE_POOL.offer(b)) b.recycle();
    }

    private static void ensureCapturePool() {
        synchronized (CAP_POOL_LOCK) {
            // 每次启动都补齐：上次推流中断时可能有 Bitmap 还留在旧实例的 encQueue 里没归还，
            // 静态池被耗光后 captureTick 拿不到缓冲，表现为打转向灯 HUD 一帧都不发。
            while (CAPTURE_POOL.size() < 3) {
                CAPTURE_POOL.offer(Bitmap.createBitmap(CAP_W, CAP_H, Bitmap.Config.ARGB_8888));
            }
        }
    }

    private void startCameraCapture() {
        final int side = sideId();
        // 抓帧固定按 16:9（640×360）取相机原比例，避免按目标 W/H 拉伸画面
        final int capW = CAP_W, capH = CAP_H;
        ensureCapturePool();
        // 预连窗口已经存在时直接拿 TextureView，省掉一次主线程往返和 10ms 延迟
        TextureView tv = null;
        try { tv = camera == null ? null : camera.textureOf(side); } catch (Throwable ignored) {}
        if (tv != null) {
            texture = tv;
            main.post(this::captureTick);
        } else {
            main.post(() -> {
                try {
                    camera.captureBoost(side, capW, capH);
                    texture = camera.textureOf(side);
                } catch (Throwable t) {
                    Log.w(TAG, "captureBoost: " + t);
                }
                main.postDelayed(this::captureTick, 10);
            });
        }
        if (lane == null) {
            Thread et = new Thread(this::encodeLoop, "q07-hudtest-enc");
            encThread = et;
            et.start();
        }
    }

    private boolean poolWarned;

    private void captureTick() {
        if (!running) return;
        long t0 = SystemClock.uptimeMillis();
        try {
            // 编码队列满时跳过这次抓帧；复用固定 Bitmap 缓冲，避免 60fps 反复分配大对象
            if (encQueue.remainingCapacity() > 0) {
                TextureView tv = texture;
                // 未预连的一路（左补盲）刚建窗口时 TextureView 还是空黑层，必须等真正的首帧渲染后再抓，
                // 否则会先编码发送一帧黑图，导致 HUD 压制 SR 后先黑一下才出画面。
                boolean frameReady = camera == null || camera.hasRenderedFrame(sideId());
                if (frameReady && tv != null && tv.isAvailable()) {
                    Bitmap bmp = CAPTURE_POOL.poll();
                    if (bmp != null) {
                        long g0 = System.nanoTime();
                        Bitmap out = null;
                        try {
                            out = tv.getBitmap(bmp);
                        } catch (Throwable t) {
                            Log.w(TAG, "getBitmap: " + t + " view=" + tv.getWidth() + "x" + tv.getHeight()
                                    + " bmp=" + bmp.getWidth() + "x" + bmp.getHeight());
                        }
                        long g1 = System.nanoTime();
                        if (out != null) {
                            long dt = g1 - g0;
                            capMsSumNs += dt;
                            if (dt > capMsMaxNs) capMsMaxNs = dt;
                            capTsNs = g1;
                            if (!running || !encQueue.offer(out)) releaseCaptureBitmap(out);
                            else capFrames++;
                            if (lane != null && !laneAttachRequested) {
                                laneAttachRequested = true;
                                new Thread(() -> {
                                    try { lane.requestAttach(); } catch (Throwable ignored) {}
                                }, "q07-lane-attach").start();
                            }
                        } else {
                            releaseCaptureBitmap(bmp);
                        }
                    } else if (!poolWarned) {
                        poolWarned = true;
                        Log.w(TAG, "capture pool empty");
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "capture: " + t);
        }
        long spent = SystemClock.uptimeMillis() - t0;
        long delay = Math.max(0, 1000L / CAM_CAPTURE_FPS - spent);
        if (running) main.postDelayed(this::captureTick, delay);
    }

    private void encodeLoop() {
        final int outW = width, outH = height;
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        float appliedGain = -1f;
        Bitmap dst = null;
        Canvas c = null;
        ByteBuffer pixelBuf = null;
        byte[] pixelArr = null;
        int rowBytes = 0;
        int[] strip = null, prevStrip = null;
        lastCapLogNs = System.nanoTime();
        lastCapLogCount = capFrames;
        lastNewLogCount = newFrames;
        lastEncLog = System.currentTimeMillis();
        try {
            while (running) {
                Bitmap src = null;
                try {
                    src = encQueue.take();
                    if (!running) { releaseCaptureBitmap(src); break; }
                    if (dst == null) {
                        dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565);
                        c = new Canvas(dst);
                        rowBytes = dst.getRowBytes();
                        pixelBuf = ByteBuffer.allocate(rowBytes * outH);
                        pixelArr = pixelBuf.array();
                    }
                    float gain = Math.max(0.5f, Math.min(3.0f, brightness));
                    if (Math.abs(gain - appliedGain) > 0.001f) {
                        appliedGain = gain;
                        if (Math.abs(gain - 1f) > 0.01f) {
                            // 亮度：整体乘增益 + 暗部抬升（避免只放大中间调导致发灰）
                            float bias = (gain - 1f) * 30f;
                            ColorMatrix cm = new ColorMatrix(new float[]{
                                    gain, 0, 0, 0, bias,
                                    0, gain, 0, 0, bias,
                                    0, 0, gain, 0, bias,
                                    0, 0, 0, 1, 0
                            });
                            paint.setColorFilter(new ColorMatrixColorFilter(cm));
                        } else {
                            paint.setColorFilter(null);
                        }
                    }
                    c.drawColor(Color.BLACK);
                    int sw = src.getWidth(), sh = src.getHeight();
                    if (strip == null) {
                        strip = new int[sw * 8];
                        prevStrip = new int[sw * 8];
                        Arrays.fill(prevStrip, 0x12345678);
                    }
                    int sy = Math.max(0, sh / 2 - 4);
                    if (sy + 8 > sh) sy = Math.max(0, sh - 8);
                    src.getPixels(strip, 0, sw, 0, sy, sw, 8);
                    if (Arrays.equals(strip, prevStrip)) {
                        // 同一源帧重复抓到：跳过编码，省 CPU
                        releaseCaptureBitmap(src);
                        continue;
                    }
                    newFrames++;
                    System.arraycopy(strip, 0, prevStrip, 0, strip.length);
                    Rect srcRect = new Rect(0, 0, sw, sh);
                    // 保持相机原始比例：完整显示（目标比例不同时上下/左右留黑边），不拉伸
                    float srcAspect = (float) sw / sh;
                    float dstAspect = (float) outW / outH;
                    float dw, dh;
                    if (srcAspect > dstAspect) {
                        dw = outW;
                        dh = outW / srcAspect;
                    } else {
                        dh = outH;
                        dw = outH * srcAspect;
                    }
                    float dx = (outW - dw) / 2f, dy = (outH - dh) / 2f;
                    RectF dstRect = new RectF(dx, dy, dx + dw, dy + dh);
                    c.drawColor(Color.BLACK);
                    if (mirrorH) {
                        c.save();
                        c.scale(-1f, 1f, outW / 2f, outH / 2f);
                        c.drawBitmap(src, srcRect, dstRect, paint);
                        c.restore();
                    } else {
                        c.drawBitmap(src, srcRect, dstRect, paint);
                    }
                    releaseCaptureBitmap(src);
                    src = null;
                    // 统一用 cmd=3 原始 RGB565（和系统导航一致，250×220 实测延迟最低），按行上下翻转匹配 HUD
                    pixelBuf.rewind();
                    dst.copyPixelsToBuffer(pixelBuf);
                    int outRowBytes = outW * 2;
                    byte[] frame = new byte[6 + outRowBytes * outH];
                    frame[0] = 0x7F;
                    frame[1] = 0x03;
                    frame[2] = (byte) (outW & 0xFF);
                    frame[3] = (byte) ((outW >> 8) & 0xFF);
                    frame[4] = (byte) (outH & 0xFF);
                    frame[5] = (byte) ((outH >> 8) & 0xFF);
                    int fp = 6;
                    for (int y = outH - 1; y >= 0; y--) {
                        System.arraycopy(pixelArr, y * rowBytes, frame, fp, outRowBytes);
                        fp += outRowBytes;
                    }
                    boolean first = camSeq == 0;
                    camFrameCapNs = capTsNs;
                    camFrameEncNs = System.nanoTime();
                    camFrame = frame;
                    camSeq++;
                    encFrames++;
                    if (first) {
                        Log.i(TAG, "first camera frame encoded (cmd=3) " + outW + "x" + outH
                                + " bytes=" + frame.length + " bright=" + brightness
                                + (lane != null ? " composite=" + lane.getViewId()
                                        + " laneFrames=" + lane.getFrames() : ""));
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastEncLog >= 3000) {
                        long nowNs = System.nanoTime();
                        double sec = Math.max(0.001, (nowNs - lastCapLogNs) / 1e9);
                        long dCap = capFrames - lastCapLogCount;
                        long dNew = newFrames - lastNewLogCount;
                        long avgCapUs = capFrames > 0 ? (capMsSumNs / Math.max(1, capFrames)) / 1000 : 0;
                        lastEncLog = now;
                        lastCapLogNs = nowNs;
                        lastCapLogCount = capFrames;
                        lastNewLogCount = newFrames;
                        String lat = "";
                        if (latCount > 0) {
                            lat = " cap2encMs=" + String.format(java.util.Locale.US, "%.1f", latCap2EncNs / 1e6 / latCount)
                                    + " enc2sendMs=" + String.format(java.util.Locale.US, "%.1f", latEnc2SendNs / 1e6 / latCount)
                                    + " writeMs=" + String.format(java.util.Locale.US, "%.1f", latWriteNs / 1e6 / latCount);
                            latCap2EncNs = latEnc2SendNs = latWriteNs = 0;
                            latCount = 0;
                        }
                        Log.i(TAG, "enc frames=" + encFrames + " cap=" + capFrames
                                + " new=" + newFrames + " frame=" + camFrame.length
                                + " capFps=" + Math.round(dCap / sec)
                                + " newFps=" + Math.round(dNew / sec)
                                + " getBitmapAvgUs=" + avgCapUs
                                + " getBitmapMaxMs=" + (capMsMaxNs / 1000000)
                                + " src=" + sw + "x" + sh + " out=" + outW + "x" + outH + lat);
                    }
                } catch (InterruptedException ie) {
                    releaseCaptureBitmap(src);
                    break;
                } catch (Throwable t) {
                    releaseCaptureBitmap(src);
                    if (running) Log.w(TAG, "encode: " + t);
                }
            }
        } finally {
            Bitmap left;
            while ((left = encQueue.poll()) != null) releaseCaptureBitmap(left);
            if (dst != null) { try { dst.recycle(); } catch (Throwable ignored) {} }
        }
    }

    // ---------------------------------------------------------------- 合成快速通道
    /**
     * 原车 SR (view1 RGB565 250×220，黑底透明) + 摄像头 (16:9 452×254 贴右) 合成到 753×254。
     * 摄像头区域预渲染到 frame 右侧；SR 新帧到达时只做区域 memcpy（约 120KB）后立即发送，
     * 把从 SR 出帧到发出合成帧的延迟压到 ~1ms，尽量晚于原车 250×220 帧到达 HUD。
     */
    private void compositeLoop(OutputStream out) throws Exception {
        final int outW = width, outH = height;
        final int laneW = lane.getWidth(), laneH = lane.getHeight();
        final int outRowBytes = outW * 2;
        final int payloadLen = 6 + outRowBytes * outH;
        final byte[] frame = new byte[payloadLen];
        frame[0] = 0x7F;
        frame[1] = 0x03;
        frame[2] = (byte) (outW & 0xFF);
        frame[3] = (byte) ((outW >> 8) & 0xFF);
        frame[4] = (byte) (outH & 0xFF);
        frame[5] = (byte) ((outH >> 8) & 0xFF);
        byte[] tx = new byte[16 + payloadLen];
        int camH = outH;
        int camW = Math.round(camH * 16f / 9f);
        if (camW > outW - laneW) {
            camW = outW - laneW;
            camH = Math.round(camW * 9f / 16f);
        }
        int camX = outW - camW;
        int camY = (outH - camH) / 2;
        Bitmap camDst = null;
        Canvas cc = null;
        ByteBuffer camBuf = null;
        byte[] camBytes = null;
        int camRowBytes = 0;
        Paint camPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        float appliedGain = -1f;
        int[] strip = null, prevStrip = null;
        long lastLaneSeq = -1;
        boolean cameraReady = false;
        long sent = 0, totalBytes = 0;
        long winStart = System.nanoTime(), winSent = 0, winBytes = 0, winNew = 0, winSr = 0;
        long lastLog = System.currentTimeMillis();
        String statPrefix = "运行中  [" + srcName() + "] " + outW + "x" + outH
                + " @" + targetFps + "fps  ";
        Log.i(TAG, "composite loop lane=" + laneW + "x" + laneH + " cam=" + camW + "x" + camH
                + " at " + camX + "," + camY + " out=" + outW + "x" + outH);
        try {
            while (running) {
                boolean didSend = false;
                Bitmap latestBmp = null;
                Bitmap bmp;
                while ((bmp = encQueue.poll()) != null) {
                    if (latestBmp != null) releaseCaptureBitmap(latestBmp);
                    latestBmp = bmp;
                }
                if (latestBmp != null) {
                    try {
                        int sw = latestBmp.getWidth(), sh = latestBmp.getHeight();
                        if (strip == null) {
                            strip = new int[sw * 8];
                            prevStrip = new int[sw * 8];
                            Arrays.fill(prevStrip, 0x12345678);
                        }
                        int sy = Math.max(0, sh / 2 - 4);
                        if (sy + 8 > sh) sy = Math.max(0, sh - 8);
                        latestBmp.getPixels(strip, 0, sw, 0, sy, sw, 8);
                        if (!Arrays.equals(strip, prevStrip)) {
                            System.arraycopy(strip, 0, prevStrip, 0, strip.length);
                            newFrames++;
                            if (camDst == null) {
                                camDst = Bitmap.createBitmap(camW, camH, Bitmap.Config.RGB_565);
                                cc = new Canvas(camDst);
                                camRowBytes = camDst.getRowBytes();
                                camBuf = ByteBuffer.allocate(camRowBytes * camH);
                                camBytes = camBuf.array();
                            }
                            float gain = Math.max(0.5f, Math.min(3.0f, brightness));
                            if (Math.abs(gain - appliedGain) > 0.001f) {
                                appliedGain = gain;
                                if (Math.abs(gain - 1f) > 0.01f) {
                                    float bias = (gain - 1f) * 30f;
                                    ColorMatrix cm = new ColorMatrix(new float[]{
                                            gain, 0, 0, 0, bias,
                                            0, gain, 0, 0, bias,
                                            0, 0, gain, 0, bias,
                                            0, 0, 0, 1, 0
                                    });
                                    camPaint.setColorFilter(new ColorMatrixColorFilter(cm));
                                } else {
                                    camPaint.setColorFilter(null);
                                }
                            }
                            cc.drawColor(Color.BLACK);
                            Rect srcRect = new Rect(0, 0, sw, sh);
                            float srcAspect = (float) sw / sh;
                            float dstAspect = (float) camW / camH;
                            float dw, dh;
                            if (srcAspect > dstAspect) {
                                dw = camW;
                                dh = camW / srcAspect;
                            } else {
                                dh = camH;
                                dw = camH * srcAspect;
                            }
                            float dx = (camW - dw) / 2f, dy = (camH - dh) / 2f;
                            RectF dstRect = new RectF(dx, dy, dx + dw, dy + dh);
                            if (mirrorH) {
                                cc.save();
                                cc.scale(-1f, 1f, camW / 2f, camH / 2f);
                                cc.drawBitmap(latestBmp, srcRect, dstRect, camPaint);
                                cc.restore();
                            } else {
                                cc.drawBitmap(latestBmp, srcRect, dstRect, camPaint);
                            }
                            camBuf.rewind();
                            camDst.copyPixelsToBuffer(camBuf);
                            for (int y = 0; y < camH; y++) {
                                int dest = 6 + (outH - 1 - (camY + y)) * outRowBytes + camX * 2;
                                System.arraycopy(camBytes, y * camRowBytes, frame, dest, camW * 2);
                            }
                            cameraReady = true;
                            camFrameCapNs = capTsNs;
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "composite cam: " + t);
                    } finally {
                        releaseCaptureBitmap(latestBmp);
                    }
                }
                long lseq = lane.getSeq();
                if (cameraReady && lseq > 0 && lseq != lastLaneSeq) {
                    if (maskOnly || lane.fillFrameLeft(frame, 6, outRowBytes, outH)) {
                        lastLaneSeq = lseq;
                        long sendStart = System.nanoTime();
                        int wrote = sendRgb565(out, tx, frame);
                        publishPreview(frame, outW, outH);
                        long sendEnd = System.nanoTime();
                        totalBytes += wrote;
                        sent++;
                        encFrames++;
                        camFrameEncNs = sendEnd;
                        camFrame = frame;
                        didSend = true;
                        if (sent == 1) {
                            Log.i(TAG, "first composite frame sent " + outW + "x" + outH
                                    + " bytes=" + wrote + " lane=" + laneW + "x" + laneH
                                    + " cam=" + camW + "x" + camH + " bright=" + brightness);
                            saveCompositeFramePng(frame, outW, outH, outRowBytes);
                            if (onFirstFrameSent != null) {
                                try { onFirstFrameSent.run(); } catch (Throwable ignored) {}
                            }
                        }
                        long now = System.nanoTime();
                        if (now - winStart >= 500_000_000L) {
                            double sec = (now - winStart) / 1e9;
                            long ds = sent - winSent;
                            long db = totalBytes - winBytes;
                            long dn = newFrames - winNew;
                            long srNow = lane.getFrames();
                            long dsr = srNow - winSr;
                            double actual = ds / sec;
                            double kbps = db / 1024.0 / sec;
                            status(String.format(java.util.Locale.US,
                                    "%s实际 %.1ffps   SR %.0ffps   新帧 %.0ffps   RGB565 %.1fKB   %.0f KB/s",
                                    statPrefix, actual, dsr / sec, dn / sec,
                                    payloadLen / 1024.0, kbps));
                            if (Log.isLoggable(TAG, Log.INFO)) {
                                long nowMs = System.currentTimeMillis();
                                if (nowMs - lastLog >= 3000) {
                                    lastLog = nowMs;
                                    Log.i(TAG, "composite frames=" + sent + " bytes=" + totalBytes
                                            + " fps=" + String.format(java.util.Locale.US, "%.1f", actual)
                                            + " cap=" + capFrames + " new=" + newFrames
                                            + " srFrames=" + srNow + " srFps="
                                            + String.format(java.util.Locale.US, "%.1f", dsr / sec)
                                            + " writeMs=" + String.format(java.util.Locale.US, "%.2f",
                                                    (sendEnd - sendStart) / 1e6));
                                }
                            }
                            winStart = now;
                            winSent = sent;
                            winBytes = totalBytes;
                            winNew = newFrames;
                            winSr = srNow;
                        }
                    }
                }
                if (!didSend) LockSupport.parkNanos(300_000L);
            }
        } finally {
            if (camDst != null) {
                try { camDst.recycle(); } catch (Throwable ignored) {}
            }
            Log.i(TAG, "composite exit sent=" + sent + " bytes=" + totalBytes);
        }
    }

    private void saveCompositeFramePng(byte[] frame, int outW, int outH, int outRowBytes) {
        try {
            byte[] upright = new byte[outRowBytes * outH];
            for (int y = 0; y < outH; y++) {
                System.arraycopy(frame, 6 + (outH - 1 - y) * outRowBytes,
                        upright, y * outRowBytes, outRowBytes);
            }
            Bitmap b = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565);
            b.copyPixelsFromBuffer(ByteBuffer.wrap(upright));
            LaneSrCapture.saveBitmapAsync(lane, b, "lane_composite_first.png");
            b.recycle();
        } catch (Throwable t) {
            Log.w(TAG, "saveCompositeFramePng: " + t);
        }
    }

    // ---------------------------------------------------------------- 测试图预编码

    private byte[][] buildFrames(int W, int H, int fps) {
        // 按 native CMapService 的 cmd=3 原始帧格式预生成：
        // 7F 03 + uint16 LE 宽 + uint16 LE 高 + RGB565LE 像素
        final int n = ((long) W * H <= 500_000L) ? 100 : 40;
        byte[][] frames = new byte[n][];
        int[] pixels = new int[W * H];
        int ts1 = Math.max(14, Math.min(30, W / 28));
        int bigTs = Math.max(24, Math.min((int) (H * 0.56f), (int) (W * 0.30f)));
        for (int f = 0; f < n; f++) {
            Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Paint p = new Paint();
            p.setAntiAlias(false);
            p.setColor(Color.rgb(0, 180, 0));
            c.drawRect(0, 0, W, H, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2);
            p.setColor(Color.rgb(0, 100, 0));
            for (int x = 0; x <= W; x += 50) c.drawLine(x, 0, x, H, p);
            for (int y = 0; y <= H; y += 50) c.drawLine(0, y, W, y, p);
            // 顶部信息
            p.setStyle(Paint.Style.FILL);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextAlign(Paint.Align.LEFT);
            p.setColor(Color.BLACK);
            p.setTextSize(ts1);
            String info = W + "x" + H + "  " + fps + "fps  #" + f + "/" + n;
            c.drawText(info, 17, 17 + ts1, p);
            p.setColor(Color.WHITE);
            c.drawText(info, 15, 15 + ts1, p);
            // 中间超大帧号（每发送一帧 +1）
            String num = String.format(java.util.Locale.US, "%03d", f);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(bigTs);
            p.setColor(Color.BLACK);
            c.drawText(num, W / 2f + 3, H * 0.62f + 3, p);
            p.setColor(Color.WHITE);
            c.drawText(num, W / 2f, H * 0.62f, p);
            // 底部黄条按帧号移动
            p.setStyle(Paint.Style.FILL);
            int bw = Math.max(24, W / 24);
            int bx = (int) ((long) f * (W - bw) / Math.max(1, n - 1));
            p.setColor(Color.YELLOW);
            int bh = Math.max(10, Math.min(22, H / 12));
            c.drawRect(bx, H - bh - 8, bx + bw, H - 8, p);
            // 外框
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4);
            p.setColor(Color.WHITE);
            c.drawRect(2, 2, W - 2, H - 2, p);

            bmp.getPixels(pixels, 0, W, 0, 0, W, H);
            bmp.recycle();
            byte[] out = new byte[6 + W * H * 2];
            out[0] = 0x7F;
            out[1] = 0x03;
            out[2] = (byte) (W & 0xFF);
            out[3] = (byte) ((W >> 8) & 0xFF);
            out[4] = (byte) (H & 0xFF);
            out[5] = (byte) ((H >> 8) & 0xFF);
            int pos = 6;
            // HUD 对 cmd=3 行序是上下翻转的（OpenGL 底行优先）：只倒序行、保持每行左右顺序
            for (int y = H - 1; y >= 0; y--) {
                int row = y * W;
                for (int x = 0; x < W; x++) {
                    int px = pixels[row + x];
                    int r = (px >> 16) & 0xFF;
                    int g = (px >> 8) & 0xFF;
                    int b = px & 0xFF;
                    int v = ((r >> 3) << 11) | ((g >> 2) << 5) | (b >> 3);
                    out[pos++] = (byte) (v & 0xFF);
                    out[pos++] = (byte) ((v >> 8) & 0xFF);
                }
            }
            frames[f] = out;
        }
        return frames;
    }

    // ---------------------------------------------------------------- WebSocket

    private static boolean wsHandshake(OutputStream out, InputStream in) throws Exception {
        byte[] keyBytes = new byte[16];
        RND.nextBytes(keyBytes);
        String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
        String req = "GET / HTTP/1.1\r\n"
                + "Host: " + WS_HOST + ":" + WS_PORT + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes("US-ASCII"));
        out.flush();
        ByteArrayOutputStream hs = new ByteArrayOutputStream();
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            int b;
            try { b = in.read(); } catch (java.net.SocketTimeoutException te) { break; }
            if (b < 0) break;
            hs.write(b);
            byte[] h = hs.toByteArray();
            int n = h.length;
            if (n >= 4 && h[n - 4] == '\r' && h[n - 3] == '\n'
                    && h[n - 2] == '\r' && h[n - 1] == '\n') break;
        }
        String hsStr = new String(hs.toByteArray(), "US-ASCII");
        return hsStr.startsWith("HTTP/1.1 101") || hsStr.contains(" 101 ");
    }

    private static int sendRgb565(OutputStream out, byte[] tx, byte[] payload) throws Exception {
        int payloadLen = payload.length;
        int pos = 0;
        tx[pos++] = (byte) 0x82;
        if (payloadLen <= 125) {
            tx[pos++] = (byte) (0x80 | payloadLen);
        } else if (payloadLen <= 65535) {
            tx[pos++] = (byte) (0x80 | 126);
            tx[pos++] = (byte) ((payloadLen >> 8) & 0xFF);
            tx[pos++] = (byte) (payloadLen & 0xFF);
        } else {
            tx[pos++] = (byte) (0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                tx[pos++] = (byte) (((long) payloadLen >> (8 * i)) & 0xFF);
            }
        }
        long rnd = RND.nextLong();
        byte m0 = (byte) rnd, m1 = (byte) (rnd >> 8), m2 = (byte) (rnd >> 16), m3 = (byte) (rnd >> 24);
        byte[] mask = {m0, m1, m2, m3};
        tx[pos++] = m0;
        tx[pos++] = m1;
        tx[pos++] = m2;
        tx[pos++] = m3;
        int n = payload.length;
        for (int i = 0; i < n; i++) {
            tx[pos + i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        int total = pos + n;
        out.write(tx, 0, total);
        return total;
    }

    private static void sendSmall(OutputStream out, byte[] payload) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream(payload.length + 8);
        b.write(0x82);
        int len = payload.length;
        b.write(0x80 | len);
        byte[] mask = new byte[4];
        RND.nextBytes(mask);
        b.write(mask, 0, 4);
        for (int i = 0; i < len; i++) b.write(payload[i] ^ mask[i & 3]);
        out.write(b.toByteArray());
        out.flush();
    }
}
