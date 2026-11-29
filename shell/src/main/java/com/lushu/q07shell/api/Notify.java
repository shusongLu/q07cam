package com.lushu.q07shell.api;

/** 通知/媒体能力（壳持有 NotificationListenerService，插件通过回调使用）。 */
public interface Notify {

    boolean isEnabled();

    void setListener(NotifyListener listener);
}
