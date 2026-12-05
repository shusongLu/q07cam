package com.lushu.q07shell;

import android.app.Notification;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * 通知/媒体转发：把正在播放的歌曲、通知内容交给插件。
 *
 * 歌词来源（按优先级）：
 *  1. MediaMetadata 里的 metadata.LYRIC（Android 13+，少数 App 提供）
 *  2. 通知的 title/text/bigText（很多国产音乐 App 把当前歌词放在这里）
 *  3. 插件自己去拿 MediaController 轮询
 */
public class NotificationRelay extends NotificationListenerService {

    private static final String TAG = "Q07Shell";

    @Override
    public void onListenerConnected() {
        Log.i(TAG, "notification listener connected");
        // 进程被杀后系统只会把通知监听重新拉起来（不会拉 ShellService）——
        // 这里顺手把插件加载上，否则锁车后摄像头/打灯弹窗要等用户打开一次界面才恢复。
        PluginManager.get(this).ensureLoaded();
        try { ShellService.start(this); } catch (Throwable ignored) {}
        PluginManager.dispatchNotifyState(true);
    }

    @Override
    public void onListenerDisconnected() {
        PluginManager.dispatchNotifyState(false);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        try {
            String pkg = sbn.getPackageName();
            Notification n = sbn.getNotification();
            Bundle ex = n.extras;
            String title = str(ex, Notification.EXTRA_TITLE);
            String text = str(ex, Notification.EXTRA_TEXT);
            String big = str(ex, Notification.EXTRA_BIG_TEXT);
            String sub = str(ex, Notification.EXTRA_SUB_TEXT);

            String mTitle = null, artist = null, album = null, lyric = null;
            boolean playing = false;
            long pos = -1, dur = -1;

            MediaSession.Token token = null;
            try {
                Object o = ex.getParcelable(Notification.EXTRA_MEDIA_SESSION);
                if (o instanceof MediaSession.Token) token = (MediaSession.Token) o;
            } catch (Throwable ignored) {
            }
            if (token != null) {
                MediaController mc = null;
                try {
                    mc = new MediaController(this, token);
                    MediaMetadata md = mc.getMetadata();
                    if (md != null) {
                        mTitle = md.getString(MediaMetadata.METADATA_KEY_TITLE);
                        artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST);
                        album = md.getString(MediaMetadata.METADATA_KEY_ALBUM);
                        dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
                        try {
                            lyric = md.getString("android.media.metadata.LYRIC");
                        } catch (Throwable ignored) {
                        }
                    }
                    PlaybackState ps = mc.getPlaybackState();
                    if (ps != null) {
                        playing = ps.getState() == PlaybackState.STATE_PLAYING;
                        pos = ps.getPosition();
                    }
                } finally {
                    if (mc != null) {
                        try {
                            mc.unregisterCallback(new MediaController.Callback() {
                            });
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }

            PluginManager.dispatchNotification(pkg, title, text, big, sub,
                    mTitle, artist, album, lyric, playing, pos, dur);
        } catch (Throwable t) {
            Log.w(TAG, "notification parse: " + t);
        }
    }

    private static String str(Bundle b, String key) {
        if (b == null) return null;
        CharSequence c = b.getCharSequence(key);
        return c == null ? null : c.toString();
    }
}
