package dev.rajab.huddash;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import org.junit.Test;

public class LogicTest {
    private static ByteBuffer le(byte[] b) {
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
    }

    @Test
    public void frameRoundTrip() throws IOException {
        byte[] f = Protocol.frame("SYNC", 0x1234, 7, new byte[] {1, 2, 3});
        assertEquals(19, le(f).getInt(0));
        assertEquals('C', f[4]); // token stored reversed
        Protocol.Frame r = Protocol.read(new ByteArrayInputStream(f));
        assertEquals("SYNC", r.name);
        assertEquals(0x1234, r.magic);
        assertEquals(7, r.value);
        assertArrayEquals(new byte[] {1, 2, 3}, r.body);
    }

    @Test
    public void keepaliveEofAndBadLength() throws IOException {
        assertSame(Protocol.KEEPALIVE, Protocol.read(new ByteArrayInputStream(new byte[4])));
        assertNull(Protocol.read(new ByteArrayInputStream(new byte[0])));
        try {
            Protocol.read(new ByteArrayInputStream(new byte[] {8, 0, 0, 0}));
            fail();
        } catch (IOException expected) {
        }
    }

    @Test
    public void replyLayouts() {
        ByteBuffer s = le(Protocol.syncReply(0xAB));
        assertEquals(28, s.getInt(0));
        assertEquals(0xAB, s.getInt(8));
        assertEquals(0xAB, s.getInt(12));
        assertEquals(2, s.getShort(16));
        assertEquals(1, s.getShort(22));

        ByteBuffer st = le(Protocol.startReply(5, 1280, 720, 2_000_000));
        assertEquals(40, st.getInt(0));
        assertEquals(0, st.getInt(12));
        assertEquals("STAR", Protocol.token(st.array(), 16));
        assertEquals(1280, st.getShort(20));
        assertEquals(720, st.getShort(22));
        assertEquals(2_000_000, st.getInt(24));
        assertEquals(1280, st.getShort(28));

        byte[] v = Protocol.video(new byte[] {9, 9, 0, 0, 0, 1, 0x67}, 2, 5, 90, 0x1_0000_0005L);
        ByteBuffer vb = le(v);
        assertEquals(37, vb.getInt(0));
        assertEquals(5, vb.getInt(8)); // magic = timestamp (low 32 bits)
        assertEquals("VDAT", Protocol.token(v, 16));
        assertEquals(5, vb.getInt(20));
        assertEquals(90, vb.getInt(24));
        assertEquals(5, vb.getInt(28));
        assertEquals(0x67, v[36]);
    }

    @Test
    public void parseStart() {
        ByteBuffer b = le(new byte[16]);
        b.put(Protocol.tokenWire("STAR")).putShort((short) 1280).putShort((short) 720).putInt(2097152).putInt(30);
        Protocol.StartRequest r = Protocol.parseStart(b.array());
        assertEquals(1280, r.width);
        assertEquals(720, r.height);
        assertEquals(2097152, r.bitrate);
        assertEquals(30, r.fps);
        assertNull(Protocol.parseStart(new byte[8]));
    }

    @Test
    public void geoRoundTrip() {
        for (int z : new int[] {10, 16, 19}) {
            assertEquals(52.52, Geo.lat(Geo.worldY(52.52, z), z), 1e-9);
            assertEquals(13.405, Geo.lon(Geo.worldX(13.405, z), z), 1e-9);
        }
        assertEquals(128.0, Geo.worldX(0, 0), 1e-9);
    }

    @Test
    public void autoZoomHoldsBeforeChanging() {
        ZoomLogic z = new ZoomLogic(null);
        assertEquals(16, z.value());
        z.update(100 / 3.6, 0);
        z.update(100 / 3.6, 3999);
        assertEquals(16, z.value());
        z.update(100 / 3.6, 4000);
        assertEquals(14, z.value());
        z.update(Double.NaN, 9000);
        assertEquals(14, z.value());
        z.zoomIn();
        assertEquals("zoom 15 (auto +1)", z.label());
        z.resetAuto();
        assertEquals("zoom 14 (auto)", z.label());
        ZoomLogic fixed = new ZoomLogic(19);
        fixed.zoomIn();
        assertEquals(19, fixed.value());
    }

    @Test
    public void touchRotationUndo() {
        // The same physical point (natural 0.25, 0.75) on a 1000x2000 portrait display.
        double[][] cases = {
                {250, 1500, 1000, 2000, 0},
                {1500, 750, 2000, 1000, 1},
                {750, 500, 1000, 2000, 2},
                {500, 250, 2000, 1000, 3},
        };
        for (double[] c : cases) {
            double[] n = TouchMap.natural(c[0], c[1], (int) c[2], (int) c[3], (int) c[4]);
            assertEquals("rotation " + c[4], 0.25, n[0], 1e-9);
            assertEquals("rotation " + c[4], 0.75, n[1], 1e-9);
        }
    }

    @Test
    public void touchToHudScreen() {
        // Angle 90: portrait (nx, ny) -> landscape (ny, 1 - nx); edges clamp.
        float[] p = TouchMap.toScreen(0.25, 0.5);
        assertEquals(Layout.W / 2f, p[0], 0.01);
        assertEquals(Layout.H * (0.75 - TouchMap.EDGE) / (1 - 2 * TouchMap.EDGE), p[1], 0.01);
        float[] corner = TouchMap.toScreen(1.0, 0.0);
        assertEquals(0, corner[0], 0.01);
        assertEquals(0, corner[1], 0.01);
        float[] edge = TouchMap.toScreen(0.0, 1.0 - TouchMap.EDGE / 2);
        assertEquals(Layout.W, edge[0], 0.01);
        assertEquals(Layout.H, edge[1], 0.01);
    }

    @Test
    public void tapOnZoomButton() {
        MapGestures g = new MapGestures();
        double[] gps = {52.5, 13.4};
        g.touch(MapGestures.DOWN, Layout.BTN_X, Layout.ZOOM_IN_Y, gps, 16, 0);
        assertEquals(MapGestures.Button.ZOOM_IN, g.pressed());
        assertEquals(MapGestures.Button.ZOOM_IN, g.touch(MapGestures.UP, Layout.BTN_X + 5, Layout.ZOOM_IN_Y, gps, 16, 50));
        assertFalse(g.panned());
        // Sliding off the button cancels it.
        g.touch(MapGestures.DOWN, Layout.BTN_X, Layout.ZOOM_OUT_Y, gps, 16, 100);
        g.touch(MapGestures.MOVE, 700, 400, gps, 16, 120);
        assertEquals(MapGestures.Button.NONE, g.touch(MapGestures.UP, Layout.BTN_X, Layout.ZOOM_OUT_Y, gps, 16, 150));
        assertFalse(g.panned());
    }

    @Test
    public void musicButtonsOnlyWhenShown() {
        MapGestures g = new MapGestures();
        g.touch(MapGestures.DOWN, Layout.PLAY_X, Layout.MEDIA_Y, null, 16, 0);
        assertEquals(MapGestures.Button.NONE, g.touch(MapGestures.UP, Layout.PLAY_X, Layout.MEDIA_Y, null, 16, 50));
        g.setMediaShown(true);
        int[][] taps = {{Layout.PREV_X, 0}, {Layout.PLAY_X, 1}, {Layout.NEXT_X, 2}};
        MapGestures.Button[] want = {MapGestures.Button.PREV, MapGestures.Button.PLAY_PAUSE, MapGestures.Button.NEXT};
        for (int[] t : taps) {
            g.touch(MapGestures.DOWN, t[0], Layout.MEDIA_Y + 20, null, 16, 100);
            assertEquals(want[t[1]], g.touch(MapGestures.UP, t[0], Layout.MEDIA_Y + 20, null, 16, 150));
        }
    }

    @Test
    public void dragPansThenRecentre() {
        MapGestures g = new MapGestures();
        double[] gps = {52.5, 13.4};
        g.touch(MapGestures.DOWN, 800, 400, gps, 16, 0);
        g.touch(MapGestures.MOVE, 805, 402, gps, 16, 10);
        assertFalse("within slop", g.panned());
        g.touch(MapGestures.MOVE, 900, 400, gps, 16, 20);
        g.touch(MapGestures.UP, 900, 400, gps, 16, 30);
        assertTrue(g.panned());
        double[] c = g.centre(gps, 40);
        // Dragging right moves the view west by 100 px at this zoom.
        assertEquals(Geo.worldX(13.4, 16) - 100, Geo.worldX(c[1], 16), 1e-6);
        assertEquals(Geo.worldY(52.5, 16), Geo.worldY(c[0], 16), 1e-6);
        // The recentre button only exists while panned.
        g.touch(MapGestures.DOWN, Layout.BTN_X, Layout.RECENTRE_Y, gps, 16, 50);
        assertEquals(MapGestures.Button.RECENTRE, g.touch(MapGestures.UP, Layout.BTN_X, Layout.RECENTRE_Y, gps, 16, 60));
        assertFalse(g.panned());
        assertSame(gps, g.centre(gps, 70));
    }

    @Test
    public void dragFromPanelDoesNothingAndPanTimesOut() {
        MapGestures g = new MapGestures();
        double[] gps = {52.5, 13.4};
        g.touch(MapGestures.DOWN, 100, 400, gps, 16, 0);
        g.touch(MapGestures.MOVE, 600, 400, gps, 16, 10);
        g.touch(MapGestures.UP, 600, 400, gps, 16, 20);
        assertFalse(g.panned());

        g.touch(MapGestures.DOWN, 800, 400, gps, 16, 0);
        g.touch(MapGestures.MOVE, 900, 400, gps, 16, 10);
        g.touch(MapGestures.UP, 900, 400, gps, 16, 20);
        assertNotSame(gps, g.centre(gps, 20 + MapGestures.RECENTRE_AFTER_MS));
        assertSame(gps, g.centre(gps, 21 + MapGestures.RECENTRE_AFTER_MS));
    }

    @Test
    public void spsDetection() {
        assertTrue(Streamer.startsWithSps(ByteBuffer.wrap(new byte[] {0, 0, 0, 1, 0x67, 1})));
        assertTrue(Streamer.startsWithSps(ByteBuffer.wrap(new byte[] {0, 0, 1, 0x27})));
        assertFalse(Streamer.startsWithSps(ByteBuffer.wrap(new byte[] {0, 0, 0, 1, 0x65})));
        assertFalse(Streamer.startsWithSps(ByteBuffer.wrap(new byte[] {0, 0, 0, 1})));
    }

    // --- Navigation ---

    private static Route straightRoute() {
        // ~1112 m due north along the prime meridian, with a right turn at 600 m.
        double[] lat = {0, 0.005, 0.01}, lon = {0, 0, 0};
        java.util.List<Route.Step> steps = java.util.Arrays.asList(
                new Route.Step("depart", "", "Start Rd", 0, 0),
                new Route.Step("turn", "right", "High Street", 0, 600),
                new Route.Step("arrive", "", "", 0, 1112));
        return new Route(lat, lon, steps, 120);
    }

    @Test
    public void polylineDecode() {
        double[][] p = Route.decodePolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@", 5);
        assertEquals(3, p[0].length);
        assertEquals(38.5, p[0][0], 1e-9);
        assertEquals(-120.2, p[1][0], 1e-9);
        assertEquals(43.252, p[0][2], 1e-9);
        assertEquals(-126.453, p[1][2], 1e-9);
    }

    @Test
    public void routeProgressSnapsAndFindsNextTurn() {
        Route r = straightRoute();
        assertEquals(1112, r.length(), 2);
        Route.Progress p = r.progress(0.003, 0.0001, 0);
        assertEquals(333.6, p.along, 1);
        assertEquals(11.1, p.off, 0.5);
        assertEquals(1, p.next);
        assertEquals(266, p.toNext, 1.5);
        assertEquals(778, p.remaining, 2);
        assertEquals(120 * 778 / 1112.0, p.remainingSeconds, 0.5);
        // Past the turn the next step is the arrival.
        assertEquals(2, r.progress(0.0075, 0, 333).next);
        // Far from the route.
        assertTrue(r.progress(0.003, 0.01, 0).off > 1000);
    }

    @Test
    public void distanceFormatting() {
        assertEquals("250 m", Route.formatDistance(247));
        assertEquals("1.2 km", Route.formatDistance(1234));
        assertEquals("15 km", Route.formatDistance(15_400));
        assertEquals("300 metres", Route.speakDistance(320));
        assertEquals("50 metres", Route.speakDistance(20));
        assertEquals("1 kilometre", Route.speakDistance(1020));
        assertEquals("2.5 kilometres", Route.speakDistance(2480));
    }

    @Test
    public void instructionText() {
        assertEquals("Turn left", Guidance.action(new Route.Step("turn", "left", "", 0, 0)));
        assertEquals("Keep right", Guidance.action(new Route.Step("fork", "slight right", "", 0, 0)));
        assertEquals("Make a U-turn", Guidance.action(new Route.Step("continue", "uturn", "", 0, 0)));
        assertEquals("Take the exit on the right", Guidance.action(new Route.Step("off ramp", "slight right", "", 0, 0)));
        assertEquals("At the roundabout, take exit 2 onto A1",
                Guidance.sentence(new Route.Step("roundabout", "right", "A1", 2, 0)));
        assertEquals("Turn right onto High Street", Guidance.sentence(new Route.Step("turn", "right", "High Street", 0, 0)));
    }

    @Test
    public void voicePromptsFireOncePerStage() {
        double[] lat = {0, 0.03, 0.031}, lon = {0, 0, 0};
        java.util.List<Route.Step> steps = java.util.Arrays.asList(
                new Route.Step("depart", "", "", 0, 0),
                new Route.Step("turn", "right", "High Street", 0, 3336),
                new Route.Step("turn", "left", "", 0, 3400),
                new Route.Step("arrive", "", "", 0, 3447));
        Route r = new Route(lat, lon, steps, 300);
        Guidance g = new Guidance();
        double speed = 15; // near 105 m, far 450 m
        assertEquals("Continue for 3.3 kilometres", g.update(r, r.progress(0, 0, 0), speed));
        assertNull(g.update(r, r.progress(0.001, 0, 0), speed));
        assertEquals("In 400 metres, turn right onto High Street", g.update(r, r.progress(0.0262, 0, 2800), speed));
        assertNull(g.update(r, r.progress(0.0265, 0, 2900), speed));
        // Final prompt, chained with the turn that follows 64 m later.
        assertEquals("Turn right onto High Street, then turn left", g.update(r, r.progress(0.0292, 0, 3200), speed));
        assertNull(g.update(r, r.progress(0.0294, 0, 3250), speed));
    }

    @Test
    public void searchResultsNearestFirst() {
        java.util.List<NavApi.Place> sorted = NavApi.nearestFirst(java.util.Arrays.asList(
                new NavApi.Place("far", "", 17.60, 78.34),
                new NavApi.Place("near", "", 17.43, 78.34),
                new NavApi.Place("mid", "", 17.30, 78.34)), 17.42, 78.34);
        assertEquals("near", sorted.get(0).name);
        assertEquals("mid", sorted.get(1).name);
        assertEquals("far", sorted.get(2).name);
    }

    @Test
    public void sharedDestinations() {
        NavApi.Shared s = NavApi.parseShared("geo:0,0?q=48.8584,2.2945(Eiffel Tower)");
        assertTrue(s.hasCoords());
        assertEquals("Eiffel Tower", s.name);
        assertEquals(48.8584, s.lat, 1e-9);

        s = NavApi.parseShared("geo:51.5,-0.12");
        assertEquals(-0.12, s.lon, 1e-9);

        s = NavApi.parseShared("Louvre Museum\n75001 Paris, France\n"
                + "https://www.google.com/maps/place/Louvre/@48.86,2.33,17z/data=!3m1!4b1!3d48.8606111!4d2.337644");
        assertEquals("Louvre Museum", s.name);
        assertEquals(48.8606111, s.lat, 1e-9); // the place pin, not the map view
        assertEquals(2.337644, s.lon, 1e-9);

        s = NavApi.parseShared("Louvre Museum\n75001 Paris, France\nhttps://maps.app.goo.gl/abc123");
        assertFalse(s.hasCoords());
        assertEquals("Louvre Museum 75001 Paris, France", s.name);

        s = NavApi.parseShared("google.navigation:q=Gare+du+Nord");
        assertFalse(s.hasCoords());
        assertEquals("Gare du Nord", s.name);

        assertArrayEquals(new double[] {52.1, 4.3},
                NavApi.coordsInUrl("https://consent.google.com/m?continue=https://www.google.com/maps?q%3D52.1,4.3"), 1e-9);
    }

    private static String encode(double[][] pts) {
        StringBuilder sb = new StringBuilder();
        long pla = 0, plo = 0;
        for (double[] p : pts) {
            long la = Math.round(p[0] * 1e6), lo = Math.round(p[1] * 1e6);
            for (long v : new long[] {la - pla, lo - plo}) {
                long x = v < 0 ? ~(v << 1) : v << 1;
                while (x >= 0x20) {
                    sb.append((char) ((0x20 | (x & 0x1f)) + 63));
                    x >>= 5;
                }
                sb.append((char) (x + 63));
            }
            pla = la;
            plo = lo;
        }
        return sb.toString();
    }

    @Test
    public void osrmReplyParsing() throws IOException {
        String geom = encode(new double[][] {{0, 0}, {0.005, 0}, {0.01, 0}}).replace("\\", "\\\\");
        String json = "{\"code\":\"Ok\",\"routes\":[{\"geometry\":\"" + geom + "\",\"distance\":1100,\"duration\":95,"
                + "\"legs\":[{\"steps\":["
                + "{\"distance\":550,\"name\":\"Start Rd\",\"maneuver\":{\"type\":\"depart\",\"location\":[0,0]}},"
                + "{\"distance\":550,\"name\":\"\",\"ref\":\"A1\",\"maneuver\":{\"type\":\"roundabout\",\"modifier\":\"right\",\"exit\":3}},"
                + "{\"distance\":0,\"name\":\"\",\"maneuver\":{\"type\":\"arrive\"}}]}]}]}";
        Route r = NavApi.parseRoute(json);
        assertEquals(3, r.lat.length);
        assertEquals(0.01, r.destLat(), 1e-9);
        assertEquals(3, r.steps.size());
        assertEquals("A1", r.steps.get(1).name);
        assertEquals(3, r.steps.get(1).exit);
        // Step distances are scaled onto the decoded polyline (1112 m, not 1100).
        assertEquals(r.length() / 2, r.steps.get(1).along, 1);
        assertEquals(95, r.duration, 0);
        try {
            NavApi.parseRoute("{\"code\":\"NoRoute\",\"message\":\"Impossible route\"}");
            fail();
        } catch (IOException e) {
            assertEquals("no route found", e.getMessage());
        }
    }
}
