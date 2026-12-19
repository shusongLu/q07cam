package com.lushu.plugin;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.concurrent.locks.LockSupport;

/**
 * 调试：向 HUD 的 WebSocket (ws://172.16.119.2:10002) 直接推测试图。
 * 报文格式按 navi.service 的 HUDUtil.sendData 复刻：
 *   0x7F + cmd(0x02) + uint32 大端(data.length) + data
 * 空包：0x7F + cmd + 00 00 00 01 + 00 00 00 FF
 * 注意：navi.service 的 ScreenshotDataInfo.getPNGByteData() 虽然名字叫 PNG，
 * 实际用 Bitmap.CompressFormat.JPEG(70) 编码，发的是 JPEG。
 */
final class HudWsTest {
    private static final String TAG = "Q07HudWs";
    private static final SecureRandom RND = new SecureRandom();

    static void run(String host, int port, int seconds, int variant) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress(host, port), 5000);
            s.setSoTimeout(1500);
            try { s.setTcpNoDelay(true); } catch (Throwable ignored) {}
            Log.i(TAG, "connected " + host + ":" + port + " variant=" + variant);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            byte[] keyBytes = new byte[16];
            RND.nextBytes(keyBytes);
            String key = Base64.encodeToString(keyBytes, Base64.NO_WRAP);
            String req = "GET / HTTP/1.1\r\n"
                    + "Host: " + host + ":" + port + "\r\n"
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
                try {
                    b = in.read();
                } catch (java.net.SocketTimeoutException te) {
                    break;
                }
                if (b < 0) break;
                hs.write(b);
                byte[] h = hs.toByteArray();
                int n = h.length;
                if (n >= 4 && h[n - 4] == '\r' && h[n - 3] == '\n'
                        && h[n - 2] == '\r' && h[n - 1] == '\n') break;
            }
            String hsStr = new String(hs.toByteArray(), "US-ASCII");
            Log.i(TAG, "handshake: " + hsStr.replace("\r\n", " | "));
            if (!hsStr.startsWith("HTTP/1.1 101") && !hsStr.contains(" 101 ")) {
                Log.w(TAG, "handshake not 101, abort");
                return;
            }
            if (variant == 14) {
                runWidthSweep(out, seconds);
                return;
            }
            if (variant == 13) {
                runFineHeightSweep(out, seconds);
                return;
            }
            if (variant == 12) {
                runHeightSweep(out, seconds);
                return;
            }
            if (variant == 11) {
                runFpsSweep(out, seconds);
                return;
            }
            if (variant == 9 || variant == 10) {
                runSizeTest(out, seconds, variant == 10);
                return;
            }
            if (variant <= 2) {
                byte[] png = makePng(243, 200);
                Log.i(TAG, "png bytes=" + png.length);
                if (variant == 1 || variant == 2) {
                    sendBinary(out, new byte[]{0x7F, 0, 0, 0, 0, 0});
                    Log.i(TAG, "sent native init6");
                    Thread.sleep(100);
                }
                if (variant == 0 || variant == 2) {
                    sendBinary(out, empty(0));
                    sendBinary(out, empty(1));
                    Log.i(TAG, "sent cmd0/cmd1 empty");
                }
                int frames = Math.max(1, seconds * 5);
                for (int i = 0; i < frames; i++) {
                    sendImage(out, png);
                    if (i == 0) Log.i(TAG, "sent first image frame data=" + png.length);
                    Thread.sleep(200);
                }
                Log.i(TAG, "done sent frames=" + frames);
                return;
            }
            // variant 3: JPEG 243x200, cmd1 empty, 10fps
            // variant 4: JPEG 243x200, cmd1 empty, 20fps
            // variant 5: JPEG 243x200, no cmd, 10fps
            // variant 6: JPEG 243x200, corrected length field (=data.length), 10fps
            // variant 7: JPEG 191x156 (hudTopic==3 crop), corrected length field, 10fps
            // variant 8: cycle 243x200 / 191x156 every 5s, corrected length field, 10fps
            int fps = variant == 4 ? 20 : 10;
            if (variant != 5) {
                sendBinary(out, empty(1));
                Log.i(TAG, "sent cmd1 empty (start)");
                Thread.sleep(30);
            }
            int frames = Math.max(1, seconds * fps);
            long start = System.currentTimeMillis();
            int lastSize = -1;
            for (int i = 0; i < frames; i++) {
                boolean small = variant == 7 || (variant == 8 && ((i / 50) % 2 == 0));
                int w = small ? 191 : 243;
                int h = small ? 156 : 200;
                int sizeKey = small ? 1 : 0;
                if (sizeKey != lastSize) {
                    Log.i(TAG, "switch image size " + w + "x" + h + " at frame " + i);
                    lastSize = sizeKey;
                }
                byte[] jpg = makeJpeg(w, h, i);
                sendImage(out, jpg);
                if (i == 0) Log.i(TAG, "sent first JPEG frame data=" + jpg.length + " fps=" + fps);
                if (i > 0 && i % 100 == 0) {
                    Log.i(TAG, "sent frames=" + i + " lastJpeg=" + jpg.length
                            + " elapsedMs=" + (System.currentTimeMillis() - start));
                }
                long next = start + (long) (i + 1) * 1000L / fps;
                long sleep = next - System.currentTimeMillis();
                if (sleep > 0) Thread.sleep(sleep);
            }
            Log.i(TAG, "done JPEG frames=" + frames + " fps=" + fps
                    + " elapsedMs=" + (System.currentTimeMillis() - start));
            try {
                s.setSoTimeout(300);
                byte[] buf = new byte[256];
                int r = in.read(buf);
                if (r > 0) Log.i(TAG, "recv " + r + " bytes");
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            Log.w(TAG, "run: " + t);
        } finally {
            if (s != null) {
                try { s.close(); } catch (Throwable ignored) {}
            }
            Log.i(TAG, "closed");
        }
    }

    /**
     * 精细宽度测试：固定 100fps、H=254，W 从 660 每次 +1 到 800，每档 2 秒，循环。
     */
    private static void runWidthSweep(OutputStream out, int seconds) throws Exception {
        final int H = 254;
        final int w0 = 660, w1 = 800;
        final int nWidths = w1 - w0 + 1;
        final int targetFps = 100;
        final int phaseMs = 2000;
        byte[][] cache = new byte[nWidths][];
        for (int r = 0; r < nWidths; r++) {
            int W = w0 + r;
            Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Paint p = new Paint();
            p.setAntiAlias(false);
            p.setColor((r & 1) == 0 ? Color.rgb(0, 180, 0) : Color.rgb(0, 120, 200));
            c.drawRect(0, 0, W, H, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2);
            p.setColor(Color.rgb(0, 80, 60));
            for (int x = 0; x <= W; x += 50) c.drawLine(x, 0, x, H, p);
            for (int y = 0; y <= H; y += 50) c.drawLine(0, y, W, y, p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.WHITE);
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(18);
            p.setTextAlign(Paint.Align.LEFT);
            for (int y = 100; y <= H; y += 100) {
                c.drawText(String.valueOf(y), W - 46, y - 4, p);
            }
            for (int x = 100; x <= W; x += 100) {
                c.drawText(String.valueOf(x), x + 4, H - 8, p);
            }
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(4);
            p.setColor(Color.WHITE);
            c.drawRect(2, 2, W - 2, H - 2, p);
            p.setStyle(Paint.Style.FILL);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextAlign(Paint.Align.LEFT);
            p.setColor(Color.BLACK);
            p.setTextSize(44);
            c.drawText("W " + W + "  H " + H, 16, 52, p);
            p.setColor(Color.WHITE);
            c.drawText("W " + W + "  H " + H, 14, 50, p);
            p.setTextSize(28);
            p.setColor(Color.BLACK);
            c.drawText("100fps  W+" + r, 18, 96, p);
            p.setColor(Color.WHITE);
            c.drawText("100fps  W+" + r, 16, 94, p);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(48 * 1024);
            bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos);
            bmp.recycle();
            cache[r] = bos.toByteArray();
        }
        Log.i(TAG, "widthsweep ready jpeg660=" + cache[0].length
                + " jpeg800=" + cache[nWidths - 1].length);
        sendBinary(out, empty(1));
        int phase = 0;
        long overallStart = System.nanoTime();
        byte[] tx = new byte[14 + 256 * 1024];
        while (seconds <= 0 || (System.nanoTime() - overallStart) < seconds * 1_000_000_000L) {
            int W = w0 + phase;
            byte[] frame = cache[phase];
            long t0 = System.nanoTime();
            long sent = 0, bytes = 0;
            Log.i(TAG, "widthsweep phase START w=" + W + " h=" + H + " fps=" + targetFps);
            while (true) {
                long now = System.nanoTime();
                long elapsedNs = now - t0;
                if (elapsedNs >= phaseMs * 1_000_000L) break;
                if (seconds > 0 && (now - overallStart) >= seconds * 1_000_000_000L) break;
                long dueNs = t0 + sent * 1_000_000_000L / targetFps;
                long waitNs = dueNs - now;
                if (waitNs > 400_000L) {
                    LockSupport.parkNanos(waitNs - 200_000L);
                    continue;
                }
                bytes += sendPrepared(out, tx, frame);
                sent++;
            }
            long end = System.nanoTime();
            double ms = Math.max(1.0, (end - t0) / 1_000_000.0);
            Log.i(TAG, "widthsweep phase END w=" + W + " sent=" + sent
                    + " actualFps=" + Math.round(sent * 1000.0 / ms)
                    + " ms=" + Math.round(ms) + " bytes=" + bytes);
            phase = (phase + 1) % nWidths;
            Thread.sleep(80);
        }
        Log.i(TAG, "widthsweep done");
    }

    /**
     * 精细高度测试：固定 100fps、W=660，H 从 250 每次 +1 到 270，每档 3 秒带倒计时，循环。
     */
    private static void runFineHeightSweep(OutputStream out, int seconds) throws Exception {
        final int W = 660;
        final int h0 = 250, h1 = 270; // 含
        final int nHeights = h1 - h0 + 1;
        final int targetFps = 100;
        final int nSecs = 3;
        final int phaseMs = nSecs * 1000;
        byte[][][] cache = new byte[nHeights][nSecs][];
        for (int r = 0; r < nHeights; r++) {
            int H = h0 + r;
            for (int f = 0; f < nSecs; f++) {
                Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                Paint p = new Paint();
                p.setAntiAlias(false);
                p.setColor((r & 1) == 0 ? Color.rgb(0, 180, 0) : Color.rgb(0, 120, 200));
                c.drawRect(0, 0, W, H, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2);
                p.setColor(Color.rgb(0, 80, 60));
                for (int x = 0; x <= W; x += 50) c.drawLine(x, 0, x, H, p);
                for (int y = 0; y <= H; y += 50) c.drawLine(0, y, W, y, p);
                // 右边和下边刻度数字
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.WHITE);
                p.setTypeface(Typeface.DEFAULT);
                p.setTextSize(18);
                p.setTextAlign(Paint.Align.LEFT);
                for (int y = 100; y <= H; y += 100) {
                    c.drawText(String.valueOf(y), W - 46, y - 4, p);
                }
                for (int x = 100; x <= W; x += 100) {
                    c.drawText(String.valueOf(x), x + 4, H - 8, p);
                }
                // 黄色横条按秒移动
                p.setStyle(Paint.Style.FILL);
                int bh = 40;
                int by = H - 80 - (int) ((long) f * 40 / Math.max(1, nSecs - 1));
                p.setColor(Color.YELLOW);
                c.drawRect(200, by, 300, by + bh, p);
                // 外框
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(4);
                p.setColor(Color.WHITE);
                c.drawRect(2, 2, W - 2, H - 2, p);
                // 顶部大字
                p.setStyle(Paint.Style.FILL);
                p.setTypeface(Typeface.DEFAULT_BOLD);
                p.setTextAlign(Paint.Align.LEFT);
                p.setColor(Color.BLACK);
                p.setTextSize(44);
                c.drawText("W " + W + "  H " + H, 16, 52, p);
                p.setColor(Color.WHITE);
                c.drawText("W " + W + "  H " + H, 14, 50, p);
                p.setTextSize(28);
                p.setColor(Color.BLACK);
                c.drawText("NEXT H IN " + (nSecs - f) + "s  100fps", 18, 96, p);
                p.setColor(Color.WHITE);
                c.drawText("NEXT H IN " + (nSecs - f) + "s  100fps", 16, 94, p);
                ByteArrayOutputStream bos = new ByteArrayOutputStream(32 * 1024);
                bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos);
                bmp.recycle();
                cache[r][f] = bos.toByteArray();
            }
        }
        Log.i(TAG, "fineheight ready jpeg250=" + cache[0][0].length
                + " jpeg270=" + cache[nHeights - 1][0].length);
        sendBinary(out, empty(1));
        int phase = 0;
        long overallStart = System.nanoTime();
        byte[] tx = new byte[14 + 256 * 1024];
        while (seconds <= 0 || (System.nanoTime() - overallStart) < seconds * 1_000_000_000L) {
            int H = h0 + phase;
            byte[][] frames = cache[phase];
            long t0 = System.nanoTime();
            long sent = 0, bytes = 0;
            Log.i(TAG, "fineheight phase START w=" + W + " h=" + H + " fps=" + targetFps);
            while (true) {
                long now = System.nanoTime();
                long elapsedNs = now - t0;
                if (elapsedNs >= phaseMs * 1_000_000L) break;
                if (seconds > 0 && (now - overallStart) >= seconds * 1_000_000_000L) break;
                long dueNs = t0 + sent * 1_000_000_000L / targetFps;
                long waitNs = dueNs - now;
                if (waitNs > 400_000L) {
                    LockSupport.parkNanos(waitNs - 200_000L);
                    continue;
                }
                int secIdx = (int) (elapsedNs / 1_000_000_000L);
                if (secIdx >= nSecs) secIdx = nSecs - 1;
                bytes += sendPrepared(out, tx, frames[secIdx]);
                sent++;
            }
            long end = System.nanoTime();
            double ms = Math.max(1.0, (end - t0) / 1_000_000.0);
            Log.i(TAG, "fineheight phase END h=" + H + " sent=" + sent
                    + " actualFps=" + Math.round(sent * 1000.0 / ms)
                    + " ms=" + Math.round(ms) + " bytes=" + bytes);
            phase = (phase + 1) % nHeights;
            Thread.sleep(80);
        }
        Log.i(TAG, "fineheight done");
    }

    /**
     * 高度爬坡测试：固定 100fps、宽 730，H 从 200 逐档加高到 600，每档 5 秒并带倒计时。
     */
    private static void runHeightSweep(OutputStream out, int seconds) throws Exception {
        final int W = 730;
        final int[] heights = {200, 220, 240, 260, 280, 300, 320, 340, 360, 380,
                400, 450, 500, 550, 600};
        final int targetFps = 100;
        final int phaseMs = 5000;
        final int nSecs = 5;
        byte[][][] cache = new byte[heights.length][nSecs][];
        for (int r = 0; r < heights.length; r++) {
            int H = heights[r];
            for (int f = 0; f < nSecs; f++) {
                Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                Paint p = new Paint();
                p.setAntiAlias(false);
                p.setColor((r & 1) == 0 ? Color.rgb(0, 180, 0) : Color.rgb(0, 120, 200));
                c.drawRect(0, 0, W, H, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2);
                p.setColor(Color.rgb(0, 80, 60));
                for (int x = 0; x <= W; x += 50) c.drawLine(x, 0, x, H, p);
                for (int y = 0; y <= H; y += 50) c.drawLine(0, y, W, y, p);
                // 网格刻度数字
                p.setStyle(Paint.Style.FILL);
                p.setColor(Color.WHITE);
                p.setTypeface(Typeface.DEFAULT);
                p.setTextSize(18);
                p.setTextAlign(Paint.Align.LEFT);
                for (int y = 100; y <= H; y += 100) {
                    c.drawText(String.valueOf(y), W - 46, y - 4, p);
                }
                for (int x = 100; x <= W; x += 100) {
                    c.drawText(String.valueOf(x), x + 4, H - 8, p);
                }
                // 黄色竖条按秒移动
                p.setStyle(Paint.Style.FILL);
                int bw = 50;
                int bx = (int) ((long) f * (W - bw) / Math.max(1, nSecs - 1));
                p.setColor(Color.YELLOW);
                c.drawRect(bx, H / 2, bx + bw, H / 2 + 30, p);
                // 外框
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(6);
                p.setColor(Color.WHITE);
                c.drawRect(3, 3, W - 3, H - 3, p);
                // 文字放顶部，保证裁掉底部时也能看见
                p.setStyle(Paint.Style.FILL);
                p.setTypeface(Typeface.DEFAULT_BOLD);
                p.setTextAlign(Paint.Align.LEFT);
                p.setColor(Color.BLACK);
                p.setTextSize(40);
                c.drawText("W " + W + "  H " + H, 16, 48, p);
                p.setColor(Color.WHITE);
                c.drawText("W " + W + "  H " + H, 14, 46, p);
                p.setTextSize(28);
                p.setColor(Color.BLACK);
                c.drawText("NEXT H IN " + (nSecs - f) + "s", 18, 92, p);
                p.setColor(Color.WHITE);
                c.drawText("NEXT H IN " + (nSecs - f) + "s", 16, 90, p);
                p.setTextSize(22);
                p.setColor(Color.BLACK);
                c.drawText("100fps", 18, 126, p);
                p.setColor(Color.WHITE);
                c.drawText("100fps", 16, 124, p);
                ByteArrayOutputStream bos = new ByteArrayOutputStream(48 * 1024);
                bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos);
                bmp.recycle();
                cache[r][f] = bos.toByteArray();
            }
        }
        Log.i(TAG, "heightsweep ready jpeg200=" + cache[0][0].length
                + " jpeg600=" + cache[heights.length - 1][0].length);
        sendBinary(out, empty(1));
        int phase = 0;
        long overallStart = System.nanoTime();
        byte[] tx = new byte[14 + 512 * 1024];
        while (seconds <= 0 || (System.nanoTime() - overallStart) < seconds * 1_000_000_000L) {
            int H = heights[phase];
            byte[][] frames = cache[phase];
            long t0 = System.nanoTime();
            long sent = 0, bytes = 0;
            Log.i(TAG, "heightsweep phase START h=" + H + " fps=" + targetFps);
            while (true) {
                long now = System.nanoTime();
                long elapsedNs = now - t0;
                if (elapsedNs >= phaseMs * 1_000_000L) break;
                if (seconds > 0 && (now - overallStart) >= seconds * 1_000_000_000L) break;
                long dueNs = t0 + sent * 1_000_000_000L / targetFps;
                long waitNs = dueNs - now;
                if (waitNs > 400_000L) {
                    LockSupport.parkNanos(waitNs - 200_000L);
                    continue;
                }
                int secIdx = (int) (elapsedNs / 1_000_000_000L);
                if (secIdx >= nSecs) secIdx = nSecs - 1;
                bytes += sendPrepared(out, tx, frames[secIdx]);
                sent++;
            }
            long end = System.nanoTime();
            double ms = Math.max(1.0, (end - t0) / 1_000_000.0);
            Log.i(TAG, "heightsweep phase END h=" + H + " sent=" + sent
                    + " actualFps=" + Math.round(sent * 1000.0 / ms)
                    + " ms=" + Math.round(ms) + " bytes=" + bytes);
            phase = (phase + 1) % heights.length;
            Thread.sleep(100);
        }
        Log.i(TAG, "heightsweep done");
    }

    /**
     * 帧率爬坡测试：730x200，每个速率保持 20 秒（画面上有倒计时秒数），
     * 30 / 60 / 100 / 150 / 200 / 300 fps 逐档循环。日志打每个阶段实际发送帧率。
     */
    private static void runFpsSweep(OutputStream out, int seconds) throws Exception {
        final int W = 730, H = 200;
        final int[] rates = {30, 60, 100, 150, 200, 300};
        final int phaseMs = 20000;
        final int nSecs = 20;
        // 每个速率 20 帧（每个整秒一帧倒计时 20..1），预编码好
        byte[][][] cache = new byte[rates.length][nSecs][];
        for (int r = 0; r < rates.length; r++) {
            for (int f = 0; f < nSecs; f++) {
                Bitmap bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(bmp);
                Paint p = new Paint();
                p.setAntiAlias(false);
                p.setColor(Color.rgb(0, 180, 0));
                c.drawRect(0, 0, W, H, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2);
                p.setColor(Color.rgb(0, 110, 0));
                for (int x = 0; x <= W; x += 50) c.drawLine(x, 0, x, H, p);
                for (int y = 0; y <= H; y += 50) c.drawLine(0, y, W, y, p);
                p.setStyle(Paint.Style.FILL);
                int bw = 60;
                int bx = (int) ((long) f * (W - bw) / Math.max(1, nSecs - 1));
                p.setColor(Color.YELLOW);
                c.drawRect(bx, 0, bx + bw, H, p);
                p.setTypeface(Typeface.DEFAULT_BOLD);
                p.setTextAlign(Paint.Align.CENTER);
                p.setColor(Color.BLACK);
                p.setTextSize(72);
                c.drawText("RATE " + rates[r], W / 2f + 3, 94, p);
                p.setColor(Color.WHITE);
                c.drawText("RATE " + rates[r], W / 2f, 91, p);
                p.setTextSize(40);
                p.setColor(Color.BLACK);
                c.drawText("NEXT RATE IN " + (nSecs - f) + "s", W / 2f + 2, 150, p);
                p.setColor(Color.WHITE);
                c.drawText("NEXT RATE IN " + (nSecs - f) + "s", W / 2f, 148, p);
                p.setTextSize(22);
                p.setColor(Color.WHITE);
                c.drawText("730x200", W / 2f, 184, p);
                ByteArrayOutputStream bos = new ByteArrayOutputStream(24 * 1024);
                bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos);
                bmp.recycle();
                cache[r][f] = bos.toByteArray();
            }
        }
        Log.i(TAG, "fpssweep ready jpeg=" + cache[0][0].length);
        sendBinary(out, empty(1));
        int phase = 0;
        long overallStart = System.nanoTime();
        byte[] tx = new byte[14 + 64 * 1024];
        while (seconds <= 0 || (System.nanoTime() - overallStart) < seconds * 1_000_000_000L) {
            int target = rates[phase];
            byte[][] frames = cache[phase];
            long t0 = System.nanoTime();
            long sent = 0, bytes = 0;
            Log.i(TAG, "fpssweep phase START target=" + target);
            while (true) {
                long now = System.nanoTime();
                long elapsedNs = now - t0;
                if (elapsedNs >= phaseMs * 1_000_000L) break;
                if (seconds > 0 && (now - overallStart) >= seconds * 1_000_000_000L) break;
                long dueNs = t0 + sent * 1_000_000_000L / target;
                long waitNs = dueNs - now;
                if (waitNs > 400_000L) {
                    LockSupport.parkNanos(waitNs - 200_000L);
                    continue;
                }
                int secIdx = (int) (elapsedNs / 1_000_000_000L);
                if (secIdx >= nSecs) secIdx = nSecs - 1;
                bytes += sendPrepared(out, tx, frames[secIdx]);
                sent++;
            }
            long end = System.nanoTime();
            double ms = Math.max(1.0, (end - t0) / 1_000_000.0);
            Log.i(TAG, "fpssweep phase END target=" + target + " sent=" + sent
                    + " actualFps=" + Math.round(sent * 1000.0 / ms)
                    + " ms=" + Math.round(ms) + " bytes=" + bytes);
            phase = (phase + 1) % rates.length;
            Thread.sleep(120);
        }
        Log.i(TAG, "fpssweep done");
    }

    /** 组一帧 HUD 图像报文（7F 02 len(4) + jpg）并包成带 mask 的 WebSocket 二进制帧一次写出。 */
    private static int sendPrepared(OutputStream out, byte[] tx, byte[] jpg) throws Exception {
        int payloadLen = 6 + jpg.length;
        int hdr = 2;
        if (payloadLen <= 125) {
            hdr = 2;
        } else if (payloadLen <= 65535) {
            hdr = 4;
        } else {
            hdr = 10;
        }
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
        int dataStart = pos;
        int len = jpg.length;
        // HUD 头 6 字节（payload 位置 0..5，同样要 XOR mask）
        int pp = 0;
        tx[pos++] = (byte) (0x7F ^ mask[pp & 3]); pp++;
        tx[pos++] = (byte) (2 ^ mask[pp & 3]); pp++;
        tx[pos++] = (byte) (((len >> 24) & 0xFF) ^ mask[pp & 3]); pp++;
        tx[pos++] = (byte) (((len >> 16) & 0xFF) ^ mask[pp & 3]); pp++;
        tx[pos++] = (byte) (((len >> 8) & 0xFF) ^ mask[pp & 3]); pp++;
        tx[pos++] = (byte) ((len & 0xFF) ^ mask[pp & 3]); pp++;
        // jpg XOR mask（payload 位置 6 起）
        int n = jpg.length;
        for (int i = 0; i < n; i++) {
            tx[pos + i] = (byte) (jpg[i] ^ mask[pp & 3]);
            pp++;
        }
        int total = dataStart + 6 + n;
        out.write(tx, 0, total);
        out.flush();
        return total;
    }

    /**
     * 尺寸测试：
     *  variant 9：固定高 200，宽 243→1200 逐档，每档 2 秒，30fps。
     *  variant 10：宽 730 起测高 300，以及更大宽/高候选，每档 3 秒，30fps。
     * 画面带尺寸、帧号、50px 网格和 100px 刻度。
     */
    private static void runSizeTest(OutputStream out, int seconds, boolean heightSweep) throws Exception {
        final int[][] sizes;
        final int holdSeconds;
        if (heightSweep) {
            sizes = new int[][]{
                    {730, 300}, {760, 300}, {800, 300}, {840, 300},
                    {730, 320}, {730, 340}, {730, 360}, {730, 400},
                    {730, 280}
            };
            holdSeconds = 3;
        } else {
            int[] ws = {243, 300, 360, 420, 480, 540, 600, 680, 760, 840, 920, 1000, 1100, 1200};
            sizes = new int[ws.length][];
            for (int k = 0; k < ws.length; k++) sizes[k] = new int[]{ws[k], 200};
            holdSeconds = 2;
        }
        final int fps = 30;
        final int holdFrames = fps * holdSeconds;
        sendBinary(out, empty(1));
        Log.i(TAG, "sizetest start kind=" + (heightSweep ? "height" : "widen")
                + " fps=" + fps + " steps=" + sizes.length);
        int totalFrames = seconds > 0 ? seconds * fps : Integer.MAX_VALUE;
        long start = System.currentTimeMillis();
        int lastStep = -1;
        Bitmap bmp = null;
        Canvas canvas = null;
        Paint p = new Paint();
        p.setAntiAlias(false);
        for (int i = 0; i < totalFrames; i++) {
            int step = (i / holdFrames) % sizes.length;
            int w = sizes[step][0], h = sizes[step][1];
            if (step != lastStep) {
                if (bmp != null) bmp.recycle();
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                canvas = new Canvas(bmp);
                lastStep = step;
                Log.i(TAG, "sizetest step=" + step + " w=" + w + " h=" + h + " elapsedMs="
                        + (System.currentTimeMillis() - start));
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor((step & 1) == 0 ? Color.rgb(0, 210, 0) : Color.rgb(210, 0, 210));
            canvas.drawRect(0, 0, w, h, p);
            // 每 50px 网格，每 100px 白色并标数字（x 用底部，y 用右侧/左侧）
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(18);
            p.setTextAlign(Paint.Align.LEFT);
            for (int x = 0; x <= w; x += 50) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(x % 100 == 0 ? 3 : 1);
                p.setColor(x % 100 == 0 ? Color.WHITE : Color.BLACK);
                canvas.drawLine(x, 0, x, h, p);
                if (x >= 100 && x % 100 == 0) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(Color.WHITE);
                    canvas.drawText(String.valueOf(x), x + 4, h - 8, p);
                }
            }
            for (int y = 0; y <= h; y += 50) {
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(y % 100 == 0 ? 3 : 1);
                p.setColor(y % 100 == 0 ? Color.WHITE : Color.BLACK);
                canvas.drawLine(0, y, w, y, p);
                if (y >= 100 && y % 100 == 0) {
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(Color.WHITE);
                    canvas.drawText(String.valueOf(y), w - 46, y - 4, p);
                }
            }
            // 外框
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(6);
            p.setColor(Color.WHITE);
            canvas.drawRect(3, 3, w - 3, h - 3, p);
            // 大字：当前尺寸
            p.setStyle(Paint.Style.FILL);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextAlign(Paint.Align.LEFT);
            p.setColor(Color.BLACK);
            p.setTextSize(34);
            canvas.drawText("W " + w + " H " + h, 16, 46, p);
            p.setColor(Color.WHITE);
            p.setTextSize(22);
            canvas.drawText("F " + i + "  " + fps + "fps", 16, 78, p);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(48 * 1024);
            bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos);
            sendImage(out, bos.toByteArray());
            if (i > 0 && i % 30 == 0) {
                long el = System.currentTimeMillis() - start;
                Log.i(TAG, "sizetest frames=" + i + " w=" + w + " h=" + h + " elapsedMs=" + el
                        + " realFps=" + (int) ((long) i * 1000 / Math.max(1, el)));
            }
            long next = start + (long) (i + 1) * 1000L / fps;
            long sleep = next - System.currentTimeMillis();
            if (sleep > 0) Thread.sleep(sleep);
        }
        if (bmp != null) bmp.recycle();
        Log.i(TAG, "sizetest done frames=" + totalFrames);
    }

    private static void sendImage(OutputStream out, byte[] data) throws Exception {
        // HUDUtil.sendData: 长度字段写的是 data.length（不是 6+data.length）
        int len = data.length;
        byte[] pkt = new byte[6 + data.length];
        pkt[0] = 0x7F;
        pkt[1] = 2;
        pkt[2] = (byte) ((len >> 24) & 0xFF);
        pkt[3] = (byte) ((len >> 16) & 0xFF);
        pkt[4] = (byte) ((len >> 8) & 0xFF);
        pkt[5] = (byte) (len & 0xFF);
        System.arraycopy(data, 0, pkt, 6, data.length);
        sendBinary(out, pkt);
    }

    private static byte[] empty(int cmd) {
        return new byte[]{0x7F, (byte) cmd, 0, 0, 0, 1, 0, 0, 0, (byte) 0xFF};
    }

    private static byte[] makePng(int w, int h) {
        Bitmap bmp = drawTest(w, h, 0);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
        bmp.recycle();
        return bos.toByteArray();
    }

    private static byte[] makeJpeg(int w, int h, int frame) {
        Bitmap bmp = drawTest(w, h, frame);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, bos);
        bmp.recycle();
        return bos.toByteArray();
    }

    private static Bitmap drawTest(int w, int h, int frame) {
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint();
        p.setAntiAlias(false);
        int phase = (frame / 10) % 2;
        p.setColor(phase == 0 ? Color.rgb(0, 220, 0) : Color.rgb(220, 0, 220));
        c.drawRect(0, 0, w, h, p);
        p.setColor(Color.WHITE);
        c.drawRect(0, 0, w, 10, p);
        c.drawRect(0, h - 10, w, h, p);
        p.setColor(Color.BLACK);
        p.setTextSize(w / 5f);
        p.setTypeface(Typeface.DEFAULT_BOLD);
        p.setTextAlign(Paint.Align.CENTER);
        c.drawText("CAM TEST", w / 2f, h * 0.43f, p);
        p.setTextSize(w / 7f);
        p.setColor(Color.YELLOW);
        c.drawText(String.valueOf(frame), w / 2f, h * 0.70f, p);
        p.setTextSize(w / 13f);
        p.setColor(Color.WHITE);
        c.drawText(w + "x" + h + " JPEG", w / 2f, h * 0.87f, p);
        return bmp;
    }

    private static void sendBinary(OutputStream out, byte[] payload) throws Exception {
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
