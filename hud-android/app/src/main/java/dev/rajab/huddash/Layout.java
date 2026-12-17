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
    /** End-navigation button, top right of the panel (needs a second tap to confirm). */
    static final int END_X = PANEL_W - 50;
    static final int END_Y = 50;
    static final int END_R = 30;
    static final long END_CONFIRM_MS = 4000;
    /** Music controls along the bottom of the panel: previous, play/pause, next. */
    static final int MEDIA_Y = 684;
    static final int MEDIA_R = 28;
    static final int MEDIA_HIT_R = 54;
    static final int PREV_X = 110;
    static final int PLAY_X = PANEL_W / 2;
    static final int NEXT_X = PANEL_W - 110;

    private Layout() {}

    static boolean hit(float x, float y, int cx, int cy) {
        return hit(x, y, cx, cy, HIT_R);
    }

    static boolean hit(float x, float y, int cx, int cy, int r) {
        float dx = x - cx, dy = y - cy;
        return dx * dx + dy * dy <= r * r;
    }
}
