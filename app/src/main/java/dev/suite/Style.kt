// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite

import android.content.Context
import android.content.SharedPreferences

/** User-adjustable look of the pill, shared between the app screen and the overlay service. */
object Style {
    const val PREFS = "style"
    const val KEY_BG_OPACITY = "bgOpacity"   // 0..100 %
    const val KEY_SIZE = "size"              // 50..250 % of the base size
    const val KEY_GRAY = "grayNumbers"
    const val KEY_SHOW_LOAD = "showLoad"
    const val KEY_LOAD_BARS = "loadBars"
    const val KEY_BLUR = "blur"
    const val KEY_PORTRAIT_LAYOUT = "portraitLayout"
    const val KEY_LANDSCAPE_LAYOUT = "landscapeLayout"
    const val LAYOUT_VERTICAL = "vertical"
    const val LAYOUT_HORIZONTAL = "horizontal"
    const val LAYOUT_CAMERA = "camera"
    const val KEY_BATTERY_ONLY = "batteryOnly"
    const val KEY_HIDE_PORTRAIT = "hidePortrait"
    const val KEY_RESPAWN_CENTER = "respawnCenter"

    const val DEFAULT_BG_OPACITY = 35
    const val DEFAULT_SIZE = 100
    const val MIN_SIZE = 50
    const val MAX_SIZE = 250

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun showLoad(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SHOW_LOAD, true)
    fun loadBars(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_LOAD_BARS, false)
    fun blur(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_BLUR, true)
    fun portraitLayout(ctx: Context): String =
        prefs(ctx).getString(KEY_PORTRAIT_LAYOUT, LAYOUT_VERTICAL) ?: LAYOUT_VERTICAL
    fun landscapeLayout(ctx: Context): String =
        prefs(ctx).getString(KEY_LANDSCAPE_LAYOUT, LAYOUT_HORIZONTAL) ?: LAYOUT_HORIZONTAL
    fun batteryOnly(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_BATTERY_ONLY, false)
    fun hidePortrait(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_HIDE_PORTRAIT, false)
    fun respawnCenter(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_RESPAWN_CENTER, false)
    const val KEY_SHOW_FPS = "showFps"
    fun showFps(ctx: Context): Boolean = Components.enabled(ctx, Components.KEY_FPS)

    /** Resets both portrait and landscape pill coordinates to screen center and moves the live pill. */
    fun resetPosition(ctx: Context) {
        ctx.getSharedPreferences("pos", Context.MODE_PRIVATE).edit()
            .putFloat("fx_port", 0.5f)
            .putFloat("fy_port", 0.5f)
            .putFloat("fx_land", 0.5f)
            .putFloat("fy_land", 0.5f)
            .apply()
        TempOverlay.recenter()
    }
}
