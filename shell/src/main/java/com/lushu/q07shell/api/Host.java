package com.lushu.q07shell.api;

import android.content.Context;

/** 壳提供给插件的能力。 */
public interface Host {

    Context getContext();

    /** 插件自己的目录（外部私有目录，可放 dex/图片/配置）。 */
    String pluginDir();

    void log(String msg);

    void toast(String msg);

    /** 请求壳重新加载插件（热更后调用）。 */
    void requestReload();
}
