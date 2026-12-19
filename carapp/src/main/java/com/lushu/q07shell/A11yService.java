package com.lushu.q07shell;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * 壳自带的无障碍服务：只做转发，具体用不用由插件决定。
 *
 * 为什么放在壳里：manifest 里声明的组件必须能在应用自己的 classloader 里找到，
 * 插件类在 DexClassLoader 里，系统实例化不到。
 */
public class A11yService extends AccessibilityService {

    private static final String TAG = "Q07Shell";
    private static volatile A11yService instance;

    public static A11yService get() {
        return instance;
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
        Log.i(TAG, "a11y connected");
        // 无障碍服务被系统拉起时也确保插件加载（进程可能是刚被重建的）
        PluginManager.get(this).ensureLoaded();
        PluginManager.dispatchA11yState(true);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        String text = "";
        if (event.getText() != null && !event.getText().isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (CharSequence c : event.getText()) sb.append(c).append(' ');
            text = sb.toString().trim();
        }
        PluginManager.dispatchA11yEvent(
                event.getEventType(),
                event.getPackageName() == null ? null : event.getPackageName().toString(),
                event.getClassName() == null ? null : event.getClassName().toString(),
                text);
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        PluginManager.dispatchA11yState(false);
        return super.onUnbind(intent);
    }

    /** 供外部查询窗口列表（调试） */
    public String windows() {
        try {
            java.util.List<android.view.accessibility.AccessibilityWindowInfo> ws = getWindows();
            if (ws == null) return "无窗口";
            StringBuilder sb = new StringBuilder();
            for (android.view.accessibility.AccessibilityWindowInfo w : ws) {
                sb.append("id=").append(w.getId())
                        .append(" type=").append(w.getType())
                        .append(" active=").append(w.isActive())
                        .append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            return "读取窗口失败: " + t;
        }
    }

    /** 取根节点（部分设备需要） */
    public AccessibilityNodeInfo root() {
        try {
            return getRootInActiveWindow();
        } catch (Throwable t) {
            return null;
        }
    }
}
