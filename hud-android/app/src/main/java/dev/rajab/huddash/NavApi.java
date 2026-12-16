package dev.rajab.huddash;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Routing (public OSRM server) and place search (OSM Nominatim). Both are free services that
 * ask for light use and an identifying User-Agent; requests are only made on user action
 * and when rerouting. Blocking calls: never on the main thread.
 */
final class NavApi {
    private static final String OSRM = "https://router.project-osrm.org/route/v1/driving/";
    private static final String NOMINATIM = "https://nominatim.openstreetmap.org/search";

    static final class Place {
        final String name, address;
        final double lat, lon;

        Place(String name, String address, double lat, double lon) {
            this.name = name;
            this.address = address;
            this.lat = lat;
            this.lon = lon;
        }
    }

    private NavApi() {}

    /** Route from (lat, lon) heading {@code bearing} (NaN if unknown) to the destination. */
    static Route route(double lat, double lon, double bearing, double toLat, double toLon) throws IOException {
        String url = String.format(Locale.ROOT, "%s%.6f,%.6f;%.6f,%.6f?overview=full&geometries=polyline6&steps=true",
                OSRM, lon, lat, toLon, toLat);
        if (!Double.isNaN(bearing)) url += String.format(Locale.ROOT, "&bearings=%d,60;", Math.round(bearing) % 360);
        return parseRoute(get(url));
    }

    static Route parseRoute(String json) throws IOException {
        try {
            JSONObject o = new JSONObject(json);
            if (!"Ok".equals(o.optString("code"))) {
                throw new IOException("NoRoute".equals(o.optString("code")) ? "no route found" : o.optString("message", o.optString("code")));
            }
            JSONObject r = o.getJSONArray("routes").getJSONObject(0);
            double[][] pts = Route.decodePolyline(r.getString("geometry"), 6);
            JSONArray legs = r.getJSONArray("legs");
            double total = 0;
            List<double[]> raw = new ArrayList<>();
            List<JSONObject> stepJson = new ArrayList<>();
            for (int l = 0; l < legs.length(); l++) {
                JSONArray steps = legs.getJSONObject(l).getJSONArray("steps");
                for (int i = 0; i < steps.length(); i++) {
                    JSONObject s = steps.getJSONObject(i);
                    raw.add(new double[] {total});
                    stepJson.add(s);
                    total += s.optDouble("distance", 0);
                }
            }
            if (pts[0].length < 2 || stepJson.isEmpty()) throw new IOException("empty route");
            // Step distances and the decoded polyline differ slightly; scale onto the polyline.
            double length = 0;
            for (int i = 1; i < pts[0].length; i++) length += Route.distance(pts[0][i - 1], pts[1][i - 1], pts[0][i], pts[1][i]);
            double k = total > 0 ? length / total : 1;
            List<Route.Step> steps = new ArrayList<>();
            for (int i = 0; i < stepJson.size(); i++) {
                JSONObject s = stepJson.get(i);
                JSONObject m = s.getJSONObject("maneuver");
                String name = s.optString("name", "");
                if (name.isEmpty()) name = s.optString("ref", "");
                if (name.isEmpty()) name = s.optString("rotary_name", "");
                steps.add(new Route.Step(m.optString("type", "turn"), m.optString("modifier", ""), name,
                        m.optInt("exit", 0), raw.get(i)[0] * k));
            }
            return new Route(pts[0], pts[1], steps, r.optDouble("duration", 0));
        } catch (JSONException | IllegalArgumentException e) {
            throw new IOException("bad route reply", e);
        }
    }

    /** Half-widths in degrees of the nearby search boxes, tried in order (~10 km, ~50 km). */
    private static final double[] NEARBY_BOXES = {0.1, 0.5};

    /**
     * Place search. With a position, only places inside a box around it are returned, widening
     * the box (then searching everywhere) until something is found; results are nearest first.
     */
    static List<Place> search(String q, double lat, double lon) throws IOException {
        String base = NOMINATIM + "?format=jsonv2&limit=10&q=" + URLEncoder.encode(q, "UTF-8");
        if (Double.isNaN(lat)) return parsePlaces(nominatim(base));
        for (double d : NEARBY_BOXES) {
            List<Place> found = parsePlaces(nominatim(base + String.format(Locale.ROOT,
                    "&bounded=1&viewbox=%.4f,%.4f,%.4f,%.4f", lon - d, lat + d, lon + d, lat - d)));
            if (!found.isEmpty()) return nearestFirst(found, lat, lon);
        }
        return nearestFirst(parsePlaces(nominatim(base)), lat, lon);
    }

    static List<Place> nearestFirst(List<Place> places, double lat, double lon) {
        List<Place> out = new ArrayList<>(places);
        out.sort((a, b) -> Double.compare(Route.distance(lat, lon, a.lat, a.lon), Route.distance(lat, lon, b.lat, b.lon)));
        return out;
    }

    private static long lastNominatim;

    /** Nominatim allows at most one request per second, across all searches. */
    private static synchronized String nominatim(String url) throws IOException {
        long wait = lastNominatim + 1100 - System.currentTimeMillis();
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }
        try {
            return get(url);
        } finally {
            lastNominatim = System.currentTimeMillis();
        }
    }

    static List<Place> parsePlaces(String json) throws IOException {
        try {
            JSONArray a = new JSONArray(json);
            List<Place> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                String display = o.optString("display_name", "");
                String name = o.optString("name", "");
                if (name.isEmpty()) name = display.contains(",") ? display.substring(0, display.indexOf(',')) : display;
                String address = display.startsWith(name + ", ") ? display.substring(name.length() + 2) : display;
                out.add(new Place(name, address, Double.parseDouble(o.getString("lat")), Double.parseDouble(o.getString("lon"))));
            }
            return out;
        } catch (JSONException | NumberFormatException e) {
            throw new IOException("bad search reply", e);
        }
    }

    private static final Pattern URL_IN_TEXT = Pattern.compile("https?://\\S+");
    private static final Pattern LATLON = Pattern.compile("(-?\\d{1,2}(?:\\.\\d+)?)\\s*,\\s*(-?\\d{1,3}(?:\\.\\d+)?)");
    private static final Pattern GMAPS_PLACE = Pattern.compile("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)");
    private static final Pattern GMAPS_AT = Pattern.compile("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+)");
    private static final Pattern QUERY_COORDS = Pattern.compile(
            "[?&](?:q|query|ll|daddr|destination|center)=(?:loc:)?(-?\\d{1,2}(?:\\.\\d+)?)\\s*,\\s*(-?\\d{1,3}(?:\\.\\d+)?)");

    /** A shared destination: coordinates if they could be found, otherwise a search query. */
    static final class Shared {
        final String name;
        final double lat, lon;

        Shared(String name, double lat, double lon) {
            this.name = name;
            this.lat = lat;
            this.lon = lon;
        }

        boolean hasCoords() {
            return !Double.isNaN(lat);
        }
    }

    /**
     * Parses shared text or a geo:/google.navigation: URI without network access.
     * Google Maps' share text is "Name\nAddress\nhttps://maps.app.goo.gl/..."; short links
     * need {@link #resolve} to find coordinates.
     */
    static Shared parseShared(String text) {
        text = text.trim();
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.startsWith("geo:") || lower.startsWith("google.navigation:")) {
            String uri = decode(text);
            String label = "";
            Matcher lm = Pattern.compile("\\(([^)]*)\\)").matcher(uri);
            if (lm.find()) label = lm.group(1).trim();
            int qi = uri.indexOf("q=");
            String q = qi >= 0 ? uri.substring(qi + 2).replaceAll("\\(.*$", "").split("&")[0].trim() : "";
            Matcher m = LATLON.matcher(q);
            if (m.lookingAt()) return coords(label.isEmpty() ? "Shared location" : label, m.group(1), m.group(2));
            if (lower.startsWith("geo:")) {
                m = LATLON.matcher(uri.substring(4));
                if (m.lookingAt() && !(Double.parseDouble(m.group(1)) == 0 && Double.parseDouble(m.group(2)) == 0)) {
                    return coords(label.isEmpty() ? (q.isEmpty() ? "Shared location" : q) : label, m.group(1), m.group(2));
                }
            }
            return new Shared(label.isEmpty() ? q.replace('+', ' ').trim() : label, Double.NaN, Double.NaN);
        }
        String name = text;
        Matcher u = URL_IN_TEXT.matcher(text);
        String url = null;
        if (u.find()) {
            url = u.group();
            name = text.substring(0, u.start()).trim();
        }
        String first = name.split("\n")[0].trim();
        if (url != null) {
            double[] c = coordsInUrl(url);
            if (c != null) return new Shared(first.isEmpty() ? "Shared location" : first, c[0], c[1]);
        }
        Matcher m = LATLON.matcher(first);
        if (m.matches()) return coords("Shared location", m.group(1), m.group(2));
        // Name plus address lines make a good search query.
        return new Shared(name.replace('\n', ' ').replaceAll("\\s+", " ").trim(), Double.NaN, Double.NaN);
    }

    /** Coordinates in a (decoded) map URL, or null. Exact place pins win over the map view. */
    static double[] coordsInUrl(String url) {
        String d = decode(decode(url));
        for (Pattern p : new Pattern[] {GMAPS_PLACE, QUERY_COORDS, GMAPS_AT}) {
            Matcher m = p.matcher(d);
            if (m.find()) {
                double la = Double.parseDouble(m.group(1)), lo = Double.parseDouble(m.group(2));
                if (Math.abs(la) <= 90 && Math.abs(lo) <= 180) return new double[] {la, lo};
            }
        }
        return null;
    }

    /** Follows short-link redirects (e.g. maps.app.goo.gl) looking for coordinates. Network. */
    static double[] resolve(String text) throws IOException {
        Matcher u = URL_IN_TEXT.matcher(text);
        if (!u.find()) return null;
        String url = u.group();
        for (int hop = 0; hop < 6 && url != null; hop++) {
            double[] c = coordsInUrl(url);
            if (c != null) return c;
            HttpURLConnection c2 = open(url);
            c2.setInstanceFollowRedirects(false);
            try {
                int code = c2.getResponseCode();
                String next = c2.getHeaderField("Location");
                if (code / 100 != 3 || next == null) return null;
                url = new URL(new URL(url), next).toString();
            } finally {
                c2.disconnect();
            }
        }
        return null;
    }

    private static Shared coords(String name, String la, String lo) {
        return new Shared(name, Double.parseDouble(la), Double.parseDouble(lo));
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (IllegalArgumentException | java.io.UnsupportedEncodingException e) {
            return s;
        }
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("User-Agent", Tiles.USER_AGENT);
        c.setRequestProperty("Accept-Language", Locale.getDefault().toLanguageTag());
        return c;
    }

    private static String get(String url) throws IOException {
        HttpURLConnection c = open(url);
        try {
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (in == null) throw new IOException("HTTP " + code);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > 8_000_000) throw new IOException("reply too large");
            }
            String body = out.toString(StandardCharsets.UTF_8.name());
            // OSRM sends JSON with its error codes on 400; let the parser report those.
            if (code >= 400 && !body.trim().startsWith("{")) throw new IOException("HTTP " + code);
            return body;
        } finally {
            c.disconnect();
        }
    }
}
