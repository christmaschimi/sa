package com.chimi.menu;

import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Spotify lyrics. The song comes from {@link SpotifyBridge}; synced lyrics are looked up on LRCLIB (lrclib.net, free, no key)
 * by artist and title, and shown either in a box on screen or floating around your character.
 *
 * Timing: the best source is the song position Spotify reports to Windows' media controls (SpotifyBridge.TIMELINE_SCRIPT).
 * When Windows doesn't give it, the position is estimated: it starts at 0 when the title changes and only counts while
 * Spotify plays. Either way the menu has Earlier / Later (and Restart for the estimate) to fine-tune.
 */
public final class Lyrics {
    private Lyrics() {}

    public static final String[] MODES = {"Off", "On screen", "Around me"};

    private static final class Song {
        final long[] t;
        final String[] s;
        Song(long[] t, String[] s) { this.t = t; this.s = s; }
    }

    private static final Song NONE = new Song(new long[0], new String[0]);
    private static final Map<String, Song> CACHE = new ConcurrentHashMap<>();
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private static final Pattern STAMP = Pattern.compile("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]");

    /** What the lyrics lookup is doing, for the menu. */
    public static volatile String status = "";

    private static final Object LOCK = new Object();
    private static volatile Song song;
    private static String songKey = "", requestedKey = "", artist = "", title = "";
    private static boolean playing;
    private static long baseMs, playSince;
    private static volatile long retryAt;
    private static volatile String note = "";

    // real position from Windows' media controls
    private static volatile long tlPos, tlAt, tlSeen;
    private static volatile boolean tlPlaying;
    private static volatile String tlWhy = "waiting for Windows";

    /** A fresh song position from Windows: posMs was true "ageMs" ago. */
    public static void onTimeline(long posMs, long lengthMs, long ageMs, boolean isPlaying) {
        if (lengthMs <= 0) { onTimelineUnavailable("Spotify reports no song length"); return; }
        long now = System.currentTimeMillis();
        tlPos = posMs + (isPlaying ? ageMs : 0);
        tlAt = now;
        tlPlaying = isPlaying;
        tlSeen = now;
    }

    public static void onTimelineUnavailable(String why) { tlWhy = why; }

    private static boolean live() { return System.currentTimeMillis() - tlSeen < 2500; }

    /** For the menu: where the timing comes from. */
    public static String timingInfo() {
        return live() ? "Timing: live from Spotify" : "Timing: estimated";
    }

    /** Why the timing is only estimated (empty while it is live). */
    public static String timingWhy() { return live() ? "" : tlWhy; }

    // ---------- fed by SpotifyBridge ----------

    public static void onTrack(String a, String t) {
        String key = a + "|" + t;
        synchronized (LOCK) {
            if (key.equals(songKey)) return;
            songKey = key;
            artist = a;
            title = t;
            baseMs = 0;
            playSince = System.currentTimeMillis();
            song = null;
            status = "";
            requestedKey = "";
        }
    }

    public static void onPlaying(boolean p) {
        synchronized (LOCK) {
            if (p == playing) return;
            long now = System.currentTimeMillis();
            if (playing) baseMs += now - playSince; else playSince = now;
            playing = p;
        }
    }

    /** Menu "Restart": the song has just begun (or you restarted it), so count from 0 again. */
    public static void restart() {
        synchronized (LOCK) {
            baseMs = 0;
            playSince = System.currentTimeMillis();
        }
    }

    public static String currentSong() {
        synchronized (LOCK) {
            return songKey.isEmpty() ? "-" : (artist.isEmpty() ? title : artist + " - " + title);
        }
    }

    private static long positionMs() {
        long now = System.currentTimeMillis();
        if (live()) return tlPos + (tlPlaying ? now - tlAt : 0) + Config.I.lyricsNudgeMs;
        synchronized (LOCK) {
            // +500: the song title is only read once a second, so on average the real start was half a second ago
            return baseMs + (playing ? now - playSince : 0) + 500 + Config.I.lyricsNudgeMs;
        }
    }

    // ---------- lookup ----------

    private static void ensureLoaded() {
        String key, a, t;
        synchronized (LOCK) {
            key = songKey;
            a = artist;
            t = title;
            if (key.isEmpty()) return;
            if (key.equals(requestedKey)) {
                if (retryAt == 0 || System.currentTimeMillis() < retryAt) return;
                retryAt = 0; // the last try couldn't reach the service: try again
            }
            requestedKey = key;
        }
        if (a.isEmpty()) { // an ad, or a title without an artist
            finish(key, NONE, "No lyrics for this one");
            return;
        }
        Song cached = CACHE.get(key);
        if (cached != null) {
            finish(key, cached, cached == NONE ? "No synced lyrics found" : "Synced lyrics loaded");
            return;
        }
        status = "Searching for lyrics...";
        Thread th = new Thread(() -> {
            try {
                note = "";
                Song r = lookup(a, t);
                CACHE.put(key, r);
                finish(key, r, r == NONE ? (note.isEmpty() ? "No synced lyrics found" : note) : "Synced lyrics loaded (" + r.s.length + " lines)");
            } catch (Exception e) {
                retryAt = System.currentTimeMillis() + 30_000;
                status = "Couldn't reach the lyrics service (retrying)";
            }
        }, "chimi-lyrics");
        th.setDaemon(true);
        th.start();
    }

    private static void finish(String key, Song s, String st) {
        synchronized (LOCK) {
            if (!key.equals(songKey)) return; // the song changed while we were looking
            song = s;
            status = st;
        }
    }

    private static Song lookup(String a, String t) throws Exception {
        Object o = getJson("https://lrclib.net/api/get?artist_name=" + enc(a) + "&track_name=" + enc(t));
        Song s = fromObject(o);
        if (s != null) return s;
        String clean = t.replaceAll("\\s*[(\\[][^)\\]]*[)\\]]", "").replaceAll("\\s+-\\s+.*$", "").trim();
        Object arr = getJson("https://lrclib.net/api/search?q=" + enc(a + " " + clean));
        for (Object e : MiniJson.list(arr)) {
            s = fromObject(e);
            if (s != null) return s;
        }
        return NONE;
    }

    private static Song fromObject(Object o) {
        if (o == null) return null;
        if (Boolean.TRUE.equals(MiniJson.at(o, "instrumental"))) note = "Instrumental, no lyrics";
        String lrc = MiniJson.str(MiniJson.at(o, "syncedLyrics"));
        if (lrc == null || lrc.isBlank()) return null;
        Song s = parse(lrc);
        return s.s.length == 0 ? null : s;
    }

    private static Object getJson(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .header("User-Agent", "ChimisMenu (Minecraft Fabric mod)")
                .timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<String> r = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (r.statusCode() == 404) return null;
        if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode());
        return MiniJson.parse(r.body());
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    /** "[01:23.45] words" lines (a line may carry several stamps), sorted by time. */
    private static Song parse(String lrc) {
        List<long[]> times = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        for (String line : lrc.split("\\r?\\n")) {
            Matcher m = STAMP.matcher(line);
            List<Long> stamps = new ArrayList<>();
            int end = 0;
            while (m.find() && m.start() == end) {
                long ms = Long.parseLong(m.group(1)) * 60_000L + Long.parseLong(m.group(2)) * 1000L;
                String f = m.group(3);
                if (f != null) ms += Long.parseLong(f) * (f.length() == 1 ? 100 : f.length() == 2 ? 10 : 1);
                stamps.add(ms);
                end = m.end();
            }
            if (stamps.isEmpty()) continue;
            String text = line.substring(end).trim();
            for (long ms : stamps) { times.add(new long[]{ms, texts.size()}); texts.add(text); }
        }
        times.sort((x, y) -> Long.compare(x[0], y[0]));
        long[] t = new long[times.size()];
        String[] s = new String[times.size()];
        for (int i = 0; i < t.length; i++) { t[i] = times.get(i)[0]; s[i] = texts.get((int) times.get(i)[1]); }
        return new Song(t, s);
    }

    /** Index of the line being sung at pos, or -1 before the first line. */
    private static int indexAt(Song s, long pos) {
        int lo = 0, hi = s.t.length - 1, ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (s.t[mid] <= pos) { ans = mid; lo = mid + 1; } else hi = mid - 1;
        }
        return ans;
    }

    // ---------- settings helpers ----------

    public static int lines() { int n = Config.I.lyricsLines; return n == 1 || n == 5 ? n : 3; }
    public static int boxW() { return Math.max(120, Math.min(480, Config.I.lyricsWidth)); }
    private static final int BIG_H = 18, SMALL_H = 11;
    public static int boxH() { return (lines() - 1) * SMALL_H + BIG_H + 4; }

    /** Bright colours for the pop-ups, one after the other. */
    private static final int[] POP = {0x35F2FF, 0xFF4FD8, 0x7CFF4F, 0xFFB02E, 0xA66BFF, 0xFF6B9A, 0x4FFFC0, 0xFFE14F, 0x5B8CFF};
    private static int popColor(int n) {
        return Config.I.lyricsMulti ? POP[Math.floorMod(n, POP.length)] : Palette.resolve(Config.I.lyricsActiveColor) & 0xFFFFFF;
    }

    // ---------- drawing ----------

    public static void draw(GuiGraphicsExtractor g, DeltaTracker delta) {
        Config c = Config.I;
        Minecraft mc = Minecraft.getInstance();
        if (!c.spotifyEnabled || "Off".equals(c.lyricsMode) || mc.player == null || mc.level == null) return;
        String st = SpotifyBridge.state;
        if (!st.equals("playing") && !st.equals("paused")) return;
        ensureLoaded();
        Song s = song;
        int idx = s == null || s == NONE ? -1 : indexAt(s, positionMs());
        if ("Around me".equals(c.lyricsMode)) drawAround(g, mc, delta, s, idx);
        else drawScreen(g, mc, s, idx);
    }

    /** Text to show instead of lyrics (searching, none found). Empty = show nothing. */
    private static String notice(Song s) {
        if (s == null) return status;
        if (s == NONE) return positionMs() < 6000 ? status : "";
        return "";
    }

    // ----- on screen: big current line that pops in, the lines around it smaller -----
    private static int shownIdx = -2;
    private static long shownAt;

    private static void drawScreen(GuiGraphicsExtractor g, Minecraft mc, Song s, int idx) {
        Config c = Config.I;
        long now = System.currentTimeMillis();
        int n = lines(), mid = n / 2;
        String[] rows = new String[n];
        int midRgb = popColor(Math.max(idx, 0));
        int other = Palette.resolve(c.lyricsColor);
        boolean any = false;
        if (idx != shownIdx) { shownIdx = idx; shownAt = now; }
        if (s == null || s == NONE) {
            rows[mid] = notice(s);
            midRgb = 0xB0B0C8;
            any = rows[mid] != null && !rows[mid].isEmpty();
        } else {
            for (int i = 0; i < n; i++) {
                int li = idx - mid + i;
                String t = li >= 0 && li < s.s.length ? s.s[li] : "";
                if (i == mid && t.isEmpty() && idx >= 0) t = "...";
                rows[i] = t;
                if (!t.isEmpty()) any = true;
            }
        }
        if (!any) return;
        float sc = HudLayout.scale(5);
        int[] pos = HudLayout.pos(5, boxW(), boxH(), false);
        g.pose().pushMatrix();
        g.pose().scale(sc, sc);
        drawRows(g, mc, Math.round(pos[0] / sc), Math.round(pos[1] / sc), rows, mid, midRgb, other, (now - shownAt) / 1000.0);
        g.pose().popMatrix();
    }

    /** Rows centred in the box, no backing: the middle row large, in colour, popping in; the rest small and see-through. */
    private static void drawRows(GuiGraphicsExtractor g, Minecraft mc, int x, int y, String[] rows, int mid, int midRgb, int otherRgb, double sinceChange) {
        int w = boxW();
        float cx = x + w / 2f;
        float yy = y + 2;
        for (int i = 0; i < rows.length; i++) {
            boolean cur = i == mid;
            float rowH = cur ? BIG_H : SMALL_H;
            String t = rows[i];
            if (t != null && !t.isEmpty()) {
                double k = cur ? Math.min(1.0, sinceChange / 0.22) : 1.0;
                float scale = cur ? (float) (1.55 * (0.85 + 0.15 * easeOutBack(k))) : 0.9f;
                int alpha = cur ? (int) (255 * Math.min(1.0, sinceChange / 0.12 + 0.15)) : 0x88;
                int tw = Math.max(1, HudText.width(mc, t));
                float maxScale = (w - 8f) / tw;
                scale = Math.min(scale, maxScale);
                float th = 9 * scale;
                g.pose().pushMatrix();
                g.pose().translate(cx - tw * scale / 2f, yy + (rowH - th) / 2f);
                g.pose().scale(scale, scale);
                HudText.draw(g, mc, t, 1, 1, Palette.withAlpha(0x000000, alpha * 2 / 3));
                HudText.draw(g, mc, t, 0, 0, Palette.withAlpha(cur ? midRgb : otherRgb, alpha));
                g.pose().popMatrix();
            }
            yy += rowH;
        }
    }

    private static double easeOutBack(double t) {
        double c1 = 1.70158, c3 = c1 + 1, u = t - 1;
        return 1 + c3 * u * u * u + c1 * u * u;
    }

    /** Sample for the HUD editor, same size and look as the real thing. */
    public static void drawPreview(GuiGraphicsExtractor g, Minecraft mc, int x, int y) {
        int n = lines(), mid = n / 2;
        String[] sample = {"A line you already heard", "Another line before it", "The line being sung now", "The next line is here", "And one after that"};
        String[] rows = new String[n];
        for (int i = 0; i < n; i++) rows[i] = sample[(2 - mid) + i];
        drawRows(g, mc, x, y, rows, mid, popColor(0), Palette.resolve(Config.I.lyricsColor), 9);
    }

    // ----- "Around me": a word or two pops up in front of you at a time, in a new colour, then fades -----

    private record Pop(String text, double yaw, double h, long born, int rgb, double life) {}
    private static final List<Pop> POPS = new ArrayList<>();
    private static final double[] YAW_SLOT = {-28, 24, -10, 34, 2, -36, 14};     // degrees from where you look
    private static final double[] H_SLOT = {0.15, -0.35, 0.4, -0.05, -0.5, 0.3, -0.2};
    private static String seenKey = "";
    private static int lastIdx = -2, lastChunk = -1, popCount;
    private static String noticeShown = "";

    private static String[] chText = new String[0];
    private static double[] chFrac = new double[0];
    private static Song chSong;
    private static int chLine = -1, chWords;

    /** Splits a line into groups of `words` words and says how far through the line each group begins (0..1, by length). */
    private static void ensureChunks(Song s, int idx, int words) {
        if (s == chSong && idx == chLine && words == chWords) return;
        chSong = s;
        chLine = idx;
        chWords = words;
        String[] w = s.s[idx].trim().split("\\s+");
        List<String> texts = new ArrayList<>();
        List<Integer> weights = new ArrayList<>();
        for (int i = 0; i < w.length; i += words) {
            StringBuilder b = new StringBuilder();
            int len = 0;
            for (int j = i; j < Math.min(w.length, i + words); j++) { if (j > i) b.append(' '); b.append(w[j]); len += w[j].length() + 1; }
            texts.add(b.toString());
            weights.add(len);
        }
        int total = weights.stream().mapToInt(Integer::intValue).sum();
        chText = texts.toArray(new String[0]);
        chFrac = new double[chText.length];
        int acc = 0;
        for (int i = 0; i < chText.length; i++) { chFrac[i] = total == 0 ? 0 : acc / (double) total; acc += weights.get(i); }
    }

    private static void drawAround(GuiGraphicsExtractor g, Minecraft mc, DeltaTracker delta, Song s, int idx) {
        if (!mc.options.getCameraType().isFirstPerson()) return;
        Config c = Config.I;
        long now = System.currentTimeMillis();
        long pos = positionMs();
        String key;
        synchronized (LOCK) { key = songKey; }
        boolean newSong = !key.equals(seenKey);
        if (newSong || idx < lastIdx) { // new song, or the song was restarted
            POPS.clear();
            if (newSong) { popCount = 0; lastIdx = -2; lastChunk = -1; noticeShown = ""; }
            seenKey = key;
        }
        float pt = delta.getGameTimeDeltaPartialTick(true);
        double yaw = Math.toRadians(mc.player.getViewYRot(pt)), pit = Math.toRadians(mc.player.getViewXRot(pt));

        if (s == null || s == NONE) {
            String msg = notice(s);
            if (!msg.isEmpty() && !(key + msg).equals(noticeShown)) {
                noticeShown = key + msg;
                POPS.add(new Pop(msg, yaw, 0.0, now, 0xB0B0C8, 3.0));
            }
            lastIdx = idx;
        } else if (idx >= 0 && !s.s[idx].isBlank()) {
            int words = Math.max(1, Math.min(3, c.lyricsWords));
            ensureChunks(s, idx, words);
            long start = s.t[idx];
            long next = idx + 1 < s.t.length ? s.t[idx + 1] : start + 4000;
            double dur = Math.max(800, Math.min(8000, next - start)) * 0.92;
            int ci = 0;
            for (int i = 0; i < chText.length; i++) if (start + dur * chFrac[i] <= pos) ci = i;
            if (idx != lastIdx || ci != lastChunk) {
                double chunkMs = dur * ((ci + 1 < chText.length ? chFrac[ci + 1] : 1.0) - chFrac[ci]);
                double life = Math.max(1.3, Math.min(2.6, chunkMs / 1000.0 + 0.7));
                int k = popCount++;
                double jitter = (Math.sin(k * 12.9898) * 43758.5453) % 1.0;
                double ang = yaw + Math.toRadians(YAW_SLOT[k % YAW_SLOT.length] + jitter * 6);
                POPS.add(new Pop(chText[ci], ang, H_SLOT[k % H_SLOT.length] + jitter * 0.05, now, popColor(k), life));
                lastIdx = idx;
                lastChunk = ci;
            }
        } else {
            lastIdx = idx;
            lastChunk = -1;
        }
        POPS.removeIf(p -> (now - p.born()) / 1000.0 > p.life());
        while (POPS.size() > 8) POPS.remove(0);
        if (POPS.isEmpty()) return;

        double fx = -Math.sin(yaw) * Math.cos(pit), fy = -Math.sin(pit), fz = Math.cos(yaw) * Math.cos(pit);
        double rx = -Math.cos(yaw), rz = -Math.sin(yaw);
        double ux = -rz * fy, uy = rz * fx - rx * fz, uz = rx * fy;
        int W = mc.getWindow().getGuiScaledWidth(), H = mc.getWindow().getGuiScaledHeight();
        double focal = (H / 2.0) / Math.tan(Math.toRadians(ViewFov.degrees(mc, pt)) / 2);
        double radius = Math.max(1.5, Math.min(8, c.lyricsDist / 10.0));
        double textH = 0.22 * Math.max(4, Math.min(20, c.lyricsSize)) / 10.0; // height of the letters in blocks

        for (Pop p : POPS) {
            double age = (now - p.born()) / 1000.0;
            double a = p.yaw();
            double vx = -Math.sin(a) * radius, vz = Math.cos(a) * radius, vy = p.h() + 0.22 * age; // drifts upward
            double d = vx * fx + vy * fy + vz * fz;
            if (d < 0.3) continue; // behind you
            double sx = W / 2.0 + (vx * rx + vz * rz) / d * focal;
            double sy = H / 2.0 - (vx * ux + vy * uy + vz * uz) / d * focal;
            String text = p.text();
            int tw = Math.max(1, HudText.width(mc, text));
            double pop = age < 0.2 ? easeOutBack(age / 0.2) : 1.0 + 0.06 * Math.min(1.0, (age - 0.2) / 1.0);
            double sc = textH * Math.max(0.05, pop) * focal / (d * 9.0);
            sc = Math.min(sc, 0.7 * W / tw);
            if (sc < 0.25) continue;
            if (sx < -tw * sc || sx > W + tw * sc || sy < -40 || sy > H + 40) continue;
            double left = p.life() - age;
            double fade = Math.min(1.0, age / 0.06) * (left < 0.5 ? Math.max(0, left / 0.5) : 1.0);
            int alpha = (int) (255 * fade);
            if (alpha < 6) continue;
            g.pose().pushMatrix();
            g.pose().translate((float) sx, (float) sy);
            g.pose().scale((float) sc, (float) sc);
            int x0 = -tw / 2;
            int dark = Palette.withAlpha(0x000000, alpha * 3 / 4);
            HudText.draw(g, mc, text, x0 + 1, 1, dark);
            HudText.draw(g, mc, text, x0 - 1, 0, dark);
            HudText.draw(g, mc, text, x0, -1, dark);
            HudText.draw(g, mc, text, x0, 0, Palette.withAlpha(p.rgb(), alpha));
            int bar = (int) (tw * Math.max(0, 1 - age / p.life())); // a thin line under the words that runs out as they fade
            g.fill(x0, 11, x0 + bar, 12, Palette.withAlpha(p.rgb(), alpha * 2 / 3));
            g.pose().popMatrix();
        }
    }
}
