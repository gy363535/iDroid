// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.Inflater;

/**
 * Reads what the guest's Kugou (com.kugou.kgyouth) is currently playing, for the home-screen
 * widget: track title, singer, cover/avatar URLs and the current lyric line.
 *
 * The real live source is userCurrentPlayList.plist (a binary plist): its userPlayList[1] is the
 * now-playing track, unlike PlayedHistory which lags a track behind. Kugou caches lyrics as
 * .krc files named "artist - title_hash.krc"; their body is krc18 (16-byte rolling XOR + zlib),
 * which we decrypt here to get time-stamped, per-character lyric lines. Everything read is a
 * file the guest itself wrote under iDroid's own data directory — no network, no third-party SDK.
 */
final class KugouNowPlaying {
    private static final String TAG = "iDroidKugou";

    // krc18: content from byte 4 on is XORed with this repeating 16-byte key, then zlib-deflated.
    private static final byte[] KRC_KEY = {64, 71, 97, 119, 94, 50, 116, 71, 81, 54, 49, 45, (byte) 206, (byte) 210, 110, 105};

    static final class Track {
        String name;          // "温奕心 - 一路生花"
        String singer;        // "温奕心"
        String coverUrl;      // album cover (may be empty)
        String avatarUrl;     // singer image
        String hash;          // sqHash, used to locate the .krc file
        long durationMs;      // musicTime is in milliseconds
        long progressMs;      // progress snapshot written by Kugou, in milliseconds
        long snapshotWall;    // wall-clock time (ms) when Kugou wrote that snapshot = plist mtime
    }

    static final class Line {
        final long atMs;
        final String text;
        Line(long at, String t) { atMs = at; text = t; }
    }

    /** Best-effort current track, or null when the guest/player is unavailable. */
    static Track current(Context c) {
        try {
            File home = Device.PHONE.home(c);
            File apps = new File(home, "root/private/var/mobile/Containers/Data/Application").getCanonicalFile();
            File[] uuids = apps.listFiles();
            if (uuids == null) return null;
            for (File uuid : uuids) {
                File live = new File(uuid, "Library/Preferences/userCurrentPlayList.plist");
                if (!live.isFile() || live.length() > 8L * 1024 * 1024) continue;
                Object root = BPlist.parse(Files.readAllBytes(live.toPath()));
                Track t = fromRoot(root, uuid);
                if (t != null) {
                    // Kugou rewrites this plist only on track change / seek / pause, stamping the
                    // position at that instant. Its mtime is therefore the wall clock that the
                    // progress snapshot belongs to — the only correct anchor for a live clock.
                    t.snapshotWall = live.lastModified();
                    return t;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Track fromRoot(Object root, File uuid) {
        if (!(root instanceof Map)) return null;
        Object list = ((Map<String, Object>) root).get("userPlayList");
        if (!(list instanceof List)) return null;
        List<Object> arr = (List<Object>) list;
        // userPlayList[0] is the whole queue (an array); [1] is the now-playing record.
        Map<String, Object> now = null;
        for (Object e : arr) {
            if (e instanceof Map && ((Map<String, Object>) e).get("musicName") != null) { now = (Map<String, Object>) e; break; }
        }
        if (now == null) return null;
        Track t = new Track();
        t.name = str(now.get("musicName"));
        if (t.name == null || t.name.isEmpty()) return null;
        t.singer = str(now.get("singerName"));
        t.hash = str(now.get("sqHash"));
        t.coverUrl = imageUrl(firstUrl(now.get("cover_pic"), now.get("pic")));
        t.avatarUrl = imageUrl(str(now.get("youthSingerImageUrl")));
        if (t.avatarUrl == null || t.avatarUrl.isEmpty()) t.avatarUrl = imageUrl(str(now.get("singerImgUrl")));
        if (t.avatarUrl == null || t.avatarUrl.isEmpty()) t.avatarUrl = imageUrl(str(now.get("user_pic")));
        Double ms = num(now.get("musicTime"));
        if (ms != null) t.durationMs = ms.longValue();
        // Kugou is inconsistent about the unit of currentProgress: some builds/tracks write a
        // 0..1 fraction (0.053), others write elapsed SECONDS (4.686). totalProgress is always
        // the full duration in seconds and musicTime the same duration in milliseconds, so we
        // can tell them apart: <= 1 is a fraction, > 1 is seconds. Getting this wrong is exactly
        // what made the lyrics jump between positions ("sometimes fast, sometimes slow").
        Double prog = num(now.get("currentProgress"));
        if (prog != null) {
            if (prog <= 1.0) t.progressMs = (long) (prog * t.durationMs);   // fraction
            else t.progressMs = (long) (prog * 1000L);                       // seconds
        }
        return t;
    }

    private static String str(Object o) { return o instanceof String ? (String) o : null; }

    /** Kugou singer URLs carry a {size} template and use http; fix both so Android can load them. */
    private static String imageUrl(String s) {
        if (s == null || s.isEmpty()) return null;
        s = s.replace("{size}", "150");
        if (s.startsWith("http://")) s = "https://" + s.substring(7);
        return s.startsWith("https://") ? s : null;
    }

    private static Double num(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        return null;
    }

    private static String firstUrl(Object a, Object b) {
        String s = str(a);
        if (s != null && s.startsWith("http")) return s;
        if (a instanceof List && !((List<?>) a).isEmpty()) {
            String f = str(((List<?>) a).get(0));
            if (f != null && f.startsWith("http")) return f;
        }
        s = str(b);
        return s != null && s.startsWith("http") ? s : null;
    }

    /** Locates and decrypts the .krc whose filename carries this sqHash. */
    static List<Line> lyrics(Context c, Track t) {
        List<Line> out = new ArrayList<>();
        if (t == null || t.hash == null || t.hash.isEmpty()) return out;
        try {
            File home = Device.PHONE.home(c);
            File apps = new File(home, "root/private/var/mobile/Containers/Data/Application").getCanonicalFile();
            File[] uuids = apps.listFiles();
            if (uuids == null) return out;
            for (File uuid : uuids) {
                File dir = new File(uuid, "Library/Application Support/com.kugou.kgyouth/Caches/kgLyric");
                File[] fs = dir.listFiles();
                if (fs == null) continue;
                for (File f : fs) {
                    if (!f.getName().endsWith(".krc") || !f.getName().contains(t.hash)) continue;
                    String plain = decrypt(f);
                    if (plain != null) { out.addAll(parse(plain)); return out; }
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static String decrypt(File f) {
        try {
            byte[] d = Files.readAllBytes(f.toPath());
            if (d.length < 8) return null;
            byte[] body = new byte[d.length - 4];
            for (int i = 4; i < d.length; i++) body[i - 4] = (byte) (d[i] ^ KRC_KEY[(i - 4) % KRC_KEY.length]);
            Inflater inf = new Inflater();
            inf.setInput(body);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n <= 0) break;
                bos.write(buf, 0, n);
            }
            inf.end();
            String s = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            return s.startsWith("\ufeff") ? s.substring(1) : s;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final Pattern HEAD = Pattern.compile("\\[(\\d+)\\s*,\\s*\\d+\\]");
    private static final Pattern WORD = Pattern.compile("<(\\d+)\\s*,\\s*\\d+\\s*,\\s*\\d+>([^<]*)");

    /** Turns krc text into time-stamped lines. Each line's absolute time = [start] + first word offset. */
    private static List<Line> parse(String krc) {
        List<Line> out = new ArrayList<>();
        String[] rows = krc.split("\\r?\\n");
        for (String row : rows) {
            Matcher h = HEAD.matcher(row);
            if (!h.find()) continue;
            long start = Long.parseLong(h.group(1));
            Matcher w = WORD.matcher(row);
            StringBuilder sb = new StringBuilder();
            boolean first = true;
            long lineAt = start;
            while (w.find()) {
                if (first) { lineAt = start + Long.parseLong(w.group(1)); first = false; }
                sb.append(w.group(2));
            }
            String text = sb.toString().trim();
            if (!text.isEmpty()) out.add(new Line(lineAt, text));
        }
        return out;
    }

    /** The lyric line active at progressMs (progress is seconds in the plist → ms here). */
    static Line lineAt(List<Line> lines, long progressMs) {
        int i = lineIndex(lines, progressMs);
        return i < 0 ? null : lines.get(i);
    }

    /** Index of the active lyric line, or -1 when there are no lines. */
    static int lineIndex(List<Line> lines, long progressMs) {
        if (lines == null || lines.isEmpty()) return -1;
        int idx = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).atMs <= progressMs) idx = i; else break;
        }
        return idx;
    }

    private KugouNowPlaying() {}
}
