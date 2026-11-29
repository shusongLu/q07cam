package com.lushu.q07shell.api;

/** 通知/媒体回调。 */
public interface NotifyListener {

    /**
     * @param pkg      来源包名
     * @param title    通知标题
     * @param text     通知正文
     * @param bigText  展开后的正文（可能为空）
     * @param subText  副标题
     * @param mediaTitle  媒体会话里的曲名（无则 null）
     * @param artist      媒体会话里的歌手（无则 null）
     * @param album       专辑
     * @param lyric       媒体会话里的歌词（Android 13+ 的 metadata.LYRIC，多数国产音乐 App 不给）
     * @param playing     是否正在播放
     * @param positionMs  播放进度（毫秒，未知为 -1）
     * @param durationMs  总时长（毫秒，未知为 -1）
     */
    void onNotification(String pkg, String title, String text, String bigText, String subText,
                        String mediaTitle, String artist, String album, String lyric,
                        boolean playing, long positionMs, long durationMs);
}
