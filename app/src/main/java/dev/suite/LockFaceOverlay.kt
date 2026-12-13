// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite

import android.app.KeyguardManager
import android.content.Context
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Pure-black TYPE_ACCESSIBILITY_OVERLAY strip covering OriginOS's lock screen top status bar
 * (when KEY_SB_LOCK is enabled, y=0..41dp) and/or "No face detected" text area
 * (when KEY_HIDE_FACE_TIPS is enabled, y=40..74dp) while the lock screen is visible.
 *
 * Hosted inside [SolCubeA11y] so it renders above StatusBar (151000) and NotificationShade
 * (171000) at layer 311000 without triggering system overlay notifications.
 *
 * Receives 0ms touch-down notifications from CtsListener when the user's finger touches the
 * under-display ultrasonic fingerprint sensor while locked, dropping the mask ~100ms BEFORE
 * the biometric unlock animation begins so there is zero flash on unlock.
 */
class LockFaceOverlay(private val ctx: Context) {

    companion object {
        private const val SB_HEIGHT_DP = 41f    // 164 px @ 640 dpi (StatusBar height)
        private const val FACE_TOP_DP = 40f     // 160 px @ 640 dpi (vivo_face_unlock_container top)
        private const val FACE_HEIGHT_DP = 34f  // 136 px @ 640 dpi (covers y=160..296, above date @ 304)
        private const val WATCHDOG_MS = 16L
        // Delay showing after SCREEN_ON so fast screen-off fingerprint unlocks never flash the bar
        private const val SHOW_DELAY_MS = 220L
        private const val FP_GRACE_MS = 600L
        // Keep the bar visible through OriginOS's ~500ms lockscreen screen-off fade-out animation
        private const val HIDE_AFTER_SLEEP_MS = 800L
        private const val FP_VERIFY_KEY = "vivo_fingerprint_verifying_state"
    }

    private var wm: WindowManager? = null
    private var view: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var visible = false
    private var lastFpTouchMs = 0L
    private val main = Handler(Looper.getMainLooper())
    private val km = ctx.getSystemService(KeyguardManager::class.java)
    private val pm = ctx.getSystemService(PowerManager::class.java)

    private val delayedShow = Runnable {
        if (shouldShow()) show() else hide()
    }

    private val hideAfterSleep = Runnable {
        if (pm?.isInteractive != true || !isLocked()) {
            hide()
        }
    }

    private val unlockWatchdog = object : Runnable {
        override fun run() {
            if (!visible) return
            if (!isLocked() || isFpVerifying()) {
                hide()
                return
            }
            if (pm?.isInteractive != true) {
                scheduleHideAfterSleep()
                return
            }
            main.postDelayed(this, WATCHDOG_MS)
        }
    }

    private val fpObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            if (isFpVerifying()) {
                onFpTouch()
            } else if (pm?.isInteractive == true && isLocked()) {
                main.removeCallbacks(delayedShow)
                main.postDelayed(delayedShow, 220L)
            }
        }
    }
    private var fpObserverRegistered = false

    private fun dp(v: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()

    private fun screenWidth(w: WindowManager): Int {
        val bw = runCatching { w.maximumWindowMetrics.bounds.width() }.getOrDefault(0)
        return if (bw > 0) bw else ctx.resources.displayMetrics.widthPixels.coerceAtLeast(1)
    }

    /** Computes (topPx, heightPx) based on which lockscreen hide toggles are enabled. */
    private fun computeVerticalBounds(): Pair<Int, Int> {
        val hideSb = Components.enabled(ctx, Components.KEY_SB_LOCK)
        val hideFace = Components.enabled(ctx, Components.KEY_HIDE_FACE_TIPS)
        return when {
            hideSb && hideFace -> 0 to dp(FACE_TOP_DP + FACE_HEIGHT_DP) // y = 0..296 px (status bar + face text)
            hideSb -> 0 to dp(SB_HEIGHT_DP)                             // y = 0..164 px (status bar only)
            else -> dp(FACE_TOP_DP) to dp(FACE_HEIGHT_DP)               // y = 160..296 px (face text only)
        }
    }

    private fun isFpVerifying(): Boolean = runCatching {
        Settings.Secure.getInt(ctx.contentResolver, FP_VERIFY_KEY, 0) != 0
    }.getOrDefault(false)

    private fun isLocked(): Boolean {
        val k = km ?: return false
        if (!k.isKeyguardLocked) return false
        return !k.isDeviceSecure || k.isDeviceLocked
    }

    fun start() {
        val a11y = SolCubeA11y.instance ?: return
        val w = a11y.getSystemService(WindowManager::class.java) ?: return
        val (topPx, heightPx) = computeVerticalBounds()
        val v = View(a11y).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            alpha = 0f
        }
        val lp = WindowManager.LayoutParams(
            screenWidth(w),
            heightPx,
            0,
            topPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "SolCubeLockFaceMask"
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        runCatching {
            w.addView(v, lp)
            wm = w
            view = v
            params = lp
            visible = false
            runCatching {
                ctx.contentResolver.registerContentObserver(
                    Settings.Secure.getUriFor(FP_VERIFY_KEY),
                    false,
                    fpObserver,
                )
                fpObserverRegistered = true
            }
            sync()
        }
    }

    fun stop() {
        main.removeCallbacks(delayedShow)
        main.removeCallbacks(hideAfterSleep)
        main.removeCallbacks(unlockWatchdog)
        if (fpObserverRegistered) {
            runCatching { ctx.contentResolver.unregisterContentObserver(fpObserver) }
            fpObserverRegistered = false
        }
        val v = view
        val w = wm
        view = null
        wm = null
        params = null
        visible = false
        if (v != null && w != null) runCatching { w.removeView(v) }
    }

    fun updateGeometry() {
        val w = wm ?: return
        val v = view ?: return
        val lp = params ?: return
        val newW = screenWidth(w)
        val (newY, newH) = computeVerticalBounds()
        if (lp.width != newW || lp.y != newY || lp.height != newH) {
            lp.width = newW
            lp.y = newY
            lp.height = newH
            runCatching { w.updateViewLayout(v, lp) }
        }
        sync()
    }

    fun onConfigurationChanged() = updateGeometry()

    /**
     * Called at <1ms latency by CtsListener when a finger touches the ultrasonic FP sensor zone
     * on the lockscreen. Drops the bar immediately BEFORE biometric unlock animation starts;
     * if the scan fails and the screen is still locked 600ms later, re-shows automatically.
     */
    fun onFpTouch() {
        lastFpTouchMs = SystemClock.elapsedRealtime()
        hide()
        main.postDelayed(delayedShow, FP_GRACE_MS)
    }

    fun onScreenEvent(ev: String) {
        when (ev) {
            "unlock" -> hide()
            "off" -> {
                main.removeCallbacks(delayedShow)
                if (visible && isLocked()) {
                    scheduleHideAfterSleep()
                } else {
                    hide()
                }
            }
            "on" -> {
                main.removeCallbacks(hideAfterSleep)
                main.removeCallbacks(delayedShow)
                val sinceFp = SystemClock.elapsedRealtime() - lastFpTouchMs
                if (sinceFp in 0 until FP_GRACE_MS) {
                    hide()
                    main.postDelayed(delayedShow, FP_GRACE_MS - sinceFp)
                    return
                }
                if (visible) {
                    if (!shouldShow()) hide()
                    else {
                        main.removeCallbacks(unlockWatchdog)
                        main.postDelayed(unlockWatchdog, WATCHDOG_MS)
                    }
                } else {
                    main.postDelayed(delayedShow, SHOW_DELAY_MS)
                }
            }
        }
    }

    fun sync() {
        main.removeCallbacks(delayedShow)
        main.removeCallbacks(hideAfterSleep)
        if (shouldShow()) show() else hide()
    }

    private fun shouldShow(): Boolean {
        val p = pm ?: return false
        if (!p.isInteractive) return false
        if (isFpVerifying()) return false
        if (SystemClock.elapsedRealtime() - lastFpTouchMs < FP_GRACE_MS) return false
        return isLocked()
    }

    private fun scheduleHideAfterSleep() {
        main.removeCallbacks(unlockWatchdog)
        main.removeCallbacks(hideAfterSleep)
        main.postDelayed(hideAfterSleep, HIDE_AFTER_SLEEP_MS)
    }

    private fun show() {
        main.removeCallbacks(hideAfterSleep)
        val v = view ?: return
        if (!visible) {
            v.alpha = 1f
            v.visibility = View.VISIBLE
            visible = true
        }
        main.removeCallbacks(unlockWatchdog)
        main.postDelayed(unlockWatchdog, WATCHDOG_MS)
    }

    private fun hide() {
        main.removeCallbacks(delayedShow)
        main.removeCallbacks(hideAfterSleep)
        main.removeCallbacks(unlockWatchdog)
        val v = view ?: return
        if (visible) {
            v.alpha = 0f
            v.visibility = View.GONE
            visible = false
        }
    }
}
