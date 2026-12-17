package dev.rajab.huddash;

import android.content.ComponentName;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;

import java.util.List;

/**
 * The song from the active media session. Reads only media-session metadata (title/artist),
 * never notification content. Needs notification access for {@link MediaListenerService}.
 */
final class NowPlaying {
    static final class Track {
        final String title, artist;
        final boolean playing;

        Track(String title, String artist, boolean playing) {
            this.title = title;
            this.artist = artist;
            this.playing = playing;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Track)) return false;
            Track t = (Track) o;
            return t.playing == playing && t.title.equals(title) && t.artist.equals(artist);
        }

        @Override
        public int hashCode() {
            return title.hashCode() * 31 + artist.hashCode() + (playing ? 1 : 0);
        }
    }

    private final MediaSessionManager msm;
    private final ComponentName listener;
    private volatile Track track;
    private volatile MediaController controller;
    private volatile boolean allowed = true;

    NowPlaying(Context ctx) {
        msm = ctx.getSystemService(MediaSessionManager.class);
        listener = new ComponentName(ctx, MediaListenerService.class);
    }

    Track track() {
        return track;
    }

    /** False when notification access hasn't been granted. */
    boolean allowed() {
        return allowed;
    }

    void poll() {
        List<MediaController> sessions;
        try {
            sessions = msm.getActiveSessions(listener);
            allowed = true;
        } catch (SecurityException e) {
            allowed = false;
            track = null;
            controller = null;
            return;
        }
        Track best = null;
        MediaController bestController = null;
        for (MediaController c : sessions) {
            MediaMetadata m = c.getMetadata();
            if (m == null) continue;
            String title = text(m, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
            if (title.isEmpty()) continue;
            String artist = text(m, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            PlaybackState s = c.getPlaybackState();
            boolean playing = s != null && s.getState() == PlaybackState.STATE_PLAYING;
            if (best == null || (playing && !best.playing)) {
                best = new Track(title, artist, playing);
                bestController = c;
            }
            if (playing) break;
        }
        track = best;
        controller = bestController;
    }

    /** Toggles play/pause on the shown song's player. Main thread. */
    void playPause() {
        MediaController c = controller;
        if (c == null) return;
        PlaybackState s = c.getPlaybackState();
        if (s != null && s.getState() == PlaybackState.STATE_PLAYING) c.getTransportControls().pause();
        else c.getTransportControls().play();
    }

    void next() {
        MediaController c = controller;
        if (c != null) c.getTransportControls().skipToNext();
    }

    void previous() {
        MediaController c = controller;
        if (c != null) c.getTransportControls().skipToPrevious();
    }

    private static String text(MediaMetadata m, String a, String b) {
        CharSequence v = m.getText(a);
        if (v == null || v.length() == 0) v = m.getText(b);
        return v == null ? "" : v.toString().trim();
    }
}
