package com.lushu.q07shell.api;

/** 无障碍事件回调。 */
public interface A11yListener {

    /**
     * @param eventType AccessibilityEvent 的 type
     * @param packageName 事件来源包名
     * @param className 事件来源类名
     * @param text 事件里的文字（可能为空）
     */
    void onAccessibilityEvent(int eventType, String packageName, String className, String text);
}
