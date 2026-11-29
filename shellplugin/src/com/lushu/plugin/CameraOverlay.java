package com.lushu.plugin;

import android.content.Context;
import android.graphics.PixelFormat;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * 打灯弹窗：全屏覆盖层里放一个 SurfaceView，直接接 RTSP 播放器。
 *
 * 只在打灯时出现，镜像显示，离开时隐藏（播放器保活，下次秒开）。
 */
public class CameraOverlay {

    private static final String TAG = "Q07Plugin";
    public static final int SIDE_LEFT = 1;
    public static final int SIDE_RIGHT = 2;

    private static final String URL_LEFT = "rtsp://172.16.6.26:8888/lt";
    private static final String URL_RIGHT = "rtsp://172.16.6.26:8888/rt";

    private final Context ctx;
    private final WindowManager wm;

    private FrameLayout root;
    private SurfaceView surface;
    private Q07RtspPlayer player;
    private boolean added;
    private int currentSide;
    private boolean surfaceReady;

    public CameraOverlay(Context ctx) {
        this.ctx = ctx;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    private void ensureViews() {
        if (root != null) return;
        root = new FrameLayout(ctx);
        root.setBackgroundColor(0xFF000000);

        surface = new SurfaceView(ctx);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        root.addView(surface, lp);
        // 镜像
        surface.setScaleX(-1f);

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

    private void startPlayer(final int side) {
        if (!surfaceReady) return;
        // RTSP 握手是网络操作，必须离开主线程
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

    public void show(int side) {
        if (side == 0) {
            hide();
            return;
        }
        ensureViews();
        if (!added) {
            try {
                WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                        960, 540,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.END;
            p.x = 40;
            p.y = 40;
            wm.addView(root, p);
            added = true;
            root.setVisibility(View.VISIBLE);
            Log.i(TAG, "camera overlay added");
            } catch (Throwable t) {
                Log.e(TAG, "add overlay failed", t);
                return;
            }
        }
        root.setVisibility(View.VISIBLE);
        root.bringToFront();
        if (currentSide != side) {
            currentSide = side;
            startPlayer(side);
        }
    }

    public void hide() {
        if (!added) {
            currentSide = 0;
            return;
        }
        root.setVisibility(View.GONE);
        currentSide = 0;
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
