package com.lushu.q07shell.api;

import android.content.Context;
import android.view.ViewGroup;

/**
 * 插件接口 —— 壳与插件之间唯一的契约。
 *
 * 版本号变了就说明接口不兼容：壳会拒绝加载并在界面上提示。
 * 插件实现类固定为 com.lushu.plugin.Q07Plugin。
 */
public interface Plugin {

    /** 当前接口版本。壳只接受相同版本。 */
    int apiVersion();

    /** 插件自身版本号，显示在界面角落，方便确认热更是否生效。 */
    String version();

    /** 创建界面：插件把自己的 View 加进 container。 */
    void onCreate(Context ctx, Host host, ViewGroup container);

    void onResume();

    void onPause();

    void onDestroy();

    /**
     * 1.1+ 的宿主事件通道：壳收到 PluginReceiver 的广播时转发进来。
     * 旧插件不用实现（default 空实现），新插件可以按 action 处理。
     */
    default void onHostEvent(String action, android.content.Intent intent) {
    }
}
