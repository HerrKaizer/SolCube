// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.UserManager
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.roundToInt

/**
 * Emergency Lock:
 *  - Triggered by Power hold + Volume Down double-tap (or "Test lock now" in Settings).
 *  - Covers the entire display with a touch-blocking pure-black TYPE_ACCESSIBILITY_OVERLAY
 *    (layer 311000, above apps, lockscreen, status bar, and vivo's gesture bars) and locks
 *    Android's keyguard underneath via GLOBAL_ACTION_LOCK_SCREEN.
 *  - Persists its state in Device-Protected Storage so direct-boot-aware SolCubeA11y re-engages
 *    the overlay immediately after a force reboot before first unlock.
 *  - On a single Power hold, runs a 3-cycle realistic 2-part vivo boot loop:
 *      vibrate -> Part 1 (10s: vivo + Powered by Android) -> 0.1s black
 *      -> Part 2 (8s: vivo only) -> 1s black  (repeated 3 times).
 *    Pressing or holding Power again during the sequence does nothing; holding Power after it
 *    finishes launches the triple boot loop again.
 *  - Tapping the 4 invisible screen corners in the configured order & count lifts the lock ANYTIME
 *    (including during the fake boot loop).
 */
object EmergencyLock {
    const val KEY_UNLOCKED = "lock_emerg_unlocked"
    const val KEY_ENABLED = "lock_emerg_enabled"
    const val KEY_MINS = "lock_emerg_mins"
    const val KEY_UNTIL = "lock_emerg_until"
    const val KEY_SEQ = "lock_emerg_seq"

    const val DEFAULT_MINS = 60
    const val DEFAULT_SEQ = "0,0,3,1,2" // TL x2 -> BR -> TR -> BL

    const val CORNER_TL = 0
    const val CORNER_TR = 1
    const val CORNER_BL = 2
    const val CORNER_BR = 3

    private const val DE_PREFS_NAME = "suite_de"
    private const val KEY_MIGRATED = "emerg_migrated_v1"

    private val main = Handler(Looper.getMainLooper())
    private var overlay: EmergencyLockOverlay? = null

    private fun isUserUnlocked(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
    }.getOrDefault(true)

    private fun dePrefs(ctx: Context): SharedPreferences {
        val deCtx = ctx.applicationContext.createDeviceProtectedStorageContext()
        val dp = deCtx.getSharedPreferences(DE_PREFS_NAME, Context.MODE_PRIVATE)
        if (!dp.getBoolean(KEY_MIGRATED, false) && isUserUnlocked(ctx)) {
            runCatching {
                val ce = Components.prefs(ctx)
                val ed = dp.edit().putBoolean(KEY_MIGRATED, true)
                if (ce.contains(KEY_UNLOCKED)) ed.putBoolean(KEY_UNLOCKED, ce.getBoolean(KEY_UNLOCKED, false))
                if (ce.contains(KEY_ENABLED)) ed.putBoolean(KEY_ENABLED, ce.getBoolean(KEY_ENABLED, false))
                if (ce.contains(KEY_MINS)) ed.putInt(KEY_MINS, ce.getInt(KEY_MINS, DEFAULT_MINS))
                if (ce.contains(KEY_UNTIL)) ed.putLong(KEY_UNTIL, ce.getLong(KEY_UNTIL, 0L))
                if (ce.contains(KEY_SEQ)) ed.putString(KEY_SEQ, ce.getString(KEY_SEQ, DEFAULT_SEQ))
                ed.commit()
            }
        }
        return dp
    }

    private fun writeBoth(ctx: Context, block: (SharedPreferences.Editor) -> Unit) {
        dePrefs(ctx).edit().also { block(it) }.commit()
        if (isUserUnlocked(ctx)) {
            runCatching { Components.prefs(ctx).edit().also { block(it) }.commit() }
        }
    }

    /** Hidden from public builds by default; unlocked once via ADB (content call unlock_emerg or TestReceiver). */
    fun isUnlocked(ctx: Context): Boolean = dePrefs(ctx).getBoolean(KEY_UNLOCKED, false)

    fun setUnlocked(ctx: Context, unlocked: Boolean) {
        writeBoth(ctx) {
            it.putBoolean(KEY_UNLOCKED, unlocked)
            if (!unlocked) it.putBoolean(KEY_ENABLED, false)
        }
        if (!unlocked && isActive(ctx)) {
            lift(ctx, "hidden")
        } else if (isUserUnlocked(ctx)) {
            Thread { Components.syncCts(ctx) }.start()
            SolCubeService.sync(ctx)
        }
    }

    fun isEnabled(ctx: Context): Boolean = isUnlocked(ctx) && dePrefs(ctx).getBoolean(KEY_ENABLED, false)

    fun durationMinutes(ctx: Context): Int =
        dePrefs(ctx).getInt(KEY_MINS, DEFAULT_MINS).coerceIn(1, 1440)

    fun setDurationMinutes(ctx: Context, mins: Int) {
        val v = mins.coerceIn(1, 1440)
        writeBoth(ctx) { it.putInt(KEY_MINS, v) }
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        if (on && !isUnlocked(ctx)) return
        writeBoth(ctx) { it.putBoolean(KEY_ENABLED, on) }
        if (isUserUnlocked(ctx)) {
            Thread { Components.syncCts(ctx) }.start()
            SolCubeService.sync(ctx)
        }
    }

    fun sequence(ctx: Context): List<Int> {
        val raw = dePrefs(ctx).getString(KEY_SEQ, DEFAULT_SEQ).orEmpty()
        val parsed = raw.split(',').mapNotNull { it.trim().toIntOrNull()?.takeIf { c -> c in 0..3 } }
        return if (parsed.size >= 3) parsed else listOf(0, 0, 3, 1, 2)
    }

    fun setSequence(ctx: Context, seq: List<Int>) {
        if (seq.size < 3) return
        val clean = seq.filter { it in 0..3 }.take(20)
        if (clean.size < 3) return
        val joined = clean.joinToString(",")
        writeBoth(ctx) { it.putString(KEY_SEQ, joined) }
    }

    fun cornerLabel(corner: Int): String = when (corner) {
        CORNER_TL -> "TL"
        CORNER_TR -> "TR"
        CORNER_BL -> "BL"
        CORNER_BR -> "BR"
        else -> "?"
    }

    fun formatSequence(seq: List<Int>): String {
        if (seq.isEmpty()) return "Not set"
        val groups = ArrayList<String>()
        var i = 0
        while (i < seq.size) {
            val c = seq[i]
            var count = 1
            while (i + count < seq.size && seq[i + count] == c) count++
            groups.add(if (count > 1) "${cornerLabel(c)} ×$count" else cornerLabel(c))
            i += count
        }
        return groups.joinToString(" → ")
    }

    fun untilMs(ctx: Context): Long = dePrefs(ctx).getLong(KEY_UNTIL, 0L)

    fun remainingMs(ctx: Context): Long = (untilMs(ctx) - System.currentTimeMillis()).coerceAtLeast(0L)

    fun isActive(ctx: Context): Boolean {
        val until = untilMs(ctx)
        if (until <= 0L) return false
        if (System.currentTimeMillis() >= until) {
            writeBoth(ctx) { it.putLong(KEY_UNTIL, 0L) }
            return false
        }
        return true
    }

    /** Engages Emergency Lock for [mins] minutes (default: user's configured duration). */
    fun activate(ctx: Context, mins: Int = durationMinutes(ctx)) {
        val app = ctx.applicationContext
        if (!isUnlocked(app)) return
        val until = System.currentTimeMillis() + mins.coerceIn(1, 1440) * 60_000L
        writeBoth(app) { it.putLong(KEY_UNTIL, until) }
        if (isUserUnlocked(app)) runCatching { AppLog.add(app, "Emergency lock activated (${mins}m)") }
        main.post {
            ensureOverlay(app)
            overlay?.showBlack()
            // Lock real Android keyguard + sleep underneath slightly after our black overlay draws
            main.postDelayed({
                if (isActive(app)) {
                    runCatching {
                        SolCubeA11y.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                    }
                }
            }, 150)
        }
        if (isUserUnlocked(app)) {
            SolCubeService.sync(app)
            Thread {
                runCatching {
                    val cts = Shell.service(Shell.Kind.CTS)
                    if (cts != null) cts.command("emerg_stealth on")
                    else Shell.oneShot(app, "emerg-stealth-on")
                }
                Components.syncCts(app)
            }.start()
        }
    }

    /** Lifts Emergency Lock immediately (called by secret corner combo or expiry). */
    fun lift(ctx: Context, reason: String = "combo") {
        val app = ctx.applicationContext
        writeBoth(app) { it.putLong(KEY_UNTIL, 0L) }
        if (isUserUnlocked(app)) runCatching { AppLog.add(app, "Emergency lock lifted ($reason)") }
        main.post {
            overlay?.stop()
            overlay = null
            if (reason == "combo") {
                runCatching {
                    val vib = getVibrator(app)
                    val eff = VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
                    if (Build.VERSION.SDK_INT >= 33) {
                        val attrs = VibrationAttributes.Builder()
                            .setUsage(VibrationAttributes.USAGE_ALARM)
                            .build()
                        vib?.vibrate(eff, attrs)
                    } else {
                        @Suppress("DEPRECATION")
                        vib?.vibrate(eff)
                    }
                }
            }
        }
        if (isUserUnlocked(app)) {
            Thread {
                runCatching {
                    val cts = Shell.service(Shell.Kind.CTS)
                    if (cts != null) cts.command("emerg_stealth off")
                    else Shell.oneShot(app, "emerg-stealth-off")
                }
                Components.syncCts(app)
            }.start()
            SolCubeService.sync(app)
        }
    }

    fun triggerFakeBoot(ctx: Context) {
        val app = ctx.applicationContext
        if (!isActive(app)) {
            lift(app, "expired")
            return
        }
        main.post {
            ensureOverlay(app)
            overlay?.playFakeBootLoop()
        }
    }

    fun onPowerShort(ctx: Context) {
        val app = ctx.applicationContext
        if (!isActive(app)) {
            lift(app, "expired")
            return
        }
        main.post {
            ensureOverlay(app)
            overlay?.onPowerShort()
        }
    }

    /** Called synchronously by SolCubeA11y.onServiceConnected() (even in Direct Boot) and SolCubeHost. */
    fun syncOverlay(ctx: Context) {
        val app = ctx.applicationContext
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { syncOverlay(app) }
            return
        }
        if (isActive(app)) {
            ensureOverlay(app)
        } else {
            overlay?.stop()
            overlay = null
        }
    }

    fun onA11yDisconnected() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onA11yDisconnected() }
            return
        }
        overlay?.stop()
        overlay = null
    }

    fun onConfigurationChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { onConfigurationChanged() }
            return
        }
        overlay?.onConfigurationChanged()
    }

    internal fun getVibrator(ctx: Context): Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= 31) {
            ctx.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Vibrator::class.java)
        }
    }.getOrNull()

    /**
     * Plays the thick, heavy, gravelly raw motor buzz of a real bootloader power-on / reboot.
     * Routes through SolEngine (shell UID 2000) with bypass flags so lockscreen / haptic settings
     * never drop it, falling back to local Vibrator if SolEngine is unavailable.
     */
    internal fun vibrateBootMotor(ctx: Context) {
        val cts = Shell.service(Shell.Kind.CTS)
        if (cts != null) {
            Thread {
                val ok = runCatching { "ok" == cts.command("boot_vibrate") }.getOrDefault(false)
                if (!ok) vibrateBootMotorLocal(ctx)
            }.apply { isDaemon = true }.start()
            return
        }
        vibrateBootMotorLocal(ctx)
    }

    private fun vibrateBootMotorLocal(ctx: Context) {
        runCatching {
            val vib = getVibrator(ctx) ?: return
            val eff = VibrationEffect.createOneShot(250L, 255)
            if (Build.VERSION.SDK_INT >= 33) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ALARM)
                    .build()
                vib.vibrate(eff, attrs)
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(eff)
            }
        }
    }

    internal fun setShellBootAwake(on: Boolean) {
        val cmd = if (on) "boot_awake on" else "boot_awake off"
        Thread {
            runCatching { Shell.service(Shell.Kind.CTS)?.command(cmd) }
        }.apply { isDaemon = true }.start()
    }

    private fun ensureOverlay(app: Context) {
        if (overlay == null && SolCubeA11y.instance != null) {
            overlay = EmergencyLockOverlay(app).also { it.start() }
        } else {
            overlay?.scheduleExpiryCheck()
        }
    }
}

private class EmergencyLockOverlay(private val ctx: Context) {

    companion object {
        private const val CORNER_DP = 92f
        private const val TAP_RESET_MS = 5_000L

        // Measured directly from this vivo X300 Ultra's real /system/media/bootanimation.zip (1440x3168):
        // logo bounds (324, 1276) size 792x216 -> widthRatio = 0.5500, topRatio = 0.4028
        private const val VIVO_WIDTH_RATIO = 792f / 1440f
        private const val VIVO_TOP_RATIO = 1276f / 3168f
        // Upscaled "Powered by / Android / [Bugdroid]" flush at bottom center
        private const val ANDROID_WIDTH_RATIO = 0.37f

        // Exact 3-cycle boot loop timeline:
        //   vibrate + Part 1 (10s) -> 0.1s black -> Part 2 (8s) -> 1s black  (x3)
        private const val BOOT_CYCLES = 3
        private const val PART1_MS = 10_000L
        private const val INTER_PART_BLACK_MS = 100L
        private const val PART2_MS = 8_000L
        private const val CYCLE_END_BLACK_MS = 1_000L
        private const val WAKELOCK_SAFETY_MS = 70_000L
    }

    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var logoView: ImageView? = null
    private var poweredByView: ImageView? = null
    private var bootWakeLock: PowerManager.WakeLock? = null

    private var looping = false
    private var loopToken = 0

    private val main = Handler(Looper.getMainLooper())
    private var progress = 0
    private var lastCornerTapMs = 0L

    private val expiryCheck = Runnable {
        if (!EmergencyLock.isActive(ctx)) {
            EmergencyLock.lift(ctx, "expired")
        } else {
            scheduleExpiryCheck()
        }
    }

    private fun dp(v: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    private fun screenSize(w: WindowManager): Pair<Int, Int> {
        return runCatching {
            val b = w.maximumWindowMetrics.bounds
            if (b.width() > 0 && b.height() > 0) b.width() to b.height() else null
        }.getOrNull() ?: (ctx.resources.displayMetrics.widthPixels to ctx.resources.displayMetrics.heightPixels)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun start() {
        val a11y = SolCubeA11y.instance ?: return
        val w = a11y.getSystemService(WindowManager::class.java) ?: return
        val (sw, sh) = screenSize(w)
        val portraitW = minOf(sw, sh)
        val portraitH = maxOf(sw, sh)

        val container = object : FrameLayout(a11y) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    handleCornerTap(event.x, event.y, width, height)
                }
                return true
            }
        }.apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true
            isFocusable = false
        }

        // Exact real vivo boot logo (same #CCCCCC color, width, and vertical placement as bootanimation.zip)
        val logoW = (portraitW * VIVO_WIDTH_RATIO).roundToInt().coerceAtLeast(1)
        val logoTop = (portraitH * VIVO_TOP_RATIO).roundToInt()
        val logo = ImageView(a11y).apply {
            setImageResource(R.drawable.ic_vivo_boot_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        container.addView(
            logo,
            FrameLayout.LayoutParams(logoW, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = logoTop
            },
        )

        // Upscaled authentic "Powered by / Android / [Bugdroid]" flush at bottom center (Part 1 only)
        val androidW = (portraitW * ANDROID_WIDTH_RATIO).roundToInt().coerceAtLeast(1)
        val powered = ImageView(a11y).apply {
            setImageResource(R.drawable.ic_powered_by_android)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            isClickable = false
            isFocusable = false
            visibility = View.GONE
        }
        container.addView(
            powered,
            FrameLayout.LayoutParams(androidW, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL),
        )

        val lp = WindowManager.LayoutParams(
            MATCH_PARENT,
            MATCH_PARENT,
            0,
            0,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "SolCubeEmergencyLock"
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        runCatching {
            w.addView(container, lp)
            wm = w
            root = container
            params = lp
            logoView = logo
            poweredByView = powered
            looping = false
            scheduleExpiryCheck()
        }
    }

    fun stop() {
        loopToken++
        looping = false
        main.removeCallbacksAndMessages(null)
        EmergencyLock.setShellBootAwake(false)
        releaseWakeLock()
        val r = root
        val w = wm
        root = null
        wm = null
        params = null
        logoView = null
        poweredByView = null
        if (r != null && w != null) runCatching { w.removeView(r) }
    }

    fun onConfigurationChanged() {
        val r = root ?: return
        val w = wm ?: return
        val lp = params ?: return
        runCatching { w.updateViewLayout(r, lp) }
    }

    fun showBlack() {
        loopToken++
        looping = false
        main.removeCallbacksAndMessages(null)
        logoView?.visibility = View.GONE
        poweredByView?.visibility = View.GONE
        EmergencyLock.setShellBootAwake(false)
        releaseWakeLock()
        setKeepScreenOn(false)
        scheduleExpiryCheck()
    }

    /**
     * Plays 3 exact back-to-back vivo boot loops on a single Power hold:
     *   Cycle 0, 1, 2:
     *     vibrate + Part 1 (10s: vivo + Powered by Android)
     *     -> 0.1s black
     *     -> Part 2 (8s: vivo only)
     *     -> 1s black
     * Pressing or holding Power during the sequence is ignored; holding Power after it finishes
     * launches the triple boot loop again.
     */
    fun playFakeBootLoop() {
        if (!EmergencyLock.isActive(ctx)) {
            EmergencyLock.lift(ctx, "expired")
            return
        }
        if (looping) return
        looping = true
        val token = ++loopToken
        EmergencyLock.setShellBootAwake(true)
        acquireWakeLock()
        setKeepScreenOn(true)
        scheduleExpiryCheck()
        runBootCycle(token, cycleIndex = 0)
    }

    private fun runBootCycle(token: Int, cycleIndex: Int) {
        if (token != loopToken || root == null) return
        if (!EmergencyLock.isActive(ctx)) {
            EmergencyLock.lift(ctx, "expired")
            return
        }

        // Vibrate + immediately show Part 1 (10s: vivo + Powered by Android)
        EmergencyLock.vibrateBootMotor(ctx)
        logoView?.visibility = View.VISIBLE
        poweredByView?.visibility = View.VISIBLE

        // After 10s -> 0.1s pure black screen
        main.postDelayed({
            if (token != loopToken || root == null) return@postDelayed
            logoView?.visibility = View.GONE
            poweredByView?.visibility = View.GONE

            // After 0.1s -> Part 2 (8s: vivo only)
            main.postDelayed({
                if (token != loopToken || root == null) return@postDelayed
                logoView?.visibility = View.VISIBLE
                poweredByView?.visibility = View.GONE

                // After 8s -> 1s pure black screen
                main.postDelayed({
                    if (token != loopToken || root == null) return@postDelayed
                    logoView?.visibility = View.GONE
                    poweredByView?.visibility = View.GONE

                    // After 1s black -> either next cycle or finish sequence
                    main.postDelayed({
                        if (token != loopToken || root == null) return@postDelayed
                        if (cycleIndex + 1 < BOOT_CYCLES) {
                            runBootCycle(token, cycleIndex + 1)
                        } else {
                            looping = false
                            EmergencyLock.setShellBootAwake(false)
                            releaseWakeLock()
                            setKeepScreenOn(false)
                        }
                    }, CYCLE_END_BLACK_MS)
                }, PART2_MS)
            }, INTER_PART_BLACK_MS)
        }, PART1_MS)
    }

    fun onPowerShort() {
        // Ignore power presses completely while the triple boot loop is running
        if (looping) return
        scheduleExpiryCheck()
    }

    fun scheduleExpiryCheck() {
        main.removeCallbacks(expiryCheck)
        val rem = EmergencyLock.remainingMs(ctx)
        if (rem <= 0L) {
            EmergencyLock.lift(ctx, "expired")
            return
        }
        val delay = minOf(rem + 200L, 15_000L)
        main.postDelayed(expiryCheck, delay)
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        runCatching {
            releaseWakeLock()
            val pm = ctx.getSystemService(PowerManager::class.java) ?: return
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "SolCube:EmergencyBootLoop",
            )
            wl.setReferenceCounted(false)
            wl.acquire(WAKELOCK_SAFETY_MS)
            bootWakeLock = wl
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            bootWakeLock?.let { if (it.isHeld) it.release() }
        }
        bootWakeLock = null
    }

    private fun setKeepScreenOn(keep: Boolean) {
        val r = root ?: return
        val w = wm ?: return
        val lp = params ?: return
        val has = (lp.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        if (has == keep) return
        lp.flags = if (keep) {
            lp.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        }
        runCatching { w.updateViewLayout(r, lp) }
    }

    private fun handleCornerTap(x: Float, y: Float, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val zone = dp(CORNER_DP)
        val corner = when {
            x <= zone && y <= zone -> EmergencyLock.CORNER_TL
            x >= w - zone && y <= zone -> EmergencyLock.CORNER_TR
            x <= zone && y >= h - zone -> EmergencyLock.CORNER_BL
            x >= w - zone && y >= h - zone -> EmergencyLock.CORNER_BR
            else -> -1
        }
        if (corner < 0) {
            progress = 0
            return
        }
        val now = System.currentTimeMillis()
        if (lastCornerTapMs > 0L && now - lastCornerTapMs > TAP_RESET_MS) {
            progress = 0
        }
        lastCornerTapMs = now

        val seq = EmergencyLock.sequence(ctx)
        if (seq.isEmpty()) return
        if (corner == seq[progress]) {
            progress++
            if (progress >= seq.size) {
                progress = 0
                EmergencyLock.lift(ctx, "combo")
            }
        } else {
            progress = if (corner == seq[0]) 1 else 0
        }
    }
}
