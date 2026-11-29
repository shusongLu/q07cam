package com.lushu.plugin;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 歌词：按 歌名+歌手 从网易云公开接口抓 LRC，按播放进度取当前行。
 *
 * 为什么这么做：播放器（网易云等）的 MediaSession 里没有歌词文本，
 * 鱼蛋桌面也是同样的思路（自己维护歌词库 + 按进度同步）。
 */
public final class Lyrics {

    private static final String TAG = "Q07Plugin";

    public static final class Line implements Comparable<Line> {
        public final long atMs;
        public final String text;

        Line(long atMs, String text) {
            this.atMs = atMs;
            this.text = text;
        }

        @Override
        public int compareTo(Line o) {
            return Long.compare(atMs, o.atMs);
        }
    }

    private Lyrics() {
    }

    /** 抓取并解析歌词；失败返回空列表。网络操作，必须在子线程调用。 */
    public static List<Line> fetch(String title, String artist) {
        try {
            String q = (title == null ? "" : title) + " " + (artist == null ? "" : artist);
            String searchJson = get("https://music.163.com/api/search/get?s="
                    + URLEncoder.encode(q.trim(), "UTF-8") + "&type=1&limit=3", "https://music.163.com/");
            long id = firstSongId(searchJson);
            if (id <= 0) {
                Log.i(TAG, "lyric: 没搜到 " + q);
                return Collections.emptyList();
            }
            String lyricUrl = "https://music.163.com/api/song/lyric?os=pc&id=" + id
                    + "&lv=-1&kv=-1&tv=-1";
            String json = get(lyricUrl, "https://music.163.com/");
            String lrc = extractJsonString(json, "lyric");
            if (lrc == null || lrc.isEmpty() || lrc.contains("暂无歌词")) {
                Log.i(TAG, "lyric: 无歌词 id=" + id);
                return Collections.emptyList();
            }
            List<Line> lines = parse(lrc);
            Log.i(TAG, "lyric: id=" + id + " 行数=" + lines.size());
            return lines;
        } catch (Throwable t) {
            Log.w(TAG, "lyric fetch: " + t);
            return Collections.emptyList();
        }
    }

    /** 按毫秒找当前行，没有则返回 null。 */
    public static String lineAt(List<Line> lines, long posMs) {
        if (lines == null || lines.isEmpty()) return null;
        int idx = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).atMs <= posMs) idx = i;
            else break;
        }
        if (idx < 0) return null;
        String t = lines.get(idx).text;
        return (t == null || t.trim().isEmpty()) ? null : t.trim();
    }

    // ---------------------------------------------------------------- 解析

    private static final Pattern LRC = Pattern.compile("\\[(\\d{1,2}):(\\d{1,2})[.:](\\d{1,3})\\](.*)");

    static List<Line> parse(String lrc) {
        List<Line> out = new ArrayList<>();
        for (String raw : lrc.split("\\r?\\n")) {
            Matcher m = LRC.matcher(raw.trim());
            if (!m.find()) continue;
            int min = Integer.parseInt(m.group(1));
            int sec = Integer.parseInt(m.group(2));
            String frac = m.group(3);
            int ms;
            if (frac.length() == 3) ms = Integer.parseInt(frac);
            else if (frac.length() == 2) ms = Integer.parseInt(frac) * 10;
            else ms = Integer.parseInt(frac) * 100;
            long at = min * 60000L + sec * 1000L + ms;
            String text = m.group(4);
            if (text != null) text = text.trim();
            if (text == null || text.isEmpty()) continue;
            out.add(new Line(at, text));
        }
        Collections.sort(out);
        return out;
    }

    private static long firstSongId(String json) {
        if (json == null) return -1;
        int songs = json.indexOf("\"songs\"");
        if (songs < 0) return -1;
        int start = json.indexOf('{', songs);
        if (start < 0) return -1;
        // 取第一个 song 对象（括号配平），取其中最后一个 "id"（歌曲 id 在对象末尾）
        int depth = 0;
        int end = -1;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) {
                    end = i;
                    break;
                }
            }
        }
        if (end < 0) return -1;
        String obj = json.substring(start, end);
        Matcher m = Pattern.compile("\"id\"\\s*:\\s*(\\d+)").matcher(obj);
        long id = -1;
        while (m.find()) {
            long v = Long.parseLong(m.group(1));
            if (v > 0) id = v;          // 取最后一个：歌曲自身的 id
        }
        return id;
    }

    /** 从 JSON 里取出某个字符串字段（处理 \\n \\" 等转义）。 */
    private static String extractJsonString(String json, String key) {
        if (json == null) return null;
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return null;
        int c = json.indexOf(':', i);
        if (c < 0) return null;
        int s = json.indexOf('"', c);
        if (s < 0) return null;
        StringBuilder sb = new StringBuilder();
        for (int p = s + 1; p < json.length(); p++) {
            char ch = json.charAt(p);
            if (ch == '\\') {
                p++;
                if (p >= json.length()) break;
                char e = json.charAt(p);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 'r': break;
                    case 't': sb.append('\t'); break;
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case 'u':
                        if (p + 4 < json.length()) {
                            sb.append((char) Integer.parseInt(json.substring(p + 1, p + 5), 16));
                            p += 4;
                        }
                        break;
                    default: sb.append(e);
                }
            } else if (ch == '"') {
                break;
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String get(String url, String referer) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(6000);
            c.setReadTimeout(8000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11)");
            c.setRequestProperty("Referer", referer);
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            c.disconnect();
        }
    }
}
