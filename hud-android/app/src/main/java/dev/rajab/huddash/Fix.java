package dev.rajab.huddash;

import android.location.Location;

/** The best current position from GPS and network, shared between threads. */
final class Fix {
    final double lat, lon;
    /** m/s, or NaN */
    final double speed;
    /** degrees, or NaN */
    final double bearing;
    final double accuracy;
    final String provider;
    /** System.currentTimeMillis() when received */
    final long received;

    Fix(Location l, long received) {
        lat = l.getLatitude();
        lon = l.getLongitude();
        speed = l.hasSpeed() ? l.getSpeed() : Double.NaN;
        bearing = l.hasBearing() ? l.getBearing() : Double.NaN;
        accuracy = l.hasAccuracy() ? l.getAccuracy() : 0;
        provider = l.getProvider() == null ? "?" : l.getProvider();
        this.received = received;
    }
}
