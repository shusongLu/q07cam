package com.lushu.q07shell.api;

/**
 * 本地 ADB 能力：以 shell(uid 2000) 身份执行命令，不需要电脑。
 *
 * 前提：车机 adbd 在本机 5555 上监听（我们自己的 App 会把 service.adb.tcp.port 设成 5555），
 * 且首次连接时在车机上点一次"允许调试"。
 */
public interface Shell {

    boolean isReady();

    /** 主动连接（可能触发车机上的授权弹窗）。 */
    boolean connect();

    /** 执行命令并返回输出（stdout+stderr）。失败返回以 "ADB" / "执行失败" 开头的说明。 */
    String exec(String command);

    String lastError();
}
