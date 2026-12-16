package dev.rajab.huddash;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.IOException;

/** Foreground service running the dashboard server while the app is "on". */
public final class HudService extends Service {
    private static final String TAG = "HudService";
    static final String ACTION_STOP = "dev.rajab.huddash.STOP";
    static final String ACTION_ZOOM_IN = "dev.rajab.huddash.ZOOM_IN";
    static final String ACTION_ZOOM_OUT = "dev.rajab.huddash.ZOOM_OUT";
    static final String ACTION_ZOOM_AUTO = "dev.rajab.huddash.ZOOM_AUTO";
    private static final String CHANNEL = "hud";
    private static final int NOTIFICATION_ID = 1;
    private static final long TICK_MS = 500;

    static volatile HudService instance;
    static volatile int videoAngle = 90;
    /** Shown in the app; also readable while the service is stopped. */
    static volatile String status = "stopped";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ZoomLogic zoom = new ZoomLogic(null);
    private final MapGestures gestures = new MapGestures();
    private Tiles tiles;
    private Renderer renderer;
    private LocationSource location;
    private NowPlaying nowPlaying;
    private HudServer server;
    private PowerManager.WakeLock wakeLock;
    private volatile boolean showTouches;
    private volatile String noFixMessage = "waiting for location\u2026";
    private String shownStatus;
    private int ticks;
    private boolean failed;

    /** Starts the service; false (and nothing started) without location permission. */
    static boolean start(Context c) {
        if (c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            status = "location permission needed";
            return false;
        }
        c.startForegroundService(new Intent(c, HudService.class));
        return true;
    }

    static boolean streaming() {
        HudService s = instance;
        return s != null && s.server != null && s.server.streaming();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "HUD dashboard", NotificationManager.IMPORTANCE_LOW));
        status = "starting";
        try {
            startForeground(NOTIFICATION_ID, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } catch (RuntimeException e) {
            // Missing location permission (or background start restrictions).
            Log.e(TAG, "startForeground", e);
            status = "cannot start: " + e.getMessage();
            failed = true;
            stopSelf();
            return;
        }
        instance = this;
        videoAngle = Prefs.angle90(this) ? 90 : 0;
        showTouches = Prefs.showTouches(this);
        tiles = new Tiles(getCacheDir());
        renderer = new Renderer(tiles);
        location = new LocationSource(this);
        location.start(Looper.getMainLooper());
        nowPlaying = new NowPlaying(this);
        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "huddash:stream");
        wakeLock.acquire();
        server = new HudServer(Protocol.PORT, new HudServer.Listener() {
            @Override
            public void status(String s) {
                status = s;
            }

            @Override
            public Streamer startVideo(Streamer.Sink sink, Runnable onFailure) throws IOException {
                Streamer st = new Streamer(HudService.this::paint, sink, onFailure);
                st.start();
                return st;
            }
        });
        try {
            server.start();
        } catch (IOException e) {
            status = "port " + Protocol.PORT + " busy (Mirroring or hud_dash.py running?)";
            Log.e(TAG, "bind", e);
            server = null;
        }
        main.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(a)) {
            stopSelf();
        } else if (ACTION_ZOOM_IN.equals(a)) {
            zoom.zoomIn();
        } else if (ACTION_ZOOM_OUT.equals(a)) {
            zoom.zoomOut();
        } else if (ACTION_ZOOM_AUTO.equals(a)) {
            zoom.resetAuto();
        }
        // Not sticky: a system restart is a background start, which Android refuses
        // for location foreground services.
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(tick);
        if (instance == this) instance = null;
        if (server != null) server.stop();
        if (location != null) location.stop();
        if (tiles != null) tiles.close();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        TouchCaptureService.update(false);
        if (!failed) status = "stopped";
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    void setShowTouches(boolean v) {
        showTouches = v;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            try {
                ticks++;
                if (ticks % 2 == 0) nowPlaying.poll();
                Fix f = location.get();
                zoom.update(f == null ? Double.NaN : f.speed, System.currentTimeMillis());
                String err = location.error();
                noFixMessage = err != null ? err
                        : !location.locationEnabled() ? "Location is off"
                        : "waiting for location\u2026";
                if (server != null) server.checkStale();
                TouchCaptureService.update(streaming() && Prefs.touch(HudService.this));
                if (!status.equals(shownStatus)) {
                    shownStatus = status;
                    getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(status));
                }
            } catch (RuntimeException e) {
                Log.e(TAG, "tick", e);
            }
            main.postDelayed(this, TICK_MS);
        }
    };

    /** A touch from the HUD, in HUD pixels. Main thread. */
    void onHudTouch(int action, float x, float y) {
        Fix f = location.get();
        double[] gps = f == null ? null : new double[] {f.lat, f.lon};
        switch (gestures.touch(action, x, y, gps, zoom.value(), System.currentTimeMillis())) {
            case ZOOM_IN:
                zoom.zoomIn();
                break;
            case ZOOM_OUT:
                zoom.zoomOut();
                break;
            default:
                break;
        }
    }

    /** Encoder render thread. */
    private void paint(Canvas c) {
        long now = System.currentTimeMillis();
        Renderer.State s = new Renderer.State();
        Fix f = location.get();
        s.fix = f;
        s.centre = gestures.centre(f == null ? null : new double[] {f.lat, f.lon}, now);
        s.panned = gestures.panned();
        s.zoom = zoom.value();
        s.zoomLabel = zoom.label();
        s.pressed = gestures.pressed();
        s.track = nowPlaying.track();
        if (showTouches) s.touchDot = gestures.lastTouch(now);
        s.noFixMessage = noFixMessage;
        renderer.draw(c, s);
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("HUD dashboard")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .addAction(action("Zoom \u2212", ACTION_ZOOM_OUT, 1))
                .addAction(action("Auto", ACTION_ZOOM_AUTO, 2))
                .addAction(action("Zoom +", ACTION_ZOOM_IN, 3))
                .addAction(action("Stop", ACTION_STOP, 4))
                .build();
    }

    private Notification.Action action(String label, String act, int req) {
        PendingIntent pi = PendingIntent.getService(this, req, new Intent(this, HudService.class).setAction(act),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, label, pi).build();
    }
}
