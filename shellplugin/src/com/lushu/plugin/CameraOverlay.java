package com.lushu.plugin;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 侧摄像头窗口：预连（移到屏幕外）、打灯显示、可拖动、可缩放、可关闭。
 *
 * 所有窗口/View 操作都投递到主线程执行（转向灯回调在数据线程里），
 * 坐标统一用 gravity=TOP|LEFT 的绝对像素，拖动按增量累加，不会跳。
 */
public class CameraOverlay {

    private static final String TAG = "Q07Plugin";
    public static final int SIDE_LEFT = 1;
    public static final int SIDE_RIGHT = 2;

    private static final String URL_LEFT = "rtsp://172.16.6.26:8888/lt";
    private static final String URL_RIGHT = "rtsp://172.16.6.26:8888/rt";

    private static final int HIDDEN_W = 64;
    private static final int HIDDEN_H = 36;
    private static final int MIN_W = 640;
    private static final int MAX_W = 2200;

    private final Context ctx;
    private final WindowManager wm;
    private final SharedPreferences sp;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final int screenW, screenH;

    private FrameLayout root;
    private SurfaceView surface;
    private volatile Q07RtspPlayer player;
    private WindowManager.LayoutParams lp;
    private boolean added;
    private int currentSide;
    private boolean surfaceReady;
    private boolean visible;
    private boolean mirror = true;

    private int shownW, shownH, posX, posY;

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

        int defW = (int) (screenW * 0.52f);
        if (defW < 960) defW = 960;
        shownW = sp.getInt("camW", defW);
        if (shownW < MIN_W || shownW > MAX_W) shownW = defW;
        shownH = shownW * 9 / 16;
        posX = sp.getInt("camX", screenW - shownW - 40);
        posY = sp.getInt("camY", 40);
        clampPos();
        Log.i(TAG, "camera size=" + shownW + "x" + shownH + " at " + posX + "," + posY);
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }

    private void clampPos() {
        if (posX < 0) posX = 0;
        if (posY < 0) posY = 0;
        int maxX = Math.max(0, screenW - shownW);
        int maxY = Math.max(0, screenH - shownH);
        if (posX > maxX) posX = maxX;
        if (posY > maxY) posY = maxY;
    }

    public void setMirror(final boolean on) {
        mirror = on;
        h.post(() -> { if (surface != null) surface.setScaleX(on ? -1f : 1f); });
    }

    private void ensureViews() {
        if (root != null) return;
        root = new FrameLayout(ctx);
        root.setBackgroundColor(0xFF000000);

        surface = new SurfaceView(ctx);
        surface.setScaleX(mirror ? -1f : 1f);
        root.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {
                surfaceReady = true;
                if (currentSide != 0) startPlayer(currentSide);
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}
            @Override public void surfaceDestroyed(SurfaceHolder h) { surfaceReady = false; }
        });

        // 拖动画面 → 移动窗口（增量式，绝对坐标）
        surface.setOnTouchListener(new View.OnTouchListener() {
            float lastX, lastY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        lastX = e.getRawX();
                        lastY = e.getRawY();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (lp == null) return true;
                        int dx = (int) (e.getRawX() - lastX);
                        int dy = (int) (e.getRawY() - lastY);
                        lastX = e.getRawX();
                        lastY = e.getRawY();
                        lp.x += dx;
                        lp.y += dy;
                        int maxX = Math.max(0, screenW - lp.width);
                        int maxY = Math.max(0, screenH - lp.height);
                        if (lp.x < 0) lp.x = 0;
                        if (lp.y < 0) lp.y = 0;
                        if (lp.x > maxX) lp.x = maxX;
                        if (lp.y > maxY) lp.y = maxY;
                        try { wm.updateViewLayout(root, lp); } catch (Throwable ignored) {}
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (lp != null) {
                            posX = lp.x;
                            posY = lp.y;
                            sp.edit().putInt("camX", posX).putInt("camY", posY).apply();
                        }
                        return true;
                }
                return false;
            }
        });

        // 关闭
        TextView close = new TextView(ctx);
        close.setText("✕");
        close.setTextSize(20);
        close.setTextColor(Color.WHITE);
        close.setTypeface(Typeface.DEFAULT_BOLD);
        close.setGravity(Gravity.CENTER);
        close.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(48), dp(48));
        clp.gravity = Gravity.TOP | Gravity.END;
        clp.topMargin = dp(8);
        clp.rightMargin = dp(8);
        close.setLayoutParams(clp);
        close.setOnClickListener(v -> hide());
        root.addView(close);

        // 缩放（右下角）
        TextView handle = new TextView(ctx);
        handle.setText("◢");
        handle.setTextSize(20);
        handle.setTextColor(Color.WHITE);
        handle.setGravity(Gravity.CENTER);
        handle.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(dp(48), dp(48));
        hlp.gravity = Gravity.BOTTOM | Gravity.END;
        handle.setLayoutParams(hlp);
        handle.setOnTouchListener(new View.OnTouchListener() {
            float lastX;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        lastX = e.getRawX();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        if (lp == null) return true;
                        int dx = (int) (e.getRawX() - lastX);
                        lastX = e.getRawX();
                        int w = lp.width + dx;
                        if (w < MIN_W) w = MIN_W;
                        if (w > MAX_W) w = MAX_W;
                        if (lp.x + w > screenW) w = screenW - lp.x;
                        lp.width = w;
                        lp.height = w * 9 / 16;
                        try { wm.updateViewLayout(root, lp); } catch (Throwable ignored) {}
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (lp != null) {
                            shownW = lp.width;
                            shownH = lp.height;
                            sp.edit().putInt("camW", shownW).apply();
                        }
                        return true;
                }
                return false;
            }
        });
        root.addView(handle);
    }

    private void addWindow() {
        if (added) return;
        try {
            if (root == null) return;
            lp = new WindowManager.LayoutParams(
                    HIDDEN_W, HIDDEN_H,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.x = -1000;
            lp.y = -1000;
            root.setAlpha(1f);
            wm.addView(root, lp);
            added = true;
            Log.i(TAG, "camera window added");
        } catch (Throwable t) {
            Log.e(TAG, "addWindow", t);
        }
    }

    private void startPlayer(final int side) {
        if (!surfaceReady) return;
        new Thread(() -> {
            try {
                if (player != null) {
                    try { player.stop(); } catch (Throwable ignored) {}
                    player = null;
                }
                String url = side == SIDE_LEFT ? URL_LEFT : URL_RIGHT;
                Q07RtspPlayer p = new Q07RtspPlayer(ctx, url);
                player = p;
                p.start(surface.getHolder().getSurface());
                Log.i(TAG, "camera start side=" + side);
            } catch (Throwable t) {
                Log.e(TAG, "startPlayer", t);
            }
        }, "q07-cam-start").start();
    }

    /** 预连：窗口藏在屏幕外，Surface 一直活着。任何线程可调用。 */
    public void preconnect(final int side) {
        h.post(() -> preconnectUi(side));
    }

    private void preconnectUi(int side) {
        if (side == 0) { hideUi(); return; }
        ensureViews();
        addWindow();
        if (currentSide != side) { currentSide = side; startPlayer(side); }
        if (!visible) applyHidden();
        Log.i(TAG, "preconnect side=" + side + " visible=" + visible);
    }

    private void applyHidden() {
        if (lp == null || root == null) return;
        visible = false;
        try {
            // SurfaceView 不受 View alpha 影响，只能移出屏幕外才真正看不见
            lp.width = HIDDEN_W;
            lp.height = HIDDEN_H;
            lp.x = -1000;
            lp.y = -1000;
            root.setAlpha(1f);
            if (added) wm.updateViewLayout(root, lp);
            Log.i(TAG, "camera hidden");
        } catch (Throwable t) {
            Log.e(TAG, "applyHidden", t);
        }
    }

    private void applyShown() {
        if (lp == null || root == null) return;
        visible = true;
        clampPos();
        try {
            lp.width = shownW;
            lp.height = shownH;
            lp.x = posX;
            lp.y = posY;
            root.setAlpha(1f);
            if (added) wm.updateViewLayout(root, lp);
            Log.i(TAG, "camera shown " + shownW + "x" + shownH + " at " + posX + "," + posY);
        } catch (Throwable t) {
            Log.e(TAG, "applyShown", t);
        }
    }

    /** 显示摄像头窗口。任何线程可调用。 */
    public void show(final int side) {
        Log.i(TAG, "show request side=" + side);
        h.post(() -> showUi(side));
    }

    private void showUi(int side) {
        if (side == 0) { hideUi(); return; }
        ensureViews();
        addWindow();
        if (currentSide != side) { currentSide = side; startPlayer(side); }
        applyShown();
    }

    /** 隐藏摄像头窗口（保留预连）。任何线程可调用。 */
    public void hide() {
        h.post(this::hideUi);
    }

    private void hideUi() {
        if (!added) { currentSide = 0; return; }
        if (visible) applyHidden();
    }

    public long frames() { Q07RtspPlayer p = player; return p == null ? -1 : p.frames(); }

    public boolean isPlaying() { Q07RtspPlayer p = player; return p != null && p.isPlaying(); }

    public void release() {
        h.post(() -> {
            try { if (player != null) player.stop(); } catch (Throwable ignored) {}
            player = null;
            try { if (added && root != null) wm.removeView(root); } catch (Throwable ignored) {}
            added = false;
            visible = false;
            root = null;
            surface = null;
        });
    }
}
