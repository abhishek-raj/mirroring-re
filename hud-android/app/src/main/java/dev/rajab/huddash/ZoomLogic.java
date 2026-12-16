package dev.rajab.huddash;

/** Map zoom: chosen by speed (with a hold so it doesn't flap), plus a manual offset. */
final class ZoomLogic {
    static final int MIN = 10;
    static final int MAX = 19;
    static final int DEFAULT = 16;
    static final long HOLD_MS = 4000;

    private final boolean autoOn;
    private int auto;
    private int offset;
    private int candidate = -1;
    private long since;

    ZoomLogic(Integer fixed) {
        autoOn = fixed == null;
        auto = fixed == null ? DEFAULT : fixed;
    }

    static int forSpeed(double kmh) {
        if (kmh < 25) return 17;
        if (kmh < 55) return 16;
        if (kmh < 90) return 15;
        return 14;
    }

    synchronized int value() {
        return Math.max(MIN, Math.min(MAX, auto + offset));
    }

    synchronized String label() {
        if (!autoOn) return "zoom " + value();
        if (offset != 0) return String.format(java.util.Locale.ROOT, "zoom %d (auto %+d)", value(), offset);
        return "zoom " + value() + " (auto)";
    }

    synchronized void zoomIn() {
        if (value() < MAX) offset++;
    }

    synchronized void zoomOut() {
        if (value() > MIN) offset--;
    }

    synchronized void resetAuto() {
        offset = 0;
    }

    /** Feed the current speed (m/s, or NaN if unknown) at time {@code nowMs}. */
    synchronized void update(double speedMs, long nowMs) {
        if (!autoOn || Double.isNaN(speedMs)) return;
        int target = forSpeed(speedMs * 3.6);
        if (target == auto) {
            candidate = -1;
        } else if (target != candidate) {
            candidate = target;
            since = nowMs;
        } else if (nowMs - since >= HOLD_MS) {
            auto = target;
            candidate = -1;
        }
    }
}
