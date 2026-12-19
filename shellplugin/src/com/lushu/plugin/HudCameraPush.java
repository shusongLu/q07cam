package com.lushu.plugin;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.view.TextureView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * 把车机侧摄像头（RTSP 172.16.6.26:8888/rt 或 /lt）抓成 JPEG，按 HUDUtil 协议推到
 * ws://172.16.119.2:10002，显示在 HUD 上。
 *
 * 复用 CameraOverlay 已经建好的隐藏 TextureView 解码画面（避免再开一条 RTSP 会话抢流），
 * 把该隐藏窗口临时放大到 384x216，然后周期 getBitmap -> 裁剪/镜像/缩放 -> JPEG(70) -> WS。
 */
final class HudCameraPush {
    private static final String TAG = "Q07HudCam";
    private static final String WS_HOST = "172.16.119.2";
    private static final int WS_PORT = 10002;
    private static final int CAP_W = 384;
    private static final int CAP_H = 216;
    private static final int FPS = 12;
    private static final SecureRandom RND = new SecureRandom();

    private static HudCameraPush current;

    private final Context ctx;
    private final CameraOverlay camera;
    private final int side;
    private final int outW, outH;
    private final boolean mirrorH;
    private final boolean fit;
    private final int seconds;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayBlockingQueue<Bitmap> encQueue = new ArrayBlockingQueue<>(1);
    private final Object jpegLock = new Object();

    private volatile boolean running = true;
    private volatile byte[] latestJpeg;
    private volatile long jpegSeq = 0;
    private TextureView texture;
    private Thread encThread;
    private Thread sendThread;
    private Socket socket;
    private long encFrames = 0;
    private long lastEncLog = 0;

    private HudCameraPush(Context ctx, CameraOverlay camera, int side, int outW, int outH,
                          boolean mirrorH, boolean fit, int seconds) {
        this.ctx = ctx;
        this.camera = camera;
        this.side = side;
        this.outW = outW;
        this.outH = outH;
        this.mirrorH = mirrorH;
        this.fit = fit;
        this.seconds = seconds;
    }

    static synchronized void start(Context ctx, CameraOverlay camera, boolean right,
                                   int sizeMode, boolean mirrorH, boolean fit, int seconds) {
        stopLocked();
        // sizeMode: 0 = 243x200（完整 HUD），1 = 191x156（地图模式裁剪区）
        int w = sizeMode == 0 ? 243 : 191;
        int h = sizeMode == 0 ? 200 : 156;
        HudCameraPush p = new HudCameraPush(ctx, camera,
                right ? CameraOverlay.SIDE_RIGHT : CameraOverlay.SIDE_LEFT,
                w, h, mirrorH, fit, seconds);
        current = p;
        p.begin();
    }

    static synchronized void stop() {
        stopLocked();
    }

    private static void stopLocked() {
        HudCameraPush p = current;
        current = null;
        if (p != null) p.shutdown();
    }

    private void begin() {
        Log.i(TAG, "start side=" + side + " out=" + outW + "x" + outH
                + " mirrorH=" + mirrorH + " fit=" + fit + " seconds=" + seconds);
        encThread = new Thread(this::encodeLoop, "q07-hudcam-enc");
        encThread.start();
        sendThread = new Thread(this::sendLoop, "q07-hudcam-ws");
        sendThread.start();
        main.post(() -> {
            camera.captureBoost(side, CAP_W, CAP_H);
            texture = camera.textureOf(side);
            main.postDelayed(this::captureTick, 300);
        });
        if (seconds > 0) {
            main.postDelayed(() -> {
                Log.i(TAG, "auto stop after " + seconds + "s");
                stop();
            }, seconds * 1000L);
        }
    }

    private void shutdown() {
        if (!running) return;
        running = false;
        Log.i(TAG, "shutdown");
        main.removeCallbacksAndMessages(null);
        main.post(() -> {
            camera.captureRelease(side);
        });
        try { if (sendThread != null) sendThread.interrupt(); } catch (Throwable ignored) {}
        try { if (encThread != null) encThread.interrupt(); } catch (Throwable ignored) {}
        try { if (socket != null) socket.close(); } catch (Throwable ignored) {}
        Bitmap b = encQueue.poll();
        if (b != null) { try { b.recycle(); } catch (Throwable ignored) {} }
    }

    // ---------------------------------------------------------------- 抓帧（主线程）

    private void captureTick() {
        if (!running) return;
        try {
            TextureView tv = texture;
            if (tv != null && tv.isAvailable()) {
                Bitmap bmp = tv.getBitmap(CAP_W, CAP_H);
                if (bmp != null) {
                    if (!encQueue.offer(bmp)) {
                        bmp.recycle();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "capture: " + t);
        }
        if (running) {
            main.postDelayed(this::captureTick, 1000L / FPS);
        }
    }

    // ---------------------------------------------------------------- 裁剪 / 镜像 / JPEG

    private void encodeLoop() {
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        while (running) {
            Bitmap src = null;
            try {
                src = encQueue.take();
                if (!running) { src.recycle(); break; }
                Bitmap dst = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(dst);
                c.drawColor(Color.BLACK);
                int sw = src.getWidth(), sh = src.getHeight();
                Rect srcRect = new Rect(0, 0, sw, sh);
                RectF dstRect = new RectF(0, 0, outW, outH);
                if (fit) {
                    float scale = Math.min((float) outW / sw, (float) outH / sh);
                    float dw = sw * scale, dh = sh * scale;
                    dstRect.set((outW - dw) / 2f, (outH - dh) / 2f,
                            (outW + dw) / 2f, (outH + dh) / 2f);
                } else {
                    // 铺满：按目标比例从源图中间裁一块
                    float srcAspect = (float) sw / sh;
                    float dstAspect = (float) outW / outH;
                    if (srcAspect > dstAspect) {
                        int cw = Math.round(sh * dstAspect);
                        int x = (sw - cw) / 2;
                        srcRect.set(x, 0, x + cw, sh);
                    } else {
                        int ch = Math.round(sw / dstAspect);
                        int y = (sh - ch) / 2;
                        srcRect.set(0, y, sw, y + ch);
                    }
                }
                if (mirrorH) {
                    c.save();
                    c.scale(-1f, 1f, outW / 2f, outH / 2f);
                    c.drawBitmap(src, srcRect, dstRect, paint);
                    c.restore();
                } else {
                    c.drawBitmap(src, srcRect, dstRect, paint);
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
                dst.compress(Bitmap.CompressFormat.JPEG, 70, bos);
                dst.recycle();
                src.recycle();
                src = null;
                byte[] jpg = bos.toByteArray();
                synchronized (jpegLock) {
                    latestJpeg = jpg;
                    jpegSeq++;
                }
                encFrames++;
                long now = System.currentTimeMillis();
                if (now - lastEncLog >= 3000) {
                    lastEncLog = now;
                    Log.i(TAG, "enc frames=" + encFrames + " jpeg=" + jpg.length
                            + " src=" + sw + "x" + sh + " out=" + outW + "x" + outH);
                }
            } catch (InterruptedException ie) {
                if (src != null) { try { src.recycle(); } catch (Throwable ignored) {} }
                break;
            } catch (Throwable t) {
                if (src != null) { try { src.recycle(); } catch (Throwable ignored) {} }
                if (running) Log.w(TAG, "encode: " + t);
            }
        }
    }

    // ---------------------------------------------------------------- WebSocket 发送

    private void sendLoop() {
        try {
            socket = new Socket();
            socket.connect(new InetSocketAddress(WS_HOST, WS_PORT), 5000);
            socket.setTcpNoDelay(true);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            Log.i(TAG, "ws connected " + WS_HOST + ":" + WS_PORT);
            byte[] key = new byte[16];
            RND.nextBytes(key);
            String req = "GET / HTTP/1.1\r\n"
                    + "Host: " + WS_HOST + ":" + WS_PORT + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + Base64.encodeToString(key, Base64.NO_WRAP) + "\r\n"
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
            if (!hsStr.startsWith("HTTP/1.1 101") && !hsStr.contains(" 101 ")) {
                Log.e(TAG, "ws handshake failed: " + hsStr.replace("\r\n", " | "));
                return;
            }
            // cmd=1 空包：开始显示
            sendWs(out, new byte[]{0x7F, 1, 0, 0, 0, 1, 0, 0, 0, (byte) 0xFF});
            Log.i(TAG, "ws handshake ok, sent start");
            long sentSeq = 0, sentFrames = 0, lastLog = System.currentTimeMillis();
            while (running) {
                byte[] jpg;
                long seq;
                synchronized (jpegLock) {
                    jpg = latestJpeg;
                    seq = jpegSeq;
                }
                if (jpg != null && seq != sentSeq) {
                    sentSeq = seq;
                    int len = jpg.length;
                    byte[] pkt = new byte[6 + len];
                    pkt[0] = 0x7F;
                    pkt[1] = 2;
                    pkt[2] = (byte) ((len >> 24) & 0xFF);
                    pkt[3] = (byte) ((len >> 16) & 0xFF);
                    pkt[4] = (byte) ((len >> 8) & 0xFF);
                    pkt[5] = (byte) (len & 0xFF);
                    System.arraycopy(jpg, 0, pkt, 6, len);
                    sendWs(out, pkt);
                    sentFrames++;
                }
                long now = System.currentTimeMillis();
                if (now - lastLog >= 3000) {
                    lastLog = now;
                    Log.i(TAG, "ws sent frames=" + sentFrames + " encFrames=" + encFrames
                            + " jpegSeq=" + jpegSeq);
                }
                Thread.sleep(1000L / FPS);
            }
            try {
                sendWs(out, new byte[]{0x7F, 0, 0, 0, 0, 1, 0, 0, 0, (byte) 0xFF});
            } catch (Throwable ignored) {
            }
            Log.i(TAG, "ws sender exit sentFrames=" + sentFrames);
        } catch (Throwable t) {
            if (running) Log.w(TAG, "ws: " + t);
        } finally {
            try { if (socket != null) socket.close(); } catch (Throwable ignored) {}
        }
    }

    private static void sendWs(OutputStream out, byte[] payload) throws Exception {
        int len = payload.length;
        ByteArrayOutputStream b = new ByteArrayOutputStream(len + 14);
        b.write(0x82);
        if (len <= 125) {
            b.write(0x80 | len);
        } else if (len <= 65535) {
            b.write(0x80 | 126);
            b.write((len >> 8) & 0xFF);
            b.write(len & 0xFF);
        } else {
            b.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) b.write((int) (((long) len >> (8 * i)) & 0xFF));
        }
        byte[] mask = new byte[4];
        RND.nextBytes(mask);
        b.write(mask, 0, 4);
        for (int i = 0; i < len; i++) b.write(payload[i] ^ mask[i & 3]);
        out.write(b.toByteArray());
        out.flush();
    }
}
