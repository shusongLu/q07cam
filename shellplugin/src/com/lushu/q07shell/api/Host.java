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
}
