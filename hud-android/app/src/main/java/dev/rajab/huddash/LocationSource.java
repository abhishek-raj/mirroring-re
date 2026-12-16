package dev.rajab.huddash;

import android.annotation.SuppressLint;
import android.content.Context;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Looper;
import android.util.Log;

/** GPS every second plus network every 5 s; a fresh GPS fix wins over network. */
final class LocationSource {
    private static final String TAG = "HudLocation";
    static final long GPS_PREFER_MS = 10_000;

    private final LocationManager lm;
    private volatile Fix gps, network;
    private volatile String error;
    private final LocationListener gpsListener = l -> gps = new Fix(l, System.currentTimeMillis());
    private final LocationListener netListener = l -> network = new Fix(l, System.currentTimeMillis());

    LocationSource(Context ctx) {
        lm = ctx.getSystemService(LocationManager.class);
    }

    @SuppressLint("MissingPermission")
    void start(Looper looper) {
        error = null;
        try {
            for (String p : new String[] {LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                Location last = lm.getLastKnownLocation(p);
                if (last != null && System.currentTimeMillis() - last.getTime() < 120_000) {
                    Fix f = new Fix(last, last.getTime());
                    if (p.equals(LocationManager.GPS_PROVIDER)) gps = f; else network = f;
                }
            }
        } catch (SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "last known: " + e);
        }
        request(LocationManager.GPS_PROVIDER, 1000, gpsListener, looper);
        request(LocationManager.NETWORK_PROVIDER, 5000, netListener, looper);
    }

    @SuppressLint("MissingPermission")
    private void request(String provider, long ms, LocationListener l, Looper looper) {
        try {
            lm.requestLocationUpdates(provider, ms, 0f, l, looper);
        } catch (SecurityException e) {
            error = "location permission needed";
            Log.w(TAG, provider + ": " + e);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, provider + " unavailable: " + e);
        }
    }

    void stop() {
        lm.removeUpdates(gpsListener);
        lm.removeUpdates(netListener);
    }

    String error() {
        return error;
    }

    boolean locationEnabled() {
        return lm.isLocationEnabled();
    }

    /** The position to show, or null. */
    Fix get() {
        Fix g = gps, n = network;
        long now = System.currentTimeMillis();
        if (g != null && now - g.received < GPS_PREFER_MS) return g;
        if (g == null) return n;
        if (n == null) return g;
        return n.received > g.received ? n : g;
    }
}
