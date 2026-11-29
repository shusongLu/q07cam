package com.lushu.q07shell.api;

/** 无障碍能力（壳持有服务，插件通过回调使用）。 */
public interface A11y {

    boolean isEnabled();

    /** 全局动作，见 AccessibilityService.GLOBAL_ACTION_* */
    void performGlobalAction(int action);

    /** 当前所有窗口的简要描述（调试用）。 */
    String describeWindows();

    void setListener(A11yListener listener);
}
