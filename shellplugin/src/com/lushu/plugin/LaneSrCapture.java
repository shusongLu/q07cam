package com.lushu.plugin;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.locks.LockSupport;

/**
 * 通过 navi.service 的 ILaneBinder，把原车车道级/SR 视图直接渲染到本应用自己的 Surface。
 *
 * 关键事实（来自 NaviService.apk 静态分析）：
 *  - INaviBinder.getLaneBinder()      transact 21
 *  - ILaneBinder.attachSurface(int viewId, int w, int h, Surface)
 *                                     transact 13；detachSurface transact 14
 *  - ILaneBinder.EnterHDLaneMap()     transact 17；ExitHDLaneMap transact 18
 *  - viewId=1 (Native.VIEW_HUD) 是 HUD 用的 250x220 车道/SR 视图；
 *    viewId=0 (Native.VIEW_SR) 是中控屏的 SR 视图。
 *
 * 注入 qnx_0x8010 res_topic=2 会让原车 CMapService 退出 HDLaneMap 并暂停渲染；
 * 此时再调 ILaneBinder.EnterHDLaneMap()，可以只恢复车道视图渲染而保持 HUD 状态
 * 为“非原车推流”（SetHUDStatusInfo 的 HUD 发送条件仍为 false），于是我们可以拿到
 * 实时 SR 帧，与摄像头合成后再通过 cmd=3 推回 HUD。
 */
final class LaneSrCapture {
    private static final String TAG = "Q07LaneSr";
    private static final String NAVI_ACTION = "com.incall.apps.navi.service.NaviService";
    private static final String NAVI_PKG = "com.incall.apps.navi.service";
    private static final String D_INAVI =
            "com.incall.apps.navi.service.common.aidl.INaviBinder";
    private static final String D_LANE =
            "com.incall.apps.navi.service.common.aidl.lane.ILaneBinder";

    static final int VIEW_SR = 0;
    static final int VIEW_HUD = 1;

    interface Listener {
        void onFirstFrame(LaneSrCapture self, int w, int h);
        void onTimeout(LaneSrCapture self);
        void onError(LaneSrCapture self, String msg);
    }

    private static LaneSrCapture current;

    static synchronized LaneSrCapture ensure(Context ctx, int viewId, int w, int h, Listener l) {
        LaneSrCapture c = current;
        if (c != null && c.running && c.viewId == viewId
                && c.width == w && c.height == h) {
            c.listener = l;
            return c;
        }
        stopLocked();
        LaneSrCapture n = new LaneSrCapture(ctx, viewId, w, h, l);
        current = n;
        n.begin();
        return n;
    }

    static synchronized void stop() {
        stopLocked();
    }

    private static void stopLocked() {
        LaneSrCapture c = current;
        current = null;
        if (c != null) c.shutdown();
    }

    static synchronized LaneSrCapture get() {
        return current;
    }

    static synchronized boolean isRunning() {
        return current != null && current.running;
    }

    static synchronized long frameCount() {
        LaneSrCapture c = current;
        return c == null ? 0 : c.frames;
    }

    long getFrames() {
        return frames;
    }

    static boolean attachNow() {
        LaneSrCapture c = get();
        if (c == null) return false;
        c.requestAttach();
        return true;
    }

    static int callLane(int code, int... args) {
        LaneSrCapture c = get();
        IBinder b;
        if (c == null) return -2;
        synchronized (c.binderLock) {
            b = c.laneBinder;
        }
        if (b == null) return -3;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_LANE);
            if (args != null) for (int a : args) d.writeInt(a);
            boolean tr = b.transact(code, d, r, 0);
            if (!tr) return -4;
            try { r.readException(); } catch (Throwable ignored) {}
            if (r.dataAvail() >= 4) {
                try { return r.readInt(); } catch (Throwable ignored) {}
            }
            return 0;
        } catch (Throwable t) {
            Log.w(TAG, "callLane code=" + code + ": " + t);
            return -1;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    static boolean resumeForComposite() {
        LaneSrCapture c = get();
        if (c == null) return false;
        c.keepRendering = true;
        return true;
    }

    static int enterHd() {
        LaneSrCapture c = get();
        if (c == null) return -1;
        return c.callEnterHd();
    }

    static int exitHd() {
        LaneSrCapture c = get();
        if (c == null) return -1;
        return c.callExitHd();
    }

    static boolean saveSnapshot(Context ctx, String name) {
        LaneSrCapture c = get();
        if (c != null) return c.savePng(name);
        return false;
    }

    /**
     * 调试恢复：向原生 view 传入一个空 Surface（native pointer=0），让 JNI 走 null SurfaceData
     * 分支，重建默认离屏 surface（对应 CLaneNaviSDKInitialize 初始化时的 attachSurface(view,null)。
     */
    static void resetNativeSurface(Context ctx, int viewId, int w, int h) {
        try {
            Intent it = new Intent(NAVI_ACTION);
            it.setPackage(NAVI_PKG);
            final Context appCtx = ctx;
            ServiceConnection conn = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    try {
                        Parcel d = Parcel.obtain(), r = Parcel.obtain();
                        try {
                            d.writeInterfaceToken(D_INAVI);
                            boolean tr = service.transact(21, d, r, 0);
                            IBinder lane = null;
                            if (tr) {
                                try { r.readException(); } catch (Throwable ignored) {}
                                lane = r.readStrongBinder();
                            }
                            d.recycle(); r.recycle();
                            d = Parcel.obtain(); r = Parcel.obtain();
                            d.writeInterfaceToken(D_LANE);
                            d.writeInt(viewId);
                            d.writeInt(w);
                            d.writeInt(h);
                            Surface empty = newEmptySurface();
                            d.writeInt(1);
                            empty.writeToParcel(d, 0);
                            boolean tr2 = lane != null && lane.transact(13, d, r, 0);
                            try { r.readException(); } catch (Throwable ignored) {}
                            Log.i(TAG, "resetNativeSurface view=" + viewId + " lane=" + lane
                                    + " tr=" + tr2);
                        } finally {
                            d.recycle(); r.recycle();
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "resetNativeSurface: " + t);
                    } finally {
                        try { appCtx.unbindService(this); } catch (Throwable ignored) {}
                    }
                }
                @Override public void onServiceDisconnected(ComponentName name) {}
            };
            boolean bound = ctx.bindService(it, conn, Context.BIND_AUTO_CREATE);
            Log.i(TAG, "resetNativeSurface bind=" + bound);
        } catch (Throwable t) {
            Log.w(TAG, "resetNativeSurface bind: " + t);
        }
    }

    static void saveBitmapAsync(LaneSrCapture lane, Bitmap bmp, String name) {
        if (lane == null || bmp == null) return;
        lane.saveBitmapAsyncInternal(bmp, name);
    }

    // ------------------------------------------------------------------ instance

    private final Context ctx;
    private final int viewId, width, height;
    private volatile Listener listener;

    private final Object lock = new Object();
    // 原始 RGB565 紧凑帧（行优先、顶行在前），大小 width*height*2；直接用于合成省 CPU
    private final byte[] rgb565;
    private long frameSeq;
    private volatile long visibleSeq;
    private long lastFrameNanos;
    private long lastStatNanos;
    private long lastStatFrames;
    private boolean savedFirstPng;

    private volatile boolean running = true;
    private volatile boolean keepRendering;
    private volatile long frames;
    private volatile boolean firstFrameNotified;
    private boolean savedFirstPngStarted;

    private final Object binderLock = new Object();
    private IBinder laneBinder;
    private boolean bound;
    private ServiceConnection conn;
    private ImageReader reader;
    private Surface surface;
    private HandlerThread thread;
    private Handler handler;
    private Thread watchdog;
    private boolean attachRequested;
    private boolean attached;
    private long attachAtNs;
    private boolean timeoutNotified;
    private long lastEnterNs;
    private int initialEnterTries;

    private LaneSrCapture(Context ctx, int viewId, int w, int h, Listener l) {
        this.ctx = ctx;
        this.viewId = viewId;
        this.width = w;
        this.height = h;
        this.listener = l;
        this.rgb565 = new byte[w * h * 2];
    }

    private void begin() {
        Log.i(TAG, "start view=" + viewId + " " + width + "x" + height);
        try {
            thread = new HandlerThread("q07-lane-sr");
            thread.start();
            handler = new Handler(thread.getLooper());
            // 实测原车车道引擎给 Surface 的 buffer format 是 HAL_PIXEL_FORMAT_RGB_565(0x4)，
            // ImageReader 必须用 RGB_565 配置，否则 acquire 时抛 format mismatch。
            reader = ImageReader.newInstance(width, height, PixelFormat.RGB_565, 2);
            reader.setOnImageAvailableListener(this::onImageAvailable, handler);
            surface = reader.getSurface();
        } catch (Throwable t) {
            Log.w(TAG, "reader init failed: " + t);
            notifyError("reader: " + t);
            return;
        }
        try {
            Intent it = new Intent(NAVI_ACTION);
            it.setPackage(NAVI_PKG);
            conn = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder service) {
                    onNaviConnected(service);
                }

                @Override public void onServiceDisconnected(ComponentName name) {
                    Log.w(TAG, "navi service disconnected");
                    synchronized (binderLock) {
                        laneBinder = null;
                    }
                }
            };
            bound = ctx.bindService(it, conn, Context.BIND_AUTO_CREATE);
            Log.i(TAG, "bindService -> " + bound);
            if (!bound) {
                notifyError("bindService failed");
                return;
            }
        } catch (Throwable t) {
            Log.w(TAG, "bindService: " + t);
            notifyError("bindService: " + t);
            return;
        }
        watchdog = new Thread(this::watchLoop, "q07-lane-watch");
        watchdog.start();
    }

    private void notifyError(String msg) {
        Listener l = listener;
        if (l != null) {
            try { l.onError(this, msg); } catch (Throwable ignored) {}
        }
    }

    private void onNaviConnected(IBinder navi) {
        IBinder lane = null;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_INAVI);
            boolean tr = navi.transact(21, d, r, 0); // getLaneBinder()
            if (tr) {
                try { r.readException(); } catch (Throwable ignored) {}
                lane = r.readStrongBinder();
            }
            Log.i(TAG, "getLaneBinder tr=" + tr + " lane=" + lane);
        } catch (Throwable t) {
            Log.w(TAG, "getLaneBinder: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
        if (lane == null) {
            notifyError("laneBinder null");
            return;
        }
        synchronized (binderLock) {
            laneBinder = lane;
            if (attachRequested && running && !attached) attachLocked();
        }
    }

    void requestAttach() {
        synchronized (binderLock) {
            attachRequested = true;
            if (laneBinder != null && running && !attached) attachLocked();
        }
    }

    private boolean attachLocked() {
        if (attached || laneBinder == null || surface == null) return attached;
        if (viewId == VIEW_HUD) {
            // view1 默认已有原生俯冲 surface（init 时 attachSurface(1,null) 创建的 pbuffer），
            // 直接再 attach 不会生效；必须先 detach 掉旧 window，再挂载我们的 Surface。
            sendDetachTransact(laneBinder, viewId);
        }
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        boolean ok = false;
        try {
            d.writeInterfaceToken(D_LANE);
            d.writeInt(viewId);
            d.writeInt(width);
            d.writeInt(height);
            if (surface != null) {
                d.writeInt(1);
                surface.writeToParcel(d, 0);
            } else {
                d.writeInt(0);
            }
            ok = laneBinder.transact(13, d, r, 0); // attachSurface
            try { r.readException(); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            Log.w(TAG, "attachSurface: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
        Log.i(TAG, "attachSurface view=" + viewId + " " + width + "x" + height + " -> " + ok);
        if (ok) {
            attached = true;
            attachAtNs = System.nanoTime();
            lastFrameNanos = attachAtNs;
            timeoutNotified = false;
        } else {
            notifyError("attachSurface failed");
        }
        return attached;
    }

    private void sendDetachTransact(IBinder b, int id) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_LANE);
            d.writeInt(id);
            boolean tr = b.transact(14, d, r, 0); // detachSurface
            try { r.readException(); } catch (Throwable ignored) {}
            Log.i(TAG, "detachSurface(pre) view=" + id + " -> " + tr);
        } catch (Throwable t) {
            Log.w(TAG, "detachSurface(pre): " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private void detachLocked() {
        IBinder b = laneBinder;
        if (b == null || !attached) return;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_LANE);
            d.writeInt(viewId);
            boolean tr = b.transact(14, d, r, 0); // detachSurface
            try { r.readException(); } catch (Throwable ignored) {}
            Log.i(TAG, "detachSurface view=" + viewId + " -> " + tr);
        } catch (Throwable t) {
            Log.w(TAG, "detachSurface: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
        attached = false;
    }

    private static Surface newEmptySurface() throws Exception {
        try {
            java.lang.reflect.Constructor<Surface> ctor =
                    Surface.class.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (Throwable t) {
            Log.w(TAG, "empty Surface ctor: " + t);
        }
        Parcel p = Parcel.obtain();
        try {
            p.writeInt(0);
            p.writeString(null);
            p.setDataPosition(0);
            return Surface.CREATOR.createFromParcel(p);
        } finally {
            p.recycle();
        }
    }

    private void attachEmptyLocked(IBinder b, int id, int w, int h) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            Surface empty = newEmptySurface();
            d.writeInterfaceToken(D_LANE);
            d.writeInt(id);
            d.writeInt(w);
            d.writeInt(h);
            d.writeInt(1);
            empty.writeToParcel(d, 0);
            boolean tr = b.transact(13, d, r, 0);
            try { r.readException(); } catch (Throwable ignored) {}
            Log.i(TAG, "attachEmptySurface view=" + id + " -> " + tr);
        } catch (Throwable t) {
            Log.w(TAG, "attachEmptySurface: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private int callEnterHd() {
        IBinder b;
        synchronized (binderLock) {
            b = laneBinder;
        }
        if (b == null) return -1;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        int ret = -1;
        try {
            d.writeInterfaceToken(D_LANE);
            boolean tr = b.transact(17, d, r, 0); // EnterHDLaneMap
            if (tr) {
                try { r.readException(); } catch (Throwable ignored) {}
                ret = r.readInt();
            }
            Log.i(TAG, "EnterHDLaneMap tr=" + tr + " ret=" + ret);
        } catch (Throwable t) {
            Log.w(TAG, "EnterHDLaneMap: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
        return ret;
    }

    private int callExitHd() {
        IBinder b;
        synchronized (binderLock) {
            b = laneBinder;
        }
        if (b == null) return -1;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        int ret = -1;
        try {
            d.writeInterfaceToken(D_LANE);
            boolean tr = b.transact(18, d, r, 0); // ExitHDLaneMap
            if (tr) {
                try { r.readException(); } catch (Throwable ignored) {}
                ret = r.readInt();
            }
            Log.i(TAG, "ExitHDLaneMap tr=" + tr + " ret=" + ret);
        } catch (Throwable t) {
            Log.w(TAG, "ExitHDLaneMap: " + t);
        } finally {
            d.recycle();
            r.recycle();
        }
        return ret;
    }

    private void watchLoop() {
        while (running) {
            LockSupport.parkNanos(40_000_000L);
            if (!running) break;
            long now = System.nanoTime();
            boolean doEnter = false;
            boolean doTimeout = false;
            synchronized (binderLock) {
                if (attached && laneBinder != null) {
                    long idleNs = now - lastFrameNanos;
                    long idleMs = idleNs / 1_000_000L;
                    if (frames == 0) {
                        if (!timeoutNotified
                                && now - attachAtNs > 1_250_000_000L) {
                            timeoutNotified = true;
                            doTimeout = true;
                        }
                        if (initialEnterTries < 4 && idleMs > 350
                                && now - lastEnterNs > 350_000_000L) {
                            initialEnterTries++;
                            lastEnterNs = now;
                            doEnter = true;
                        }
                    } else if (keepRendering && idleMs > 120
                            && now - lastEnterNs > 120_000_000L) {
                        lastEnterNs = now;
                        doEnter = true;
                    }
                }
            }
            if (doEnter) {
                int ret = callEnterHd();
                Log.i(TAG, "watch: kick EnterHDLaneMap ret=" + ret
                        + " keep=" + keepRendering + " frames=" + frames);
            }
            if (doTimeout) {
                Log.w(TAG, "SR capture timeout after attach view=" + viewId
                        + " frames=0");
                Listener l = listener;
                if (l != null) {
                    try { l.onTimeout(this); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void onImageAvailable(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null) return;
            Image.Plane plane = img.getPlanes()[0];
            ByteBuffer buf = plane.getBuffer();
            int ps = plane.getPixelStride();
            int rs = plane.getRowStride();
            int rowBytes = width * 2;
            long seq;
            synchronized (lock) {
                if (ps == 2) {
                    if (rs == rowBytes) {
                        buf.position(0);
                        buf.get(rgb565, 0, rowBytes * height);
                    } else {
                        ByteBuffer db = buf.duplicate();
                        for (int y = 0; y < height; y++) {
                            db.position(y * rs);
                            db.get(rgb565, y * rowBytes, rowBytes);
                        }
                    }
                } else if (ps == 4) {
                    ByteBuffer lb = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN);
                    int idx = 0;
                    for (int y = 0; y < height; y++) {
                        int row = y * rs;
                        for (int x = 0; x < width; x++) {
                            int v = lb.getInt(row + x * 4);
                            int rr = (v & 0xFF);
                            int gg = (v >>> 8) & 0xFF;
                            int bb = (v >>> 16) & 0xFF;
                            int c = ((rr >> 3) << 11) | ((gg >> 2) << 5) | (bb >> 3);
                            rgb565[idx++] = (byte) (c & 0xFF);
                            rgb565[idx++] = (byte) ((c >> 8) & 0xFF);
                        }
                    }
                } else {
                    int idx = 0;
                    for (int y = 0; y < height; y++) {
                        int row = y * rs;
                        for (int x = 0; x < width; x++) {
                            int p = row + x * ps;
                            int rr = buf.get(p) & 0xFF;
                            int gg = buf.get(p + 1) & 0xFF;
                            int bb = buf.get(p + 2) & 0xFF;
                            int c = ((rr >> 3) << 11) | ((gg >> 2) << 5) | (bb >> 3);
                            rgb565[idx++] = (byte) (c & 0xFF);
                            rgb565[idx++] = (byte) ((c >> 8) & 0xFF);
                        }
                    }
                }
                seq = ++frameSeq;
                visibleSeq = seq;
            }
            long ts = System.nanoTime();
            frames++;
            lastFrameNanos = ts;
            if (!firstFrameNotified) {
                firstFrameNotified = true;
                int sum = 0, nonBlack = 0;
                int n = width * height;
                for (int i = 0; i < n; i += 97) {
                    int p = i * 2;
                    int v = (rgb565[p] & 0xFF) | ((rgb565[p + 1] & 0xFF) << 8);
                    if (v != 0) nonBlack++;
                    sum += v;
                }
                Log.i(TAG, "first SR frame view=" + viewId + " " + width + "x" + height
                        + " seq=" + seq + " sampleNonBlack=" + nonBlack
                        + " sampleSum=" + Integer.toHexString(sum));
                logFirstFramePngAsync();
                Listener l = listener;
                if (l != null) {
                    try { l.onFirstFrame(this, width, height); } catch (Throwable ignored) {}
                }
            }
            if (lastStatNanos == 0) {
                lastStatNanos = ts;
                lastStatFrames = frames;
            } else if (ts - lastStatNanos >= 2_000_000_000L) {
                double sec = (ts - lastStatNanos) / 1e9;
                long df = frames - lastStatFrames;
                Log.i(TAG, "SR frames=" + frames + " fps="
                        + String.format(java.util.Locale.US, "%.1f", df / sec)
                        + " view=" + viewId + " keep=" + keepRendering
                        + " attached=" + attached);
                lastStatNanos = ts;
                lastStatFrames = frames;
            }
        } catch (Throwable t) {
            Log.w(TAG, "onImage: " + t);
        } finally {
            if (img != null) {
                try { img.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static int[] decodeRgb565(byte[] raw, int w, int h) {
        int n = w * h;
        int[] argb = new int[n];
        for (int i = 0; i < n; i++) {
            int p = i * 2;
            int v = (raw[p] & 0xFF) | ((raw[p + 1] & 0xFF) << 8);
            int rr = (v >> 11) & 0x1F;
            int gg = (v >> 5) & 0x3F;
            int bb = v & 0x1F;
            rr = (rr << 3) | (rr >> 2);
            gg = (gg << 2) | (gg >> 4);
            bb = (bb << 3) | (bb >> 2);
            argb[i] = 0xFF000000 | (rr << 16) | (gg << 8) | bb;
        }
        return argb;
    }

    private void logFirstFramePngAsync() {
        if (savedFirstPngStarted) return;
        savedFirstPngStarted = true;
        byte[] copy;
        synchronized (lock) {
            copy = rgb565.clone();
        }
        new Thread(() -> {
            try {
                int[] argb = decodeRgb565(copy, width, height);
                writePng(ctx, "lane_sr_first.png", width, height, argb);
                savedFirstPng = true;
            } catch (Throwable t) {
                Log.w(TAG, "save first png: " + t);
            }
        }, "q07-lane-png").start();
    }

    /** 当前帧序号（volatile 发布，供合成线程轮询）。 */
    long getSeq() {
        return visibleSeq;
    }

    /**
     * 把最新 SR 帧按 HUD 需要的行序（上下翻转）写入目标帧左侧区域。
     * 目标帧是完整 RGB565 payload（含 6 字节头），payloadOffset=6。
     */
    boolean fillFrameLeft(byte[] frame, int payloadOffset, int outRowBytes, int outH) {
        synchronized (lock) {
            if (frameSeq == 0) return false;
            int rb = width * 2;
            int yOff = Math.max(0, (outH - height) / 2);
            for (int y = 0; y < height; y++) {
                int dst = payloadOffset + (outH - 1 - (yOff + y)) * outRowBytes;
                System.arraycopy(rgb565, y * rb, frame, dst, rb);
            }
            return true;
        }
    }

    int getWidth() { return width; }

    int getHeight() { return height; }

    int getViewId() { return viewId; }

    private boolean savePng(String name) {
        byte[] copy;
        synchronized (lock) {
            if (frameSeq == 0) return false;
            copy = rgb565.clone();
        }
        int[] argb = decodeRgb565(copy, width, height);
        return writePng(ctx, name, width, height, argb);
    }

    private void saveBitmapAsyncInternal(Bitmap src, String name) {
        final Bitmap copy;
        try {
            copy = src.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable t) {
            return;
        }
        if (copy == null) return;
        final Context c = ctx;
        new Thread(() -> {
            try {
                File dir = c.getExternalFilesDir(null);
                if (dir == null) dir = c.getFilesDir();
                File f = new File(dir, name);
                FileOutputStream os = new FileOutputStream(f);
                try {
                    copy.compress(Bitmap.CompressFormat.PNG, 100, os);
                } finally {
                    try { os.close(); } catch (Throwable ignored) {}
                }
                Log.i(TAG, "saved " + f.getAbsolutePath());
            } catch (Throwable t) {
                Log.w(TAG, "saveBitmap " + name + ": " + t);
            } finally {
                try { copy.recycle(); } catch (Throwable ignored) {}
            }
        }, "q07-lane-png").start();
    }

    private static boolean writePng(Context ctx, String name, int w, int h, int[] argb) {
        try {
            File dir = ctx.getExternalFilesDir(null);
            if (dir == null) dir = ctx.getFilesDir();
            File f = new File(dir, name);
            Bitmap b = Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888);
            FileOutputStream os = new FileOutputStream(f);
            try {
                b.compress(Bitmap.CompressFormat.PNG, 100, os);
            } finally {
                try { os.close(); } catch (Throwable ignored) {}
                try { b.recycle(); } catch (Throwable ignored) {}
            }
            Log.i(TAG, "saved " + f.getAbsolutePath());
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "writePng " + name + ": " + t);
            return false;
        }
    }

    private void shutdown() {
        if (!running) return;
        running = false;
        keepRendering = false;
        Thread wt = watchdog;
        if (wt != null) wt.interrupt();
        try {
            synchronized (binderLock) {
                detachLocked();
                if (viewId == VIEW_HUD && laneBinder != null) {
                    // 恢复 view1 的原生内部 surface，否则原车 HUD SR 推流会停住
                    attachEmptyLocked(laneBinder, viewId, width, height);
                }
                laneBinder = null;
            }
        } catch (Throwable t) {
            Log.w(TAG, "shutdown detach: " + t);
        }
        try { if (surface != null) surface.release(); } catch (Throwable ignored) {}
        try { if (reader != null) reader.close(); } catch (Throwable ignored) {}
        try { if (thread != null) thread.quitSafely(); } catch (Throwable ignored) {}
        if (bound && conn != null) {
            try { ctx.unbindService(conn); } catch (Throwable ignored) {}
        }
        bound = false;
        Log.i(TAG, "stop view=" + viewId + " frames=" + frames);
    }
}
