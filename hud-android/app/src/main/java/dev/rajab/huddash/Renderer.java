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
    }

    private static final int BG = Color.rgb(12, 14, 20);
    private static final int DIM = Color.rgb(170, 180, 200);
    private static final int GREEN = Color.rgb(120, 220, 140);
    private static final int AMBER = Color.rgb(220, 160, 80);
    private static final int LINE = Color.rgb(60, 65, 80);
    private static final int BLUE = Color.rgb(30, 120, 255);

    private final Tiles tiles;
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmap = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat date = new SimpleDateFormat("EEE dd MMM  :ss", Locale.getDefault());
    private final Path path = new Path();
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
        drawPanel(c, s, now);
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
        Fix f = s.fix;
        if (f != null) {
            double kmh = Double.isNaN(f.speed) ? 0 : f.speed * 3.6;
            centred(c, String.valueOf(Math.round(kmh)), Layout.PANEL_W / 2f, 400, 96, GREEN);
            centred(c, "km/h", Layout.PANEL_W / 2f, 470, 36, DIM);
            centred(c, String.format(Locale.ROOT, "%.5f, %.5f", f.lat, f.lon), Layout.PANEL_W / 2f, 560, 22, DIM);
            long age = (now - f.received) / 1000;
            String status = String.format(Locale.ROOT, "%s \u00b1%dm", f.provider, Math.round(f.accuracy));
            if (age >= 10) status += "  (" + age + "s old)";
            centred(c, status, Layout.PANEL_W / 2f, 600, 22, age >= 10 ? AMBER : Color.rgb(120, 130, 150));
        } else {
            centred(c, "no GPS fix", Layout.PANEL_W / 2f, 420, 36, AMBER);
        }
        NowPlaying.Track t = s.track;
        if (t != null) {
            line(c, 628);
            left(c, t.playing ? "\u266b" : "\u2016", 40, 662, 28, t.playing ? GREEN : DIM);
            left(c, fit(t.title, 28, Layout.PANEL_W - 120), 80, 662, 28, Color.WHITE);
            if (!t.artist.isEmpty()) left(c, fit(t.artist, 22, Layout.PANEL_W - 120), 80, 698, 22, DIM);
        }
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
