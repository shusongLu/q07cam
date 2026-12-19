package com.lushu.q07shell.api;

import android.content.Context;

public interface Host {
    Context getContext();

    String pluginDir();

    void log(String msg);

    void toast(String msg);

    void requestReload();

    /** 无障碍能力（服务由壳声明并提供）。 */
    A11y a11y();

    /** 本地 ADB（shell 身份），不需要电脑。 */
    Shell shell();

    /** 通知/媒体（歌词、曲名）能力。 */
    Notify notifications();

    // ---------------------------------------------------------------- 1.1+ 扩展
    // 下面都是 default 方法：1.0 的壳没有它们，返回 0/null。
    // 新插件调用前请先判断 hostApi()，避免在 1.0 壳上 NoSuchMethodError。

    /** 宿主能力版本：0 = 1.0 壳（无扩展），1 = 1.1+。 */
    default int hostApi() {
        return 0;
    }

    /** 当前前台 Activity；没有就返回 null。 */
    default android.app.Activity activity() {
        return null;
    }

    /**
     * 通用扩展入口，避免以后加一个小功能就要重新上架壳。
     * 1.1 支持的操作见 PluginManager 的实现；未知操作返回 null。
     */
    default Object invoke(String op, Object arg) {
        return null;
    }
}
