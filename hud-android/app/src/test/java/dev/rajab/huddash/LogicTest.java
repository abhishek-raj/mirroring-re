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
}
