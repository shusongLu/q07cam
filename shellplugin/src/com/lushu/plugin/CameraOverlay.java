package com.lushu.plugin;

import android.content.Context;
import android.graphics.PixelFormat;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * 侧摄像头窗口。
 *
 * 预连方式与 carapp 一致：窗口常驻但 **alpha=0.004 + 64x36**（肉眼不可见），
 * Surface 一直存活 → 解码器持续出帧；打灯时把窗口放大、透明度拉回 1，秒出画面。
 */
public class CameraOverlay {

    private static final String TAG = "Q07Plugin";
    public static final int SIDE_LEFT = 1;
    public static final int SIDE_RIGHT = 2;

    private static final String URL_LEFT = "rtsp://172.16.6.26:8888/lt";
    private static final String URL_RIGHT = "rtsp://172.16.6.26:8888/rt";

    private static final float HIDDEN_ALPHA = 0.004f;
    private static final int HIDDEN_W = 64;
    private static final int HIDDEN_H = 36;
    private static final int SHOWN_W = 960;
    private static final int SHOWN_H = 540;

    private final Context ctx;
    private final WindowManager wm;

    private FrameLayout root;
    private SurfaceView surface;
    private Q07RtspPlayer player;
    private WindowManager.LayoutParams lp;
    private boolean added;
    private int currentSide;
    private boolean surfaceReady;
    private boolean visible;
    private boolean mirror = true;

    public CameraOverlay(Context ctx) {
        this.ctx = ctx;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    public void setMirror(boolean on) {
        mirror = on;
        if (surface != null) surface.setScaleX(on ? -1f : 1f);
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
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                surfaceReady = true;
                if (currentSide != 0) startPlayer(currentSide);
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceReady = false;
            }
        });
    }

    private void addWindow() {
        if (added) return;
        try {
            lp = new WindowManager.LayoutParams(
                    HIDDEN_W, HIDDEN_H,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.END;
            lp.x = 40;
            lp.y = 40;
            root.setAlpha(HIDDEN_ALPHA);
            wm.addView(root, lp);
            added = true;
            Log.i(TAG, "camera window added (hidden)");
        } catch (Throwable t) {
            Log.e(TAG, "addWindow", t);
        }
    }

    private void startPlayer(final int side) {
        if (!surfaceReady) return;
        new Thread(() -> {
            try {
                if (player != null) {
                    try {
                        player.stop();
                    } catch (Throwable ignored) {
                    }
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

    /** 预连：建窗口但保持透明隐藏，持续收流。 */
    public void preconnect(int side) {
        if (side == 0) {
            hide();
            return;
        }
        ensureViews();
        addWindow();
        if (currentSide != side) {
            currentSide = side;
            startPlayer(side);
        }
        if (!visible) applyHidden();
    }

    private void applyHidden() {
        if (lp == null) return;
        visible = false;
        try {
            lp.width = HIDDEN_W;
            lp.height = HIDDEN_H;
            root.setAlpha(HIDDEN_ALPHA);
            if (added) wm.updateViewLayout(root, lp);
        } catch (Throwable ignored) {
        }
    }

    private void applyShown() {
        if (lp == null) return;
        visible = true;
        try {
            lp.width = SHOWN_W;
            lp.height = SHOWN_H;
            root.setAlpha(1f);
            if (added) wm.updateViewLayout(root, lp);
        } catch (Throwable ignored) {
        }
    }

    public void show(int side) {
        if (side == 0) {
            hide();
            return;
        }
        ensureViews();
        addWindow();
        if (currentSide != side) {
            currentSide = side;
            startPlayer(side);
        }
        applyShown();
    }

    public void hide() {
        if (!added) {
            currentSide = 0;
            return;
        }
        applyHidden();
    }

    public long frames() {
        return player == null ? -1 : player.frames();
    }

    public boolean isPlaying() {
        return player != null && player.isPlaying();
    }

    public void release() {
        try {
            if (player != null) player.stop();
        } catch (Throwable ignored) {
        }
        player = null;
        try {
            if (added && root != null) wm.removeView(root);
        } catch (Throwable ignored) {
        }
        added = false;
        root = null;
        surface = null;
    }
}
