package dev.rajab.huddash;

import android.content.Context;
import android.content.SharedPreferences;

/** User settings. */
final class Prefs {
    static final String TOUCH = "touch_enabled";
    static final String AUTO_SWITCH = "auto_switch";
    static final String SHOW_TOUCHES = "show_touches";
    static final String ANGLE_90 = "angle_90";
    static final String VOICE = "voice";

    private Prefs() {}

    static SharedPreferences get(Context c) {
        return c.getSharedPreferences("hud", Context.MODE_PRIVATE);
    }

    static boolean touch(Context c) {
        return get(c).getBoolean(TOUCH, true);
    }

    /** Phone touch hands touch back to the phone instead of being swallowed. */
    static boolean autoSwitch(Context c) {
        return get(c).getBoolean(AUTO_SWITCH, false);
    }

    static boolean showTouches(Context c) {
        return get(c).getBoolean(SHOW_TOUCHES, false);
    }

    /** VDAT angle 90 makes the HUD report touches over its whole screen (0 = central strip only). */
    static boolean angle90(Context c) {
        return get(c).getBoolean(ANGLE_90, true);
    }

    /** Spoken navigation prompts. */
    static boolean voice(Context c) {
        return get(c).getBoolean(VOICE, true);
    }

    static void set(Context c, String key, boolean v) {
        get(c).edit().putBoolean(key, v).apply();
    }
}
