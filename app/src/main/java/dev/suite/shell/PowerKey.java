// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite.shell;

import android.media.AudioManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Power button: hold 0.5 s (screen on) -> Circle to Search with the ripple starting at the
 * power button. Everything else is passed through to the system unchanged.
 *
 * The listener takes the power key device exclusively (EVIOCGRAB), so the system only sees
 * what we inject:
 *  - screen off: presses are passed through immediately (wake-up is not delayed);
 *  - screen on, released before 0.5 s: a normal press is injected on release
 *    (Android turns the screen off on key-up anyway);
 *  - a volume key pressed while power is held: the press is passed through immediately
 *    so power+volume combos (screenshot, power off) keep working;
 *  - held 0.5 s: our gesture fires and the key never reaches the system.
 * If this process dies the kernel drops the grab and the power button works normally again.
 */
final class PowerKey {
    static final int EV_KEY = 1, KEY_POWER = 116, KEY_VOLUMEDOWN = 114, KEY_VOLUMEUP = 115;
    static final int EVIOCGRAB = 0x40044590;   // _IOW('E', 0x90, int)

    // where the ripple starts: power button on the right edge (natural portrait, 0..1)
    static float fx = 1.0f, fy = 0.37f;
    static volatile long holdMs = 350;      // set from SolCube
    static volatile boolean cts = true;     // hold = Circle to Search
    static volatile boolean act = false;    // hold = "Power button hold" card's action
    static volatile boolean routine = false; // hold = Routine trigger (priority when matched)
    static volatile boolean emergEnabled = false; // Power hold + Vol Down double-tap -> Emergency Lock
    static volatile boolean emergActive = false;  // Emergency Lock currently active (Power hold -> fake boot)
    static volatile boolean hasDedicatedVolDown = false;
    static volatile boolean volDownGrabbed = false;
    static volatile boolean started;

    static final Object lock = new Object();
    static boolean down, pass, fired;
    static boolean emergPending, emergFired, emergBootFired;
    static int emergVolTaps;
    static long emergVolDownAt;
    static final long EMERG_TAP_WINDOW_MS = 850;
    static final long EMERG_SCREENSHOT_FALLBACK_MS = 450;
    static final long EMERG_FAKE_BOOT_HOLD_MS = 1200;
    static final long VOL_CHORD_DELAY_MS = 50;

    // Grabbed dedicated Volume Down state (prevents volume decrease / HUD on Power+VolDown screenshot)
    static final Object volDownLock = new Object();
    static boolean vdPending, vdInjected;
    static long vdDownUptime;
    static int vdRepeatCount;
    static ScheduledFuture<?> vdDelayTask, vdRepeater;
    // volume keys: currently held (0 = down, 1 = up) and when one was last pressed
    static final boolean[] volHeld = new boolean[2];
    static long volPressedAt = -1_000_000;
    static long volDownPressedAt = -1_000_000;
    static final long COMBO_WINDOW_MS = 250;
    static long downAt, downUptime;
    static CtsListener.Capture cap;

    static Object input, power, audioSvc;
    static Method inject, isInteractive, userActivity, adjustVol;
    static volatile boolean bootAwake;
    static volatile long bootAwakeUntil;
    static final Object bootAwakeLock = new Object();
    static Thread bootAwakeThread;
    static final Map<Integer, Integer> scanToKey = new HashMap<>();
    static final ScheduledExecutorService keyRepeater = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "key-repeat");
        t.setDaemon(true);
        return t;
    });

    static final class HeldKey {
        final int scanCode, keyCode;
        final long downTime;
        int repeatCount;
        boolean sawKernelRepeat;
        boolean released;
        ScheduledFuture<?> repeater;

        HeldKey(int scanCode, int keyCode, long downTime) {
            this.scanCode = scanCode;
            this.keyCode = keyCode;
            this.downTime = downTime;
        }
    }

    static synchronized void start(String powerDev, String... volumeDevs) {
        start(powerDev, "", null, volumeDevs);
    }

    static synchronized void start(String powerDev, String powerDevName, String... volumeDevs) {
        start(powerDev, powerDevName, null, volumeDevs);
    }

    static synchronized void start(String powerDev, String powerDevName, String volDownGrabDev, String... volumeDevs) {
        if (started || powerDev == null || powerDev.isEmpty()) return;
        try {
            Class<?> img = Class.forName("android.hardware.input.InputManagerGlobal");
            input = img.getMethod("getInstance").invoke(null);
            inject = img.getMethod("injectInputEvent", android.view.InputEvent.class, int.class);
            IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "power");
            power = Class.forName("android.os.IPowerManager$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, b);
            isInteractive = power.getClass().getMethod("isInteractive");
            // Find IPowerManager.userActivity(int displayId, long time, int event, int flags) or (long time, int event, int flags)
            for (Method m : power.getClass().getMethods()) {
                if (!"userActivity".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if ((ps.length == 4 && ps[0] == int.class && ps[1] == long.class && ps[2] == int.class && ps[3] == int.class)
                        || (ps.length == 3 && ps[0] == long.class && ps[1] == int.class && ps[2] == int.class)) {
                    userActivity = m;
                    break;
                }
            }
        } catch (Throwable t) {
            L.i("power key disabled (no inject/power service): " + t);
            return;
        }
        loadKeyLayout(powerDev, powerDevName);
        started = true;
        volDownGrabbed = false;
        Thread t = new Thread(() -> readPower(powerDev), "power");
        t.setDaemon(true); t.start();
        for (String v : volumeDevs) {
            boolean grab = volDownGrabDev != null && volDownGrabDev.equals(v);
            if (grab) volDownGrabbed = true;
            Thread vt = new Thread(() -> {
                if (grab) readVolumeDownGrabbed(v);
                else readVolume(v);
            }, grab ? "volume-down" : "volume");
            vt.setDaemon(true); vt.start();
        }
        Thread timer = new Thread(PowerKey::timer, "power-timer");
        timer.setDaemon(true); timer.start();
    }

    private static void loadKeyLayout(String devPath, String devName) {
        scanToKey.clear();
        // Standard Linux input-event-codes fallbacks for hardware keys sharing a PMIC/kpd node
        scanToKey.put(114, KeyEvent.KEYCODE_VOLUME_DOWN);
        scanToKey.put(115, KeyEvent.KEYCODE_VOLUME_UP);
        scanToKey.put(113, KeyEvent.KEYCODE_VOLUME_MUTE);
        scanToKey.put(102, KeyEvent.KEYCODE_HOME);
        scanToKey.put(172, KeyEvent.KEYCODE_HOME);
        scanToKey.put(158, KeyEvent.KEYCODE_BACK);
        scanToKey.put(139, KeyEvent.KEYCODE_MENU);
        scanToKey.put(127, KeyEvent.KEYCODE_MENU);
        scanToKey.put(212, KeyEvent.KEYCODE_CAMERA);
        scanToKey.put(528, KeyEvent.KEYCODE_FOCUS);
        scanToKey.put(217, KeyEvent.KEYCODE_SEARCH);
        scanToKey.put(226, KeyEvent.KEYCODE_HEADSETHOOK);
        scanToKey.put(164, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        scanToKey.put(163, KeyEvent.KEYCODE_MEDIA_NEXT);
        scanToKey.put(165, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
        scanToKey.put(166, KeyEvent.KEYCODE_MEDIA_STOP);
        scanToKey.put(143, KeyEvent.KEYCODE_WAKEUP);
        scanToKey.put(142, KeyEvent.KEYCODE_SLEEP);
        scanToKey.put(582, KeyEvent.KEYCODE_VOICE_ASSIST);
        scanToKey.put(583, KeyEvent.KEYCODE_ASSIST);

        List<String> loaded = new ArrayList<>();
        String[] genericPaths = {
            "/system/usr/keylayout/Generic.kl",
            "/product/usr/keylayout/Generic.kl",
            "/vendor/usr/keylayout/Generic.kl",
            "/odm/usr/keylayout/Generic.kl",
        };
        for (String p : genericPaths) {
            if (parseKlFile(p)) loaded.add(p);
        }
        if (devName != null && devName.toLowerCase(Locale.US).contains("mtk")) {
            if (parseKlFile("/system/usr/keylayout/mtk-kpd.kl")) loaded.add("/system/usr/keylayout/mtk-kpd.kl");
            if (parseKlFile("/vendor/usr/keylayout/mtk-kpd.kl")) loaded.add("/vendor/usr/keylayout/mtk-kpd.kl");
        }
        if (devName != null && !devName.isEmpty()) {
            String kl = devName.replaceAll("[^A-Za-z0-9_-]", "_") + ".kl";
            String[] dirs = {"/system", "/system_ext", "/product", "/vendor", "/odm"};
            for (String d : dirs) {
                String p = d + "/usr/keylayout/" + kl;
                if (parseKlFile(p)) loaded.add(p);
            }
        }
        String dumpsysKl = findKeyLayoutInDumpsys(devPath, devName);
        if (dumpsysKl != null && !dumpsysKl.isEmpty() && parseKlFile(dumpsysKl)) {
            loaded.add(dumpsysKl + " (dumpsys)");
        }
        L.i("keylayout for " + devName + " (" + devPath + "): " + loaded);
    }

    private static String findKeyLayoutInDumpsys(String devPath, String devName) {
        try {
            String dump = SysSettings.exec("dumpsys", "input");
            if (dump == null || dump.isEmpty()) return null;
            String curHeaderName = null, curPath = null, curKl = null;
            String nameFallback = null;
            for (String raw : dump.split("\n")) {
                String line = raw.trim();
                if (line.startsWith("Device ") && line.contains(":")) {
                    if (curKl != null) {
                        if (devPath != null && devPath.equals(curPath)) return curKl;
                        if (nameFallback == null && devName != null && !devName.isEmpty() && devName.equals(curHeaderName)) {
                            nameFallback = curKl;
                        }
                    }
                    curHeaderName = line.substring(line.indexOf(':') + 1).trim();
                    curPath = null;
                    curKl = null;
                } else if (line.startsWith("Path:")) {
                    curPath = line.substring(5).trim();
                } else if (line.startsWith("KeyLayoutFile:")) {
                    String kl = line.substring(14).trim();
                    if (!kl.isEmpty() && !"none".equalsIgnoreCase(kl)) curKl = kl;
                }
            }
            if (curKl != null) {
                if (devPath != null && devPath.equals(curPath)) return curKl;
                if (nameFallback == null && devName != null && !devName.isEmpty() && devName.equals(curHeaderName)) {
                    nameFallback = curKl;
                }
            }
            return nameFallback;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean parseKlFile(String path) {
        boolean parsed = false;
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            parsed = true;
            String line;
            while ((line = r.readLine()) != null) {
                int hash = line.indexOf('#');
                if (hash >= 0) line = line.substring(0, hash);
                line = line.trim();
                if (line.isEmpty()) continue;
                String[] parts = line.split("\\s+");
                if (parts.length >= 3 && "key".equals(parts[0])) {
                    try {
                        int scan = Integer.decode(parts[1]);
                        int kc = KeyEvent.keyCodeFromString("KEYCODE_" + parts[2]);
                        if (kc != KeyEvent.KEYCODE_UNKNOWN) scanToKey.put(scan, kc);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return parsed;
    }

    static boolean interactive() {
        try { return (Boolean) isInteractive.invoke(power); } catch (Throwable t) { return true; }
    }

    /** Resets Android's Keyguard / PowerManager user-activity sleep timer from shell UID 2000. */
    static void pokeUserActivity() {
        long now = SystemClock.uptimeMillis();
        if (!interactive()) {
            injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_WAKEUP, now, now, 0);
            injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_WAKEUP, now, now, 0);
        }
        try {
            if (power != null && userActivity != null) {
                if (userActivity.getParameterCount() == 4) {
                    userActivity.invoke(power, 0, now, 0, 0);
                } else {
                    userActivity.invoke(power, now, 0, 0);
                }
                return;
            }
        } catch (Throwable t) {
            L.i("userActivity invoke failed: " + t);
        }
        // Fallback if IPowerManager.userActivity signature differs: inject harmless wake key
        injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_WAKEUP, now, now, 0);
        injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_WAKEUP, now, now, 0);
    }

    /** Keeps the screen awake across Android's 5s Keyguard timeout for the entire triple boot loop. */
    static void setBootAwake(boolean on) {
        synchronized (bootAwakeLock) {
            if (!on) {
                bootAwake = false;
                bootAwakeUntil = 0L;
                bootAwakeLock.notifyAll();
                return;
            }
            bootAwake = true;
            bootAwakeUntil = SystemClock.elapsedRealtime() + 65_000L;
            if (bootAwakeThread == null || !bootAwakeThread.isAlive()) {
                bootAwakeThread = new Thread(() -> {
                    while (true) {
                        synchronized (bootAwakeLock) {
                            if (!bootAwake || SystemClock.elapsedRealtime() >= bootAwakeUntil) {
                                bootAwake = false;
                                break;
                            }
                        }
                        pokeUserActivity();
                        synchronized (bootAwakeLock) {
                            if (!bootAwake) break;
                            try { bootAwakeLock.wait(2000L); } catch (InterruptedException e) { break; }
                        }
                    }
                }, "boot-awake");
                bootAwakeThread.setDaemon(true);
                bootAwakeThread.start();
            } else {
                bootAwakeLock.notifyAll();
            }
        }
    }

    static boolean injectKeyEvent(int action, int keyCode, long downTime, long eventTime, int repeatCount) {
        try {
            KeyEvent e = new KeyEvent(downTime, eventTime, action, keyCode, repeatCount, 0,
                    -1 /* virtual keyboard */, 0 /* scanCode */, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
            Object ok = inject.invoke(input, e, 0 /* async */);
            if (Boolean.FALSE.equals(ok)) {
                L.i("inject returned false for keyCode=" + keyCode + " action=" + action);
                return false;
            }
            return true;
        } catch (Throwable t) {
            L.i("inject failed for keyCode=" + keyCode + ": " + t);
            return false;
        }
    }

    private static void adjustVolumeFallback(int keyCode) {
        int dir = keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ? AudioManager.ADJUST_LOWER : AudioManager.ADJUST_RAISE;
        int flags = AudioManager.FLAG_SHOW_UI | AudioManager.FLAG_PLAY_SOUND;
        try {
            if (audioSvc == null || adjustVol == null) {
                IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                        .getMethod("getService", String.class).invoke(null, "audio");
                if (b != null) {
                    audioSvc = Class.forName("android.media.IAudioService$Stub")
                            .getMethod("asInterface", IBinder.class).invoke(null, b);
                    for (Method m : audioSvc.getClass().getMethods()) {
                        if (!"adjustSuggestedStreamVolume".equals(m.getName())) continue;
                        Class<?>[] ps = m.getParameterTypes();
                        if (ps.length >= 4 && ps[0] == int.class && ps[1] == int.class && ps[2] == int.class) {
                            adjustVol = m;
                            break;
                        }
                    }
                }
            }
            if (audioSvc != null && adjustVol != null) {
                Class<?>[] ps = adjustVol.getParameterTypes();
                Object[] args = new Object[ps.length];
                args[0] = dir;
                args[1] = AudioManager.USE_DEFAULT_STREAM_TYPE;
                args[2] = flags;
                int strIdx = 0;
                for (int i = 3; i < ps.length; i++) {
                    if (ps[i] == String.class) args[i] = strIdx++ == 0 ? "com.android.shell" : "SolCube";
                    else if (ps[i] == int.class) args[i] = 0;
                    else if (ps[i] == boolean.class) args[i] = false;
                }
                adjustVol.invoke(audioSvc, args);
                return;
            }
        } catch (Throwable t) {
            audioSvc = null;
            adjustVol = null;
            L.i("IAudioService volume fallback failed: " + t);
        }
        SysSettings.exec("cmd", "media_session", "volume", "--adj", dir < 0 ? "lower" : "raise", "--show");
    }

    static void injectKey(int action, long downTime) {
        injectKeyEvent(action, KeyEvent.KEYCODE_POWER, downTime, SystemClock.uptimeMillis(), 0);
    }

    static void readPower(String dev) {
        FileDescriptor fd = null;
        Map<Integer, HeldKey> otherDown = new HashMap<>();
        try {
            fd = android.system.Os.open(dev, android.system.OsConstants.O_RDONLY, 0);
            Method ioctl = android.system.Os.class.getMethod("ioctlInt", FileDescriptor.class, int.class);
            ioctl.invoke(null, fd, EVIOCGRAB);
            L.i("power key grabbed: " + dev);
            FileInputStream in = new FileInputStream(fd);
            byte[] b = new byte[24 * 16];
            while (true) {
                int n = in.read(b);
                if (n <= 0) break;
                for (int o = 0; o + 24 <= n; o += 24) {
                    int type = (b[o + 16] & 0xff) | (b[o + 17] & 0xff) << 8;
                    int code = (b[o + 18] & 0xff) | (b[o + 19] & 0xff) << 8;
                    int val = (b[o + 20] & 0xff) | (b[o + 21] & 0xff) << 8 | (b[o + 22] & 0xff) << 16 | (b[o + 23]) << 24;
                    if (type == EV_KEY) {
                        if (code == KEY_POWER) onPower(val);
                        else onOtherKey(code, val, otherDown);
                    }
                }
            }
        } catch (Throwable t) {
            L.i("power key reader stopped: " + t);
        } finally {
            long now = SystemClock.uptimeMillis();
            for (HeldKey hk : otherDown.values()) {
                synchronized (hk) {
                    hk.released = true;
                    if (hk.repeater != null) { hk.repeater.cancel(false); hk.repeater = null; }
                }
                injectKeyEvent(KeyEvent.ACTION_UP, hk.keyCode, hk.downTime, now, 0);
            }
            // closing the fd releases the grab -> the system gets the button back
            try { if (fd != null) android.system.Os.close(fd); } catch (Throwable ignored) {}
            started = false;
        }
    }

    static void onOtherKey(int scanCode, int val, Map<Integer, HeldKey> otherDown) {
        if (val != 0 && val != 1 && val != 2) return;
        Integer mapped = scanToKey.get(scanCode);
        int keyCode = mapped != null ? mapped : KeyEvent.KEYCODE_UNKNOWN;
        if (val == 1 && keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            L.i("unmapped key on grabbed power dev: scan=" + scanCode);
        }
        boolean isVol = keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP;
        long now = SystemClock.uptimeMillis();
        if (val == 1) {
            if (isVol) onVolume(keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ? 0 : 1, true);
            HeldKey stale = otherDown.remove(scanCode);
            if (stale != null) {
                synchronized (stale) {
                    stale.released = true;
                    if (stale.repeater != null) { stale.repeater.cancel(false); stale.repeater = null; }
                }
            }
            HeldKey hk = new HeldKey(scanCode, keyCode, now);
            otherDown.put(scanCode, hk);
            if (!injectKeyEvent(KeyEvent.ACTION_DOWN, keyCode, now, now, 0) && isVol) {
                adjustVolumeFallback(keyCode);
            }
            hk.repeater = keyRepeater.scheduleAtFixedRate(() -> {
                int rep;
                synchronized (hk) {
                    if (hk.released || hk.sawKernelRepeat) return;
                    rep = ++hk.repeatCount;
                }
                if (!injectKeyEvent(KeyEvent.ACTION_DOWN, hk.keyCode, hk.downTime, SystemClock.uptimeMillis(), rep) && isVol) {
                    adjustVolumeFallback(hk.keyCode);
                }
            }, 400, 50, TimeUnit.MILLISECONDS);
        } else if (val == 2) {
            HeldKey hk = otherDown.get(scanCode);
            if (hk == null) return;
            int rep;
            long dt;
            synchronized (hk) {
                if (hk.released) return;
                hk.sawKernelRepeat = true;
                if (hk.repeater != null) { hk.repeater.cancel(false); hk.repeater = null; }
                rep = ++hk.repeatCount;
                dt = hk.downTime;
            }
            if (!injectKeyEvent(KeyEvent.ACTION_DOWN, keyCode, dt, now, rep) && isVol) {
                adjustVolumeFallback(keyCode);
            }
        } else {
            if (isVol) onVolume(keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ? 0 : 1, false);
            HeldKey hk = otherDown.remove(scanCode);
            long dt = now;
            if (hk != null) {
                synchronized (hk) {
                    hk.released = true;
                    if (hk.repeater != null) { hk.repeater.cancel(false); hk.repeater = null; }
                    dt = hk.downTime;
                }
            }
            injectKeyEvent(KeyEvent.ACTION_UP, keyCode, dt, now, 0);
        }
    }

    static void onVolume(int idx, boolean pressed) {
        boolean triggerLock = false;
        synchronized (lock) {
            volHeld[idx] = pressed;
            if (pressed) {
                long now = CtsListener.now();
                volPressedAt = now;
                if (idx == 0) volDownPressedAt = now;
                if (emergActive) {
                    return;
                }
                if (idx == 0 && down && emergEnabled && !emergFired) {
                    if (emergVolTaps == 0 || now - emergVolDownAt > EMERG_TAP_WINDOW_MS) {
                        emergVolTaps = 1;
                    } else {
                        emergVolTaps++;
                    }
                    emergVolDownAt = now;
                    if (emergVolTaps >= 2) {
                        emergFired = true;
                        emergPending = false;
                        fired = true;
                        pass = false;
                        emergActive = true;
                        emergVolTaps = 0;
                        cap = null;
                        triggerLock = true;
                    } else if (!pass && !fired) {
                        emergPending = true;
                        cap = null;
                        lock.notifyAll();
                    }
                } else if (down && !pass && !fired) {             // combo: hand power to the system now
                    pass = true;
                    injectKey(KeyEvent.ACTION_DOWN, downUptime);
                }
            }
        }
        if (triggerLock) {
            L.i("emergency lock triggered (power hold + vol down x2)");
            Haptics.singleClick();
            Thread st = new Thread(EmergencyStealth::engage, "emerg-stealth");
            st.setDaemon(true);
            st.start();
            SysSettings.sendEmergencyEvent("lock");
        }
    }

    static void onPower(int val) {
        if (val == 2) return;   // autorepeat
        boolean shortWhileLocked = false;
        boolean wakeFirst = false;
        boolean takeScreenshot = false;
        boolean cancelVol = false;
        synchronized (lock) {
            if (val == 1) {
                down = true; fired = false; cap = null;
                emergPending = false; emergFired = false; emergBootFired = false;
                emergVolTaps = 0; emergVolDownAt = 0;
                AppKeeper.kick();
                downAt = CtsListener.now(); downUptime = SystemClock.uptimeMillis();
                if (emergActive) {
                    pass = false;
                    cancelVol = true;
                    lock.notifyAll();
                } else {
                    // If Emergency Lock is enabled and Vol Down was just pressed / is held right with Power,
                    // enter emergPending so pressing Power+VolDown together + tapping VolDown a 2nd time
                    // triggers Emergency Lock without firing power_hold; releasing after 1 tap (or holding)
                    // triggers a native screenshot via KEYCODE_SYSRQ.
                    boolean volDownFirst = emergEnabled && !volHeld[1] && (volHeld[0] || downAt - volDownPressedAt < COMBO_WINDOW_MS);
                    if (volDownFirst && interactive()) {
                        emergPending = true;
                        emergVolTaps = 1;
                        emergVolDownAt = downAt;
                        pass = false;
                        cancelVol = true;
                        lock.notifyAll();
                    } else {
                        // a volume key already down (or pressed a moment ago): it's a combo
                        // (screenshot / power menu), so give power to the system right away
                        boolean combo = volHeld[0] || volHeld[1] || downAt - volPressedAt < COMBO_WINDOW_MS;
                        pass = combo || !interactive();
                        if (combo) L.i("power+volume combo (volume first)");
                        if (pass) injectKey(KeyEvent.ACTION_DOWN, downUptime);   // screen off: wake now
                        lock.notifyAll();                                        // wake the hold timer
                    }
                }
            } else {
                down = false;
                if (emergActive) {
                    if (!emergBootFired && !emergFired) {
                        shortWhileLocked = true;
                        wakeFirst = !interactive();
                    }
                    emergBootFired = false;
                    emergFired = false;
                    cap = null;
                } else {
                    boolean wasEmerg = emergFired || emergPending;
                    // User pressed Power + Vol Down once and released Power -> normal screenshot!
                    if (emergPending && !emergFired && emergVolTaps == 1 && !pass && !fired) {
                        takeScreenshot = true;
                    }
                    emergPending = false; emergFired = false; emergVolTaps = 0;
                    if (pass) injectKey(KeyEvent.ACTION_UP, downUptime);
                    else if (!fired && !wasEmerg) {                      // short press
                        injectKey(KeyEvent.ACTION_DOWN, downUptime);
                        injectKey(KeyEvent.ACTION_UP, downUptime);
                    }
                    cap = null;
                }
            }
        }
        if (cancelVol) {
            cancelPendingVolDown();
            return;
        }
        if (takeScreenshot) {
            L.i("power + vol down -> screenshot");
            long now = SystemClock.uptimeMillis();
            if (!injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SYSRQ, now, now, 0)
                    || !injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SYSRQ, now, now, 0)) {
                SysSettings.exec("input", "keyevent", "120");
            }
        }
        if (shortWhileLocked) {
            if (wakeFirst) {
                long now = SystemClock.uptimeMillis();
                injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_WAKEUP, now, now, 0);
                injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_WAKEUP, now, now, 0);
            }
            SysSettings.sendEmergencyEvent("power_short");
        }
    }

    static void cancelPendingVolDown() {
        synchronized (volDownLock) {
            vdPending = false;
            if (vdDelayTask != null) { vdDelayTask.cancel(false); vdDelayTask = null; }
        }
    }

    private static void startInjectedVolDownLocked() {
        long now = SystemClock.uptimeMillis();
        vdInjected = true;
        vdDownUptime = now;
        vdRepeatCount = 0;
        if (!injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, now, now, 0)) {
            adjustVolumeFallback(KeyEvent.KEYCODE_VOLUME_DOWN);
        }
        if (vdRepeater != null) vdRepeater.cancel(false);
        final long dt = now;
        vdRepeater = keyRepeater.scheduleAtFixedRate(() -> {
            int rep;
            synchronized (volDownLock) {
                if (!vdInjected || vdDownUptime != dt) return;
                rep = ++vdRepeatCount;
            }
            if (!injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, dt, SystemClock.uptimeMillis(), rep)) {
                adjustVolumeFallback(KeyEvent.KEYCODE_VOLUME_DOWN);
            }
        }, 400, 50, TimeUnit.MILLISECONDS);
    }

    private static void handleGrabbedVolDown(int val) {
        if (val != 0 && val != 1) return; // ignore kernel autorepeat; we drive clean repeats via keyRepeater
        onVolume(0, val == 1);
        if (val == 1) {
            boolean swallow;
            boolean delayForChord;
            synchronized (lock) {
                swallow = emergActive || (emergEnabled && (down || emergPending || emergFired));
                delayForChord = emergEnabled && !swallow;
            }
            synchronized (volDownLock) {
                if (vdDelayTask != null) { vdDelayTask.cancel(false); vdDelayTask = null; }
                if (vdRepeater != null) { vdRepeater.cancel(false); vdRepeater = null; }
                vdPending = false;
                if (swallow) return;
                if (delayForChord) {
                    vdPending = true;
                    vdDelayTask = keyRepeater.schedule(() -> {
                        boolean suppress;
                        synchronized (lock) {
                            suppress = down || emergActive || emergPending || emergFired;
                        }
                        synchronized (volDownLock) {
                            if (!vdPending) return;
                            vdPending = false;
                            vdDelayTask = null;
                            if (suppress) return;
                            startInjectedVolDownLocked();
                        }
                    }, VOL_CHORD_DELAY_MS, TimeUnit.MILLISECONDS);
                } else {
                    startInjectedVolDownLocked();
                }
            }
        } else {
            boolean wasPending = false;
            boolean sendUp = false;
            long dt = SystemClock.uptimeMillis();
            synchronized (volDownLock) {
                if (vdDelayTask != null) { vdDelayTask.cancel(false); vdDelayTask = null; }
                if (vdRepeater != null) { vdRepeater.cancel(false); vdRepeater = null; }
                if (vdPending) {
                    vdPending = false;
                    wasPending = true;
                } else if (vdInjected) {
                    vdInjected = false;
                    dt = vdDownUptime;
                    sendUp = true;
                }
            }
            boolean tapNow = false;
            if (wasPending) {
                synchronized (lock) {
                    tapNow = !down && !emergActive && !emergPending && !emergFired;
                }
            }
            if (tapNow) {
                long now = SystemClock.uptimeMillis();
                if (!injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, now, now, 0)) {
                    adjustVolumeFallback(KeyEvent.KEYCODE_VOLUME_DOWN);
                } else {
                    injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, now, now, 0);
                }
            } else if (sendUp) {
                injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, dt, SystemClock.uptimeMillis(), 0);
            }
        }
    }

    static void readVolumeDownGrabbed(String dev) {
        FileDescriptor fd = null;
        try {
            fd = android.system.Os.open(dev, android.system.OsConstants.O_RDONLY, 0);
            Method ioctl = android.system.Os.class.getMethod("ioctlInt", FileDescriptor.class, int.class);
            ioctl.invoke(null, fd, EVIOCGRAB);
            L.i("volume-down key grabbed: " + dev);
            FileInputStream in = new FileInputStream(fd);
            byte[] b = new byte[24 * 16];
            while (true) {
                int n = in.read(b);
                if (n <= 0) break;
                for (int o = 0; o + 24 <= n; o += 24) {
                    int type = (b[o + 16] & 0xff) | (b[o + 17] & 0xff) << 8;
                    int code = (b[o + 18] & 0xff) | (b[o + 19] & 0xff) << 8;
                    int val = (b[o + 20] & 0xff) | (b[o + 21] & 0xff) << 8 | (b[o + 22] & 0xff) << 16 | (b[o + 23]) << 24;
                    if (type == EV_KEY && code == KEY_VOLUMEDOWN) {
                        handleGrabbedVolDown(val);
                    }
                }
            }
        } catch (Throwable t) {
            L.i("volume-down grabbed reader stopped (" + dev + "): " + t);
        } finally {
            boolean sendUp = false;
            long dt = SystemClock.uptimeMillis();
            synchronized (volDownLock) {
                vdPending = false;
                if (vdDelayTask != null) { vdDelayTask.cancel(false); vdDelayTask = null; }
                if (vdRepeater != null) { vdRepeater.cancel(false); vdRepeater = null; }
                if (vdInjected) { vdInjected = false; dt = vdDownUptime; sendUp = true; }
            }
            if (sendUp) injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, dt, SystemClock.uptimeMillis(), 0);
            try { if (fd != null) android.system.Os.close(fd); } catch (Throwable ignored) {}
        }
    }

    static void readVolume(String dev) {
        try (FileInputStream in = new FileInputStream(dev)) {
            byte[] b = new byte[24 * 16];
            while (true) {
                int n = in.read(b);
                if (n <= 0) break;
                for (int o = 0; o + 24 <= n; o += 24) {
                    int type = (b[o + 16] & 0xff) | (b[o + 17] & 0xff) << 8;
                    int code = (b[o + 18] & 0xff) | (b[o + 19] & 0xff) << 8;
                    int val = (b[o + 20] & 0xff) | (b[o + 21] & 0xff) << 8 | (b[o + 22] & 0xff) << 16 | (b[o + 23]) << 24;
                    if (type != EV_KEY || (code != KEY_VOLUMEDOWN && code != KEY_VOLUMEUP)) continue;
                    if (val != 0 && val != 1) continue;
                    onVolume(code == KEY_VOLUMEDOWN ? 0 : 1, val == 1);
                }
            }
        } catch (Throwable t) {
            L.i("volume reader " + dev + " stopped: " + t);
        }
    }

    static void timer() {
        while (true) {
            // sleep until the power key is held with the screen on (onPower notifies)
            synchronized (lock) {
                while (!(down && !pass && !fired)) {
                    try { lock.wait(); } catch (InterruptedException e) { return; }
                }
            }
            try { Thread.sleep(15); } catch (InterruptedException e) { return; }
            CtsListener.Capture c = null;
            boolean fire = false;
            boolean fireFakeBoot = false;
            boolean fireScreenshot = false;
            synchronized (lock) {
                if (down && !pass && !fired) {
                    long now = CtsListener.now();
                    long held = now - downAt;
                    if (emergActive) {
                        if (!emergBootFired && held >= EMERG_FAKE_BOOT_HOLD_MS) {
                            emergBootFired = true;
                            fired = true;
                            fireFakeBoot = true;
                        }
                    } else if (emergPending) {
                        // Waiting to see if Vol Down is tapped a second time, or held for a real screenshot
                        if (volHeld[0] && now - emergVolDownAt >= EMERG_SCREENSHOT_FALLBACK_MS) {
                            emergPending = false;
                            fired = true;
                            fireScreenshot = true;
                        } else if (!volHeld[0] && now - emergVolDownAt > EMERG_TAP_WINDOW_MS) {
                            emergPending = false;
                        }
                    } else if (!cts && !act && !routine) {
                        // Only emergency lock is using the power-key grab: wait 800 ms for a Vol Down
                        // combo, then pass through so normal power-menu long-press still works.
                        if (held >= 800) {
                            pass = true;
                            injectKey(KeyEvent.ACTION_DOWN, downUptime);
                        }
                    } else {
                        if (cts && CtsListener.animate && cap == null && held >= CtsListener.captureAfter(holdMs)) {
                            cap = new CtsListener.Capture();
                            cap.start();
                        }
                        if (held >= holdMs) { fired = true; fire = true; c = cap; }
                    }
                }
            }
            if (fireScreenshot) {
                L.i("power + vol down hold -> screenshot");
                long now = SystemClock.uptimeMillis();
                if (!injectKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SYSRQ, now, now, 0)
                        || !injectKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SYSRQ, now, now, 0)) {
                    SysSettings.exec("input", "keyevent", "120");
                }
            }
            if (fireFakeBoot) {
                L.i("emergency lock: power hold -> fake vivo boot loop");
                if (!bootAwake) {
                    setBootAwake(true);
                }
                SysSettings.sendEmergencyEvent("fake_boot");
            }
            if (fire) {
                if (routine && CtsListener.triggerRoutine("power_hold")) {
                    L.i("power hold → routine");
                    Haptics.powerHold();
                } else if (cts) {
                    L.i("power hold");
                    CtsListener.fire(fx, fy, new float[]{fx, fy, fx, fy}, c);
                } else if (act) {
                    L.i("power hold → SolCube action");
                    // the "Power button hold" card: SolCube's invisible activity opens the app / switches the sound mode / runs action
                    Haptics.powerHold();
                    SysSettings.exec("am", "start", "-n", "dev.suite/.HoldActivity",
                            "-f", "0x10800000");   // NEW_TASK | NO_ANIMATION
                } else {
                    L.i("power hold → no matching routine");
                }
            }
        }
    }
}

