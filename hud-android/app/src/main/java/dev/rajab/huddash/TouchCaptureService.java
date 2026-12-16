package dev.rajab.huddash;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;

/**
 * Receives the HUD's Bluetooth touchscreen and turns it into dashboard touches.
 *
 * <p>Android maps the HUD's touch panel onto the phone's own screen, and accessibility can only
 * capture every touchscreen at once. By default, phone touches are swallowed while the HUD
 * streams. With auto-switch ({@link Prefs#autoSwitch}) touch moves between the two instead:
 * <ul>
 *   <li>HUD mode: all touches are captured. HUD touches drive the dashboard; a phone touch
 *       switches to phone mode (that first touch is used up by the switch).
 *   <li>Phone mode: nothing is captured, so the phone works normally. A 1 px overlay watches
 *       touch-downs anywhere (ACTION_OUTSIDE, coordinates hidden by Android, device kept). A HUD
 *       touch, {@link #PHONE_IDLE_MS} without a phone touch, or the screen turning off switches
 *       back to HUD mode.
 * </ul>
 * A long press of volume-down (0.8 s) turns HUD touch off and on. Reads no screen content.
 *
 * <p>Replaying phone touches with dispatchGesture does not work: injected gestures pass
 * through the same capture filter. Observing touches without consuming them needs a signature
 * permission.
 */
public final class TouchCaptureService extends AccessibilityService {
    private static final String TAG = "HudTouch";
    private static final long LONG_PRESS_MS = 800;
    private static final long TOAST_EVERY_MS = 5000;
    static final long PHONE_IDLE_MS = 10_000;

    private static final int OFF = 0, HUD = 1, PHONE = 2;

    private static volatile TouchCaptureService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private int mode = -1;
    private boolean capturing;
    private View watcher;
    private long lastPhoneDown;
    private long lastToast;
    private long volumeDownAt = -1;
    private int activePointer = -1;

    static boolean connected() {
        return instance != null;
    }

    /** Called from the main thread by {@link HudService}; {@code wanted} = streaming and touch on. */
    static void update(boolean wanted) {
        TouchCaptureService s = instance;
        if (s != null) s.refresh(wanted && s.externalTouchscreen() != null);
    }

    private InputDevice externalTouchscreen() {
        InputManager im = getSystemService(InputManager.class);
        for (int id : im.getInputDeviceIds()) {
            InputDevice d = im.getInputDevice(id);
            if (isHud(d)) return d;
        }
        return null;
    }

    private static boolean isHud(InputDevice d) {
        return d != null && d.isExternal() && d.supportsSource(InputDevice.SOURCE_TOUCHSCREEN);
    }

    private void refresh(boolean wanted) {
        if (!wanted) {
            setMode(OFF);
        } else if (mode != PHONE || !Prefs.autoSwitch(this)) {
            setMode(HUD);
        } else if (!getSystemService(PowerManager.class).isInteractive()
                || SystemClock.uptimeMillis() - lastPhoneDown > PHONE_IDLE_MS) {
            setMode(HUD);
        }
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
        capturing = true;
        mode = -1;
        setMode(OFF);
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        showWatcher(false);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        showWatcher(false);
        super.onDestroy();
    }

    private void setMode(int m) {
        if (m == mode) return;
        if (!setCapture(m == HUD)) return;
        showWatcher(m == PHONE);
        mode = m;
        activePointer = -1;
        if (m == PHONE) lastPhoneDown = SystemClock.uptimeMillis();
        Log.i(TAG, "touch mode " + (m == HUD ? "hud" : m == PHONE ? "phone" : "off"));
    }

    private boolean setCapture(boolean on) {
        if (on == capturing) return true;
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) return false;
        info.setMotionEventSources(on ? InputDevice.SOURCE_TOUCHSCREEN : 0);
        setServiceInfo(info);
        capturing = on;
        return true;
    }

    private void showWatcher(boolean show) {
        WindowManager wm = getSystemService(WindowManager.class);
        try {
            if (show && watcher == null) {
                View v = new View(this);
                v.setOnTouchListener((view, e) -> {
                    if (e.getActionMasked() == MotionEvent.ACTION_OUTSIDE) onOutsideDown(e);
                    return false;
                });
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                        PixelFormat.TRANSPARENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                wm.addView(v, lp);
                watcher = v;
            } else if (!show && watcher != null) {
                View v = watcher;
                watcher = null;
                wm.removeView(v);
            }
        } catch (RuntimeException ex) {
            Log.w(TAG, "touch watcher", ex);
        }
    }

    private void onOutsideDown(MotionEvent e) {
        if (mode != PHONE) return;
        if (isHud(e.getDevice())) {
            setMode(HUD);
        } else {
            lastPhoneDown = SystemClock.uptimeMillis();
        }
    }

    @Override
    public void onMotionEvent(MotionEvent e) {
        if (mode != HUD) return;
        InputDevice d = e.getDevice();
        if (!isHud(d)) {
            if (e.getActionMasked() != MotionEvent.ACTION_DOWN) return;
            if (Prefs.autoSwitch(this)) {
                setMode(PHONE);
                Toast.makeText(this, "Phone touch on. The car screen takes over again after "
                        + PHONE_IDLE_MS / 1000 + " s without touching the phone.",
                        Toast.LENGTH_SHORT).show();
            } else {
                long now = SystemClock.uptimeMillis();
                if (now - lastToast > TOAST_EVERY_MS) {
                    lastToast = now;
                    Toast.makeText(this, "Phone touch is paused while the HUD is connected. "
                            + "Hold volume-down to toggle.", Toast.LENGTH_LONG).show();
                }
            }
            return;
        }
        HudService s = HudService.instance;
        if (s == null) return;
        int action;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                activePointer = e.getPointerId(0);
                action = MapGestures.DOWN;
                break;
            case MotionEvent.ACTION_MOVE:
                action = MapGestures.MOVE;
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                action = MapGestures.UP;
                break;
            default:
                return; // extra fingers are ignored
        }
        int i = activePointer < 0 ? -1 : e.findPointerIndex(activePointer);
        if (i < 0) return;
        float[] p = toHud(e.getX(i), e.getY(i));
        s.onHudTouch(action, p[0], p[1]);
        if (action == MapGestures.UP) activePointer = -1;
    }

    private float[] toHud(float x, float y) {
        Display disp = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Point size = new Point();
        disp.getRealSize(size);
        double[] n = TouchMap.natural(x, y, size.x, size.y, disp.getRotation());
        return TouchMap.toScreen(n[0], n[1]);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent e) {
        if (e.getKeyCode() != KeyEvent.KEYCODE_VOLUME_DOWN) return false;
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            volumeDownAt = e.getEventTime();
        } else if (e.getAction() == KeyEvent.ACTION_UP && volumeDownAt >= 0) {
            if (e.getEventTime() - volumeDownAt >= LONG_PRESS_MS) {
                boolean on = !Prefs.touch(this);
                Prefs.set(this, Prefs.TOUCH, on);
                main.post(() -> {
                    update(on && HudService.streaming());
                    Toast.makeText(this, on ? "HUD touch on" : "HUD touch off (phone touch restored)",
                            Toast.LENGTH_SHORT).show();
                });
            }
            volumeDownAt = -1;
        }
        return false; // never swallow the key; the volume still changes
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}
}
