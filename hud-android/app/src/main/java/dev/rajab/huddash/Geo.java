package dev.rajab.huddash;

/** Web Mercator pixel maths for 256 px OSM tiles. */
final class Geo {
    private Geo() {}

    static double worldX(double lon, int z) {
        return (lon + 180.0) / 360.0 * 256.0 * (1 << z);
    }

    static double worldY(double lat, int z) {
        double r = Math.toRadians(Math.max(-85.0, Math.min(85.0, lat)));
        double n = 256.0 * (1 << z);
        return (1.0 - Math.log(Math.tan(r) + 1.0 / Math.cos(r)) / Math.PI) / 2.0 * n;
    }

    static double lon(double worldX, int z) {
        return worldX / (256.0 * (1 << z)) * 360.0 - 180.0;
    }

    static double lat(double worldY, int z) {
        double n = Math.PI - 2.0 * Math.PI * worldY / (256.0 * (1 << z));
        return Math.toDegrees(Math.atan(Math.sinh(n)));
    }
}
