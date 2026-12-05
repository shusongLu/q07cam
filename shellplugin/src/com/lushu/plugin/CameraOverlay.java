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
 * 侧摄像头窗口：预连（透明隐藏）、打灯显示、可拖动、可缩放、可关闭。
 *
 * 用 TextureView 而不是 SurfaceView：SurfaceView 是系统合成层，View 的 alpha/scale
 * 都不生效，既藏不住也镜像不了；TextureView 是应用侧合成，setTransform 即可翻转。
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

    /**
     * 预连隐藏：留在原位、alpha 0.004 + 64×36。
     * TextureView 在窗口完全移出屏幕时会停止绘制，解码器会被队列堵住，
     * 所以不能像 SurfaceView 那样移到屏幕外。
     */
    private static final float HIDDEN_ALPHA = 0.004f;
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
    private TextureView texture;
    private TextView closeBtn, resizeBtn;
    private Surface renderSurface;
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

    /** 镜像：以视图中心翻转。TextureView 是应用侧合成，矩阵一定生效。 */
    private void applyMirror() {
        if (texture == null) return;
        int w = texture.getWidth(), hh = texture.getHeight();
        if (!mirror || w <= 0 || hh <= 0) {
            texture.setTransform(null);
            return;
        }
        Matrix m = new Matrix();
        m.setScale(-1f, 1f, w / 2f, hh / 2f);
        texture.setTransform(m);
        Log.i(TAG, "mirror applied w=" + w + " h=" + hh);
    }

    public void setMirror(final boolean on) {
        mirror = on;
        h.post(() -> { applyMirror(); Log.i(TAG, "mirror=" + on); });
    }

    private void ensureViews() {
        if (root != null) return;
        root = new FrameLayout(ctx);
        root.setBackgroundColor(0xFF000000);

        texture = new TextureView(ctx);
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int hh) {
                renderSurface = new Surface(st);
                surfaceReady = true;
                applyMirror();
                Log.i(TAG, "texture available " + w + "x" + hh);
                if (currentSide != 0) startPlayer(currentSide);
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int hh) {
                applyMirror();
            }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                surfaceReady = false;
                final Surface old = renderSurface;
                renderSurface = null;
                new Thread(() -> {
                    try { if (player != null) player.stop(); } catch (Throwable ignored) {}
                    player = null;
                    try { if (old != null) old.release(); } catch (Throwable ignored) {}
                }, "q07-cam-stop").start();
                return true;
            }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
        });
        root.addView(texture, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 拖动画面 → 移动窗口（增量式，绝对坐标）
        texture.setOnTouchListener(new View.OnTouchListener() {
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
        closeBtn = new TextView(ctx);
        closeBtn.setText("✕");
        closeBtn.setTextSize(20);
        closeBtn.setTextColor(Color.WHITE);
        closeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(dp(48), dp(48));
        clp.gravity = Gravity.TOP | Gravity.END;
        clp.topMargin = dp(8);
        clp.rightMargin = dp(8);
        closeBtn.setLayoutParams(clp);
        closeBtn.setOnClickListener(v -> hide());
        closeBtn.setVisibility(View.GONE);
        root.addView(closeBtn);

        // 缩放（右下角）
        resizeBtn = new TextView(ctx);
        resizeBtn.setText("◢");
        resizeBtn.setTextSize(20);
        resizeBtn.setTextColor(Color.WHITE);
        resizeBtn.setGravity(Gravity.CENTER);
        resizeBtn.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(dp(48), dp(48));
        hlp.gravity = Gravity.BOTTOM | Gravity.END;
        resizeBtn.setLayoutParams(hlp);
        resizeBtn.setOnTouchListener(new View.OnTouchListener() {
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
        resizeBtn.setVisibility(View.GONE);
        root.addView(resizeBtn);
    }

    private void addWindow() {
        if (added) return;
        try {
            if (root == null) return;
            lp = new WindowManager.LayoutParams(
                    HIDDEN_W, HIDDEN_H,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.OPAQUE);
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.x = posX;
            lp.y = posY;
            lp.alpha = HIDDEN_ALPHA;
            wm.addView(root, lp);
            added = true;
            Log.i(TAG, "camera window added (hidden)");
        } catch (Throwable t) {
            Log.e(TAG, "addWindow", t);
        }
    }

    private void startPlayer(final int side) {
        if (!surfaceReady) return;
        final Surface s = renderSurface;
        if (s == null) return;
        new Thread(() -> {
            try {
                if (player != null) {
                    try { player.stop(); } catch (Throwable ignored) {}
                    player = null;
                }
                String url = side == SIDE_LEFT ? URL_LEFT : URL_RIGHT;
                Q07RtspPlayer p = new Q07RtspPlayer(ctx, url);
                player = p;
                p.start(s);
                Log.i(TAG, "camera start side=" + side);
            } catch (Throwable t) {
                Log.e(TAG, "startPlayer", t);
            }
        }, "q07-cam-start").start();
    }

    /** 预连：窗口留在原位、近全透明，SurfaceTexture 一直有人取帧。任何线程可调用。 */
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
            lp.width = HIDDEN_W;
            lp.height = HIDDEN_H;
            lp.x = posX;
            lp.y = posY;
            lp.alpha = HIDDEN_ALPHA;
            // 隐藏时是 64x36 的小窗，必须 NOT_TOUCHABLE，否则会吞掉下面的点击
            lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (closeBtn != null) closeBtn.setVisibility(View.GONE);
            if (resizeBtn != null) resizeBtn.setVisibility(View.GONE);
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
            lp.alpha = 1f;
            lp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (closeBtn != null) closeBtn.setVisibility(View.VISIBLE);
            if (resizeBtn != null) resizeBtn.setVisibility(View.VISIBLE);
            if (added) wm.updateViewLayout(root, lp);
            applyMirror();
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
            try { if (renderSurface != null) renderSurface.release(); } catch (Throwable ignored) {}
            renderSurface = null;
            added = false;
            visible = false;
            root = null;
            texture = null;
            closeBtn = null;
            resizeBtn = null;
        });
    }
}
