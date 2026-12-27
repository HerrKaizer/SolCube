// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite.shell;

import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/**
 * Temporarily suppresses vivo/Android lockscreen overlays & animations that can draw above
 * TYPE_ACCESSIBILITY_OVERLAY while Emergency Lock is active (under-display fingerprint icon,
 * touch glow, notification edge halo / Night Pearl, charging animations, wake gestures, sound),
 * and reliably restores every original value when Emergency Lock lifts or expires (even across
 * reboots, backed by /data/local/tmp/.solcube_emerg_stealth.json).
 *
 * NOTE: Intentionally does NOT toggle global zen_mode / DND, so user Focus Modes or SolCube
 * dnd_on routines (e.g. closing apps / airplane mode / wifi off) are never accidentally fired.
 */
final class EmergencyStealth {
    private static final File BACKUP = new File("/data/local/tmp/.solcube_emerg_stealth.json");
    private static final String UNSET_SENTINEL = "__UNSET__";
    private static final Object LOCK = new Object();

    // table, key, suppressedValue
    private static final String[][] OVERRIDES = {
        // Under-display fingerprint icon, touch glow, AOD, wake gestures, edge light flag
        { "secure", "fingerprint_keyguard_enabled", "0" },
        { "secure", "vivo_touch_light_state", "0" },
        { "secure", "globalanimaiotn_is_light_effect", "0" },
        { "secure", "double_tap_to_wake", "0" },
        { "secure", "wake_gesture_enabled", "0" },
        { "secure", "doze_always_on", "0" },
        { "secure", "full_screen_aod_enabled", "0" },
        { "secure", "vivo_integration_aod_enable", "0" },
        { "secure", "screen_off_remind_aod_notification_type", "0" },
        { "secure", "charging_sounds_enabled", "0" },
        { "secure", "charging_vibration_enabled", "0" },

        // vivo Global Animations (edge halo, USB/charging animation, Night Pearl, wake-on-notif, mute)
        { "system", "global_animation_switch_all", "0" },
        { "system", "global_animation_le_screenoff_switch", "0" },
        { "system", "global_animation_le_screenon_switch", "0" },
        { "system", "global_animation_le_notification_all_app_switch", "0" },
        { "system", "notification_wake_nightpearl", "0" },
        { "system", "superx_nightpearl_notification", "0" },
        { "system", "superx_lockscreen_notification", "0" },
        { "system", "notification_wake_up", "0" },
        { "system", "notification_light_pulse", "0" },
        { "system", "status_bar_keygard_notification", "0" },
        { "system", "block_notification_sound_vibration", "1" },
        { "system", "vivo_keyguard_show_charge_mode_switch", "0" },
        { "system", "charge_sound_tips", "0" },
        { "system", "bbk_smart_wakeup", "0" },
        { "system", "bbk_raiseup_wake_enable_setting", "0" },

        // Android heads-up popups
        { "global", "heads_up_notifications_enabled", "0" },
    };

    static void engage() {
        synchronized (LOCK) {
            try {
                // Only snapshot originals if we haven't already saved them (never overwrite originals with 0s!)
                if (!BACKUP.exists()) {
                    JSONObject saved = new JSONObject();
                    for (String[] row : OVERRIDES) {
                        String cur = SysSettings.get(row[0], row[1]);
                        if (cur != null && !cur.isEmpty() && !"null".equals(cur)) {
                            saved.put(row[0] + ":" + row[1], cur);
                        } else {
                            saved.put(row[0] + ":" + row[1], UNSET_SENTINEL);
                        }
                    }
                    writeFile(BACKUP, saved.toString());
                }

                for (String[] row : OVERRIDES) {
                    SysSettings.put(row[0], row[1], row[2]);
                }
                // Android Lockdown Mode: disables fingerprint sensor/icon, face unlock & lockscreen notifications until PIN unlock
                SysSettings.exec("cmd", "lock_settings", "require-strong-auth", "STRONG_AUTH_REQUIRED_AFTER_USER_LOCKDOWN");
                L.i("emergency stealth engaged");
            } catch (Throwable t) {
                L.e("emergency stealth engage failed", t);
            }
        }
    }

    static void restore() {
        synchronized (LOCK) {
            if (!BACKUP.exists()) return;
            try {
                String raw = readFile(BACKUP);
                JSONObject saved = new JSONObject(raw);
                Iterator<String> it = saved.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String val = saved.optString(k, "");
                    if ("zen_mode".equals(k)) {
                        // Legacy backup cleanup from previous build if any remained
                        String mode = switch (val) {
                            case "1" -> "priority";
                            case "2" -> "on";
                            case "3" -> "alarms";
                            default -> "off";
                        };
                        SysSettings.exec("cmd", "notification", "set_dnd", mode);
                        continue;
                    }
                    int sep = k.indexOf(':');
                    if (sep > 0) {
                        String table = k.substring(0, sep);
                        String key = k.substring(sep + 1);
                        if (UNSET_SENTINEL.equals(val)) {
                            if ("system".equals(table) && "block_notification_sound_vibration".equals(key)) {
                                SysSettings.put(table, key, "0");
                            }
                            SysSettings.exec("settings", "delete", table, key);
                        } else if (!val.isEmpty() && !"null".equals(val)) {
                            SysSettings.put(table, key, val);
                        }
                    }
                }
                BACKUP.delete();
                L.i("emergency stealth restored");
            } catch (Throwable t) {
                L.e("emergency stealth restore failed", t);
            }
        }
    }

    static boolean hasBackup() {
        return BACKUP.exists();
    }

    static void sync(boolean active) {
        if (active) engage();
        else restore();
    }

    private static void writeFile(File f, String content) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readFile(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), 65536)];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8) : "{}";
        }
    }

    private EmergencyStealth() {}
}
