package dev.rajab.huddash;

/** Screen layout shared by the renderer and touch handling (HUD pixels). */
final class Layout {
    static final int W = 1280;
    static final int H = 720;
    static final int FPS = 15;
    static final int BITRATE = 2_000_000;
    static final int PANEL_W = 440;
    static final int MAP_W = W - PANEL_W;

    static final int BUTTON_R = 40;
    /** Touch target radius: bigger than the drawing, for use while driving. */
    static final int HIT_R = 64;
    static final int BTN_X = W - 64;
    static final int ZOOM_IN_Y = 250;
    static final int ZOOM_OUT_Y = 360;
    static final int RECENTRE_Y = H - 120;

    private Layout() {}

    static boolean hit(float x, float y, int cx, int cy) {
        float dx = x - cx, dy = y - cy;
        return dx * dx + dy * dy <= HIT_R * HIT_R;
    }
}
