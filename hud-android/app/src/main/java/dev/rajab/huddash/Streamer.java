package dev.rajab.huddash;

import android.graphics.Canvas;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * Renders dashboard frames into a hardware H.264 encoder and hands out Annex-B packets:
 * first SPS+PPS, then one access unit per packet (what the HUD expects).
 */
final class Streamer {
    private static final String TAG = "HudStreamer";

    interface Sink {
        /** Called on the encoder thread. Throwing stops the stream. */
        void packet(byte[] data, int len) throws IOException;
    }

    interface Painter {
        void paint(Canvas c);
    }

    private final Painter painter;
    private final Sink sink;
    private final Runnable onFailure;
    private MediaCodec codec;
    private Surface surface;
    private Thread renderThread, drainThread;
    private volatile boolean running;
    private byte[] config;
    private boolean hardwareCanvas = true;

    Streamer(Painter painter, Sink sink, Runnable onFailure) {
        this.painter = painter;
        this.sink = sink;
        this.onFailure = onFailure;
    }

    void start() throws IOException {
        IOException last = null;
        for (boolean baseline : new boolean[] {true, false}) {
            try {
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                codec.configure(format(baseline), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                break;
            } catch (IOException | RuntimeException e) {
                last = e instanceof IOException ? (IOException) e : new IOException(e);
                Log.w(TAG, "configure (baseline=" + baseline + ") failed: " + e);
                if (codec != null) codec.release();
                codec = null;
            }
        }
        if (codec == null) throw last;
        try {
            surface = codec.createInputSurface();
            codec.start();
        } catch (RuntimeException e) {
            codec.release();
            codec = null;
            if (surface != null) surface.release();
            surface = null;
            throw new IOException("encoder start failed", e);
        }
        running = true;
        renderThread = new Thread(this::renderLoop, "hud-render");
        drainThread = new Thread(this::drainLoop, "hud-encode");
        renderThread.start();
        drainThread.start();
    }

    private static MediaFormat format(boolean baseline) {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, Layout.W, Layout.H);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, Layout.BITRATE);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, Layout.FPS);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        f.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
        // A static dashboard would otherwise get no frames at all between changes.
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000 / Layout.FPS);
        if (baseline) {
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31);
        }
        return f;
    }

    void requestKeyFrame() {
        MediaCodec c = codec;
        if (c == null || !running) return;
        Bundle b = new Bundle();
        b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        try {
            c.setParameters(b);
        } catch (IllegalStateException ignored) {
        }
    }

    void stop() {
        if (!running && codec == null) return;
        running = false;
        join(renderThread);
        join(drainThread);
        try {
            if (codec != null) {
                codec.stop();
            }
        } catch (RuntimeException ignored) {
        }
        if (codec != null) codec.release();
        if (surface != null) surface.release();
        codec = null;
        surface = null;
    }

    private static void join(Thread t) {
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join(3000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void fail(String why, Throwable e) {
        if (!running) return;
        Log.e(TAG, why, e);
        running = false;
        onFailure.run();
    }

    private void renderLoop() {
        long period = 1000 / Layout.FPS;
        long next = System.currentTimeMillis();
        try {
            while (running) {
                Canvas c = null;
                try {
                    c = hardwareCanvas ? surface.lockHardwareCanvas() : surface.lockCanvas(null);
                } catch (RuntimeException e) {
                    if (!hardwareCanvas) throw e;
                    Log.w(TAG, "hardware canvas unavailable, using software: " + e);
                    hardwareCanvas = false;
                    continue;
                }
                try {
                    painter.paint(c);
                } catch (RuntimeException e) {
                    // A bad frame must not stop the video; the encoder repeats the last one.
                    Log.e(TAG, "render failed", e);
                } finally {
                    surface.unlockCanvasAndPost(c);
                }
                next += period;
                long wait = next - System.currentTimeMillis();
                if (wait > 0) {
                    Thread.sleep(wait);
                } else {
                    next = System.currentTimeMillis();
                }
            }
        } catch (InterruptedException ignored) {
        } catch (RuntimeException e) {
            fail("render loop", e);
        }
    }

    private void drainLoop() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] buf = new byte[256 * 1024];
        try {
            while (running) {
                int i = codec.dequeueOutputBuffer(info, 100_000);
                if (i < 0) continue;
                try {
                    if (info.size == 0) continue;
                    ByteBuffer out = codec.getOutputBuffer(i);
                    if (out == null) continue;
                    out.position(info.offset).limit(info.offset + info.size);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        config = new byte[info.size];
                        out.get(config);
                        sink.packet(config, config.length);
                        continue;
                    }
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    int pre = key && config != null && !startsWithSps(out) ? config.length : 0;
                    if (buf.length < pre + info.size) buf = new byte[(pre + info.size) * 2];
                    if (pre > 0) System.arraycopy(config, 0, buf, 0, pre);
                    out.get(buf, pre, info.size);
                    sink.packet(buf, pre + info.size);
                } finally {
                    codec.releaseOutputBuffer(i, false);
                }
            }
        } catch (IOException | RuntimeException e) {
            fail("encoder output", e);
        }
    }

    /** True if the access unit already begins with an SPS NAL (header prepended by the codec). */
    static boolean startsWithSps(ByteBuffer b) {
        int p = b.position(), n = b.remaining();
        int s = n >= 4 && b.get(p) == 0 && b.get(p + 1) == 0 && b.get(p + 2) == 0 && b.get(p + 3) == 1 ? 4
                : n >= 3 && b.get(p) == 0 && b.get(p + 1) == 0 && b.get(p + 2) == 1 ? 3 : -1;
        return s > 0 && n > s && (b.get(p + s) & 0x1F) == 7;
    }
}
