package dev.rajab.huddash;

/**
 * Maps HUD touches, as Android delivers them, to HUD screen pixels.
 *
 * <p>The HUD is a Bluetooth touchscreen that Android maps onto the phone's own display.
 * With VDAT angle 90 the HUD reports touches across its whole screen, but in portrait
 * "phone" coordinates, so they are rotated back here. The panel also stops short of its
 * logical range near the edges (see windows-sender/hud_touch.py), so a small margin at each
 * edge maps to the screen edge.
 */
final class TouchMap {
    static final double EDGE = 16.0 / 1024.0;

    private TouchMap() {}

    /**
     * Normalised position in the display's natural (unrotated) orientation, from event
     * coordinates on a display of {@code w}x{@code h} currently at {@code rotation}
     * (Surface.ROTATION_* as 0..3).
     */
    static double[] natural(double x, double y, int w, int h, int rotation) {
        double u = x / w, v = y / h;
        switch (rotation & 3) {
            case 1: return new double[] {1 - v, u};
            case 2: return new double[] {1 - u, 1 - v};
            case 3: return new double[] {v, 1 - u};
            default: return new double[] {u, v};
        }
    }

    /** HUD screen pixels for a natural-orientation position. */
    static float[] toScreen(double nx, double ny) {
        double lx = edge(ny), ly = edge(1 - nx);
        return new float[] {(float) (lx * Layout.W), (float) (ly * Layout.H)};
    }

    static double edge(double v) {
        return Math.max(0.0, Math.min(1.0, (v - EDGE) / (1 - 2 * EDGE)));
    }
}
