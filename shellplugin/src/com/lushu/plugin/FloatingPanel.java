package com.lushu.plugin;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 悬浮数据面板：车速/挡位/电量，左上角常驻，不接收触摸。
 */
public class FloatingPanel {

    private static final String TAG = "Q07Plugin";

    private final Context ctx;
    private final WindowManager wm;

    private LinearLayout root;
    private TextView tvSpeed, tvGear, tvSoc;
    private boolean added;
    private float alpha = 0.8f;

    public FloatingPanel(Context ctx) {
        this.ctx = ctx;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }

    public void setAlpha(float a) {
        alpha = a;
        if (root != null) root.setAlpha(a);
    }

    public void show() {
        if (added) {
            if (root != null) root.setVisibility(View.VISIBLE);
            return;
        }
        try {
            root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setBackgroundColor(0xCC0B0F14);
            root.setPadding(dp(16), dp(10), dp(16), dp(10));
            root.setAlpha(alpha);

            tvSpeed = new TextView(ctx);
            tvSpeed.setText("0 km/h");
            tvSpeed.setTextSize(26);
            tvSpeed.setTextColor(Color.WHITE);
            tvSpeed.setTypeface(Typeface.DEFAULT_BOLD);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            tvGear = new TextView(ctx);
            tvGear.setText("P");
            tvGear.setTextSize(22);
            tvGear.setTextColor(0xFF4DA3FF);
            tvSoc = new TextView(ctx);
            tvSoc.setText("  电量 --");
            tvSoc.setTextSize(18);
            tvSoc.setTextColor(0xFFB8C2D0);

            root.addView(tvSpeed);
            row.addView(tvGear);
            row.addView(tvSoc);
            root.addView(row);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 40;
            lp.y = 120;
            wm.addView(root, lp);
            added = true;
            Log.i(TAG, "panel shown");
        } catch (Throwable t) {
            Log.e(TAG, "panel show", t);
        }
    }

    public void hide() {
        try {
            if (added && root != null) wm.removeView(root);
        } catch (Throwable ignored) {
        }
        added = false;
        root = null;
    }

    public void update(int speed, int gear, int soc) {
        if (root == null) return;
        tvSpeed.setText(speed + " km/h");
        tvGear.setText(gearText(gear));
        tvSoc.setText("  电量 " + soc + "%");
    }

    private static String gearText(int g) {
        switch (g) {
            case 1: return "P";
            case 2: return "R";
            case 3: return "N";
            case 4: return "D";
            default: return "--";
        }
    }

    public void release() {
        hide();
    }
}
