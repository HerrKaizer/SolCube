// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite.shell;

import android.content.ComponentName;
import android.content.IntentFilter;
import android.os.IBinder;

import dev.suite.ISolCubeService;

import java.lang.reflect.Method;

/**
 * One-off shell-user jobs ("dev.suite:util"), started when needed and stopped right after.
 *   prefer-double <component> <set,comma,separated>
 *       makes <component> the "always" handler of vivo's double-power-press intent
 *       (vivo.intent.action.NFC_BUS_SWINGSPLASH), like picking it with "Always" in the chooser.
 */
public class UtilUserService extends ISolCubeService.Stub {
    public UtilUserService() { L.tag = "SolCube.util"; }

    private static volatile Thread session;

    private static final String RESTART_SCRIPT =
            "sleep 0.3\n" +
            "HAD_A11Y=0\n" +
            "A11Y='dev.suite/dev.suite.SolCubeA11y'\n" +
            "CUR=$(settings get secure enabled_accessibility_services 2>/dev/null)\n" +
            "case \":$CUR:\" in\n" +
            "  *\":$A11Y:\"*|*\":dev.suite/.SolCubeA11y:\"*) HAD_A11Y=1 ;;\n" +
            "esac\n" +
            "kill_suite() {\n" +
            "  ps -A -o PID=,NAME= 2>/dev/null | while read -r p n; do\n" +
            "    [ \"$p\" = \"$$\" ] && continue\n" +
            "    case \"$n\" in\n" +
            "      dev.suite|dev.suite:*) kill -9 \"$p\" 2>/dev/null ;;\n" +
            "    esac\n" +
            "  done\n" +
            "}\n" +
            "kill_suite\n" +
            "am force-stop dev.suite >/dev/null 2>&1\n" +
            "sleep 0.3\n" +
            "kill_suite\n" +
            "am force-stop dev.suite >/dev/null 2>&1\n" +
            "sleep 2\n" +
            "if [ \"$HAD_A11Y\" = 1 ]; then\n" +
            "  NOW=$(settings get secure enabled_accessibility_services 2>/dev/null)\n" +
            "  [ \"$NOW\" = \"null\" ] && NOW=''\n" +
            "  case \":$NOW:\" in\n" +
            "    *\":$A11Y:\"*|*\":dev.suite/.SolCubeA11y:\"*) ;;\n" +
            "    *)\n" +
            "      if [ -z \"$NOW\" ]; then NEXT=\"$A11Y\"; else NEXT=\"$NOW:$A11Y\"; fi\n" +
            "      ESC=$(printf '%s' \"$NEXT\" | sed 's/:/\\\\:/g')\n" +
            "      content insert --uri content://settings/secure --bind name:s:enabled_accessibility_services --bind \"value:s:$ESC\" >/dev/null 2>&1\n" +
            "      ;;\n" +
            "  esac\n" +
            "  content insert --uri content://settings/secure --bind name:s:accessibility_enabled --bind value:s:1 >/dev/null 2>&1\n" +
            "fi\n" +
            "sleep 0.4\n" +
            "am start -n dev.suite/.MainActivity -f 0x10008000 >/dev/null 2>&1\n";

    @Override public String command(String cmd) {
        try {
            if (cmd.equals("restart-suite")) {
                ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c",
                        "setsid /system/bin/sh -c 'eval \"$SUITE_RESTART_SCRIPT\"' </dev/null >/dev/null 2>&1 &");
                pb.environment().put("SUITE_RESTART_SCRIPT", RESTART_SCRIPT);
                pb.redirectInput(new java.io.File("/dev/null"));
                pb.redirectOutput(new java.io.File("/dev/null"));
                pb.redirectError(new java.io.File("/dev/null"));
                pb.start().waitFor();
                return "ok";
            }
            if (cmd.startsWith("put ")) {   // put <table> <key> <value>
                String[] p = cmd.split(" ");
                SysSettings.put(p[1], p[2], p[3]);
                L.i("put " + p[1] + " " + p[2] + " = " + p[3]);
                return "ok";
            }
            if (cmd.equals("cleanup-old-backup")) {
                // 2.1.1–2.1.2 saved all settings (routines, Wi-Fi names, apps) to public Downloads
                java.io.File f = new java.io.File("/sdcard/Download/Suite/suite-backup.json");
                if (f.exists() && !f.delete()) return "failed";
                java.io.File dir = f.getParentFile();
                String[] left = dir == null ? null : dir.list();
                if (left != null && left.length == 0) dir.delete();
                // drop the media index entry too, so it doesn't linger in file pickers
                SysSettings.exec("content", "delete", "--uri", "content://media/external/file",
                        "--where", "_display_name='suite-backup.json'");
                L.i("old public backup removed");
                return "ok";
            }
            if (cmd.equals("keep-alive")) {
                // Android's own background exemptions for SolCube. vivo's per-app "background high power
                // usage" switch lives inside com.iqoo.powersaving with no shell interface, so it can't be set here.
                SysSettings.exec("dumpsys", "deviceidle", "whitelist", "+dev.suite");
                SysSettings.exec("cmd", "appops", "set", "dev.suite", "RUN_ANY_IN_BACKGROUND", "allow");
                SysSettings.exec("cmd", "appops", "set", "dev.suite", "RUN_IN_BACKGROUND", "allow");
                SysSettings.exec("cmd", "appops", "set", "dev.suite", "AUTO_REVOKE_PERMISSIONS_IF_UNUSED", "ignore");
                SysSettings.exec("am", "set-standby-bucket", "dev.suite", "active");
                return "ok";
            }
            if (cmd.equals("routines-orphans")) {   // all routines off: put back what a "Back to before" was waiting for
                return "put back " + RoutinesUserService.restoreOrphansSaved();
            }
            if (cmd.equals("grant-basics")) {
                // Once, right after the engine first connects: what a user would otherwise have to grant by hand.
                // (Accessibility is switched on separately, only while a feature needs it.)
                SysSettings.exec("pm", "grant", "dev.suite", "android.permission.POST_NOTIFICATIONS");
                SysSettings.exec("appops", "set", "dev.suite", "SYSTEM_ALERT_WINDOW", "allow");
                SysSettings.exec("cmd", "notification", "allow_dnd", "dev.suite");
                SysSettings.exec("dumpsys", "deviceidle", "whitelist", "+dev.suite");
                L.i("basic permissions granted");
                return "ok";
            }
            if (cmd.equals("cts-assistant")) {
                // Circle to Search & Gemini CTS need Google bound as the active VoiceInteractionService
                // with screen text/screenshot access on (toggling Dev Options or OriginOS can unbind it).
                return ShellActions.ensureGoogleAssistant(false);
            }
            if (cmd.equals("cts")) {   // Circle to Search straight away (no ripple: the listener isn't running)
                if (CtsTrigger.trigger(CtsTrigger.service(), 1)) return "ok";
                String repaired = ShellActions.ensureGoogleAssistant(true);
                if (!"no-google".equals(repaired) && !"failed".equals(repaired)) {
                    try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                    if (CtsTrigger.trigger(CtsTrigger.service(), 1)) return "ok";
                }
                return "failed";
            }
            if (cmd.equals("emerg-stealth-on")) {
                EmergencyStealth.engage();
                return "ok";
            }
            if (cmd.equals("emerg-stealth-off")) {
                EmergencyStealth.restore();
                return "ok";
            }
            if (cmd.equals("enable-a11y")) {
                AppKeeper.ensureA11y();
                return "ok";
            }
            if (cmd.equals("disable-a11y")) {
                AppKeeper.disableA11y();
                return "ok";
            }
            if (cmd.startsWith("run_action ")) {
                ShellActions.runAction(new org.json.JSONObject(cmd.substring(11).trim()), true);
                return "ok";
            }
            if (cmd.equals("list-shortcuts")) {
                return ShellActions.listShortcutsJson();
            }
            if (cmd.equals("display-dp-info")) {
                return displayDpInfoJson();
            }
            if (cmd.startsWith("set-dp ")) {
                int dp = Integer.parseInt(cmd.substring(7).trim());
                return applyDisplayDp(dp);
            }
            if (cmd.startsWith("set-dpi ")) {
                int dpi = Integer.parseInt(cmd.substring(8).trim());
                if (dpi <= 0) {
                    SysSettings.exec("wm", "density", "reset");
                } else {
                    int clamped = Math.max(160, Math.min(800, dpi));
                    SysSettings.exec("wm", "density", String.valueOf(clamped));
                }
                L.i("display dpi -> " + dpi);
                return "ok";
            }
            if (cmd.equals("reset-dp")) {
                SysSettings.exec("wm", "density", "reset");
                L.i("display density reset");
                return "ok";
            }
            if (cmd.startsWith("ringer ")) {   // ringer normal|vibrate|silent
                String m = cmd.substring(7).trim().toUpperCase(java.util.Locale.US);
                SysSettings.exec("cmd", "audio", "set-ringer-mode", m);
                L.i("ringer " + m);
                return "ok";
            }
            if (cmd.startsWith("allow-dnd ")) {   // Do Not Disturb access for SolCube (instant ring changes)
                SysSettings.exec("cmd", "notification", "allow_dnd", cmd.substring(10).trim());
                return "ok";
            }
            if (cmd.startsWith("nfc-session ")) {
                String pkg = cmd.substring(12).trim();
                if (session != null && session.isAlive()) return "ok";   // already watching
                session = new Thread(() -> nfcSession(pkg), "nfc-session");
                session.start();
                return "ok";
            }
            if (cmd.startsWith("prefer-double ")) {
                String[] p = cmd.split(" ");
                ComponentName me = ComponentName.unflattenFromString(p[1]);
                String[] parts = p[2].split(",");
                ComponentName[] set = new ComponentName[parts.length];
                for (int i = 0; i < parts.length; i++) set[i] = ComponentName.unflattenFromString(parts[i]);

                IntentFilter f = new IntentFilter("vivo.intent.action.NFC_BUS_SWINGSPLASH");
                f.addCategory("android.intent.category.DEFAULT");
                int match = IntentFilter.MATCH_CATEGORY_EMPTY | IntentFilter.MATCH_ADJUSTMENT_NORMAL;

                IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "package");
                Object ipm = Class.forName("android.content.pm.IPackageManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
                // drop older "always" choices (e.g. the Double Power Key app), then set ours
                for (ComponentName c : set) {
                    if (c.equals(me)) continue;
                    try {
                        ipm.getClass().getMethod("clearPackagePreferredActivities", String.class).invoke(ipm, c.getPackageName());
                    } catch (Throwable t) {
                        L.e("clear " + c.getPackageName(), t);
                    }
                }
                Method replace = null;
                for (Method m : ipm.getClass().getMethods()) if (m.getName().equals("replacePreferredActivity")) replace = m;
                if (replace == null) return "no replacePreferredActivity";
                replace.invoke(ipm, f, match, set, me, 0);
                L.i("double press → " + me.flattenToShortString());
                return "ok";
            }
        } catch (Throwable t) {
            L.e(cmd, t);
            return String.valueOf(t.getCause() != null ? t.getCause() : t);
        }
        return "";
    }

    private static int[] readDisplayMetrics() {
        int minPx = 0;
        String sz = SysSettings.exec("wm", "size");
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile("Physical size:\\s*(\\d+)x(\\d+)").matcher(sz);
        if (sm.find()) {
            minPx = Math.min(Integer.parseInt(sm.group(1)), Integer.parseInt(sm.group(2)));
        }
        int physDpi = 0, overDpi = 0;
        String dn = SysSettings.exec("wm", "density");
        java.util.regex.Matcher pm = java.util.regex.Pattern.compile("Physical density:\\s*(\\d+)").matcher(dn);
        if (pm.find()) physDpi = Integer.parseInt(pm.group(1));
        java.util.regex.Matcher om = java.util.regex.Pattern.compile("Override density:\\s*(\\d+)").matcher(dn);
        if (om.find()) overDpi = Integer.parseInt(om.group(1));
        return new int[] { minPx, physDpi, overDpi };
    }

    private static String displayDpInfoJson() throws Exception {
        int[] m = readDisplayMetrics();
        int minPx = m[0], physDpi = m[1], overDpi = m[2];
        int curDpi = overDpi > 0 ? overDpi : physDpi;
        int defDp = (minPx > 0 && physDpi > 0) ? Math.round(minPx * 160f / physDpi) : 0;
        int curDp = (minPx > 0 && curDpi > 0) ? Math.round(minPx * 160f / curDpi) : 0;
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("minPx", minPx);
        o.put("physDpi", physDpi);
        o.put("curDpi", curDpi);
        o.put("defaultDp", defDp);
        o.put("currentDp", curDp);
        o.put("overridden", overDpi > 0);
        return o.toString();
    }

    private static String applyDisplayDp(int reqDp) {
        int dp = Math.max(320, Math.min(720, reqDp));
        int[] m = readDisplayMetrics();
        int minPx = m[0], physDpi = m[1], overDpi = m[2];
        if (minPx <= 0 || physDpi <= 0) return "failed";
        int curDpi = overDpi > 0 ? overDpi : physDpi;
        int targetDpi = Math.max(160, Math.min(800, Math.round(minPx * 160f / dp)));
        if (curDpi == targetDpi) return "same";
        if (targetDpi == physDpi) {
            SysSettings.exec("wm", "density", "reset");
        } else {
            SysSettings.exec("wm", "density", String.valueOf(targetDpi));
        }
        L.i("display dp=" + dp + " -> dpi=" + targetDpi + " (minPx=" + minPx + ")");
        return "ok:" + targetDpi;
    }

    /**
     * NFC on now; off again as soon as <pkg> stops being the app in front (~0.4 s; still in
     * recents doesn't count; it gets 10 s to show up first), or once the phone has been locked
     * over it for 3 min. No limit while it's on screen and unlocked. Left alone if NFC was
     * already on. Exits the process when done.
     */
    private static void nfcSession(String pkg) {
        boolean wasOn = nfcOn();
        if (!wasOn) { ShellActions.setNfc(true); L.i("NFC on for " + pkg); SysSettings.notice("NFC on", true); }
        else L.i("NFC was already on");
        try {
            long start = System.currentTimeMillis(), goneSince = 0, lockedSince = 0;
            boolean seen = false;
            while (true) {
                // checked 5x a second so NFC goes off right when the app is left (user: "instant")
                Thread.sleep(200);
                String fp = frontPackage();
                boolean front = pkg.equals(fp);
                long now = System.currentTimeMillis();
                if (front) {
                    seen = true;
                    goneSince = 0;
                    // on screen and unlocked: no limit; locked (screen off / lock screen) over it: 3 min
                    if (!locked()) { lockedSince = 0; continue; }
                    if (lockedSince == 0) lockedSince = now;
                    if (now - lockedSince >= 3 * 60_000L) { L.i("locked for 3 min"); break; }
                    continue;
                }
                if (!seen) { if (now - start > 10_000) break; continue; }
                // two misses in a row (~0.4 s) so a one-frame focus blip doesn't cut NFC mid-payment
                if (goneSince == 0) goneSince = now;
                else if (now - goneSince >= 200) break;
            }
        } catch (InterruptedException ignored) {}
        if (!wasOn) {
            ShellActions.setNfc(false);
            L.i("NFC off (" + pkg + " closed)");
            // notice() runs on its own thread: send it here, before the process exits
            SysSettings.sendNoticeNow("NFC off", true);
        }
        System.exit(0);
    }

    private static boolean nfcOn() {
        for (String l : SysSettings.exec("dumpsys", "nfc").split("\n")) {
            String t = l.trim();
            if (t.startsWith("mState=")) return t.equals("mState=on") || t.equals("mState=turning on");
        }
        return false;
    }

    private static Object wm, pm;
    private static Method keyguard, interactive;

    /** Screen off or lock screen showing. */
    private static boolean locked() {
        try {
            if (wm == null) {
                Method get = Class.forName("android.os.ServiceManager").getMethod("getService", String.class);
                wm = Class.forName("android.view.IWindowManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, get.invoke(null, "window"));
                pm = Class.forName("android.os.IPowerManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, get.invoke(null, "power"));
                keyguard = wm.getClass().getMethod("isKeyguardLocked");
                interactive = pm.getClass().getMethod("isInteractive");
            }
            return (boolean) keyguard.invoke(wm) || !(boolean) interactive.invoke(pm);
        } catch (Throwable t) {
            L.e("lock state", t);
            return false;
        }
    }

    private static Object atm;
    private static Method focused;

    /** Package of the focused task's top activity. */
    private static String frontPackage() {
        try {
            if (atm == null) {
                atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
                focused = atm.getClass().getMethod("getFocusedRootTaskInfo");
            }
            Object info = focused.invoke(atm);
            if (info == null) return "";
            ComponentName top = (ComponentName) info.getClass().getField("topActivity").get(info);
            return top == null ? "" : top.getPackageName();
        } catch (Throwable t) {
            L.e("front app", t);
            return "";
        }
    }

    @Override public void destroy() { System.exit(0); }
    @Override public String status() { return "{\"running\":true}"; }
    @Override public void configure(String json) {
        try {
            SysSettings.setNoticeSecret(new org.json.JSONObject(json).optString("secret", ""));
        } catch (Throwable ignored) {}
    }
}
