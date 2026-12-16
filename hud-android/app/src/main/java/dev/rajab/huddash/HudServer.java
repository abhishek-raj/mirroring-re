package dev.rajab.huddash;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;

/**
 * Plays the phone side of the protocol on port 28329 for one HUD at a time; a new
 * connection replaces the previous one (the HUD reconnects quickly after Wi-Fi blips).
 */
final class HudServer {
    private static final String TAG = "HudServer";
    static final int HUD_TIMEOUT_MS = 20_000;

    interface Listener {
        void status(String s);

        /** A HUD asked for video; return a started streamer feeding {@code sink}. */
        Streamer startVideo(Streamer.Sink sink, Runnable onFailure) throws IOException;
    }

    private final int port;
    private final Listener listener;
    private volatile ServerSocket server;
    private volatile boolean running;
    private Thread acceptThread;
    private Session current;

    HudServer(int port, Listener listener) {
        this.port = port;
        this.listener = listener;
    }

    /** True only while the current HUD connection is receiving video. */
    boolean streaming() {
        Session s;
        synchronized (this) {
            s = current;
        }
        return s != null && s.hasStreamer();
    }

    /** Binds immediately so a port clash is reported to the caller. */
    void start() throws IOException {
        ServerSocket s = new ServerSocket();
        s.setReuseAddress(true);
        s.bind(new InetSocketAddress(port), 4);
        server = s;
        running = true;
        acceptThread = new Thread(this::acceptLoop, "hud-accept");
        acceptThread.start();
        listener.status("waiting for the HUD on port " + port);
    }

    void stop() {
        running = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        Session s;
        synchronized (this) {
            s = current;
            current = null;
        }
        if (s != null) s.close();
    }

    /**
     * Drops a HUD that has gone quiet. The socket timeout alone misses this when a write to
     * a vanished HUD blocks the session thread; call regularly.
     */
    void checkStale() {
        Session s;
        synchronized (this) {
            s = current;
        }
        if (s != null && System.currentTimeMillis() - s.lastRx > HUD_TIMEOUT_MS + 5000) {
            Log.i(TAG, "HUD gone quiet (stalled write?); dropping it");
            s.close();
        }
    }

    private void acceptLoop() {
        while (running) {
            Socket sock;
            try {
                sock = server.accept();
            } catch (IOException e) {
                if (running) Log.e(TAG, "accept", e);
                break;
            }
            Session old;
            Session s = new Session(sock);
            synchronized (this) {
                old = current;
                current = s;
            }
            if (old != null) {
                Log.i(TAG, "new connection replaces the old one");
                old.close();
            }
            new Thread(s::run, "hud-session").start();
        }
    }

    private final class Session {
        private final Socket sock;
        private final Object writeLock = new Object();
        private OutputStream out;
        private Streamer streamer;
        private volatile boolean closed;
        private volatile long lastRx = System.currentTimeMillis();

        Session(Socket sock) {
            this.sock = sock;
        }

        private void send(byte[] data) throws IOException {
            synchronized (writeLock) {
                out.write(data);
                out.flush();
            }
        }

        synchronized boolean hasStreamer() {
            return streamer != null && !closed;
        }

        void close() {
            closed = true;
            try {
                sock.close();
            } catch (IOException ignored) {
            }
        }

        void run() {
            String peer = String.valueOf(sock.getRemoteSocketAddress());
            Log.i(TAG, "HUD connected from " + peer);
            listener.status("HUD connected (" + peer + ")");
            try {
                sock.setSoTimeout(HUD_TIMEOUT_MS);
                sock.setTcpNoDelay(true);
                out = sock.getOutputStream();
                InputStream in = new BufferedInputStream(sock.getInputStream());
                while (!closed) {
                    Protocol.Frame f = Protocol.read(in);
                    lastRx = System.currentTimeMillis();
                    if (f == null) {
                        Log.i(TAG, "HUD closed the connection");
                        break;
                    }
                    handle(f);
                }
            } catch (SocketTimeoutException e) {
                Log.i(TAG, "HUD silent for " + HUD_TIMEOUT_MS / 1000 + " s; dropping it");
            } catch (IOException | RuntimeException e) {
                if (!closed) Log.i(TAG, "session ended: " + e);
            } finally {
                Streamer st;
                synchronized (this) {
                    st = streamer;
                    streamer = null;
                }
                if (st != null) st.stop();
                close();
                boolean last;
                synchronized (HudServer.this) {
                    last = current == this;
                    if (last) current = null;
                }
                if (last) {
                    if (running) listener.status("waiting for the HUD on port " + port);
                }
            }
        }

        private void handle(Protocol.Frame f) throws IOException {
            if (f == Protocol.KEEPALIVE) {
                send(new byte[4]);
                return;
            }
            String tok = f.bodyToken();
            if (f.name.equals("MIRR") && tok.equals("VDAT")) return;
            Log.d(TAG, "rx " + f.name + " " + tok + " magic=" + Integer.toHexString(f.magic));
            if (f.name.equals("SYNC")) {
                send(Protocol.syncReply(f.magic));
            } else if (f.name.equals("LIVE")) {
                send(Protocol.liveReply(f.magic));
            } else if (f.name.equals("MIRR") && tok.equals("STAR")) {
                Protocol.StartRequest r = Protocol.parseStart(f.body);
                if (r != null) {
                    Log.i(TAG, "HUD asked " + r.width + "x" + r.height + " @ " + r.fps + " fps, " + r.bitrate + " bps");
                }
                send(Protocol.startReply(f.magic, Layout.W, Layout.H, Layout.BITRATE));
                Streamer old;
                synchronized (this) {
                    old = streamer;
                    streamer = null;
                }
                if (old != null) old.stop();
                Streamer st = listener.startVideo(this::sendVideo, this::close);
                boolean stale;
                synchronized (this) {
                    stale = closed;
                    if (!stale) streamer = st;
                }
                // Stopped outside the lock: the encoder thread may be waiting for it in send().
                if (stale) {
                    st.stop();
                    return;
                }
                st.requestKeyFrame();
                listener.status("streaming to the HUD");
            }
        }

        private void sendVideo(byte[] data, int len) throws IOException {
            send(Protocol.video(data, 0, len, HudService.videoAngle, System.currentTimeMillis()));
        }
    }
}
