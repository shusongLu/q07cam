package com.lushu.plugin;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.lushu.q07shell.api.Host;
import com.lushu.q07shell.api.Plugin;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Q07 数据页插件。
 *
 * 数据：厂商 SOA HIDL（soa*.dex 与插件同目录）+ car service 属性。
 * 界面：直接往壳给的 container 里加 View，不用悬浮窗、不会挡触摸。
 */
public class Q07Plugin implements Plugin {

    private static final String TAG = "Q07Plugin";

    private static final int ID_VEH_SPD = 0x00418006;
    private static final int ID_GEAR_POSN = 0x00418037;
    private static final int ID_PT_LAMP = 0x00419788;
    private static final int ID_BCU_OPER = 0x00419307;
    private static final int ID_PDU_OPER = 0x00419309;
    private static final int ID_RESI_MILG = 0x00412055;
    private static final int ID_TOTAL_MILG = 0x00501000;
    private static final int ID_ENG_THML = 0x0041317B;
    private static final int ID_VCU_STS = 0x00419310;
    private static final int ID_TURN_LI = 0x00415244;

    private Host host;
    private Object soa;
    private Method mGet, mVal;
    private CameraOverlay camera;
    private int lastTurn;

    private volatile boolean running;
    private Thread worker;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView tvStatus, tvSpeed, tvGear, tvSoc, tvRange, tvOdo, tvPower, tvMotor, tvTurn, tvMusic;
    private android.media.session.MediaSessionManager msm;
    private final android.content.ComponentName listenerCn =
            new android.content.ComponentName("com.lushu.q07shell", "com.lushu.q07shell.NotificationRelay");
    private String lastLyric = "";

    @Override
    public int apiVersion() {
        return 1;
    }

    @Override
    public String version() {
        return "1.2";
    }

    @Override
    public void onCreate(Context ctx, Host host, ViewGroup container) {
        this.host = host;
        camera = new CameraOverlay(host.getContext());
        container.setBackgroundColor(0xFF0A0E13);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(ctx, 28), dp(ctx, 22), dp(ctx, 28), dp(ctx, 18));
        container.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = tv(ctx, "Q07 实时数据", 26, 0xFFFFFFFF, true);
        head.addView(title);
        tvStatus = tv(ctx, "  ·  插件 v" + version(), 14, 0xFF6B7686, false);
        head.addView(tvStatus);
        root.addView(head);

        LinearLayout big = new LinearLayout(ctx);
        big.setOrientation(LinearLayout.HORIZONTAL);
        big.setGravity(Gravity.BOTTOM);
        big.setPadding(0, dp(ctx, 18), 0, dp(ctx, 6));
        tvSpeed = tv(ctx, "--", 66, 0xFFFFFFFF, true);
        tvGear = tv(ctx, "  --", 56, 0xFF4DA3FF, true);
        big.addView(tvSpeed);
        big.addView(tvGear);
        root.addView(big);

        tvSoc = tv(ctx, "电量 --", 22, 0xFFB8C2D0, false);
        root.addView(tvSoc);
        tvRange = tv(ctx, "续航 -- km", 22, 0xFFB8C2D0, false);
        root.addView(tvRange);
        tvOdo = tv(ctx, "总里程 -- km", 22, 0xFFB8C2D0, false);
        root.addView(tvOdo);
        tvPower = tv(ctx, "电池 -- V", 22, 0xFFB8C2D0, false);
        root.addView(tvPower);
        tvMotor = tv(ctx, "增程器 -- rpm", 22, 0xFFB8C2D0, false);
        root.addView(tvMotor);
        tvTurn = tv(ctx, "转向灯 --", 22, 0xFFB8C2D0, false);
        root.addView(tvTurn);

        tvMusic = tv(ctx, "♪ --", 20, 0xFF7FD1A0, false);
        root.addView(tvMusic);

        // 媒体/歌词：壳的通知监听转发过来
        try {
            host.notifications().setListener((pkg, nTitle, nText, nBig, nSub,
                                              mTitle, artist, album, lyric,
                                              playing, pos, dur) -> {
                String line;
                if (mTitle != null) {
                    line = (playing ? "▶ " : "⏸ ") + mTitle + (artist != null ? " - " + artist : "");
                } else if (nBig != null || nText != null) {
                    line = (nTitle != null ? nTitle + " · " : "") + (nBig != null ? nBig : nText);
                } else {
                    return;
                }
                final String show = line.length() > 80 ? line.substring(0, 80) + "…" : line;
                ui.post(() -> tvMusic.setText("♪ " + show));
                Log.i(TAG, "notify[" + pkg + "] " + line);
            });
        } catch (Throwable t) {
            Log.w(TAG, "setListener: " + t);
        }

        running = true;
        worker = new Thread(this::loop, "q07-data");
        worker.start();

        // 测试钩子：放 shell_test 文件就执行一次 id，验证本地 ADB
        if (new java.io.File(host.pluginDir(), "shell_test").exists()) {
            new java.io.File(host.pluginDir(), "shell_test").renameTo(
                    new java.io.File(host.pluginDir(), "shell_test.done"));
            new Thread(() -> {
                String r = host.shell().exec("id");
                Log.i(TAG, "shell id => " + r);
                ui.post(() -> tvStatus.setText("  ·  shell: " + r.trim()));
            }, "q07-shell-test").start();
        }

        Log.i(TAG, "plugin created");
    }

    @Override
    public void onResume() {
        running = true;
        if (worker == null || !worker.isAlive()) {
            worker = new Thread(this::loop, "q07-data");
            worker.start();
        }
    }

    @Override
    public void onPause() {
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) worker.interrupt();
        worker = null;
        soa = null;
        if (camera != null) camera.release();
        camera = null;
    }

    // ---------------------------------------------------------------- 数据

    private void loop() {
        int tick = 0;
        while (running) {
            try {
                if (soa == null) initSoa();
                pollMedia();
                final int speed = val(ID_VEH_SPD, 0) / 10;
                final int gear = val(ID_GEAR_POSN, 0);
                final int soc = val(ID_PT_LAMP, 25);
                final int range = val(ID_RESI_MILG, 0);
                final int odo = val(ID_TOTAL_MILG, 0);
                final int bcu = val(ID_BCU_OPER, 12);
                final int bus = val(ID_PDU_OPER, 8);
                final int cur = val(ID_PDU_OPER, 15);
                final int rpm = val(ID_ENG_THML, 8);
                final int turnL = val(ID_TURN_LI, 0);
                final int turnR = val(ID_TURN_LI, 1);
                final int turn = turnL == 1 ? 1 : (turnR == 1 ? 2 : 0);
                final int vcu = val(ID_VCU_STS, 0);
                ui.post(() -> render(speed, gear, soc, range, odo, bcu, bus, cur, rpm, turn, vcu));
            } catch (Throwable t) {
                Log.w(TAG, "loop: " + t);
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private int val(int id, int idx) {
        int[] a = read(id);
        return (a != null && idx < a.length) ? a[idx] : 0;
    }

    private int[] read(int id) {
        if (soa == null) return null;
        try {
            Object p = mGet.invoke(soa, id);
            if (p == null) return null;
            Object v = mVal.invoke(p);
            if (v instanceof int[]) return (int[]) v;
            if (v instanceof Object[]) {
                Object[] a = (Object[]) v;
                int[] r = new int[a.length];
                for (int i = 0; i < a.length; i++)
                    r[i] = a[i] instanceof Number ? ((Number) a[i]).intValue() : 0;
                return r;
            }
            if (v instanceof Number) return new int[]{((Number) v).intValue()};
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---------------------------------------------------------------- 媒体会话

    private boolean dumpedExtras;
    private boolean loggedSessions;
    private String lyricKey = "";
    private volatile java.util.List<Lyrics.Line> lyricLines;
    private volatile long curPosMs;

    private void pollMedia() {
        try {
            if (msm == null) {
                msm = (android.media.session.MediaSessionManager)
                        host.getContext().getSystemService(Context.MEDIA_SESSION_SERVICE);
            }
            if (msm == null) return;
            java.util.List<android.media.session.MediaController> list = msm.getActiveSessions(listenerCn);
            if (list == null) return;
            if (!loggedSessions) {
                loggedSessions = true;
                Log.i(TAG, "pollMedia sessions=" + list.size());
                for (android.media.session.MediaController c : list) {
                    android.media.session.PlaybackState s = c.getPlaybackState();
                    Log.i(TAG, "  session pkg=" + c.getPackageName() + " state=" + (s == null ? -1 : s.getState()));
                }
            }
            for (android.media.session.MediaController c : list) {
                android.media.session.PlaybackState ps = c.getPlaybackState();
                if (ps == null || ps.getState() != android.media.session.PlaybackState.STATE_PLAYING) continue;

                android.media.MediaMetadata md = c.getMetadata();
                String title = md == null ? null : md.getString(android.media.MediaMetadata.METADATA_KEY_TITLE);
                String artist = md == null ? null : md.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST);
                String lyric = md == null ? null : md.getString("android.media.metadata.LYRIC");

                android.os.Bundle ex = ps.getExtras();
                if (!dumpedExtras && ex != null) {
                    dumpedExtras = true;
                    Log.i(TAG, "media extras keys=" + ex.keySet());
                    for (String k : ex.keySet()) {
                        Object v = ex.get(k);
                        Log.i(TAG, "  extras[" + k + "]=" + (v == null ? "null" : v.toString()));
                    }
                }
                if (lyric == null && ex != null) {
                    for (String k : ex.keySet()) {
                        String lk = k.toLowerCase();
                        if (lk.contains("lyric") || lk.contains("lrc")) {
                            Object v = ex.get(k);
                            if (v != null) {
                                lyric = v.toString();
                                break;
                            }
                        }
                    }
                }

                final String line = (title == null ? "" : (artist == null ? title : title + " - " + artist));

                // 播放进度：用 PlaybackState 的更新时间推算，避免 position 不刷新
                long pos = ps.getPosition();
                long base = ps.getLastPositionUpdateTime();
                if (ps.getState() == android.media.session.PlaybackState.STATE_PLAYING && base > 0) {
                    long delta = android.os.SystemClock.elapsedRealtime() - base;
                    if (delta > 0 && delta < 3600_000) pos += (long) (delta * ps.getPlaybackSpeed());
                }
                curPosMs = pos;

                // 换歌就重新抓歌词（子线程）
                final String key = (title == null ? "" : title) + "|" + (artist == null ? "" : artist);
                if (!key.equals(lyricKey)) {
                    lyricKey = key;
                    lyricLines = null;
                    final String t2 = title, a2 = artist;
                    new Thread(() -> lyricLines = Lyrics.fetch(t2, a2), "q07-lyric").start();
                }

                final String ly = Lyrics.lineAt(lyricLines, pos);
                if (!line.isEmpty() || ly != null) {
                    ui.post(() -> tvMusic.setText("♪ " + line + (ly == null ? "" : "    |    " + ly)));
                }
                return;
            }
        } catch (Throwable t) {
            Log.w(TAG, "pollMedia: " + t);
        }
    }

    private void initSoa() {
        try {
            File dir = new File(host.pluginDir());
            StringBuilder sb = new StringBuilder();
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String n = f.getName();
                    if (!n.endsWith(".dex") || n.equals("plugin.dex")) continue;
                    if (sb.length() > 0) sb.append(File.pathSeparator);
                    sb.append(f.getAbsolutePath());
                }
            }
            if (sb.length() == 0) {
                ui.post(() -> tvStatus.setText("  ·  插件 v" + version() + " · 无 SOA dex"));
                return;
            }
            dalvik.system.DexClassLoader l = new dalvik.system.DexClassLoader(
                    sb.toString(), host.getContext().getCodeCacheDir().getAbsolutePath(), null,
                    Q07Plugin.class.getClassLoader());
            Class<?> iface = Class.forName("android.hardware.automotive.soabridge.V1_0.ISoaBridgeNative", false, l);
            Object svc = iface.getMethod("getService").invoke(null);
            if (svc == null) return;
            Class<?> c = Class.forName("com.incall.soabridge.impl.SoaBridgeServiceManagement.SoaBridgeNativeClient", false, l);
            soa = c.getConstructor(iface).newInstance(svc);
            mGet = c.getMethod("getProperty", int.class);
            Class<?> pc = Class.forName("com.incall.soabridge.bean.SoaClientProperty", false, l);
            mVal = pc.getMethod("getPropertyValue");
            ui.post(() -> tvStatus.setText("  ·  插件 v" + version() + " · SOA 就绪"));
        } catch (Throwable t) {
            Log.w(TAG, "SOA init: " + t);
        }
    }

    // ---------------------------------------------------------------- 渲染

    private void render(int speed, int gear, int soc, int range, int odo,
                        int bcu, int bus, int cur, int rpm, int turn, int vcu) {
        tvSpeed.setText(speed + " km/h");
        tvGear.setText("  " + gearText(gear));
        tvSoc.setText("电量 " + soc + "%");
        tvRange.setText("续航 " + range + " km");
        tvOdo.setText("总里程 " + odo + " km");
        tvPower.setText("电池 " + bcu + " V  ·  母线 " + String.format("%.1f", bus / 10f)
                + " V  ·  电流 " + cur + " A  ·  "
                + (vcu == 2 ? "充电中" : vcu == 3 ? "放电中" : "--"));
        tvMotor.setText("增程器 " + rpm + " rpm");
        tvTurn.setText(turn == 1 ? "转向灯 左 ◀" : turn == 2 ? "转向灯 右 ▶" : "转向灯 --");

        // 打灯 → 弹出侧摄像头画面；灭灯 → 收起
        if (turn != lastTurn || cameraTestPending()) {
            lastTurn = turn;
            if (camera != null) {
                int show = turn;
                if (turn == 0 && cameraTestPending()) {
                    show = CameraOverlay.SIDE_RIGHT;
                    markCameraTested();
                    ui.postDelayed(() -> {
                        if (camera != null) camera.hide();
                    }, 5000);
                }
                if (show == 0) {
                    camera.hide();
                } else {
                    camera.show(show == 1 ? CameraOverlay.SIDE_LEFT : CameraOverlay.SIDE_RIGHT);
                }
            }
        }
    }

    /** 测试钩子：插件目录下放 camera_test 文件，就弹一次右侧画面（验证悬浮窗权限用）。 */
    private java.io.File testFile() {
        return new java.io.File(host.pluginDir(), "camera_test");
    }

    private boolean cameraTestPending() {
        return testFile().exists();
    }

    private void markCameraTested() {
        try {
            testFile().renameTo(new java.io.File(host.pluginDir(), "camera_test.done"));
        } catch (Throwable ignored) {
        }
    }

    private static String gearText(int g) {
        switch (g) {
            case 1: return "P";
            case 2: return "R";
            case 3: return "N";
            case 4: return "D";
            default: return "--";
        }
    }

    private static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    private static TextView tv(Context c, String text, float size, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(c, 3), 0, dp(c, 3));
        return t;
    }
}
