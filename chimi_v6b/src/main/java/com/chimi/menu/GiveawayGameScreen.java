package com.chimi.menu;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Plays the giveaway game. The winner is drawn first (SecureRandom), then the animation is scripted so that it ends on
 * that winner - every game is a pure function of the elapsed time, so Skip simply jumps to the end.
 */
public class GiveawayGameScreen extends Screen {
    private static final int GOLD = 0xFFFFD24A;

    interface Game {
        void init(List<Giveaway.Entrant> p, int win, Random r);
        long duration();
        void draw(Ctx c, long t);
    }

    record Ctx(GuiGraphicsExtractor g, Minecraft mc, int x, int y, int w, int h) {
        void text(String s, int x, int y, int color) { g.text(mc.font, s, x, y, color); }
        int width(String s) { return mc.font.width(s); }

        /** Name centred on cx, cut short to fit maxW. */
        void name(String s, int cx, int y, int maxW, int color) {
            while (s.length() > 2 && width(s) > maxW) s = s.substring(0, s.length() - 1);
            text(s, cx - width(s) / 2, y, color);
        }

        void box(int x1, int y1, int x2, int y2, int color) {
            g.fill(x1, y1, x2, y1 + 1, color);
            g.fill(x1, y2 - 1, x2, y2, color);
            g.fill(x1, y1, x1 + 1, y2, color);
            g.fill(x2 - 1, y1, x2, y2, color);
        }

        void head(Giveaway.Entrant e, int x, int y, int size) { Giveaway.head(g, mc, e, x, y, size); }
    }

    private final List<Giveaway.Entrant> all;
    private List<Giveaway.Entrant> pool;
    private final String gameName;
    private final String prize;
    private final Random rnd = new Random();
    private Game game;
    private Giveaway.Entrant winner;
    private long startMs;
    private boolean skipped, recorded;
    private long skipAt;
    private Button skipBtn, againBtn, nextBtn;

    public GiveawayGameScreen(List<Giveaway.Entrant> players, String gameName, String prize) {
        super(Component.literal("Giveaway"));
        this.all = new ArrayList<>(players);
        this.pool = new ArrayList<>(players);
        this.gameName = gameName;
        this.prize = prize == null ? "" : prize.trim();
        begin();
    }

    private static Game create(String name) {
        return switch (name) {
            case "Free-for-all" -> new Ffa();
            case "Roulette" -> new Roulette();
            case "Hot Potato" -> new Potato();
            case "Bracket" -> new Bracket();
            case "High Roll" -> new HighRoll();
            case "Spotlight" -> new Spotlight();
            default -> new Race();
        };
    }

    private static int maxPlayers(String name) {
        return switch (name) {
            case "Free-for-all" -> 40;
            case "Roulette" -> 999;
            case "Hot Potato" -> 24;
            case "Bracket" -> 32;
            case "High Roll", "Spotlight" -> 48;
            default -> 24;
        };
    }

    /** Draws the winner from everybody still in the pool, then sets the game up to end on them. */
    private void begin() {
        winner = pool.get(Giveaway.pickWinner(pool.size()));
        List<Giveaway.Entrant> p = new ArrayList<>(pool);
        Collections.shuffle(p, rnd);
        p.remove(winner);
        int keep = Math.max(1, maxPlayers(gameName) - 1);
        if (p.size() > keep) p = new ArrayList<>(p.subList(0, keep));
        p.add(winner);
        Collections.shuffle(p, rnd);
        game = create(gameName);
        game.init(p, p.indexOf(winner), rnd);
        startMs = System.currentTimeMillis();
        skipped = false;
        recorded = false;
    }

    private long time() {
        long e = System.currentTimeMillis() - startMs;
        return skipped ? game.duration() + (System.currentTimeMillis() - skipAt) : e;
    }

    @Override
    protected void init() {
        int by = height - 26, bw = 96, gap = 6, total = bw * 4 + gap * 3, x = (width - total) / 2;
        skipBtn = Button.builder(Component.literal("Skip"), b -> { if (!skipped && time() < game.duration()) { skipped = true; skipAt = System.currentTimeMillis(); } })
                .bounds(x, by, bw, 20).build();
        againBtn = Button.builder(Component.literal("Draw again"), b -> begin()).bounds(x + (bw + gap), by, bw, 20).build();
        nextBtn = Button.builder(Component.literal("Next winner"), b -> { pool.remove(winner); if (!pool.isEmpty()) begin(); })
                .bounds(x + 2 * (bw + gap), by, bw, 20).build();
        Button close = Button.builder(Component.literal("Close"), b -> onClose()).bounds(x + 3 * (bw + gap), by, bw, 20).build();
        addRenderableWidget(skipBtn);
        addRenderableWidget(againBtn);
        addRenderableWidget(nextBtn);
        addRenderableWidget(close);
    }

    @Override
    public boolean isPauseScreen() { return false; }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
        long t = time();
        boolean done = t >= game.duration();
        g.fill(0, 0, width, height, 0xF00C0C16);
        g.text(font, "GIVEAWAY  -  " + gameName, 16, 10, GOLD);
        if (!prize.isEmpty()) {
            String pz = "Prize: " + prize;
            g.text(font, pz, width - 16 - font.width(pz), 10, 0xFFFFFFFF);
        }
        Ctx c = new Ctx(g, Minecraft.getInstance(), 16, 28, width - 32, height - 28 - 34);
        g.fill(c.x(), c.y(), c.x() + c.w(), c.y() + c.h(), 0x40000000);
        game.draw(c, t);

        if (done) {
            if (!recorded) {
                recorded = true;
                Giveaway.HISTORY.add(0, winner.name + (prize.isEmpty() ? "" : "  -  " + prize));
                while (Giveaway.HISTORY.size() > 8) Giveaway.HISTORY.remove(Giveaway.HISTORY.size() - 1);
            }
            confetti(c, t - game.duration());
            winnerPanel(c, Math.min(1f, (t - game.duration()) / 450f));
        }
        skipBtn.active = !done;
        againBtn.active = done;
        nextBtn.active = done && pool.size() > 1;
        super.extractRenderState(g, mx, my, delta);
    }

    private void confetti(Ctx c, long since) {
        for (int k = 0; k < 90; k++) {
            int h1 = (k * 7919 + 13) & 0x7fffffff, h2 = (k * 104729 + 7) & 0x7fffffff;
            int x = c.x() + h1 % c.w();
            int y = c.y() + (int) ((h2 % c.h() + since * (0.08f + (k % 5) * 0.03f)) % c.h());
            int col = 0xFF000000 | (java.awt.Color.HSBtoRGB((k % 12) / 12f, 0.75f, 1f) & 0xFFFFFF);
            c.g().fill(x, y, x + 3, y + 5, col);
        }
    }

    private void winnerPanel(Ctx c, float in) {
        int pw = 300, ph = 104, px = c.x() + (c.w() - pw) / 2, py = c.y() + (int) ((c.h() - ph) / 2 - (1 - in) * 20);
        GuiGraphicsExtractor g = c.g();
        g.fill(px - 2, py - 2, px + pw + 2, py + ph + 2, GOLD);
        g.fill(px, py, px + pw, py + ph, 0xFF14141F);
        c.head(winner, px + 12, py + 12, 80);
        c.box(px + 11, py + 11, px + 93, py + 93, GOLD);
        int tx = px + 104, tw = pw - 104 - 10;
        g.text(font, "WINNER!", tx, py + 12, GOLD);
        float sc = Math.min(2f, tw / (float) Math.max(1, font.width(winner.name)));
        g.pose().pushMatrix();
        g.pose().translate(tx, py + 28);
        g.pose().scale(sc, sc);
        g.text(font, winner.name, 0, 0, 0xFFFFFFFF);
        g.pose().popMatrix();
        if (!prize.isEmpty()) g.text(font, "wins " + fit(prize, tw - 30), tx, py + 52, 0xFFB8F0C8);
        if (!winner.viewer.startsWith("test:")) {
            String v = winner.viewer.substring(winner.viewer.indexOf(':') + 1);
            g.text(font, "chat: " + fit(v, tw - 40), tx, py + 66, 0xFF9A98C0);
        }
        g.text(font, "(" + all.size() + " entered)", tx, py + 82, 0xFF6A678F);
    }

    private String fit(String s, int w) {
        while (s.length() > 2 && font.width(s) > w) s = s.substring(0, s.length() - 1);
        return s;
    }

    // ================= helpers =================
    static int hue(float h) { return 0xFF000000 | (java.awt.Color.HSBtoRGB(h, 0.7f, 1f) & 0xFFFFFF); }

    static float clamp01(float x) { return x < 0 ? 0 : Math.min(1, x); }

    static float easeOut4(float x) { float p = 1 - clamp01(x); return 1 - p * p * p * p; }

    static float tri(float v) { // bounces between 0 and 1
        float m = ((v % 2f) + 2f) % 2f;
        return m < 1f ? m : 2f - m;
    }

    /** Best square grid for n cells in a w x h area. */
    static final class Grid {
        final int cols, rows, cs, ox, oy;

        Grid(Ctx c, int n) {
            int bc = 1, bs = 0;
            for (int cols = 1; cols <= n; cols++) {
                int rows = (n + cols - 1) / cols;
                int s = Math.min(c.w() / cols, c.h() / rows);
                if (s > bs) { bs = s; bc = cols; }
            }
            cols = bc;
            rows = (n + bc - 1) / bc;
            cs = Math.max(4, bs);
            ox = c.x() + (c.w() - cs * cols) / 2;
            oy = c.y() + (c.h() - cs * rows) / 2;
        }

        int x(int i) { return ox + (i % cols) * cs; }
        int y(int i) { return oy + (i / cols) * cs; }
    }

    // ================= 1. Race =================
    static final class Race implements Game {
        static final long RUN = 9000;
        List<Giveaway.Entrant> p;
        int n, win;
        float[] d, a, ph;
        int[] k;

        public void init(List<Giveaway.Entrant> pl, int w, Random r) {
            p = pl; n = pl.size(); win = w;
            d = new float[n]; a = new float[n]; ph = new float[n]; k = new int[n];
            for (int i = 0; i < n; i++) {
                d[i] = i == w ? 0f : 0.03f + r.nextFloat() * 0.2f;
                a[i] = 0.3f + r.nextFloat() * 0.65f;
                k[i] = 2 + r.nextInt(4);
                ph[i] = r.nextFloat() * 6.2832f;
            }
        }

        public long duration() { return RUN + 700; }

        /** 0..1 along the track. Always moves forward; the winner is exactly 1 at u = 1, everyone else falls short. */
        float prog(int i, float u) {
            if (u <= 1f) {
                float w = 6.2832f * k[i];
                return (1 - d[i]) * (u + a[i] * ((float) Math.sin(w * u + ph[i]) - (float) Math.sin(ph[i])) / w);
            }
            float base = prog(i, 1f);
            return base + (1 - base) * clamp01((u - 1f) / 0.1f);
        }

        public void draw(Ctx c, long t) {
            float u = Math.min(1.2f, t / (float) RUN);
            float lh = c.h() / (float) n;
            int hs = Math.max(4, Math.min(26, (int) lh - 2));
            int nameW = lh >= 10 ? 92 : 0;
            int x0 = c.x() + nameW + 4, fin = c.x() + c.w() - 14, x1 = fin - hs;
            int lead = 0;
            float best = -1;
            for (int i = 0; i < n; i++) { float pr = prog(i, u); if (pr > best) { best = pr; lead = i; } }
            for (int i = 0; i < n; i++) {
                int ly = c.y() + Math.round(i * lh);
                c.g().fill(c.x(), ly, c.x() + c.w(), ly + Math.round(lh), (i & 1) == 0 ? 0x28FFFFFF : 0x12FFFFFF);
                if (nameW > 0) c.text(trim(c, p.get(i).name, nameW - 4), c.x() + 3, ly + (int) (lh - 8) / 2, i == lead ? GOLD : 0xFFC9C6EE);
                float pr = prog(i, u);
                int hx = x0 + Math.round(pr * (x1 - x0));
                int bounce = u < 1f ? (int) Math.round(Math.sin(t / 90.0 + i * 1.7) * Math.min(1.5, lh / 8)) : 0;
                int hy = ly + (int) (lh - hs) / 2 + bounce;
                c.g().fill(x0, ly + (int) lh / 2, hx, ly + (int) lh / 2 + 1, 0x40FFFFFF);
                c.head(p.get(i), hx, hy, hs);
                if (i == lead && u < 1.1f) c.box(hx - 1, hy - 1, hx + hs + 1, hy + hs + 1, GOLD);
            }
            for (int yy = c.y(); yy < c.y() + c.h(); yy += 6) {
                c.g().fill(fin + 2, yy, fin + 6, yy + 3, 0xFFFFFFFF);
                c.g().fill(fin + 6, yy + 3, fin + 10, yy + 6, 0xFFFFFFFF);
            }
        }
    }

    static String trim(Ctx c, String s, int maxW) {
        while (s.length() > 2 && c.width(s) > maxW) s = s.substring(0, s.length() - 1);
        return s;
    }

    // ================= 2. Free-for-all =================
    static final class Ffa implements Game {
        static final long D = 10500;
        List<Giveaway.Entrant> p;
        int n, win;
        float[] px, py, vx, vy;
        long[] out;

        public void init(List<Giveaway.Entrant> pl, int w, Random r) {
            p = pl; n = pl.size(); win = w;
            px = new float[n]; py = new float[n]; vx = new float[n]; vy = new float[n]; out = new long[n];
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                px[i] = r.nextFloat() * 2f; py[i] = r.nextFloat() * 2f;
                vx[i] = (0.07f + r.nextFloat() * 0.16f) * (r.nextBoolean() ? 1 : -1);
                vy[i] = (0.07f + r.nextFloat() * 0.16f) * (r.nextBoolean() ? 1 : -1);
                out[i] = Long.MAX_VALUE;
                if (i != w) order.add(i);
            }
            Collections.shuffle(order, r);
            long span = D - 3600 - 1500;
            for (int k = 0; k < order.size(); k++) out[order.get(k)] = 1500 + k * span / Math.max(1, order.size());
        }

        public long duration() { return D; }

        public void draw(Ctx c, long t) {
            int hs = Math.max(8, Math.min(30, (int) Math.sqrt(c.w() * (double) c.h() / (n * 7.0))));
            float sec = t / 1000f;
            int alive = 0;
            long lastOut = 0;
            for (int i = 0; i < n; i++) if (out[i] != Long.MAX_VALUE) lastOut = Math.max(lastOut, out[i]);
            for (int i = 0; i < n; i++) {
                if (t < out[i]) alive++;
                if (t >= out[i] + 700) continue;
                int x = c.x() + Math.round(tri(px[i] + vx[i] * sec) * (c.w() - hs));
                int y = c.y() + Math.round(tri(py[i] + vy[i] * sec) * (c.h() - hs));
                if (t >= out[i]) {
                    float pr = (t - out[i]) / 700f;
                    int s = Math.max(2, Math.round(hs * (1 - pr)));
                    int rr = Math.round(hs * (0.6f + pr * 1.6f));
                    c.box(x + hs / 2 - rr, y + hs / 2 - rr, x + hs / 2 + rr, y + hs / 2 + rr, 0xFFFF4F4F);
                    c.head(p.get(i), x + (hs - s) / 2, y - Math.round(pr * 36) + (hs - s) / 2, s);
                } else {
                    c.head(p.get(i), x, y, hs);
                    if (hs >= 18) c.name(p.get(i).name, x + hs / 2, y + hs + 1, 70, 0xFFC9C6EE);
                    if (i == win && t > lastOut + 700) {
                        int pulse = 1 + (int) (Math.sin(t / 120.0) * 1.5 + 1.5);
                        c.box(x - pulse, y - pulse, x + hs + pulse, y + hs + pulse, GOLD);
                    }
                }
            }
            c.text("Alive: " + alive + " / " + n, c.x() + 6, c.y() + 5, 0xFFFFFFFF);
        }
    }

    // ================= 3. Roulette =================
    static final class Roulette implements Game {
        static final long RUN = 7500;
        static final int CELLS = 60, WIN_AT = 48;
        List<Giveaway.Entrant> p;
        int win;
        int[] strip = new int[CELLS];
        float jitter;

        public void init(List<Giveaway.Entrant> pl, int w, Random r) {
            p = pl; win = w;
            int prev = -1;
            for (int i = 0; i < CELLS; i++) {
                int v;
                do { v = r.nextInt(pl.size()); } while (pl.size() > 1 && v == prev);
                strip[i] = v;
                prev = v;
            }
            strip[WIN_AT] = w;
            jitter = (r.nextFloat() - 0.5f) * 0.7f;
        }

        public long duration() { return RUN + 600; }

        public void draw(Ctx c, long t) {
            int cell = Math.max(32, Math.min(72, c.h() / 3));
            int midY = c.y() + c.h() / 2;
            float target = WIN_AT * cell + cell / 2f + jitter * cell;
            float scroll = target * easeOut4(t / (float) RUN);
            int cxm = c.x() + c.w() / 2;
            c.g().fill(c.x(), midY - cell / 2 - 6, c.x() + c.w(), midY + cell / 2 + 6, 0x30FFFFFF);
            int centerCell = Math.round((scroll - cell / 2f) / cell);
            for (int i = 0; i < CELLS; i++) {
                int x = Math.round(cxm - scroll + i * cell);
                if (x + cell < c.x() || x > c.x() + c.w()) continue;
                int hs = cell - 10;
                int x1 = Math.max(x, c.x()), x2 = Math.min(x + cell, c.x() + c.w());
                if (x1 != x || x2 != x + cell) continue; // partially outside: skip instead of spilling over the arena
                Giveaway.Entrant e = p.get(strip[i]);
                c.head(e, x + 5, midY - hs / 2 - 4, hs);
                c.name(e.name, x + cell / 2, midY + hs / 2 + 1, cell - 2, i == centerCell ? 0xFFFFFFFF : 0xFF8F8CB8);
            }
            int edge = Math.max(16, c.w() / 5);
            for (int k = 0; k < edge; k += 2) { // fade the sides
                int a = (int) (0xD0 * (1 - k / (float) edge));
                c.g().fill(c.x() + k, midY - cell / 2 - 6, c.x() + k + 2, midY + cell / 2 + 6, a << 24 | 0x0C0C16);
                c.g().fill(c.x() + c.w() - k - 2, midY - cell / 2 - 6, c.x() + c.w() - k, midY + cell / 2 + 6, a << 24 | 0x0C0C16);
            }
            c.g().fill(cxm - 1, midY - cell / 2 - 14, cxm + 1, midY + cell / 2 + 14, GOLD);
            c.g().fill(cxm - 5, midY - cell / 2 - 14, cxm + 5, midY - cell / 2 - 10, GOLD);
            c.g().fill(cxm - 5, midY + cell / 2 + 10, cxm + 5, midY + cell / 2 + 14, GOLD);
        }
    }

    // ================= 4. Hot Potato =================
    static final class Potato implements Game {
        static final long D = 11000;
        List<Giveaway.Entrant> p;
        int n, win, start;
        long[] elim;
        List<long[]> hops = new ArrayList<>(); // {time, from, to}
        long hopMs = 160;

        public void init(List<Giveaway.Entrant> pl, int w, Random r) {
            p = pl; n = pl.size(); win = w;
            elim = new long[n];
            java.util.Arrays.fill(elim, Long.MAX_VALUE);
            List<Integer> order = new ArrayList<>(), alive = new ArrayList<>();
            for (int i = 0; i < n; i++) { alive.add(i); if (i != w) order.add(i); }
            Collections.shuffle(order, r);
            double per = (D - 800 - 1700) / (double) Math.max(1, n - 1);
            int rounds = order.size();
            hopMs = (long) Math.max(60, Math.min(170, per * 0.16));
            int cur = alive.get(r.nextInt(alive.size()));
            start = cur;
            for (int k = 0; k < rounds; k++) {
                int loser = order.get(k);
                long rs = 800 + (long) (k * per);
                int nh = per >= 1000 ? 4 : per >= 600 ? 3 : per >= 350 ? 2 : 1;
                for (int h = 0; h < nh; h++) {
                    int to;
                    if (h == nh - 1) to = loser;
                    else do { to = alive.get(r.nextInt(alive.size())); } while (alive.size() > 1 && to == cur);
                    hops.add(new long[]{rs + (long) (h * per * 0.7 / nh), cur, to});
                    cur = to;
                }
                elim[loser] = rs + (long) (per * 0.82);
                alive.remove((Integer) loser);
                if (k < rounds - 1) {
                    int nx = alive.get(r.nextInt(alive.size()));
                    hops.add(new long[]{rs + (long) (per * 0.9), cur, nx});
                    cur = nx;
                }
            }
        }

        public long duration() { return D; }

        public void draw(Ctx c, long t) {
            int cx = c.x() + c.w() / 2, cy = c.y() + c.h() / 2;
            int rad = Math.min(c.w(), c.h()) / 2 - 22;
            int hs = Math.max(8, Math.min(34, (int) (2 * Math.PI * rad / n * 0.8)));
            if (n == 1) hs = 34;
            int[][] pos = new int[n][2];
            for (int i = 0; i < n; i++) {
                double ang = -Math.PI / 2 + i * 2 * Math.PI / n;
                pos[i][0] = cx + (int) Math.round(Math.cos(ang) * rad);
                pos[i][1] = cy + (int) Math.round(Math.sin(ang) * rad);
            }
            int alive = 0;
            for (int i = 0; i < n; i++) {
                if (t < elim[i]) alive++;
                if (t >= elim[i] + 700) continue;
                int hx = pos[i][0] - hs / 2, hy = pos[i][1] - hs / 2;
                if (t >= elim[i]) {
                    float pr = (t - elim[i]) / 700f;
                    int rr = Math.round(hs * (0.5f + pr * 2f));
                    int col = pr < 0.5f ? 0xFFFFB02E : 0xFFFF4F4F;
                    c.box(pos[i][0] - rr, pos[i][1] - rr, pos[i][0] + rr, pos[i][1] + rr, col);
                    int s = Math.max(2, Math.round(hs * (1 - pr)));
                    c.head(p.get(i), pos[i][0] - s / 2, pos[i][1] - s / 2, s);
                } else {
                    c.head(p.get(i), hx, hy, hs);
                    if (hs >= 16) c.name(p.get(i).name, pos[i][0], hy + hs + 1, 70, 0xFFC9C6EE);
                }
            }
            // the potato
            int from = start, to = start;
            long since = Long.MAX_VALUE;
            for (long[] h : hops) {
                if (h[0] <= t) { from = (int) h[1]; to = (int) h[2]; since = t - h[0]; } else break;
            }
            float f = since >= hopMs ? 1f : since / (float) hopMs;
            int ex = Math.round(pos[from][0] + (pos[to][0] - pos[from][0]) * f);
            int ey = Math.round(pos[from][1] + (pos[to][1] - pos[from][1]) * f) - (int) (Math.sin(f * Math.PI) * 14);
            if (t < D - 500 || alive > 1) {
                int px = ex - 5 + (cx > ex ? hs / 2 + 2 : -hs / 2 - 2), py = ey - 5;
                boolean flash = (t / 110) % 2 == 0;
                c.g().fill(px, py, px + 10, py + 10, flash ? 0xFFFF7A1A : 0xFFE0A030);
                c.g().fill(px + 4, py - 4, px + 6, py, 0xFFFFFFFF);
                c.g().fill(px + 3, py - 6, px + 7, py - 4, flash ? 0xFFFF4F4F : 0xFFFFD24A);
            }
            c.text("Left: " + alive, c.x() + 6, c.y() + 5, 0xFFFFFFFF);
        }
    }

    // ================= 5. Bracket =================
    static final class Bracket implements Game {
        List<Giveaway.Entrant> p;
        int n, win, size, rounds;
        int[][] slot; // slot[round][i] = player index or -1

        public void init(List<Giveaway.Entrant> pl, int w, Random r) {
            p = pl; n = pl.size(); win = w;
            size = 2;
            while (size < n) size *= 2;
            rounds = Integer.numberOfTrailingZeros(size);
            slot = new int[rounds + 1][];
            for (int i = 0; i <= rounds; i++) { slot[i] = new int[size >> i]; java.util.Arrays.fill(slot[i], -1); }
            int byes = size - n;
            List<int[]> pairs = new ArrayList<>();
            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < n; i++) ids.add(i);
            Collections.shuffle(ids, r);
            int q = 0;
            for (int b = 0; b < byes; b++) pairs.add(new int[]{ids.get(q++), -1});
            while (q < n) { pairs.add(new int[]{ids.get(q), ids.get(q + 1)}); q += 2; }
            Collections.shuffle(pairs, r);
            for (int j = 0; j < pairs.size(); j++) {
                slot[0][2 * j] = pairs.get(j)[0];
                slot[0][2 * j + 1] = pairs.get(j)[1];
            }
            for (int rd = 0; rd < rounds; rd++) {
                for (int j = 0; j < slot[rd].length / 2; j++) {
                    int a = slot[rd][2 * j], b = slot[rd][2 * j + 1];
                    int res = a < 0 ? b : b < 0 ? a : a == w ? a : b == w ? b : (r.nextBoolean() ? a : b);
                    slot[rd + 1][j] = res;
                }
            }
        }

        public long duration() { return 1500 + rounds * 1700L; }

        long revealAt(int rd) { return 900 + rd * 1700L; } // when round rd's winners move on

        public void draw(Ctx c, long t) {
            int cols = rounds + 1, colW = c.w() / cols;
            for (int col = 0; col <= rounds; col++) {
                int slots = size >> col;
                float sh = c.h() / (float) slots;
                int hs = Math.max(4, Math.min(28, Math.min((int) sh - 2, colW - 26)));
                boolean shown = col == 0 || t >= revealAt(col - 1);
                int x = c.x() + col * colW + 6;
                for (int i = 0; i < slots; i++) {
                    int pi = slot[col][i];
                    if (pi < 0 || !shown) continue;
                    int y = c.y() + Math.round(i * sh + (sh - hs) / 2);
                    c.head(p.get(pi), x, y, hs);
                    boolean lost = col < rounds && t >= revealAt(col) && slot[col + 1][i / 2] != pi;
                    if (lost) c.g().fill(x, y, x + hs, y + hs, 0xB0000000);
                    else if (pi == win && col == rounds) c.box(x - 2, y - 2, x + hs + 2, y + hs + 2, GOLD);
                    if (hs >= 16 && col < rounds && !lost) c.name(p.get(pi).name, x + hs / 2, y + hs, colW - 4, 0xFFC9C6EE);
                    if (col < rounds && t >= revealAt(col) && !lost) {
                        // connector to the next round
                        int j = i / 2;
                        float nsh = c.h() / (float) (slots / 2);
                        int ny = c.y() + Math.round(j * nsh + nsh / 2);
                        int mx = c.x() + (col + 1) * colW + 1;
                        int cy2 = y + hs / 2;
                        c.g().fill(x + hs, cy2, mx, cy2 + 1, 0xFFFFD24A);
                        c.g().fill(mx, Math.min(cy2, ny), mx + 1, Math.max(cy2, ny) + 1, 0xFFFFD24A);
                    }
                }
            }
            int rd = 0;
            while (rd < rounds && t >= revealAt(rd)) rd++;
            String label = rd >= rounds ? "Final done" : rd == rounds - 1 ? "Final" : rd == rounds - 2 && rounds > 2 ? "Semi-finals" : "Round " + (rd + 1) + " of " + rounds;
            c.text(label, c.x() + 6, c.y() + 4, 0xFFFFFFFF);
        }
    }

    // ================= 6. High Roll =================
    static final class HighRoll implements Game {
        static final long D = 9500;
        List<Giveaway.Entrant> p;
        int n, win;
        int[] roll;
        long[] lock;

        public void init(List<Giveaway.Entrant> pl, int w, Random r) {
            p = pl; n = pl.size(); win = w;
            roll = new int[n];
            lock = new long[n];
            int top = 85 + r.nextInt(16);
            for (int i = 0; i < n; i++) roll[i] = i == w ? top : 1 + r.nextInt(top - 1);
            Integer[] idx = new Integer[n];
            for (int i = 0; i < n; i++) idx[i] = i;
            java.util.Arrays.sort(idx, (x, y) -> i2(roll[x], roll[y], x, y, w));
            long span = D - 2800 - 1400;
            for (int k = 0; k < n; k++) lock[idx[k]] = 1400 + k * span / Math.max(1, n - 1);
            lock[w] = D - 1000;
        }

        private static int i2(int a, int b, int x, int y, int w) {
            if (x == w) return 1;
            if (y == w) return -1;
            return Integer.compare(a, b);
        }

        public long duration() { return D; }

        public void draw(Ctx c, long t) {
            Grid gr = new Grid(c, n);
            int hs = gr.cs >= 26 ? gr.cs - 16 : gr.cs - 4;
            boolean nums = gr.cs >= 26;
            for (int i = 0; i < n; i++) {
                int x = gr.x(i), y = gr.y(i);
                boolean locked = t >= lock[i];
                boolean top = locked && i == win && t >= D - 1000;
                c.g().fill(x + 1, y + 1, x + gr.cs - 1, y + gr.cs - 1, locked ? 0x30FFFFFF : 0x18FFFFFF);
                c.head(p.get(i), x + (gr.cs - hs) / 2, y + 2, hs);
                if (nums) {
                    int shown = locked ? roll[i] : 1 + (int) (((t / 55) * 37 + i * 91L) % 100);
                    String s = String.valueOf(shown);
                    c.text(s, x + (gr.cs - c.width(s)) / 2, y + hs + 5, locked ? (top ? GOLD : 0xFFB8F0C8) : 0xFF8F8CB8);
                } else if (locked) {
                    c.g().fill(x + 1, y + gr.cs - 3, x + gr.cs - 1, y + gr.cs - 1, 0xFF4FD8A0);
                }
                if (top) c.box(x, y, x + gr.cs, y + gr.cs, GOLD);
            }
        }
    }

    // ================= 7. Spotlight =================
    static final class Spotlight implements Game {
        List<Giveaway.Entrant> p;
        int n, win;
        int[] seq;
        long[] at;

        public void init(List<Giveaway.Entrant> pl, int w, Random r) {
            p = pl; n = pl.size(); win = w;
            int steps = n == 1 ? 1 : 38;
            seq = new int[steps];
            at = new long[steps];
            long tt = 700;
            int prev = -1;
            for (int k = 0; k < steps; k++) {
                int v;
                if (k == steps - 1) v = w;
                else do { v = r.nextInt(n); } while (n > 1 && (v == prev || (n > 2 && k == steps - 2 && v == w)));
                seq[k] = v;
                prev = v;
                at[k] = tt;
                float f = k / (float) steps;
                tt += (long) (60 + 460 * f * f * f);
            }
        }

        public long duration() { return at[at.length - 1] + 900; }

        public void draw(Ctx c, long t) {
            Grid gr = new Grid(c, n);
            int hs = Math.max(4, gr.cs - 8);
            int cur = -1, prev = -1;
            for (int k = 0; k < seq.length; k++) { if (at[k] <= t) { prev = cur; cur = seq[k]; } else break; }
            boolean end = t >= at[at.length - 1];
            for (int i = 0; i < n; i++) {
                int x = gr.x(i), y = gr.y(i);
                c.g().fill(x + 1, y + 1, x + gr.cs - 1, y + gr.cs - 1, 0x18FFFFFF);
                c.head(p.get(i), x + (gr.cs - hs) / 2, y + (gr.cs - hs) / 2, hs);
                if (cur >= 0 && i != cur) c.g().fill(x + 1, y + 1, x + gr.cs - 1, y + gr.cs - 1, 0x88000000);
            }
            if (prev >= 0 && !end) c.box(gr.x(prev), gr.y(prev), gr.x(prev) + gr.cs, gr.y(prev) + gr.cs, 0x80FFD24A);
            if (cur >= 0) {
                int x = gr.x(cur), y = gr.y(cur);
                int pulse = end ? (int) (Math.sin(t / 110.0) * 1.5 + 1.5) : 0;
                c.box(x - pulse, y - pulse, x + gr.cs + pulse, y + gr.cs + pulse, GOLD);
                c.box(x + 1 - pulse, y + 1 - pulse, x + gr.cs - 1 + pulse, y + gr.cs - 1 + pulse, GOLD);
                if (gr.cs >= 34) c.name(p.get(cur).name, x + gr.cs / 2, y + gr.cs - 9, gr.cs, 0xFFFFFFFF);
            }
        }
    }
}
