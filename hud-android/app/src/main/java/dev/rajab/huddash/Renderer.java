package dev.rajab.huddash;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Draws one dashboard frame (a port of hud-dash/hud_dash.py's layout, plus touch buttons). */
final class Renderer {
    static final class State {
        Fix fix;
        String noFixMessage;
        double[] centre;
        boolean panned;
        int zoom;
        String zoomLabel;
        NowPlaying.Track track;
        MapGestures.Button pressed = MapGestures.Button.NONE;
        float[] touchDot;
        Navigator.Snapshot nav;
        /** The end-navigation button was tapped once; the next tap ends navigation. */
        boolean endArmed;
    }

    private static final int BG = Color.rgb(12, 14, 20);
    private static final int DIM = Color.rgb(170, 180, 200);
    private static final int GREEN = Color.rgb(120, 220, 140);
    private static final int AMBER = Color.rgb(220, 160, 80);
    private static final int LINE = Color.rgb(60, 65, 80);
    private static final int BLUE = Color.rgb(30, 120, 255);
    private static final int ROUTE = Color.rgb(70, 160, 255);
    private static final int STREET = Color.rgb(140, 200, 255);

    private final Tiles tiles;
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmap = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat date = new SimpleDateFormat("EEE dd MMM  :ss", Locale.getDefault());
    private final Path path = new Path();
    private final Path head = new Path();
    private final RectF rect = new RectF();

    Renderer(Tiles tiles) {
        this.tiles = tiles;
        text.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
        stroke.setStyle(Paint.Style.STROKE);
    }

    void draw(Canvas c, State s) {
        c.drawColor(BG);
        long now = System.currentTimeMillis();
        if (s.centre != null) {
            drawMap(c, s);
        } else {
            centred(c, s.noFixMessage, Layout.PANEL_W + Layout.MAP_W / 2f, Layout.H / 2f, 36, Color.rgb(200, 200, 200));
        }
        if (s.nav != null) drawNavPanel(c, s, now); else drawPanel(c, s, now);
        if (s.touchDot != null) {
            fill.setColor(Color.argb(160, 255, 60, 200));
            c.drawCircle(s.touchDot[0], s.touchDot[1], 22, fill);
        }
    }

    private void drawPanel(Canvas c, State s, long now) {
        Date d = new Date(now);
        centred(c, clock.format(d), Layout.PANEL_W / 2f, 140, 120, Color.WHITE);
        centred(c, date.format(d), Layout.PANEL_W / 2f, 245, 36, DIM);
        line(c, 300);
        speedAndStatus(c, s.fix, now, 400, 470, 600);
        if (s.fix != null) {
            Fix f = s.fix;
            centred(c, String.format(Locale.ROOT, "%.5f, %.5f", f.lat, f.lon), Layout.PANEL_W / 2f, 560, 22, DIM);
        }
        song(c, s.track, s.pressed);
    }

    private void drawNavPanel(Canvas c, State s, long now) {
        Navigator.Snapshot n = s.nav;
        Route.Progress p = n.progress;
        float cx = Layout.PANEL_W / 2f;
        if (n.route == null || p == null) {
            centred(c, n.message == null ? "" : n.message, cx, 130, 34, AMBER);
            centred(c, fit(n.destName, 28, Layout.PANEL_W - 60), cx, 190, 28, DIM);
        } else {
            Route.Step st = n.route.steps.get(p.next);
            arrow(c, st, 105, 118, 150);
            left(c, fit(Route.formatDistance(p.toNext), 60, Layout.PANEL_W - 200 - 70), 195, 118, 60, Color.WHITE);
            left(c, fit(Guidance.action(st), 34, Layout.PANEL_W - 60), 30, 220, 34, Color.WHITE);
            String sub = s.endArmed ? "Tap \u2715 again to end" : n.message != null ? n.message : st.name;
            int color = s.endArmed || n.message != null ? AMBER : STREET;
            if (!sub.isEmpty()) left(c, fit(sub, 30, Layout.PANEL_W - 60), 30, 264, 30, color);
        }
        endButton(c, s.endArmed);
        line(c, 300);
        speedAndStatus(c, s.fix, now, 385, 450, 600);
        Date d = new Date(now);
        if (p != null) {
            centred(c, Route.formatDistance(p.remaining) + "  \u00b7  " + duration(p.remainingSeconds), cx, 512, 32, Color.WHITE);
            centred(c, "arrive " + clock.format(new Date(now + Math.round(p.remainingSeconds * 1000))) + "   \u00b7   now " + clock.format(d),
                    cx, 556, 24, DIM);
        } else {
            centred(c, clock.format(d), cx, 530, 56, Color.WHITE);
        }
        song(c, s.track, s.pressed);
    }

    /** Speed (number at y1, unit at y2) and GPS status at y4; "no GPS fix" otherwise. */
    private void speedAndStatus(Canvas c, Fix f, long now, float y1, float y2, float y4) {
        float cx = Layout.PANEL_W / 2f;
        if (f != null) {
            double kmh = Double.isNaN(f.speed) ? 0 : f.speed * 3.6;
            centred(c, String.valueOf(Math.round(kmh)), cx, y1, 96, GREEN);
            centred(c, "km/h", cx, y2, 36, DIM);
            long age = (now - f.received) / 1000;
            String status = String.format(Locale.ROOT, "%s \u00b1%dm", f.provider, Math.round(f.accuracy));
            if (age >= 10) status += "  (" + age + "s old)";
            centred(c, status, cx, y4, 22, age >= 10 ? AMBER : Color.rgb(120, 130, 150));
        } else {
            centred(c, "no GPS fix", cx, (y1 + y2) / 2, 36, AMBER);
        }
    }

    /** Song title and artist, with previous / play-pause / next buttons below. */
    private void song(Canvas c, NowPlaying.Track t, MapGestures.Button pressed) {
        if (t == null) return;
        line(c, 618);
        String label = t.artist.isEmpty() ? t.title : t.title + "  \u00b7  " + t.artist;
        centred(c, fit(label, 24, Layout.PANEL_W - 60), Layout.PANEL_W / 2f, 641, 24, t.playing ? Color.WHITE : DIM);
        mediaButton(c, Layout.PREV_X, pressed == MapGestures.Button.PREV);
        mediaButton(c, Layout.PLAY_X, pressed == MapGestures.Button.PLAY_PAUSE);
        mediaButton(c, Layout.NEXT_X, pressed == MapGestures.Button.NEXT);
        float y = Layout.MEDIA_Y, s = 11;
        fill.setColor(Color.WHITE);
        // Previous: bar and left-pointing triangle.
        c.drawRect(Layout.PREV_X - s - 3, y - s, Layout.PREV_X - s + 1, y + s, fill);
        triangle(c, Layout.PREV_X + s, y, -1, s);
        // Next: right-pointing triangle and bar.
        triangle(c, Layout.NEXT_X - s, y, 1, s);
        c.drawRect(Layout.NEXT_X + s - 1, y - s, Layout.NEXT_X + s + 3, y + s, fill);
        if (t.playing) {
            c.drawRect(Layout.PLAY_X - 9, y - s, Layout.PLAY_X - 3, y + s, fill);
            c.drawRect(Layout.PLAY_X + 3, y - s, Layout.PLAY_X + 9, y + s, fill);
        } else {
            triangle(c, Layout.PLAY_X - 7, y, 1, s + 1);
        }
    }

    private void mediaButton(Canvas c, int x, boolean pressed) {
        fill.setColor(pressed ? Color.rgb(60, 110, 200) : Color.rgb(40, 44, 56));
        c.drawCircle(x, Layout.MEDIA_Y, Layout.MEDIA_R, fill);
    }

    /** Triangle with its flat side at x, pointing right (dir 1) or left (-1), height 2h. */
    private void triangle(Canvas c, float x, float y, int dir, float h) {
        path.reset();
        path.moveTo(x, y - h);
        path.lineTo(x + dir * h * 1.7f, y);
        path.lineTo(x, y + h);
        path.close();
        c.drawPath(path, fill);
    }

    private static String duration(double secs) {
        long min = Math.round(secs / 60);
        if (min < 60) return Math.max(1, min) + " min";
        return String.format(Locale.ROOT, "%d h %02d min", min / 60, min % 60);
    }

    private void endButton(Canvas c, boolean armed) {
        fill.setColor(armed ? Color.rgb(200, 60, 50) : Color.rgb(40, 44, 56));
        c.drawCircle(Layout.END_X, Layout.END_Y, Layout.END_R, fill);
        centred(c, "\u2715", Layout.END_X, Layout.END_Y, 30, Color.WHITE);
    }

    /** Manoeuvre arrow in a box of {@code size} centred on (cx, cy). */
    private void arrow(Canvas c, Route.Step st, float cx, float cy, float size) {
        String m = st.modifier == null ? "" : st.modifier;
        stroke.setColor(Color.WHITE);
        stroke.setStrokeWidth(size * 0.12f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        fill.setColor(Color.WHITE);
        float bottom = cy + size * 0.45f;
        if (st.type.equals("arrive")) {
            float r = size * 0.22f, py = cy - size * 0.1f;
            path.reset();
            path.moveTo(cx - r * 0.9f, py + r * 0.45f);
            path.lineTo(cx, cy + size * 0.42f);
            path.lineTo(cx + r * 0.9f, py + r * 0.45f);
            path.close();
            c.drawPath(path, fill);
            c.drawCircle(cx, py, r, fill);
            fill.setColor(BG);
            c.drawCircle(cx, py, r * 0.42f, fill);
        } else if (m.equals("uturn")) {
            float w = size * 0.2f, top = cy - size * 0.2f;
            path.reset();
            path.moveTo(cx + w, bottom);
            path.lineTo(cx + w, top);
            rect.set(cx - w, top - w, cx + w, top + w);
            path.arcTo(rect, 0, -180, false);
            path.lineTo(cx - w, cy + size * 0.12f);
            c.drawPath(path, stroke);
            arrowHead(c, cx - w, cy + size * 0.3f, 180, size);
        } else if (st.type.startsWith("roundabout") || st.type.startsWith("rotary") || st.type.startsWith("exit r")) {
            double a = Math.toRadians(angle(m));
            float r = size * 0.2f;
            c.drawLine(cx, bottom, cx, cy + r, stroke);
            c.drawCircle(cx, cy, r, stroke);
            float ex = (float) (cx + size * 0.34 * Math.sin(a)), ey = (float) (cy - size * 0.34 * Math.cos(a));
            c.drawLine((float) (cx + r * Math.sin(a)), (float) (cy - r * Math.cos(a)), ex, ey, stroke);
            arrowHead(c, (float) (cx + size * 0.46 * Math.sin(a)), (float) (cy - size * 0.46 * Math.cos(a)), angle(m), size);
        } else {
            double deg = angle(m), a = Math.toRadians(deg);
            float jy = deg == 0 ? cy : cy + size * 0.08f;
            float len = deg == 0 ? size * 0.3f : size * 0.26f;
            float ex = (float) (cx + len * Math.sin(a)), ey = (float) (jy - len * Math.cos(a));
            path.reset();
            path.moveTo(cx, bottom);
            path.lineTo(cx, jy);
            path.lineTo(ex, ey);
            c.drawPath(path, stroke);
            float tip = size * 0.14f;
            arrowHead(c, (float) (ex + tip * Math.sin(a)), (float) (ey - tip * Math.cos(a)), deg, size);
        }
        stroke.setStrokeCap(Paint.Cap.BUTT);
        stroke.setStrokeJoin(Paint.Join.MITER);
    }

    /** Filled arrow head with its tip at (x, y), pointing at {@code deg} (0 = up, clockwise). */
    private void arrowHead(Canvas c, float x, float y, double deg, float size) {
        double a = Math.toRadians(deg);
        float h = size * 0.24f, w = size * 0.2f;
        float sx = (float) Math.sin(a), sy = (float) -Math.cos(a);
        float bx = x - sx * h, by = y - sy * h;
        head.reset();
        head.moveTo(x, y);
        head.lineTo(bx - sy * w, by + sx * w);
        head.lineTo(bx + sy * w, by - sx * w);
        head.close();
        fill.setColor(Color.WHITE);
        c.drawPath(head, fill);
    }

    private static double angle(String modifier) {
        switch (modifier) {
            case "slight right": return 45;
            case "right": return 90;
            case "sharp right": return 135;
            case "slight left": return -45;
            case "left": return -90;
            case "sharp left": return -135;
            default: return 0;
        }
    }

    private void drawRoute(Canvas c, Route r, double along, int z, double left, double top) {
        int i = 1;
        while (i < r.cum.length - 1 && r.cum[i] <= along) i++;
        double seg = r.cum[i] - r.cum[i - 1];
        double t = seg > 0 ? Math.max(0, Math.min(1, (along - r.cum[i - 1]) / seg)) : 0;
        double sLat = r.lat[i - 1] + t * (r.lat[i] - r.lat[i - 1]), sLon = r.lon[i - 1] + t * (r.lon[i] - r.lon[i - 1]);
        path.reset();
        float px = (float) (Layout.PANEL_W + Geo.worldX(sLon, z) - left), py = (float) (Geo.worldY(sLat, z) - top);
        path.moveTo(px, py);
        for (; i < r.lat.length; i++) {
            float x = (float) (Layout.PANEL_W + Geo.worldX(r.lon[i], z) - left), y = (float) (Geo.worldY(r.lat[i], z) - top);
            if (i < r.lat.length - 1 && Math.abs(x - px) + Math.abs(y - py) < 3) continue;
            path.lineTo(x, y);
            px = x;
            py = y;
        }
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(Color.rgb(10, 40, 90));
        stroke.setStrokeWidth(15);
        c.drawPath(path, stroke);
        stroke.setColor(ROUTE);
        stroke.setStrokeWidth(9);
        c.drawPath(path, stroke);
        stroke.setStrokeCap(Paint.Cap.BUTT);
        stroke.setStrokeJoin(Paint.Join.MITER);
        float dx = (float) (Layout.PANEL_W + Geo.worldX(r.destLon(), z) - left), dy = (float) (Geo.worldY(r.destLat(), z) - top);
        fill.setColor(Color.rgb(230, 60, 60));
        c.drawCircle(dx, dy, 13, fill);
        stroke.setColor(Color.WHITE);
        stroke.setStrokeWidth(4);
        c.drawCircle(dx, dy, 13, stroke);
    }

    private void drawMap(Canvas c, State s) {
        int z = s.zoom, n = 1 << z;
        double cx = Geo.worldX(s.centre[1], z), cy = Geo.worldY(s.centre[0], z);
        double left = cx - Layout.MAP_W / 2.0, top = cy - Layout.H / 2.0;
        c.save();
        c.clipRect(Layout.PANEL_W, 0, Layout.W, Layout.H);
        fill.setColor(Color.rgb(40, 44, 52));
        c.drawRect(Layout.PANEL_W, 0, Layout.W, Layout.H, fill);
        for (int ty = (int) Math.floor(top / 256); ty <= (int) Math.floor((top + Layout.H) / 256); ty++) {
            if (ty < 0 || ty >= n) continue;
            for (int tx = (int) Math.floor(left / 256); tx <= (int) Math.floor((left + Layout.MAP_W) / 256); tx++) {
                Bitmap b = tiles.get(z, Math.floorMod(tx, n), ty);
                if (b == null) continue;
                float x = (float) (Layout.PANEL_W + tx * 256 - left), y = (float) (ty * 256 - top);
                rect.set(x, y, x + 256, y + 256);
                c.drawBitmap(b, null, rect, bitmap);
            }
        }
        Navigator.Snapshot nav = s.nav;
        if (nav != null && nav.route != null) {
            drawRoute(c, nav.route, nav.progress == null ? 0 : nav.progress.along, z, left, top);
        }
        Fix f = s.fix;
        if (f != null) {
            float mx = (float) (Layout.PANEL_W + Geo.worldX(f.lon, z) - left);
            float my = (float) (Geo.worldY(f.lat, z) - top);
            marker(c, f, mx, my);
        }
        c.restore();

        text.setTextSize(22);
        text.setTextAlign(Paint.Align.RIGHT);
        text.setColor(Color.rgb(20, 20, 20));
        c.drawText("\u00a9 OpenStreetMap contributors", Layout.W - 10, Layout.H - 10, text);
        // The zoom label sits left of the buttons' column so it never covers them.
        text.setColor(Color.rgb(200, 210, 230));
        float w = text.measureText(s.zoomLabel);
        fill.setColor(BG);
        c.drawRect(Layout.W - 12 - w - 8, 6, Layout.W - 4, 44, fill);
        c.drawText(s.zoomLabel, Layout.W - 12, 34, text);
        text.setTextAlign(Paint.Align.LEFT);

        button(c, Layout.ZOOM_IN_Y, "+", s.pressed == MapGestures.Button.ZOOM_IN);
        button(c, Layout.ZOOM_OUT_Y, "\u2212", s.pressed == MapGestures.Button.ZOOM_OUT);
        if (s.panned) button(c, Layout.RECENTRE_Y, "\u25ce", s.pressed == MapGestures.Button.RECENTRE);
    }

    private void marker(Canvas c, Fix f, float cx, float cy) {
        if (!Double.isNaN(f.speed) && f.speed > 1.0 && !Double.isNaN(f.bearing)) {
            double a = Math.toRadians(f.bearing);
            int[][] pts = {{0, 30}, {140, 22}, {180, 8}, {220, 22}};
            path.reset();
            for (int i = 0; i < pts.length; i++) {
                double t = a + Math.toRadians(pts[i][0]);
                float x = (float) (cx + pts[i][1] * Math.sin(t)), y = (float) (cy - pts[i][1] * Math.cos(t));
                if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
            }
            path.close();
            fill.setColor(BLUE);
            c.drawPath(path, fill);
            stroke.setColor(Color.WHITE);
            stroke.setStrokeWidth(3);
            c.drawPath(path, stroke);
        } else {
            fill.setColor(BLUE);
            c.drawCircle(cx, cy, 14, fill);
            stroke.setColor(Color.WHITE);
            stroke.setStrokeWidth(4);
            c.drawCircle(cx, cy, 14, stroke);
        }
    }

    private void button(Canvas c, int y, String label, boolean pressed) {
        fill.setColor(pressed ? Color.argb(235, 60, 110, 200) : Color.argb(215, 12, 14, 20));
        c.drawCircle(Layout.BTN_X, y, Layout.BUTTON_R, fill);
        stroke.setColor(Color.rgb(200, 210, 230));
        stroke.setStrokeWidth(3);
        c.drawCircle(Layout.BTN_X, y, Layout.BUTTON_R, stroke);
        centred(c, label, Layout.BTN_X, y, 48, Color.WHITE);
    }

    private void line(Canvas c, float y) {
        stroke.setColor(LINE);
        stroke.setStrokeWidth(2);
        c.drawLine(40, y, Layout.PANEL_W - 40, y, stroke);
    }

    /** Text centred on (x, y), both horizontally and vertically. */
    private void centred(Canvas c, String s, float x, float y, float size, int color) {
        text.setTextSize(size);
        text.setColor(color);
        text.setTextAlign(Paint.Align.CENTER);
        Paint.FontMetrics m = text.getFontMetrics();
        c.drawText(s, x, y - (m.ascent + m.descent) / 2, text);
        text.setTextAlign(Paint.Align.LEFT);
    }

    /** Text starting at x, vertically centred on y. */
    private void left(Canvas c, String s, float x, float y, float size, int color) {
        text.setTextSize(size);
        text.setColor(color);
        Paint.FontMetrics m = text.getFontMetrics();
        c.drawText(s, x, y - (m.ascent + m.descent) / 2, text);
    }

    private String fit(String s, float size, float width) {
        text.setTextSize(size);
        if (text.measureText(s) <= width) return s;
        int n = text.breakText(s, true, width - text.measureText("\u2026"), null);
        return s.substring(0, Math.max(0, n)).trim() + "\u2026";
    }
}
