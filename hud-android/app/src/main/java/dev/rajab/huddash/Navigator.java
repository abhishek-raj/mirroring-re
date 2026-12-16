package dev.rajab.huddash;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Turn-by-turn navigation state. Driven from HudService's tick on the main thread; the
 * renderer and the app read {@link #snapshot()} from any thread.
 */
final class Navigator {
    private static final String TAG = "Navigator";
    /** Off the route by more than this (or the GPS accuracy) for OFF_ROUTE_FIXES ticks: reroute. */
    private static final double OFF_ROUTE_M = 50;
    private static final int OFF_ROUTE_TICKS = 4;
    private static final long REROUTE_MIN_MS = 12_000;
    private static final double ARRIVED_M = 30;

    /** Immutable view of the navigation state. */
    static final class Snapshot {
        final String destName;
        /** Shown instead of the turn card when there's no usable route, e.g. "Finding route…". */
        final String message;
        final Route route;
        final Route.Progress progress;

        Snapshot(String destName, String message, Route route, Route.Progress progress) {
            this.destName = destName;
            this.message = message;
            this.route = route;
            this.progress = progress;
        }
    }

    interface Speaker {
        void say(String text);
    }

    static final Navigator INSTANCE = new Navigator();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService net = Executors.newSingleThreadExecutor(r -> new Thread(r, "hud-nav"));
    private final Guidance guidance = new Guidance();
    private volatile Snapshot snapshot;
    private String destName;
    private double destLat, destLon;
    private Route route;
    private double hint;
    private int offTicks;
    private boolean requesting;
    private long lastRequest;
    /** Wait before asking again when there is no route yet. */
    private long retryMs;
    private int generation;
    private Speaker speaker;
    /** Say "Route updated" with the next prompt (speaking it alone would be cut off). */
    private boolean announceReroute;

    private Navigator() {}

    /** Null when not navigating. */
    Snapshot snapshot() {
        return snapshot;
    }

    boolean active() {
        return snapshot != null;
    }

    void setSpeaker(Speaker s) {
        speaker = s;
    }

    /** Main thread. The route is requested on the next position update. */
    void start(String name, double lat, double lon) {
        generation++;
        destName = name == null || name.isEmpty() ? "Destination" : name;
        destLat = lat;
        destLon = lon;
        route = null;
        hint = 0;
        offTicks = 0;
        requesting = false;
        lastRequest = 0;
        retryMs = 0;
        guidance.reset();
        announceReroute = false;
        snapshot = new Snapshot(destName, "Finding route\u2026", null, null);
        Log.i(TAG, "navigation started");
    }

    /** Main thread. */
    void stop() {
        if (snapshot == null) return;
        generation++;
        route = null;
        snapshot = null;
        Log.i(TAG, "navigation stopped");
    }

    /** Main thread, on every tick with the latest fix (may be null). */
    void update(Fix f, long now) {
        if (snapshot == null) return;
        if (f == null) return;
        if (route == null) {
            if (Route.distance(f.lat, f.lon, destLat, destLon) < ARRIVED_M) {
                arrive();
                return;
            }
            if (!requesting && now - lastRequest > retryMs) request(f, now);
            return;
        }
        Route.Progress p = route.progress(f.lat, f.lon, hint);
        double limit = Math.max(OFF_ROUTE_M, Math.min(f.accuracy, 150));
        if (p.off > limit) {
            offTicks++;
        } else {
            offTicks = 0;
            hint = p.along;
        }
        if (offTicks >= OFF_ROUTE_TICKS && !requesting && now - lastRequest > REROUTE_MIN_MS) {
            snapshot = new Snapshot(destName, "Rerouting\u2026", route, p);
            request(f, now);
            return;
        }
        boolean arrived = p.next == route.steps.size() - 1 && p.toNext < ARRIVED_M && p.off <= limit;
        if (arrived || Route.distance(f.lat, f.lon, route.destLat(), route.destLon()) < ARRIVED_M) {
            arrive();
            return;
        }
        if (offTicks == 0) {
            String text = guidance.update(route, p, f.speed);
            if (announceReroute) {
                announceReroute = false;
                text = text == null ? "Route updated" : "Route updated. " + text;
            }
            if (text != null && speaker != null) speaker.say(text);
        }
        snapshot = new Snapshot(destName, requesting ? snapshot.message : null, route, p);
    }

    private void arrive() {
        if (speaker != null) speaker.say("You have arrived");
        stop();
    }

    private void request(Fix f, long now) {
        requesting = true;
        lastRequest = now;
        final int gen = generation;
        final double lat = f.lat, lon = f.lon;
        final double bearing = !Double.isNaN(f.speed) && f.speed > 3 ? f.bearing : Double.NaN;
        final double toLat = destLat, toLon = destLon;
        final boolean reroute = route != null;
        net.execute(() -> {
            Route r = null;
            String error = null;
            try {
                r = NavApi.route(lat, lon, bearing, toLat, toLon);
            } catch (IOException e) {
                Log.w(TAG, "route: " + e.getMessage());
                error = e.getMessage();
            }
            final Route result = r;
            final String err = error;
            main.post(() -> {
                if (gen != generation) return;
                requesting = false;
                if (result != null) {
                    route = result;
                    hint = 0;
                    offTicks = 0;
                    guidance.reset();
                    snapshot = new Snapshot(destName, null, route, route.progress(lat, lon, 0));
                    announceReroute = reroute;
                } else if (route == null) {
                    retryMs = "no route found".equals(err) ? 60_000 : 10_000;
                    snapshot = new Snapshot(destName, "no route found".equals(err) ? "No route found"
                            : "Can't get a route (retrying)", null, null);
                } else {
                    snapshot = new Snapshot(destName, null, route, snapshot.progress);
                }
            });
        });
    }
}
