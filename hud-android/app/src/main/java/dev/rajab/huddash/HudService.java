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
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.io.IOException;
import java.util.Locale;

/** Foreground service running the dashboard server while the app is "on". */
public final class HudService extends Service {
    private static final String TAG = "HudService";
    static final String ACTION_STOP = "dev.rajab.huddash.STOP";
    static final String ACTION_ZOOM_IN = "dev.rajab.huddash.ZOOM_IN";
    static final String ACTION_ZOOM_OUT = "dev.rajab.huddash.ZOOM_OUT";
    static final String ACTION_ZOOM_AUTO = "dev.rajab.huddash.ZOOM_AUTO";
    static final String ACTION_END_NAV = "dev.rajab.huddash.END_NAV";
    static final String ACTION_QUIT = "dev.rajab.huddash.QUIT";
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
    private boolean shownNav;
    /** Until when a second tap on the HUD's end-navigation button ends navigation. */
    private volatile long endArmedUntil;
    private TextToSpeech tts;
    private boolean ttsReady;
    private String pendingSpeech;
    private AudioFocusRequest focus;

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
        Navigator.INSTANCE.setSpeaker(this::speak);
        main.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(a)) {
            stopSelf();
        } else if (ACTION_QUIT.equals(a)) {
            MainActivity.quit(this);
        } else if (ACTION_ZOOM_IN.equals(a)) {
            zoom.zoomIn();
        } else if (ACTION_ZOOM_OUT.equals(a)) {
            zoom.zoomOut();
        } else if (ACTION_ZOOM_AUTO.equals(a)) {
            zoom.resetAuto();
        } else if (ACTION_END_NAV.equals(a)) {
            Navigator.INSTANCE.stop();
        }
        // Not sticky: a system restart is a background start, which Android refuses
        // for location foreground services.
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(tick);
        if (instance == this) instance = null;
        if (!failed) {
            Navigator.INSTANCE.setSpeaker(null);
            Navigator.INSTANCE.stop();
        }
        if (tts != null) tts.shutdown();
        if (focus != null) getSystemService(AudioManager.class).abandonAudioFocusRequest(focus);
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
                Navigator.INSTANCE.update(f, System.currentTimeMillis());
                boolean nav = Navigator.INSTANCE.active();
                gestures.setEndNavShown(nav);
                gestures.setMediaShown(nowPlaying.track() != null);
                if (!status.equals(shownStatus) || nav != shownNav) {
                    shownStatus = status;
                    shownNav = nav;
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
            case PLAY_PAUSE:
                nowPlaying.playPause();
                refreshSongSoon();
                break;
            case NEXT:
                nowPlaying.next();
                refreshSongSoon();
                break;
            case PREV:
                nowPlaying.previous();
                refreshSongSoon();
                break;
            case END_NAV:
                long now = System.currentTimeMillis();
                if (now < endArmedUntil) {
                    endArmedUntil = 0;
                    Navigator.INSTANCE.stop();
                } else {
                    endArmedUntil = now + Layout.END_CONFIRM_MS;
                }
                break;
            default:
                break;
        }
    }

    /** Shows the new song or play state without waiting for the next poll. */
    private void refreshSongSoon() {
        main.postDelayed(nowPlaying::poll, 300);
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
        s.nav = Navigator.INSTANCE.snapshot();
        s.endArmed = s.nav != null && now < endArmedUntil;
        renderer.draw(c, s);
    }

    /** Speaks a navigation prompt if voice prompts are on, ducking music. Main thread. */
    private void speak(String text) {
        if (!Prefs.voice(this)) return;
        if (tts == null) {
            pendingSpeech = text;
            tts = new TextToSpeech(this, st -> {
                if (st != TextToSpeech.SUCCESS || tts == null) {
                    Log.w(TAG, "text-to-speech unavailable");
                    return;
                }
                ttsReady = true;
                tts.setAudioAttributes(speechAttributes());
                if (!"en".equals(Locale.getDefault().getLanguage())) tts.setLanguage(Locale.UK);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String id) {}

                    @Override
                    public void onDone(String id) {
                        releaseFocus();
                    }

                    @Override
                    public void onError(String id) {
                        releaseFocus();
                    }
                });
                if (pendingSpeech != null) say(pendingSpeech);
                pendingSpeech = null;
            });
            return;
        }
        if (!ttsReady) {
            pendingSpeech = text;
            return;
        }
        say(text);
    }

    private void say(String text) {
        AudioManager am = getSystemService(AudioManager.class);
        if (focus == null) {
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(speechAttributes()).build();
        }
        am.requestAudioFocus(focus);
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nav");
    }

    private void releaseFocus() {
        AudioFocusRequest f = focus;
        if (f != null) getSystemService(AudioManager.class).abandonAudioFocusRequest(f);
    }

    private static AudioAttributes speechAttributes() {
        return new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentTitle("HUD dashboard")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .addAction(action("Zoom \u2212", ACTION_ZOOM_OUT, 1));
        if (Navigator.INSTANCE.active()) {
            b.addAction(action("Zoom +", ACTION_ZOOM_IN, 3)).addAction(action("End nav", ACTION_END_NAV, 5));
        } else {
            b.addAction(action("Auto", ACTION_ZOOM_AUTO, 2)).addAction(action("Zoom +", ACTION_ZOOM_IN, 3));
        }
        return b.addAction(action("Quit", ACTION_QUIT, 4)).build();
    }

    private Notification.Action action(String label, String act, int req) {
        PendingIntent pi = PendingIntent.getService(this, req, new Intent(this, HudService.class).setAction(act),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, label, pi).build();
    }
}
