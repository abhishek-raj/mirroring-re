package dev.rajab.huddash;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** A driving route (polyline plus turn steps) and the maths to follow it. No Android types. */
final class Route {
    static final class Step {
        final String type, modifier, name;
        /** Roundabout exit number, 0 if none. */
        final int exit;
        /** Metres from the start of the route to this manoeuvre. */
        final double along;

        Step(String type, String modifier, String name, int exit, double along) {
            this.type = type;
            this.modifier = modifier;
            this.name = name;
            this.exit = exit;
            this.along = along;
        }
    }

    /** Where the car is relative to the route. */
    static final class Progress {
        /** Metres along the route of the nearest point. */
        final double along;
        /** Metres from the route. */
        final double off;
        /** Index into steps of the next manoeuvre (the last step is "arrive"). */
        final int next;
        final double toNext;
        final double remaining;
        final double remainingSeconds;

        Progress(double along, double off, int next, double toNext, double remaining, double remainingSeconds) {
            this.along = along;
            this.off = off;
            this.next = next;
            this.toNext = toNext;
            this.remaining = remaining;
            this.remainingSeconds = remainingSeconds;
        }
    }

    final double[] lat, lon;
    /** Cumulative metres at each polyline point. */
    final double[] cum;
    final List<Step> steps;
    final double duration;

    Route(double[] lat, double[] lon, List<Step> steps, double duration) {
        if (lat.length < 2 || lat.length != lon.length || steps.isEmpty()) {
            throw new IllegalArgumentException("route needs 2+ points and steps");
        }
        this.lat = lat;
        this.lon = lon;
        this.steps = Collections.unmodifiableList(new ArrayList<>(steps));
        this.duration = duration;
        cum = new double[lat.length];
        for (int i = 1; i < lat.length; i++) cum[i] = cum[i - 1] + distance(lat[i - 1], lon[i - 1], lat[i], lon[i]);
    }

    double length() {
        return cum[cum.length - 1];
    }

    double destLat() {
        return lat[lat.length - 1];
    }

    double destLon() {
        return lon[lon.length - 1];
    }

    /**
     * Snaps a position onto the route. Segments near {@code hint} (the previous along value)
     * are preferred so that a road which passes itself doesn't make the position jump.
     */
    Progress progress(double plat, double plon, double hint) {
        double best = Double.MAX_VALUE, bestAlong = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i + 1 < lat.length; i++) {
                if (pass == 0 && (cum[i + 1] < hint - 100 || cum[i] > hint + 1500)) continue;
                double[] r = project(plat, plon, i);
                if (r[0] < best) {
                    best = r[0];
                    bestAlong = r[1];
                }
            }
            if (best < 40) break;
        }
        double along = bestAlong;
        int next = steps.size() - 1;
        for (int i = 0; i < steps.size(); i++) {
            Step s = steps.get(i);
            if (s.type.equals("depart")) continue;
            if (s.along > along + 3) {
                next = i;
                break;
            }
        }
        double remaining = Math.max(0, length() - along);
        double secs = length() > 0 ? duration * remaining / length() : 0;
        return new Progress(along, best, next, Math.max(0, steps.get(next).along - along), remaining, secs);
    }

    /** {distance from segment i in metres, along value of the nearest point}. */
    private double[] project(double plat, double plon, int i) {
        // Local flat projection around the point is accurate enough at route-segment scale.
        double k = Math.cos(Math.toRadians(plat));
        double ax = (lon[i] - plon) * k, ay = lat[i] - plat;
        double bx = (lon[i + 1] - plon) * k, by = lat[i + 1] - plat;
        double dx = bx - ax, dy = by - ay, len2 = dx * dx + dy * dy;
        double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, -(ax * dx + ay * dy) / len2));
        double qx = ax + t * dx, qy = ay + t * dy;
        double d = Math.sqrt(qx * qx + qy * qy) * 111_195.0;
        return new double[] {d, cum[i] + t * (cum[i + 1] - cum[i])};
    }

    /** Great-circle distance in metres. */
    static double distance(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * 6_371_000.0 * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** Decodes a Google encoded polyline; precision 6 for OSRM's polyline6. Returns {lats, lons}. */
    static double[][] decodePolyline(String s, int precision) {
        double f = Math.pow(10, precision);
        List<double[]> pts = new ArrayList<>();
        int i = 0, la = 0, lo = 0;
        while (i < s.length()) {
            int[] r = varint(s, i);
            la += r[0];
            r = varint(s, r[1]);
            lo += r[0];
            i = r[1];
            pts.add(new double[] {la / f, lo / f});
        }
        double[][] out = new double[2][pts.size()];
        for (int k = 0; k < pts.size(); k++) {
            out[0][k] = pts.get(k)[0];
            out[1][k] = pts.get(k)[1];
        }
        return out;
    }

    private static int[] varint(String s, int i) {
        int result = 0, shift = 0, b;
        do {
            if (i >= s.length()) throw new IllegalArgumentException("truncated polyline");
            b = s.charAt(i++) - 63;
            result |= (b & 0x1f) << shift;
            shift += 5;
        } while (b >= 0x20);
        return new int[] {(result & 1) != 0 ? ~(result >> 1) : result >> 1, i};
    }

    /** "250 m", "1.2 km", "15 km". */
    static String formatDistance(double m) {
        if (m < 950) return Math.max(0, Math.round(m / 10) * 10) + " m";
        if (m < 9950) return String.format(Locale.ROOT, "%.1f km", m / 1000);
        return Math.round(m / 1000) + " km";
    }

    /** Spoken form of {@link #formatDistance}. */
    static String speakDistance(double m) {
        if (m < 950) {
            long r = m < 300 ? Math.round(m / 50) * 50 : Math.round(m / 100) * 100;
            return Math.max(50, r) + " metres";
        }
        double km = Math.round(m / 100) / 10.0;
        if (km == 1.0) return "1 kilometre";
        return (km == Math.floor(km) || km >= 10 ? String.valueOf(Math.round(km)) : String.format(Locale.ROOT, "%.1f", km))
                + " kilometres";
    }
}
