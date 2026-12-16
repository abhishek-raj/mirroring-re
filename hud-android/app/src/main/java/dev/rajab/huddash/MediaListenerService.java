package dev.rajab.huddash;

import android.service.notification.NotificationListenerService;

/**
 * Exists only so the app can be granted notification access, which Android requires for
 * reading media sessions. It ignores every notification.
 */
public final class MediaListenerService extends NotificationListenerService {}
