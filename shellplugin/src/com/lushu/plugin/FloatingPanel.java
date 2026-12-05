package com.lushu.plugin;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 悬浮数据面板（与 carapp 同款）：
 *  - 6 行数据，第一行大号功率/充放电状态；
 *  - 可拖动（编辑模式下），位置持久化；
 *  - 可同时投到副驾屏（aux）。
 */
public class FloatingPanel {

    private static final String TAG = "Q07Plugin";

    /** carapp 的默认布局（2560×1600 屏）。 */
    public static final int DEF_X = 470, DEF_Y = 170, DEF_W = 1040, DEF_H = 560;

    private final Context ctx;
    private final SharedPreferences sp;
    private WindowManager wm;

    private LinearLayout root;
    private TextView[] lines;
    private WindowManager.LayoutParams lp;
    private boolean added;
    private boolean editMode;
    private float alpha = 0.9f;

    private LinearLayout auxRoot;
    private TextView[] auxLines;
    private WindowManager auxWm;

    private int panelX, panelY, panelW, panelH;

    public FloatingPanel(Context ctx, SharedPreferences sp) {
        this.ctx = ctx;
        this.sp = sp;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        reloadLayout();
    }

    public void reloadLayout() {
        int screenW = 2560;
        try {
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            screenW = dm.widthPixels;
        } catch (Throwable ignored) {
        }
        panelW = sp.getInt("panelW", Math.min(DEF_W, screenW));
        panelH = sp.getInt("panelH", DEF_H);
        panelX = sp.getInt("panelX", DEF_X);
        panelY = sp.getInt("panelY", DEF_Y);
        alpha = sp.getInt("alpha", 90) / 100f;
    }

    private int dp(float v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable border(int fill, int stroke, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        if (stroke != 0) d.setStroke(dp(2), stroke);
        d.setCornerRadius(dp(radius));
        return d;
    }

    /** 建 6 行文本，字号按面板高度算（和 carapp 一样）。 */
    private LinearLayout buildBox(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(0xE60A0E12);
        box.setPadding(dp(44), dp(26), dp(44), dp(26));

        float base = Math.max(10f, Math.min(40f, panelH / 19f));
        float[] sizes = {base * 2.6f, base * 0.8f, base, base, base, base * 0.52f};
        TextView[] tvs = new TextView[sizes.length];
        for (int i = 0; i < sizes.length; i++) {
            TextView t = new TextView(c);
            t.setTextSize(sizes[i]);
            t.setTextColor(0xFFE6EDF3);
            t.setTypeface(i == 0 ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            t.setSingleLine(false);
            box.addView(t);
            tvs[i] = t;
        }
        box.setTag(tvs);
        return box;
    }

    private TextView[] linesOf(LinearLayout box) {
        Object o = box.getTag();
        return o instanceof TextView[] ? (TextView[]) o : null;
    }

    public void setEditMode(boolean on) {
        editMode = on;
        if (!added) return;
        try {
            wm.removeView(root);
        } catch (Throwable ignored) {
        }
        added = false;
        root = null;
        show();
    }

    public void setAlpha(float a) {
        alpha = a;
        if (root != null) root.setAlpha(a);
    }

    public void show() {
        if (added) return;
        try {
            root = buildBox(ctx);
            lines = linesOf(root);
            root.setAlpha(alpha);
            lp = new WindowManager.LayoutParams(
                    panelW, panelH,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | (editMode ? 0 : WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.LEFT;
            lp.x = panelX;
            lp.y = panelY;
            if (editMode) {
                root.setBackground(border(0xE60A0E12, 0xCC00E5FF, 12));
                root.setOnTouchListener(new View.OnTouchListener() {
                    float lastX, lastY;

                    @Override
                    public boolean onTouch(View v, MotionEvent e) {
                        switch (e.getActionMasked()) {
                            case MotionEvent.ACTION_DOWN:
                                lastX = e.getRawX();
                                lastY = e.getRawY();
                                return true;
                            case MotionEvent.ACTION_MOVE:
                                if (lp == null) return true;
                                lp.x += (int) (e.getRawX() - lastX);
                                lp.y += (int) (e.getRawY() - lastY);
                                lastX = e.getRawX();
                                lastY = e.getRawY();
                                if (lp.x < 0) lp.x = 0;
                                if (lp.y < 0) lp.y = 0;
                                try { wm.updateViewLayout(root, lp); } catch (Throwable ignored) {}
                                return true;
                            case MotionEvent.ACTION_UP:
                                if (lp != null) {
                                    panelX = lp.x;
                                    panelY = lp.y;
                                    sp.edit().putInt("panelX", panelX).putInt("panelY", panelY).apply();
                                }
                                return true;
                        }
                        return false;
                    }
                });
            }
            wm.addView(root, lp);
            added = true;
            Log.i(TAG, "panel shown " + panelW + "x" + panelH + " at " + panelX + "," + panelY
                    + (editMode ? " (edit)" : ""));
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
        lines = null;
    }

    /** 副驾屏再投一份（carapp 同款）。 */
    public void showAux(Display d) {
        hideAux();
        try {
            Context dc = ctx.createDisplayContext(d);
            auxWm = (WindowManager) dc.getSystemService(Context.WINDOW_SERVICE);
            auxRoot = buildBox(dc);
            auxLines = linesOf(auxRoot);
            WindowManager.LayoutParams alp = new WindowManager.LayoutParams(
                    panelW, panelH,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT);
            alp.gravity = Gravity.TOP | Gravity.LEFT;
            alp.x = panelX;
            alp.y = panelY;
            auxWm.addView(auxRoot, alp);
            Log.i(TAG, "aux panel shown on display " + d.getDisplayId());
        } catch (Throwable t) {
            Log.e(TAG, "aux panel 失败（该屏可能是私有的）: " + t);
            auxRoot = null;
            auxLines = null;
        }
    }

    public void hideAux() {
        try {
            if (auxWm != null && auxRoot != null) auxWm.removeView(auxRoot);
        } catch (Throwable ignored) {
        }
        auxRoot = null;
        auxLines = null;
        auxWm = null;
    }

    /** texts 固定 6 行；colors 同样 6 个。 */
    public void update(String[] texts, int[] colors) {
        apply(lines, texts, colors);
        apply(auxLines, texts, colors);
    }

    private void apply(TextView[] tvs, String[] texts, int[] colors) {
        if (tvs == null || texts == null) return;
        int n = Math.min(Math.min(tvs.length, texts.length),
                colors == null ? texts.length : colors.length);
        for (int i = 0; i < n; i++) {
            if (texts[i] == null) continue;
            TextView t = tvs[i];
            if (!texts[i].contentEquals(t.getText())) t.setText(texts[i]);
            if (colors != null && t.getCurrentTextColor() != colors[i]) t.setTextColor(colors[i]);
        }
    }

    public boolean isShown() { return added; }

    public boolean isAuxShown() { return auxRoot != null; }

    public int x() { return panelX; }
    public int y() { return panelY; }
    public int w() { return panelW; }
    public int h() { return panelH; }

    public void release() {
        hide();
        hideAux();
    }
}
