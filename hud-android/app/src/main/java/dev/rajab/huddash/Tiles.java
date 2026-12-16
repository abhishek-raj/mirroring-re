package dev.rajab.huddash;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;
import android.util.LruCache;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * OpenStreetMap tiles: memory cache, disk cache, and one background downloader
 * (the OSM tile policy asks for few connections and an identifying User-Agent).
 */
final class Tiles {
    private static final String TAG = "HudTiles";
    static final String URL = "https://tile.openstreetmap.org/%d/%d/%d.png";
    static final String USER_AGENT = "hud-dash-android/0.1 (personal in-car display prototype)";
    private static final int MAX_QUEUE = 64;

    private final File dir;
    private final LruCache<String, Bitmap> memory = new LruCache<>(120);
    /** Wanted tiles, newest last; the downloader takes the newest first. */
    private final LinkedHashMap<String, int[]> queue = new LinkedHashMap<>();
    private final Set<String> failed = new HashSet<>();
    private volatile int version;
    private volatile boolean running = true;
    private final Thread worker;

    Tiles(File cacheDir) {
        dir = new File(cacheDir, "tiles");
        worker = new Thread(this::run, "hud-tiles");
        worker.setDaemon(true);
        worker.start();
    }

    /** Changes whenever a new tile becomes available. */
    int version() {
        return version;
    }

    void close() {
        running = false;
        worker.interrupt();
    }

    private static String key(int z, int x, int y) {
        return z + "/" + x + "/" + y;
    }

    private File file(int z, int x, int y) {
        return new File(dir, z + "/" + x + "/" + y + ".png");
    }

    /** The tile if already in memory, otherwise null (and it gets loaded in the background). */
    Bitmap get(int z, int x, int y) {
        String k = key(z, x, y);
        Bitmap b = memory.get(k);
        if (b != null) return b;
        synchronized (queue) {
            if (failed.contains(k)) return null;
            queue.remove(k);
            queue.put(k, new int[] {z, x, y});
            while (queue.size() > MAX_QUEUE) queue.remove(queue.keySet().iterator().next());
            queue.notifyAll();
        }
        return null;
    }

    private void run() {
        long backoff = 0;
        while (running) {
            int[] t;
            String k;
            synchronized (queue) {
                while (running && queue.isEmpty()) {
                    try {
                        queue.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!running) return;
                Map.Entry<String, int[]> last = null;
                for (Map.Entry<String, int[]> e : queue.entrySet()) last = e;
                k = last.getKey();
                t = last.getValue();
                queue.remove(k);
            }
            if (memory.get(k) != null) continue;
            try {
                Bitmap b = load(t[0], t[1], t[2]);
                if (b != null) {
                    memory.put(k, b);
                    version++;
                } else {
                    synchronized (queue) {
                        failed.add(k);
                    }
                }
                backoff = 0;
            } catch (IOException e) {
                // Offline or server trouble: retry later rather than marking the tile bad.
                backoff = Math.min(Math.max(backoff * 2, 1000), 60_000);
                Log.w(TAG, "tile " + k + ": " + e + ", retry in " + backoff + " ms");
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    return;
                }
            } catch (RuntimeException e) {
                Log.e(TAG, "tile " + k, e);
            }
        }
    }

    /** The decoded tile, or null if the server says it doesn't exist / it can't be decoded. */
    private Bitmap load(int z, int x, int y) throws IOException {
        File f = file(z, x, y);
        if (f.isFile()) {
            Bitmap b = BitmapFactory.decodeFile(f.getPath());
            if (b != null) return b;
            f.delete();
        }
        HttpURLConnection c = (HttpURLConnection) new URL(String.format(java.util.Locale.ROOT, URL, z, x, y))
                .openConnection();
        try {
            c.setRequestProperty("User-Agent", USER_AGENT);
            c.setConnectTimeout(10_000);
            c.setReadTimeout(15_000);
            int code = c.getResponseCode();
            if (code == 404) return null;
            if (code != 200) throw new IOException("HTTP " + code);
            byte[] data;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                data = out.toByteArray();
            }
            Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (b == null) return null;
            File parent = f.getParentFile();
            if (parent != null && (parent.isDirectory() || parent.mkdirs())) {
                File tmp = new File(parent, f.getName() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(data);
                }
                if (!tmp.renameTo(f)) tmp.delete();
            }
            return b;
        } finally {
            c.disconnect();
        }
    }
}
