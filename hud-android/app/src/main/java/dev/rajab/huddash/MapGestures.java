package dev.rajab.huddash;

/**
 * Touch gestures on the dashboard: zoom buttons, dragging the map, and recentring.
 * Thread-safe; touches arrive on the main thread, rendering reads from the encoder thread.
 */
final class MapGestures {
    static final int DOWN = 0, MOVE = 1, UP = 2;
    static final float DRAG_SLOP = 18f;
    static final long RECENTRE_AFTER_MS = 60_000;

    enum Button { NONE, ZOOM_IN, ZOOM_OUT, RECENTRE, END_NAV, PREV, PLAY_PAUSE, NEXT }

    /** A map centre that differs from the GPS position, or null to follow GPS. */
    private double[] centre;
    private long lastTouch;
    private boolean down, dragging;
    private float downX, downY;
    private double startWX, startWY;
    private int startZ;
    private Button pressed = Button.NONE;
    private float lastX = -1, lastY = -1;
    private volatile boolean endNavShown, mediaShown;

    /** Whether the end-navigation button is on screen (and so touchable). */
    void setEndNavShown(boolean v) {
        endNavShown = v;
    }

    /** Whether the music controls are on screen (and so touchable). */
    void setMediaShown(boolean v) {
        mediaShown = v;
    }

    synchronized boolean panned() {
        return centre != null;
    }

    /** The map centre to draw: the panned centre or the given GPS position (may be null). */
    synchronized double[] centre(double[] gps, long now) {
        if (centre != null && !down && now - lastTouch > RECENTRE_AFTER_MS) centre = null;
        return centre != null ? centre.clone() : gps;
    }

    synchronized Button pressed() {
        return pressed;
    }

    /** Last touch position (for the "show touches" overlay), or null. */
    synchronized float[] lastTouch(long now) {
        return lastX >= 0 && now - lastTouch < 1500 ? new float[] {lastX, lastY} : null;
    }

    /**
     * Handle one touch event at HUD pixels (x, y). {@code gps} is the current position
     * (lat, lon) or null; {@code zoom} the current zoom. Returns the button released, if any.
     */
    synchronized Button touch(int action, float x, float y, double[] gps, int zoom, long now) {
        lastTouch = now;
        lastX = x;
        lastY = y;
        switch (action) {
            case DOWN:
                down = true;
                dragging = false;
                downX = x;
                downY = y;
                pressed = buttonAt(x, y);
                double[] c = centre != null ? centre : gps;
                if (c != null) {
                    startZ = zoom;
                    startWX = Geo.worldX(c[1], zoom);
                    startWY = Geo.worldY(c[0], zoom);
                } else {
                    startZ = -1;
                }
                return Button.NONE;
            case MOVE:
                if (!down) return Button.NONE;
                if (pressed != Button.NONE) {
                    if (buttonAt(x, y) != pressed) pressed = Button.NONE;
                    return Button.NONE;
                }
                if (!dragging && downX >= Layout.PANEL_W && startZ >= 0
                        && Math.hypot(x - downX, y - downY) > DRAG_SLOP) {
                    dragging = true;
                }
                if (dragging) {
                    double wx = startWX - (x - downX), wy = startWY - (y - downY);
                    centre = new double[] {Geo.lat(wy, startZ), Geo.lon(wx, startZ)};
                }
                return Button.NONE;
            default:
                Button released = down && pressed != Button.NONE && buttonAt(x, y) == pressed
                        ? pressed : Button.NONE;
                down = false;
                dragging = false;
                pressed = Button.NONE;
                if (released == Button.RECENTRE) centre = null;
                return released;
        }
    }

    private Button buttonAt(float x, float y) {
        if (Layout.hit(x, y, Layout.BTN_X, Layout.ZOOM_IN_Y)) return Button.ZOOM_IN;
        if (Layout.hit(x, y, Layout.BTN_X, Layout.ZOOM_OUT_Y)) return Button.ZOOM_OUT;
        if (centre != null && Layout.hit(x, y, Layout.BTN_X, Layout.RECENTRE_Y)) return Button.RECENTRE;
        if (endNavShown && Layout.hit(x, y, Layout.END_X, Layout.END_Y)) return Button.END_NAV;
        if (mediaShown) {
            if (Layout.hit(x, y, Layout.PREV_X, Layout.MEDIA_Y, Layout.MEDIA_HIT_R)) return Button.PREV;
            if (Layout.hit(x, y, Layout.PLAY_X, Layout.MEDIA_Y, Layout.MEDIA_HIT_R)) return Button.PLAY_PAUSE;
            if (Layout.hit(x, y, Layout.NEXT_X, Layout.MEDIA_Y, Layout.MEDIA_HIT_R)) return Button.NEXT;
        }
        return Button.NONE;
    }
}
