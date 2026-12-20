package com.lushu.plugin;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 侧摄像头窗口（左右各一个，与 carapp 同款）：
 *  - 预连：留在原位 alpha 0.004 + 64×36，TextureView 持续出帧；
 *  - 打灯：放大到 camW×camH、alpha 1，另一侧自动隐藏；
 *  - 可拖动 / 右下角缩放 / 右上角 ✕（本次转向周期内不再弹）；
 *  - 左右可分别设置镜像模式：h(水平) / v(垂直) / hv / none。
 *
 * TextureView 是应用侧合成，setTransform 能真正翻转；SurfaceView 做不到。
 * 所有窗口操作都在主线程执行（转向灯回调在数据线程里）。
 */
public class CameraOverlay {

    private static final String TAG = "Q07Plugin";
    public static final int SIDE_LEFT = 1;
    public static final int SIDE_RIGHT = 2;

    private static final String URL_LEFT = "rtsp://172.16.6.26:8888/lt";
    private static final String URL_RIGHT = "rtsp://172.16.6.26:8888/rt";

    private static final float HIDDEN_ALPHA = 0.004f;
    private static final int HIDDEN_W = 64, HIDDEN_H = 36;
    private static final int MIN_W = 480, MAX_W = 2400;

    /** carapp 的默认布局。 */
    private static final int DEF_X = 470, DEF_Y = 745, DEF_W = 960, DEF_H = 540;

    private class Side {
        final int idx;
        FrameLayout root;
        volatile TextureView texture;
        TextView closeBtn, resizeBtn;
        Surface surface;
        volatile Q07RtspPlayer player;
        WindowManager.LayoutParams lp;
        volatile boolean added;
        boolean surfaceReady;
        volatile boolean visible;
        volatile long renderedFrames;
        volatile long lastStartAt;
        volatile boolean starting;
        volatile boolean pendingShow;
        /** 正在给 HUD 推流/抓帧：即使窗口隐藏也需要把解码帧画到 TextureView 上。 */
        volatile boolean captureActive;
        String mirror = "h";

        Side(int idx) { this.idx = idx; }
    }

    private final Context ctx;
    private final WindowManager wm;
    private final SharedPreferences sp;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final int screenW, screenH;

    private final Side left = new Side(SIDE_LEFT);
    private final Side right = new Side(SIDE_RIGHT);

    private int camW, camH, camX, camY;
    private volatile int preconnectMask = SIDE_RIGHT;
    private volatile boolean dismissed;
    private boolean healthScheduled;

    public CameraOverlay(Context ctx, SharedPreferences sp) {
        this.ctx = ctx;
        this.sp = sp;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        try {
            wm.getDefaultDisplay().getRealMetrics(dm);
        } catch (Throwable t) {
            dm = ctx.getResources().getDisplayMetrics();
        }
        screenW = Math.max(dm.widthPixels, 1280);
        screenH = Math.max(dm.heightPixels, 720);

        reloadLayout();
        left.mirror = sp.getString("mirror_left", "h");
        right.mirror = sp.getString("mirror_right", "h");
        Log.i(TAG, "camera " + camW + "x" + camH + " at " + camX + "," + camY
                + " mirror L=" + left.mirror + " R=" + right.mirror);
    }

    public void reloadLayout() {
        camW = sp.getInt("camW", DEF_W);
        if (camW < MIN_W || camW > MAX_W) camW = DEF_W;
        camH = camW * 9 / 16;
        camX = sp.getInt("camX", DEF_X);
        camY = sp.getInt("camY", DEF_Y);
        clampPos();
    }

    private int dp(float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private void clampPos() {
        if (camX < 0) camX = 0;
        if (camY < 0) camY = 0;
        int maxX = Math.max(0, screenW - camW);
        int maxY = Math.max(0, screenH - camH);
        if (camX > maxX) camX = maxX;
        if (camY > maxY) camY = maxY;
    }

    private Side side(int s) { return s == SIDE_LEFT ? left : right; }

    private String urlOf(int s) { return s == SIDE_LEFT ? URL_LEFT : URL_RIGHT; }

    // ---------------------------------------------------------------- 镜像

    private void applyMirror(Side s) {
        if (s.texture == null) return;
        int w = s.texture.getWidth(), hh = s.texture.getHeight();
        String mode = s.mirror == null ? "h" : s.mirror;
        boolean hz = mode.contains("h");
        boolean vt = mode.contains("v");
        if ((!hz && !vt) || w <= 0 || hh <= 0) {
            s.texture.setTransform(null);
            return;
        }
        Matrix m = new Matrix();
        m.setScale(hz ? -1f : 1f, vt ? -1f : 1f, w / 2f, hh / 2f);
        s.texture.setTransform(m);
    }

    public void setMirrorModes(final String leftMode, final String rightMode) {
        h.post(() -> {
            left.mirror = leftMode;
            right.mirror = rightMode;
            sp.edit().putString("mirror_left", leftMode)
                    .putString("mirror_right", rightMode).apply();
            applyMirror(left);
            applyMirror(right);
            Log.i(TAG, "mirror modes L=" + leftMode + " R=" + rightMode);
        });
    }

    // ---------------------------------------------------------------- 建窗口

    private void ensure(final Side s) {
        if (s.root != null) return;
        s.root = new FrameLayout(ctx);
        s.root.setBackgroundColor(0xFF000000);

        s.texture = new TextureView(ctx);
        s.texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int hh) {
                s.surface = new Surface(st);
                s.surfaceReady = true;
                s.renderedFrames = 0;
                applyMirror(s);
                Log.i(TAG, "texture available side=" + s.idx + " " + w + "x" + hh);
                if (s.player == null || !s.player.isPlaying()) startPlayer(s, true);
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int hh) {
                applyMirror(s);
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                s.surfaceReady = false;
                s.renderedFrames = 0;
                s.pendingShow = false;
                final Surface old = s.surface;
                final Q07RtspPlayer oldPlayer = s.player;
                s.surface = null;
                s.player = null;
                new Thread(() -> {
                    try { if (oldPlayer != null) oldPlayer.stop(); } catch (Throwable ignored) {}
                    try { if (old != null) old.release(); } catch (Throwable ignored) {}
                }, "q07-cam-stop").start();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {
                s.renderedFrames++;
                // 未预连的一路（左补盲）/隐藏预连：等 TextureView 真正收到第一帧画面更新后再显形，
                // 否则打灯瞬间会先显示纯黑窗口或旧画面。
                if (s.pendingShow) {
                    s.pendingShow = false;
                    applyShown(s);
                }
            }
        });
        s.root.addView(s.texture, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        s.texture.setOnTouchListener(new View.OnTouchListener() {
            float lastX, lastY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        lastX = e.getRawX();
                        lastY = e.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (s.lp == null) return true;
                        s.lp.x += (int) (e.getRawX() - lastX);
                        s.lp.y += (int) (e.getRawY() - lastY);
                        lastX = e.getRawX();
                        lastY = e.getRawY();
                        int maxX = Math.max(0, screenW - s.lp.width);
                        int maxY = Math.max(0, screenH - s.lp.height);
                        if (s.lp.x < 0) s.lp.x = 0;
                        if (s.lp.y < 0) s.lp.y = 0;
                        if (s.lp.x > maxX) s.lp.x = maxX;
                        if (s.lp.y > maxY) s.lp.y = maxY;
                        try { wm.updateViewLayout(s.root, s.lp); } catch (Throwable ignored) {}
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (s.lp != null) {
                            camX = s.lp.x;
                            camY = s.lp.y;
                            sp.edit().putInt("camX", camX).putInt("camY", camY).apply();
                        }
                        return true;
                }
                return false;
            }
        });

        s.closeBtn = new TextView(ctx);
        s.closeBtn.setText("✕");
        s.closeBtn.setTextSize(20);
        s.closeBtn.setTextColor(Color.WHITE);
        s.closeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        s.closeBtn.setGravity(Gravity.CENTER);
        s.closeBtn.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(48), dp(48));
        clp.gravity = Gravity.TOP | Gravity.END;
        clp.topMargin = dp(8);
        clp.rightMargin = dp(8);
        s.closeBtn.setLayoutParams(clp);
        s.closeBtn.setOnClickListener(v -> dismiss(s.idx));
        s.closeBtn.setVisibility(View.GONE);
        s.root.addView(s.closeBtn);

        s.resizeBtn = new TextView(ctx);
        s.resizeBtn.setText("◢");
        s.resizeBtn.setTextSize(20);
        s.resizeBtn.setTextColor(Color.WHITE);
        s.resizeBtn.setGravity(Gravity.CENTER);
        s.resizeBtn.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(dp(48), dp(48));
        hlp.gravity = Gravity.BOTTOM | Gravity.END;
        s.resizeBtn.setLayoutParams(hlp);
        s.resizeBtn.setOnTouchListener(new View.OnTouchListener() {
            float lastX;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        lastX = e.getRawX();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (s.lp == null) return true;
                        int w = s.lp.width + (int) (e.getRawX() - lastX);
                        lastX = e.getRawX();
                        if (w < MIN_W) w = MIN_W;
                        if (w > MAX_W) w = MAX_W;
                        if (s.lp.x + w > screenW) w = screenW - s.lp.x;
                        s.lp.width = w;
                        s.lp.height = w * 9 / 16;
                        try { wm.updateViewLayout(s.root, s.lp); } catch (Throwable ignored) {}
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (s.lp != null) {
                            camW = s.lp.width;
                            camH = s.lp.height;
                            sp.edit().putInt("camW", camW).apply();
                        }
                        return true;
                }
                return false;
            }
        });
        s.resizeBtn.setVisibility(View.GONE);
        s.root.addView(s.resizeBtn);
    }

    private void addWindow(Side s) {
        if (s.added) return;
        ensure(s);
        try {
            // 隐藏窗口直接保持显示尺寸 camW×camH（alpha 极低），
            // 打灯 show/hide 只切 alpha，不再 resize SurfaceTexture，避免首帧重新等待
            s.lp = new WindowManager.LayoutParams(
                    HIDDEN_W, HIDDEN_H,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.OPAQUE);
            s.lp.gravity = Gravity.TOP | Gravity.LEFT;
            s.lp.x = camX;
            s.lp.y = camY;
            s.lp.alpha = HIDDEN_ALPHA;
            wm.addView(s.root, s.lp);
            s.added = true;
            ensureHealthCheck();
            Log.i(TAG, "camera window added side=" + s.idx);
        } catch (Throwable t) {
            Log.e(TAG, "addWindow side=" + s.idx, t);
        }
    }

    private void removeWindow(Side s) {
        final Q07RtspPlayer oldPlayer = s.player;
        final Surface oldSurface = s.surface;
        s.player = null;
        s.surface = null;
        s.surfaceReady = false;
        new Thread(() -> {
            try { if (oldPlayer != null) oldPlayer.stop(); } catch (Throwable ignored) {}
            try { if (oldSurface != null) oldSurface.release(); } catch (Throwable ignored) {}
        }, "q07-cam-stop").start();
        try {
            if (s.added && s.root != null) wm.removeView(s.root);
        } catch (Throwable ignored) {}
        s.added = false;
        s.visible = false;
        s.renderedFrames = 0;
        s.lastStartAt = 0;
        s.starting = false;
        s.pendingShow = false;
        s.root = null;
        s.texture = null;
        s.closeBtn = null;
        s.resizeBtn = null;
        s.lp = null;
        s.captureActive = false;
    }

    private void startPlayer(final Side s) {
        startPlayer(s, false);
    }

    private void startPlayer(final Side s, boolean force) {
        if (!s.surfaceReady) return;
        final Surface surf = s.surface;
        if (surf == null) return;
        if (s.starting) return;
        if (!force && s.player != null) return;
        s.starting = true;
        s.lastStartAt = System.currentTimeMillis();
        final Q07RtspPlayer old = s.player;
        if (old != null) s.player = null;
        new Thread(() -> {
            try {
                if (old != null) {
                    try { old.stop(); } catch (Throwable ignored) {}
                }
                if (!s.added || !s.surfaceReady || s.surface != surf) return;
                Q07RtspPlayer p = new Q07RtspPlayer(ctx, urlOf(s.idx));
                s.player = p;
                // 隐藏预连不画帧：只解码/保活，省掉 TextureView 合成、RenderThread 和 HWC 刷新；
                // 打灯/抓帧时再打开，下一帧（~33ms）就会出画。
                p.setRender(needRender(s));
                // 隐藏预连只保留约 2fps 抽帧（30/15）作为“已有画面”保活；
                // 真正打灯显示/抓帧时再全速渲染并等一张新的全分辨率首帧。
                p.setHiddenPreviewEvery(15);
                p.start(surf);
                if (!p.isPlaying() || s.player != p || s.surface != surf) {
                    Log.w(TAG, "camera start failed side=" + s.idx);
                    try { p.stop(); } catch (Throwable ignored) {}
                    if (s.player == p) s.player = null;
                } else {
                    Log.i(TAG, "camera start side=" + s.idx);
                }
            } catch (Throwable t) {
                Log.e(TAG, "startPlayer side=" + s.idx, t);
                if (s.player != null && !s.player.isPlaying()) s.player = null;
            } finally {
                s.starting = false;
            }
        }, "q07-cam-start").start();
    }

    private void ensureHealthCheck() {
        if (healthScheduled) return;
        healthScheduled = true;
        h.postDelayed(this::healthTick, 1000L);
    }

    private void healthTick() {
        healthScheduled = false;
        try {
            long now = System.currentTimeMillis();
            checkSideHealth(left, now);
            checkSideHealth(right, now);
            if (left.added || right.added) {
                healthScheduled = true;
                h.postDelayed(this::healthTick, 1000L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "healthTick: " + t);
        }
    }

    private void checkSideHealth(Side s, long now) {
        if (!s.added || !s.surfaceReady || s.starting) return;
        if (s.player == null) {
            if (now - s.lastStartAt > 1200) {
                Log.i(TAG, "camera retry start side=" + s.idx);
                startPlayer(s, true);
            }
            return;
        }
        Q07RtspPlayer p = s.player;
        if (!p.isPlaying()) {
            if (now - s.lastStartAt > 2000) {
                Log.w(TAG, "camera player stopped side=" + s.idx + " -> restart");
                startPlayer(s, true);
            }
            return;
        }
        long lr = p.lastRecv();
        long silent = lr > 0 ? now - lr : now - s.lastStartAt;
        if (silent > 8000 && now - s.lastStartAt > 4000) {
            Log.w(TAG, "camera stream stale side=" + s.idx + " silentMs=" + silent + " -> restart");
            startPlayer(s, true);
        }
    }

    // ---------------------------------------------------------------- 显示 / 隐藏

    private boolean needRender(Side s) {
        return s.visible || s.pendingShow || s.captureActive;
    }

    private void syncRender(Side s) {
        Q07RtspPlayer p = s.player;
        if (p != null) {
            try { p.setRender(needRender(s)); } catch (Throwable ignored) {}
        }
    }

    private void applyHidden(Side s) {
        if (s.lp == null || s.root == null) return;
        s.visible = false;
        s.pendingShow = false;
        s.renderedFrames = 0;
        try {
            s.lp.width = HIDDEN_W;
            s.lp.height = HIDDEN_H;
            s.lp.x = camX;
            s.lp.y = camY;
            s.lp.alpha = HIDDEN_ALPHA;
            s.lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (s.closeBtn != null) s.closeBtn.setVisibility(View.GONE);
            if (s.resizeBtn != null) s.resizeBtn.setVisibility(View.GONE);
            if (s.added) wm.updateViewLayout(s.root, s.lp);
        } catch (Throwable t) {
            Log.e(TAG, "applyHidden side=" + s.idx, t);
        }
        syncRender(s);
    }

    /** 准备显示：先以全尺寸+极低 alpha 隐藏着等第一帧，保证显形时就是全分辨率画面。 */
    private void prepareFullHidden(Side s) {
        if (s.lp == null || s.root == null) return;
        s.visible = false;
        s.pendingShow = false;
        s.renderedFrames = 0;
        try {
            s.lp.width = camW;
            s.lp.height = camH;
            s.lp.x = camX;
            s.lp.y = camY;
            s.lp.alpha = HIDDEN_ALPHA;
            s.lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (s.closeBtn != null) s.closeBtn.setVisibility(View.GONE);
            if (s.resizeBtn != null) s.resizeBtn.setVisibility(View.GONE);
            if (s.added) wm.updateViewLayout(s.root, s.lp);
        } catch (Throwable t) {
            Log.e(TAG, "prepareFullHidden side=" + s.idx, t);
        }
    }

    private void applyShown(Side s) {
        if (s.lp == null || s.root == null) return;
        clampPos();
        s.visible = true;
        s.pendingShow = false;
        try {
            s.lp.width = camW;
            s.lp.height = camH;
            s.lp.x = camX;
            s.lp.y = camY;
            s.lp.alpha = 1f;
            s.lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (s.closeBtn != null) s.closeBtn.setVisibility(View.VISIBLE);
            if (s.resizeBtn != null) s.resizeBtn.setVisibility(View.VISIBLE);
            if (s.added) wm.updateViewLayout(s.root, s.lp);
            applyMirror(s);
            Log.i(TAG, "camera shown side=" + s.idx + " " + camW + "x" + camH + " at " + camX + "," + camY);
        } catch (Throwable t) {
            Log.e(TAG, "applyShown side=" + s.idx, t);
        }
        syncRender(s);
    }

    private void ensureSideStart(Side s) {
        addWindow(s);
        Q07RtspPlayer p = s.player;
        boolean dead = p == null || !p.isPlaying();
        boolean stale = false;
        if (p != null && p.isPlaying()) {
            long lr = p.lastRecv();
            if (lr > 0 && System.currentTimeMillis() - lr > 4000) stale = true;
        }
        if (dead || stale) {
            if (s.renderedFrames > 0 && p != null) {
                s.renderedFrames = 0;
            }
            startPlayer(s, true);
        }
    }

    /** 预连 mask：SIDE_LEFT|SIDE_RIGHT。任何线程可调用。 */
    public void preconnect(final int mask) {
        preconnectMask = mask;
        h.post(() -> {
            if ((mask & SIDE_LEFT) != 0) ensureSideStart(left); else if (left.added) removeWindow(left);
            if ((mask & SIDE_RIGHT) != 0) ensureSideStart(right); else if (right.added) removeWindow(right);
            if ((mask & SIDE_LEFT) != 0 && !left.visible) applyHidden(left);
            if ((mask & SIDE_RIGHT) != 0 && !right.visible) applyHidden(right);
            Log.i(TAG, "preconnect mask=" + mask);
        });
    }

    /** 显示某一侧（会隐藏另一侧）。任何线程可调用。 */
    public void show(final int side) {
        h.post(() -> showUi(side));
    }

    private void showUi(int side) {
        if (side == 0) { hideUi(); return; }
        dismissed = false;
        Side s = side(side);
        Side o = side(side == SIDE_LEFT ? SIDE_RIGHT : SIDE_LEFT);
        ensureSideStart(s);
        if (o.added) applyHidden(o);
        if (s.pendingShow) return;   // 已在等首帧
        if (s.player == null || !s.player.isPlaying()) {
            s.renderedFrames = 0;
        }
        if (s.visible) {
            applyShown(s);
        } else {
            // 隐藏预连只做低频抽帧：先按全尺寸极低 alpha 隐藏，打开全速解码输出，
            // 等 TextureView 收到一张新的全分辨率首帧再显形，保证不黑屏/不闪旧图。
            prepareFullHidden(s);
            s.pendingShow = true;
            syncRender(s);
            Log.i(TAG, "camera waiting first frame side=" + side);
        }
    }

    /** 隐藏两侧（保留预连）。任何线程可调用。 */
    public void hide() {
        h.post(this::hideUi);
    }

    private void hideUi() {
        left.captureActive = false;
        right.captureActive = false;
        if (left.added) applyHidden(left);
        if (right.added) applyHidden(right);
    }

    /** 用户点 ✕：本转向灯周期内不再自动弹出。 */
    public void dismiss(final int side) {
        h.post(() -> {
            dismissed = true;
            Log.i(TAG, "camera dismissed side=" + side);
            hideUi();
        });
    }

    public void clearDismiss() { dismissed = false; }

    public boolean isDismissed() { return dismissed; }

    public long frames() {
        long a = left.player == null ? -1 : left.player.frames();
        long b = right.player == null ? -1 : right.player.frames();
        return Math.max(a, b);
    }

    public int activeSide() {
        if (left.visible) return SIDE_LEFT;
        if (right.visible) return SIDE_RIGHT;
        return 0;
    }

    // ---------------------------------------------------------------- HUD 抓帧复用

    /**
     * HUD 推画面时复用这一侧的隐藏 TextureView：
     * 确保窗口/解码器存在，并把隐藏窗口临时放大到 w×h（提高 getBitmap 抓到的有效分辨率）。
     */
    /** Prewarm a side for HUD composite without showing it: start player and wait for rendered frame. */
    public void warmCapture(final int sideIdx) {
        h.post(() -> {
            try {
                Side s = side(sideIdx);
                s.captureActive = true;
                ensureSideStart(s);
                if (!s.visible) applyHidden(s);
                syncRender(s);
            } catch (Throwable t) {
                Log.e(TAG, "warmCapture", t);
            }
        });
    }

    public void captureBoost(final int sideIdx, final int w, final int hh) {
        h.post(() -> {
            try {
                Side s = side(sideIdx);
                s.captureActive = true;
                if (s.root == null || !s.added) addWindow(s);
                if (s.player == null && s.surfaceReady) startPlayer(s);
                if (s.added && !s.visible && s.lp != null) {
                    // 抓帧需要足够分辨率，临时放大隐藏窗口；captureRelease 再缩回 64×36
                    int bw = Math.max(64, Math.min(1920, w));
                    int bh = Math.max(64, Math.min(1200, hh));
                    s.lp.width = bw;
                    s.lp.height = bh;
                    s.lp.x = camX;
                    s.lp.y = camY;
                    s.lp.alpha = HIDDEN_ALPHA;
                    if (s.root != null) wm.updateViewLayout(s.root, s.lp);
                    s.renderedFrames = 0;   // 等一张新分辨率下的帧再抓
                }
                syncRender(s);
                Log.i(TAG, "captureBoost side=" + sideIdx + " " + w + "x" + hh);
            } catch (Throwable t) {
                Log.e(TAG, "captureBoost", t);
            }
        });
    }

    /** HUD 推画面结束：隐藏窗口恢复成 64×36 小尺寸并停止绘制。 */
    public void captureRelease(final int sideIdx) {
        h.post(() -> {
            Side s = side(sideIdx);
            s.captureActive = false;
            if ((preconnectMask & sideIdx) == 0) {
                if (s.added) removeWindow(s);
                Log.i(TAG, "captureRelease side=" + sideIdx + " released");
                return;
            }
            if (s.added && !s.visible) {
                applyHidden(s);
                Log.i(TAG, "captureRelease side=" + sideIdx);
            } else {
                syncRender(s);
            }
        });
    }

    /** 该侧 TextureView 是否已经真正渲染过至少一帧（不是刚创建时的空黑层）。 */
    public boolean hasRenderedFrame(int sideIdx) {
        return side(sideIdx).renderedFrames > 0;
    }

    /** 取该侧 TextureView（须在主线程调用）。 */
    public TextureView textureOf(int sideIdx) {
        return side(sideIdx).texture;
    }

    public void release() {
        h.post(() -> {
            removeWindow(left);
            removeWindow(right);
        });
    }
}
