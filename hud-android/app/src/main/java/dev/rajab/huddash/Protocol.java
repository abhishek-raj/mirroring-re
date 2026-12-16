package dev.rajab.huddash;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * The Sagetech HUD wire protocol (see the repository README).
 *
 * <p>Frame: u32 LE total length (including itself), a 4-character token stored
 * reversed, u32 magic, u32 value, body. A zero length is a keepalive.
 */
final class Protocol {
    static final int PORT = 28329;
    static final int MAX_FRAME = 8 * 1024 * 1024;

    private Protocol() {}

    static final class Frame {
        final String name;
        final int magic;
        final int value;
        final byte[] body;

        Frame(String name, int magic, int value, byte[] body) {
            this.name = name;
            this.magic = magic;
            this.value = value;
            this.body = body;
        }

        /** The token at the start of the body (for MIRR frames: STAR, VDAT, ...). */
        String bodyToken() {
            return body.length >= 4 ? token(body, 0) : "";
        }
    }

    static final Frame KEEPALIVE = new Frame("KEEP", 0, 0, new byte[0]);

    static byte[] tokenWire(String name) {
        byte[] b = name.getBytes(StandardCharsets.US_ASCII);
        byte[] r = new byte[4];
        for (int i = 0; i < 4; i++) r[i] = b[3 - i];
        return r;
    }

    static String token(byte[] buf, int off) {
        char[] c = new char[4];
        for (int i = 0; i < 4; i++) c[i] = (char) (buf[off + 3 - i] & 0xFF);
        return new String(c);
    }

    static ByteBuffer le(int size) {
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
    }

    static byte[] frame(String name, int magic, int value, byte[] body) {
        ByteBuffer b = le(16 + body.length);
        b.putInt(16 + body.length).put(tokenWire(name)).putInt(magic).putInt(value).put(body);
        return b.array();
    }

    static byte[] syncReply(int magic) {
        ByteBuffer body = le(12);
        body.putShort((short) 2).putShort((short) 0).putShort((short) 1).putShort((short) 1).putInt(0);
        return frame("SYNC", magic, magic, body.array());
    }

    static byte[] liveReply(int magic) {
        return frame("LIVE", magic, magic, le(4).putInt(1).array());
    }

    static byte[] startReply(int magic, int w, int h, int bitrate) {
        ByteBuffer body = le(24);
        body.put(tokenWire("STAR")).putShort((short) w).putShort((short) h).putInt(bitrate)
                .putShort((short) w).putShort((short) h).putInt(0).putInt(0);
        return frame("MIRR", magic, 0, body.array());
    }

    /**
     * One video packet: SPS+PPS or one access unit, Annex-B. {@code angle} 90 tells the HUD
     * the "phone" is landscape, so it reports touches across the whole screen.
     */
    static byte[] video(byte[] data, int off, int len, int angle, long nowMs) {
        int ts = (int) nowMs;
        ByteBuffer body = le(16 + len);
        body.put(tokenWire("VDAT")).putInt(ts).putInt(angle).putInt(len).put(data, off, len);
        return frame("MIRR", ts, 0, body.array());
    }

    static final class StartRequest {
        final int width, height, bitrate, fps;

        StartRequest(int width, int height, int bitrate, int fps) {
            this.width = width;
            this.height = height;
            this.bitrate = bitrate;
            this.fps = fps;
        }
    }

    /** The HUD's MIRR/STAR request, or null if the body is too short. */
    static StartRequest parseStart(byte[] body) {
        if (body.length < 16) return null;
        ByteBuffer b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        return new StartRequest(b.getShort(4) & 0xFFFF, b.getShort(6) & 0xFFFF, b.getInt(8), b.getInt(12));
    }

    /** Next frame, {@link #KEEPALIVE} for a zero-length frame, or null at end of stream. */
    static Frame read(InputStream in) throws IOException {
        byte[] hdr = new byte[4];
        if (!readFully(in, hdr, true)) return null;
        int length = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (length == 0) return KEEPALIVE;
        if (length < 16 || length > MAX_FRAME) throw new IOException("bad frame length " + length);
        byte[] rest = new byte[length - 4];
        readFully(in, rest, false);
        ByteBuffer b = ByteBuffer.wrap(rest).order(ByteOrder.LITTLE_ENDIAN);
        byte[] body = new byte[rest.length - 12];
        System.arraycopy(rest, 12, body, 0, body.length);
        return new Frame(token(rest, 0), b.getInt(4), b.getInt(8), body);
    }

    /** False if the stream ended before the first byte (only when {@code eofOk}). */
    private static boolean readFully(InputStream in, byte[] buf, boolean eofOk) throws IOException {
        int n = 0;
        while (n < buf.length) {
            int r = in.read(buf, n, buf.length - n);
            if (r < 0) {
                if (n == 0 && eofOk) return false;
                throw new EOFException("connection closed mid-frame");
            }
            n += r;
        }
        return true;
    }
}
