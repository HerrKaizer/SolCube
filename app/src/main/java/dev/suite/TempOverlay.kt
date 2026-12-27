// Copyright (c) 2026 HerrKaizer (SolCube). All rights reserved.
// Source-available for inspection only; copying or reuse requires written permission.

package dev.suite

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.text.Layout
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.ceil

/** Floating CPU · GPU · battery temperature pill and optional CPU · GPU load pill. */
class TempOverlay(private val ctx: Context) {

    companion object {
        private const val SOC_INTERVAL_MS = 2_000L
        private const val BATTERY_INTERVAL_MS = 10_000L
        @Volatile var running = false
        @Volatile private var active: TempOverlay? = null

        fun recenter() {
            active?.recenterNow()
        }

        private val setMaterialMethod = runCatching {
            View::class.java.getMethod("setMaterial", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        }.getOrNull()
        private val setCornerMethod = runCatching {
            View::class.java.getMethod("setMaterialCornerRadius", Float::class.javaPrimitiveType)
        }.getOrNull()
        private val setCustomMethod = runCatching {
            View::class.java.getMethod(
                "setMaterialCustomized",
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Float::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Float::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            )
        }.getOrNull()
        private val clearMaterialMethod = runCatching {
            View::class.java.getMethod("clearMaterial")
        }.getOrNull()
    }

    private var winCtx: Context = ctx
    private var wm: WindowManager = ctx.getSystemService(WindowManager::class.java)
    var usingA11y = false
        private set
    private val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
    private var root: LinearLayout? = null
    private var tempView: PillView? = null
    private var loadView: PillView? = null
    private var fpsView: PillView? = null
    private var cutoutSpacer: View? = null
    private var cameraOrder = false
    private var fps: Int? = null
    private var fpsOn = false
    private lateinit var params: WindowManager.LayoutParams
    private val main = Handler(Looper.getMainLooper())
    private var dragging = false
    private var styledPortrait: Boolean? = null   // the orientation applyStyle() last laid the pill out for
    @Volatile private var hiddenInPortrait = false

    private var cpu: Int? = null
    private var gpu: Int? = null
    private var bat: Int? = null
    private var cpuLoad: Int? = null
    private var gpuLoad: Int? = null
    private var lastTempKey: String? = null
    private var lastFpsText: String? = null
    private var lastFpsThreeDigits: Boolean? = null
    private var lastLoadKey: String? = null

    private var worker: HandlerThread? = null
    private var bg: Handler? = null

    private val socTick = object : Runnable {
        override fun run() {
            if (pm.isInteractive && !hiddenInPortrait && Components.enabled(ctx, Components.KEY_TEMP)) {
                val batOnly = Style.batteryOnly(ctx)
                val wantLoad = Style.showLoad(ctx)
                if (!batOnly) {
                    cpu = Thermal.cpu()
                    gpu = Thermal.gpu()
                } else {
                    cpu = null
                    gpu = null
                }
                val needTemps = !batOnly && (cpu == null || gpu == null)
                if (needTemps || wantLoad) {
                    val raw = runCatching { Shell.service(Shell.Kind.TEMP)?.command(if (wantLoad) "all" else "temps") }.getOrNull()
                    if (raw != null) {
                        val p = raw.trim().split(Regex("\\s+"))
                        if (!batOnly) {
                            if (cpu == null) cpu = p.getOrNull(0)?.toIntOrNull()?.takeIf { it in 1..150 }
                            if (gpu == null) gpu = p.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..150 }
                        }
                        if (wantLoad) {
                            cpuLoad = p.getOrNull(2)?.toIntOrNull()?.takeIf { it in 0..100 }?.coerceAtMost(99)
                            gpuLoad = p.getOrNull(3)?.toIntOrNull()?.takeIf { it in 0..100 }?.coerceAtMost(99)
                        } else {
                            cpuLoad = null
                            gpuLoad = null
                        }
                    } else {
                        if (Shell.state() == Shell.State.READY) Shell.start(ctx, Shell.Kind.TEMP)
                        cpuLoad = null
                        gpuLoad = null
                    }
                } else {
                    cpuLoad = null
                    gpuLoad = null
                }
                main.post(::render)
            }
            bg?.postDelayed(this, SOC_INTERVAL_MS)
        }
    }
    // frames per second of the app in front, once a second while the FPS pill is on
    private val fpsTick = object : Runnable {
        override fun run() {
            val want = Style.showFps(ctx) && pm.isInteractive && !hiddenInPortrait
            if (!want && fpsOn) { fpsOn = false; runCatching { Shell.service(Shell.Kind.TEMP)?.command("fps_stop") } }
            if (want) {
                fpsOn = true
                val raw = runCatching { Shell.service(Shell.Kind.TEMP)?.command("fps") }.getOrNull()
                fps = raw?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
                val demo = RenderTest.demoFps   // test hook: show a set range instead (screen recording caps the display at 60 Hz)
                if (demo != null && android.os.SystemClock.elapsedRealtime() < RenderTest.demoFpsUntil) fps = demo.random()
                if (raw == null && Shell.state() == Shell.State.READY) Shell.start(ctx, Shell.Kind.TEMP)
                main.post(::render)
            }
            bg?.postDelayed(this, 1000L)
        }
    }
    private val batteryTick = object : Runnable {
        override fun run() {
            if (!hiddenInPortrait) {
                bat = Thermal.battery(ctx)
                main.post(::render)
            }
            bg?.postDelayed(this, BATTERY_INTERVAL_MS)
        }
    }

    fun start() {
        if (root != null) return
        val a11y = SolCubeA11y.instance
        if (a11y == null && !android.provider.Settings.canDrawOverlays(ctx)) return
        winCtx = a11y ?: ctx
        wm = winCtx.getSystemService(WindowManager::class.java)
        usingA11y = a11y != null
        addOverlay()
        Shell.start(ctx, Shell.Kind.TEMP)
        running = true
        active = this
        val w = HandlerThread("temps").apply { start() }
        worker = w
        bg = Handler(w.looper).apply { post(socTick); post(batteryTick); post(fpsTick) }
    }

    fun stop() {
        running = false
        if (active === this) active = null
        if (fpsOn) { fpsOn = false; Thread { runCatching { Shell.service(Shell.Kind.TEMP)?.command("fps_stop") } }.start() }
        Style.prefs(ctx).unregisterOnSharedPreferenceChangeListener(styleListener)
        bg?.removeCallbacksAndMessages(null)
        worker?.quitSafely()
        bg = null; worker = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        tempView = null
        loadView = null
        fpsView = null
        cutoutSpacer = null
        cameraOrder = false
        lastTempKey = null
        lastFpsText = null
        lastFpsThreeDigits = null
        lastLoadKey = null
        hiddenInPortrait = false
        usingA11y = false
    }

    private fun recenterNow() {
        main.post {
            val v = root ?: return@post
            if (!v.isAttachedToWindow) return@post
            val oldX = params.x; val oldY = params.y
            placeFromPrefs()
            if (params.x != oldX || params.y != oldY) {
                runCatching { wm.updateViewLayout(v, params) }
            }
        }
    }

    private fun activeLayout(screenPortrait: Boolean = isPortrait()): String =
        if (screenPortrait) Style.portraitLayout(ctx) else Style.landscapeLayout(ctx)

    /** True when pills stack in a vertical column: Vertical mode in either orientation, or Around-camera in landscape. */
    private fun isStacked(screenPortrait: Boolean = isPortrait()): Boolean {
        val layout = activeLayout(screenPortrait)
        return layout == Style.LAYOUT_VERTICAL || (!screenPortrait && layout == Style.LAYOUT_CAMERA)
    }

    private fun isCameraSplit(screenPortrait: Boolean = isPortrait()): Boolean =
        activeLayout(screenPortrait) == Style.LAYOUT_CAMERA

    private fun render() {
        val screenPortrait = isPortrait()
        val stacked = isStacked(screenPortrait)
        val batOnly = Style.batteryOnly(ctx)
        val sep = if (stacked) "\n" else " "
        val tempKey = "$stacked|$batOnly|$cpu|$gpu|$bat"
        if (tempKey != lastTempKey) {
            lastTempKey = tempKey
            val sb = android.text.SpannableStringBuilder()
            fun add(v: Int?, color: Int?) {
                if (sb.isNotEmpty()) sb.append(sep)
                val start = sb.length
                sb.append(v?.toString() ?: "--")
                if (color != null) {
                    sb.setSpan(android.text.style.ForegroundColorSpan(color), start, sb.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (!batOnly) {
                add(cpu, socColor(cpu))
                add(gpu, socColor(gpu))
            }
            add(bat, batteryColor(bat))
            tempView?.text = sb
        }

        fun fmt(v: Int?) = v?.toString() ?: "--"
        val fpsText = fmt(fps)
        val threeDigits = (fps ?: 0) >= 100
        if (threeDigits != lastFpsThreeDigits) {
            lastFpsThreeDigits = threeDigits
            updateFpsPillWidth(threeDigits)
        }
        if (fpsText != lastFpsText) {
            lastFpsText = fpsText
            fpsView?.text = fpsText
        }
        loadView?.let { lv ->
            val loadKey = "$stacked|${lv.barMode}|${lv.vertical}|$cpuLoad|$gpuLoad"
            if (loadKey != lastLoadKey) {
                lastLoadKey = loadKey
                lv.barCpu = cpuLoad
                lv.barGpu = gpuLoad
                if (lv.barMode || lv.vertical) lv.invalidate() else lv.text = "${fmt(cpuLoad)}$sep${fmt(gpuLoad)}"
            }
        }
    }

    private val red = 0xFFFF4D4D.toInt()
    private val orange = 0xFFFFA62B.toInt()
    private val loadYellow = 0xFFFFD84D.toInt()
    private val loadOrange = 0xFFFF9526.toInt()

    private fun loadBarColor(v: Int): Int = when {
        v >= 90 -> red
        v >= 75 -> loadOrange
        v >= 50 -> loadYellow
        else -> 0xFFFFFFFF.toInt()
    }

    /** CPU/GPU: red at 85 °C and up. */
    private fun socColor(v: Int?) = if (v != null && v >= 85) red else null

    /** Battery: orange at 42–43 °C, red at 44 °C and up. */
    private fun batteryColor(v: Int?) = when {
        v == null -> null
        v >= 44 -> red
        v >= 42 -> orange
        else -> null
    }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)

    /** Capsule TextView with 3D Liquid Glass surface: fill, bottom bevel, top sheen, and Fresnel rim. */
    private inner class PillView(ctx: Context) : TextView(ctx) {
        var blurApplied: Boolean = false
        var fillColor: Int = 0
            set(value) {
                if (field != value) {
                    field = value
                    fillPaint.color = value
                    invalidate()
                }
            }
        var glass3d: Boolean = true
            set(value) {
                if (field != value) {
                    field = value
                    invalidate()
                }
            }
        var strokePx: Float = 0f
            set(value) {
                if (field != value) {
                    field = value
                    rimPaint.strokeWidth = value
                    updateBoundsAndShaders(width, height)
                    invalidate()
                }
            }
        var barMode: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    requestLayout()
                    invalidate()
                }
            }
        /** Stacked portrait: two upright bars side by side (CPU left, GPU right), filling from the bottom. */
        var vertical: Boolean = false
            set(value) {
                if (field != value) {
                    field = value
                    requestLayout()
                    invalidate()
                }
            }
        var barScale: Float = 1f
        var barRefHeightPx: Int = 0
        var barCpu: Int? = null
        var barGpu: Int? = null

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0x66FFFFFF   // the outline: clearly visible on light and dark wallpapers
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x33FFFFFF
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        private val bodyRect = RectF()
        private val rimRect = RectF()
        private val barRect = RectF()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            if (vertical) {
                val barW = dp(3.5f * barScale)
                val gap = dp(4f * barScale)
                setMeasuredDimension(
                    resolveSize(paddingLeft + (barW * 2f + gap).toInt() + paddingRight, widthMeasureSpec),
                    resolveSize(paddingTop + dp(30f * barScale).toInt() + paddingBottom, heightMeasureSpec),
                )
                return
            }
            if (!barMode) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            val barW = dp(34f * barScale).toInt()
            val barH = dp(3.5f * barScale)
            val gap = dp(3.5f * barScale)
            val contentH = maxOf((barH * 2f + gap).toInt(), barRefHeightPx)
            setMeasuredDimension(
                resolveSize(paddingLeft + barW + paddingRight, widthMeasureSpec),
                resolveSize(paddingTop + contentH + paddingBottom, heightMeasureSpec),
            )
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateBoundsAndShaders(w, h)
        }

        private fun updateBoundsAndShaders(w: Int, h: Int) {
            if (w <= 0 || h <= 0) return
            val wf = w.toFloat()
            val hf = h.toFloat()
            val half = strokePx / 2f
            bodyRect.set(0f, 0f, wf, hf)
            rimRect.set(half, half, wf - half, hf - half)

            surfacePaint.shader = LinearGradient(
                0f, 0f, 0f, hf,
                intArrayOf(0x0CFFFFFF, 0x03FFFFFF, 0x00000000, 0x0A000000),
                floatArrayOf(0f, 0.38f, 0.72f, 1f),
                Shader.TileMode.CLAMP,
            )
        }

        override fun onDraw(canvas: Canvas) {
            val r = minOf(bodyRect.width(), bodyRect.height()) / 2f
            if (r > 0f) {
                fillPaint.color = fillColor
                canvas.drawRoundRect(bodyRect, r, r, fillPaint)
                if (glass3d) {
                    canvas.drawRoundRect(bodyRect, r, r, surfacePaint)
                    val rr = (r - strokePx / 2f).coerceAtLeast(0f)
                    if (strokePx > 0f && rr > 0f) canvas.drawRoundRect(rimRect, rr, rr, rimPaint)
                }
            }
            if (vertical) {
                val barW = dp(3.5f * barScale)
                val gap = dp(4f * barScale)
                val top = paddingTop.toFloat()
                val trackH = (height - paddingTop - paddingBottom).toFloat()
                if (trackH <= 0f) return
                val x0 = (width - (barW * 2f + gap)) / 2f
                val br = barW / 2f
                fun drawColumn(x: Float, value: Int?) {
                    barRect.set(x, top, x + barW, top + trackH)
                    canvas.drawRoundRect(barRect, br, br, trackPaint)
                    val v = value ?: return
                    if (v <= 0) return
                    val fillH = maxOf(barW, trackH * (v.coerceIn(0, 100) / 100f))
                    barPaint.color = loadBarColor(v)
                    barRect.set(x, top + trackH - minOf(trackH, fillH), x + barW, top + trackH)
                    canvas.drawRoundRect(barRect, br, br, barPaint)
                }
                drawColumn(x0, barCpu)
                drawColumn(x0 + barW + gap, barGpu)
                return
            }
            if (!barMode) {
                super.onDraw(canvas)
                return
            }
            val left = paddingLeft.toFloat()
            val trackW = (width - paddingLeft - paddingRight).toFloat()
            if (trackW <= 0f) return
            val barH = dp(3.5f * barScale)
            val gap = dp(3.5f * barScale)
            val topY = (height - (barH * 2f + gap)) / 2f
            val br = barH / 2f

            fun drawBar(y: Float, value: Int?) {
                barRect.set(left, y, left + trackW, y + barH)
                canvas.drawRoundRect(barRect, br, br, trackPaint)
                val v = value ?: return
                if (v <= 0) return
                val fillW = maxOf(barH, trackW * (v.coerceIn(0, 100) / 100f))
                barPaint.color = loadBarColor(v)
                barRect.set(left, y, minOf(left + trackW, left + fillW), y + barH)
                canvas.drawRoundRect(barRect, br, br, barPaint)
            }
            drawBar(topY, barCpu)
            drawBar(topY + barH + gap, barGpu)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun addOverlay() {
        val prefs = ctx.getSharedPreferences("pos", Context.MODE_PRIVATE)
        if (Style.respawnCenter(ctx)) {
            prefs.edit()
                .putFloat("fx_port", 0.5f)
                .putFloat("fy_port", 0.5f)
                .putFloat("fx_land", 0.5f)
                .putFloat("fy_land", 0.5f)
                .apply()
        }
        fun makePill(initial: String) = PillView(winCtx).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum" // fixed-width digits so the pill doesn't jitter
            includeFontPadding = false
            text = initial
        }
        val tv = makePill("-- -- --")
        val lv = makePill("-- --")
        val fv = makePill("--")
        val spacer = View(winCtx).apply { visibility = View.GONE }
        val box = LinearLayout(winCtx).apply {
            // Normal order: FPS first (left of temps in horizontal, above in vertical), then temps, then load
            addView(fv, LinearLayout.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
            ))
            addView(tv, LinearLayout.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
            ))
            addView(lv, LinearLayout.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
            ))
            addView(spacer, LinearLayout.LayoutParams(0, 1))
        }
        root = box
        tempView = tv
        loadView = lv
        fpsView = fv
        cutoutSpacer = spacer
        cameraOrder = false
        applyStyle()
        render()
        Style.prefs(ctx).registerOnSharedPreferenceChangeListener(styleListener)
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (usingA11y) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            title = "SolCubeTemp"
        }

        // Drag to move; position is remembered. Hold still to turn the pill off.
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var dragged = false; var held = false
        val slop = android.view.ViewConfiguration.get(ctx).scaledTouchSlop
        val longPress = Runnable {
            held = true
            HapticPrefs.uiLongPress(ctx)
            Island.show(ctx, I18n.t("Overlay off"))
            Thread { Components.setTemp(ctx, false); Components.setFps(ctx, false) }.start()
        }
        box.setOnTouchListener { _, e ->
            val lockedToCamera = isCameraSplit()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y
                    dragged = false; held = false; dragging = !lockedToCamera
                    box.postDelayed(longPress, 1000L)   // 1 s
                }
                MotionEvent.ACTION_MOVE -> {
                    if (held) return@setOnTouchListener true
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragged && (abs(dx) > slop || abs(dy) > slop)) { dragged = true; box.removeCallbacks(longPress) }
                    if (!lockedToCamera && (abs(dx) > 2 || abs(dy) > 2)) {
                        val (maxX, maxY) = travel()
                        params.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (startY + dy.toInt()).coerceAtLeast(0).coerceAtMost(maxY)
                        wm.updateViewLayout(box, params)
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    box.removeCallbacks(longPress)
                    dragging = false
                    if (lockedToCamera || held || !dragged) return@setOnTouchListener true
                    // Saved as a fraction of the free space so it lands in the same spot after rotation.
                    val (maxX, maxY) = travel()
                    val o = orientationSuffix()
                    prefs.edit()
                        .putFloat("fx$o", if (maxX > 0) params.x / maxX.toFloat() else 0f)
                        .putFloat("fy$o", if (maxY > 0) params.y / maxY.toFloat() else 0f)
                        .apply()
                }
            }
            true
        }

        placeFromPrefs()
        wm.addView(box, params)
        box.post { applyStyle(); settle() }
        // Only settle when the overlay container's real laid-out size changes (style / rotation / mode).
        // Because every text pill has fixed EXACTLY layout dimensions, number ticks never trigger this.
        box.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, orr, ob ->
            if (r - l != orr - ol || b - t != ob - ot) v.post { settle() }
        }
    }

    /**
     * Back to the remembered spot for the current orientation, using the pill's laid-out size.
     * Avoids redundant wm.updateViewLayout() calls when coordinates didn't change so vivo's
     * hardware Material blur never drops a frame.
     */
    private fun settle() {
        val v = root ?: return
        if (!v.isAttachedToWindow || dragging) return
        if (styledPortrait != isPortrait()) { applyStyle(); render(); return }
        if (v.visibility != View.VISIBLE || v.width == 0) return
        val oldX = params.x; val oldY = params.y
        placeFromPrefs()
        if (params.x != oldX || params.y != oldY) {
            runCatching { wm.updateViewLayout(v, params) }
        }
    }

    /** Measures the exact pixel width needed for the widest sample string (immune to custom DP rounding). */
    private fun fixedTextWidth(pill: PillView, vararg samples: String): Int {
        var maxText = 0f
        for (s in samples) {
            val w = Layout.getDesiredWidth(s, pill.paint)
            if (w > maxText) maxText = w
        }
        return ceil(maxText.toDouble()).toInt() + pill.paddingLeft + pill.paddingRight + 1
    }

    private fun isPortrait(): Boolean {
        val (w, h) = screenSize()
        return h > w
    }

    private fun screenSize(): Pair<Int, Int> {
        val b = wm.currentWindowMetrics.bounds
        return b.width() to b.height()
    }

    /** Top camera punch-hole rect in screen pixels (portrait), aligned identically to Island.kt. */
    private fun portraitCutoutRect(): RectF {
        val metrics = wm.currentWindowMetrics
        val screenW = metrics.bounds.width().coerceAtLeast(1)
        val dens = ctx.resources.displayMetrics.density.coerceAtLeast(1f)
        val insetsTop = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        val resId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        val fallbackBarH = if (resId > 0) ctx.resources.getDimensionPixelSize(resId) else (36f * dens).toInt()
        val statusBarH = (if (insetsTop > 0) insetsTop else fallbackBarH).toFloat().coerceAtLeast(24f * dens)
        val cutout = metrics.windowInsets.displayCutout
        if (cutout != null) {
            val topRect = cutout.boundingRectTop
            if (!topRect.isEmpty && topRect.width() > 0 && topRect.width() < screenW * 0.55f) {
                val pathBounds = RectF()
                @Suppress("DEPRECATION")
                val cp = cutout.cutoutPath
                val hasPath = cp != null && run {
                    cp.computeBounds(pathBounds, true)
                    !pathBounds.isEmpty &&
                        pathBounds.left >= topRect.left - 4f &&
                        pathBounds.right <= topRect.right + 4f &&
                        pathBounds.bottom <= topRect.bottom + 4f &&
                        pathBounds.height() <= maxOf(statusBarH * 1.5f, 60f * dens)
                }
                val floatingHole = hasPath && pathBounds.top > 2f
                val maxHoleR = minOf(statusBarH * 0.36f, 13f * dens)
                val minHoleR = (6f * dens).coerceAtMost(maxHoleR)
                val rawR = if (floatingHole) {
                    minOf(pathBounds.width(), pathBounds.height()) / 2f
                } else {
                    (if (hasPath) pathBounds.width() else topRect.width().toFloat()) / 2f
                }
                val holeR = rawR.coerceIn(minHoleR, maxHoleR)
                val srcLeft = if (hasPath) pathBounds.left else topRect.left.toFloat()
                val srcWidth = if (hasPath) pathBounds.width() else topRect.width().toFloat()
                val holeX = if (srcWidth > holeR * 2.2f) srcLeft + holeR else srcLeft + srcWidth / 2f
                val rawY = if (floatingHole) pathBounds.centerY() else topRect.bottom - holeR
                val minY = holeR + 2f * dens
                val maxY = (maxOf(statusBarH, topRect.bottom.toFloat()) - holeR).coerceAtLeast(minY)
                val holeY = rawY.coerceIn(minY, maxY)
                return RectF(holeX - holeR, holeY - holeR, holeX + holeR, holeY + holeR)
            }
        }
        // No top punch-hole cutout: anchor centered inside the status bar band
        val cx = screenW / 2f
        val cy = statusBarH / 2f
        return RectF(cx, cy - dp(10f), cx, cy + dp(10f))
    }

    /** Side camera punch-hole rect in screen pixels (landscape), or a left-edge centered fallback. */
    private fun landscapeCutoutRect(): RectF {
        val metrics = wm.currentWindowMetrics
        val screenW = metrics.bounds.width().coerceAtLeast(1)
        val screenH = metrics.bounds.height().coerceAtLeast(1)
        val dens = ctx.resources.displayMetrics.density.coerceAtLeast(1f)
        val cutout = metrics.windowInsets.displayCutout
        if (cutout != null) {
            val leftRect = cutout.boundingRectLeft
            val rightRect = cutout.boundingRectRight
            val isLeft = !leftRect.isEmpty && leftRect.height() > 0 && leftRect.height() < screenH * 0.55f
            val isRight = !isLeft && !rightRect.isEmpty && rightRect.height() > 0 && rightRect.height() < screenH * 0.55f
            if (isLeft || isRight) {
                val sideRect = if (isLeft) leftRect else rightRect
                val pathBounds = RectF()
                @Suppress("DEPRECATION")
                val cp = cutout.cutoutPath
                val hasPath = cp != null && run {
                    cp.computeBounds(pathBounds, true)
                    !pathBounds.isEmpty &&
                        pathBounds.top >= sideRect.top - 4f &&
                        pathBounds.bottom <= sideRect.bottom + 4f &&
                        pathBounds.left >= sideRect.left - 4f &&
                        pathBounds.right <= sideRect.right + 4f
                }
                val floatingHole = hasPath && (if (isLeft) pathBounds.left > 2f else pathBounds.right < screenW - 2f)
                val maxHoleR = 13f * dens
                val minHoleR = 6f * dens
                val rawR = if (floatingHole) {
                    minOf(pathBounds.width(), pathBounds.height()) / 2f
                } else {
                    (if (hasPath) pathBounds.height() else sideRect.height().toFloat()) / 2f
                }
                val holeR = rawR.coerceIn(minHoleR, maxHoleR)
                val holeY = if (hasPath) pathBounds.centerY() else sideRect.centerY().toFloat()
                val holeX = when {
                    floatingHole -> pathBounds.centerX()
                    isLeft -> (sideRect.right - holeR).coerceAtLeast(holeR + 2f * dens)
                    else -> (sideRect.left + holeR).coerceAtMost(screenW - holeR - 2f * dens)
                }
                return RectF(holeX - holeR, holeY - holeR, holeX + holeR, holeY + holeR)
            }
        }
        val cx = dp(22f)
        val cy = screenH / 2f
        return RectF(cx - dp(10f), cy, cx + dp(10f), cy)
    }

    /** How far the pill can move on each axis while staying fully on screen. */
    private fun travel(): Pair<Int, Int> {
        val v = root ?: return 0 to 0
        val pw: Int; val ph: Int
        if (v.width > 0 && v.height > 0) { pw = v.width; ph = v.height } else {
            val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            v.measure(spec, spec)
            pw = v.measuredWidth; ph = v.measuredHeight
        }
        val (w, h) = screenSize()
        return (w - pw).coerceAtLeast(0) to (h - ph).coerceAtLeast(0)
    }

    /** Portrait and landscape each remember their own spot. */
    private fun orientationSuffix() = if (isPortrait()) "_port" else "_land"

    private fun placeFromPrefs() {
        val (maxX, maxY) = travel()
        val screenPortrait = isPortrait()
        if (isCameraSplit(screenPortrait)) {
            val v = root
            val pw: Int; val ph: Int
            if (v != null && v.width > 0 && v.height > 0) {
                pw = v.width; ph = v.height
            } else {
                val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                v?.measure(spec, spec)
                pw = v?.measuredWidth ?: 0; ph = v?.measuredHeight ?: 0
            }
            val fv = fpsView; val lv = loadView; val tv = tempView; val sp = cutoutSpacer
            val pad = dp(6f)
            if (screenPortrait) {
                val cutout = portraitCutoutRect()
                fun pillW(view: View?): Int {
                    if (view == null || view.visibility != View.VISIBLE) return 0
                    val lp = view.layoutParams as? LinearLayout.LayoutParams
                    val w = if (view.width > 0) view.width else (lp?.width?.takeIf { it > 0 } ?: view.measuredWidth)
                    return w + (lp?.leftMargin ?: 0) + (lp?.rightMargin ?: 0)
                }
                val leftW = pillW(fv) + pillW(lv)
                val rightW = pillW(tv)
                val spW = if (sp != null && sp.visibility == View.VISIBLE) (sp.layoutParams?.width ?: 0) else 0
                val targetX = when {
                    leftW > 0 && rightW > 0 -> (cutout.centerX() - leftW - spW / 2f).toInt()
                    leftW > 0 -> (cutout.left - pad - leftW).toInt()
                    rightW > 0 -> (cutout.right + pad).toInt()
                    else -> cutout.centerX().toInt()
                }
                val targetY = (cutout.centerY() - ph / 2f).toInt()
                params.x = targetX.coerceIn(0, maxX)
                params.y = targetY.coerceIn(0, maxY)
            } else {
                // Landscape Around camera: vertical column centered on the side camera hole
                // (FPS + Load above the hole, Temperatures below the hole).
                val cutout = landscapeCutoutRect()
                fun pillH(view: View?): Int {
                    if (view == null || view.visibility != View.VISIBLE) return 0
                    val lp = view.layoutParams as? LinearLayout.LayoutParams
                    val h = if (view.height > 0) view.height else (lp?.height?.takeIf { it > 0 } ?: view.measuredHeight)
                    return h + (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
                }
                val topH = pillH(fv) + pillH(lv)
                val botH = pillH(tv)
                val spH = if (sp != null && sp.visibility == View.VISIBLE) (sp.layoutParams?.height ?: 0) else 0
                val targetX = (cutout.centerX() - pw / 2f).toInt()
                val targetY = when {
                    topH > 0 && botH > 0 -> (cutout.centerY() - topH - spH / 2f).toInt()
                    topH > 0 -> (cutout.top - pad - topH).toInt()
                    botH > 0 -> (cutout.bottom + pad).toInt()
                    else -> (cutout.centerY() - ph / 2f).toInt()
                }
                params.x = targetX.coerceIn(0, maxX)
                params.y = targetY.coerceIn(0, maxY)
            }
            return
        }
        val prefs = ctx.getSharedPreferences("pos", Context.MODE_PRIVATE)
        val o = orientationSuffix()
        val fx = prefs.getFloat("fx$o", 0.02f).coerceIn(0f, 1f)
        val fy = prefs.getFloat("fy$o", 0.03f).coerceIn(0f, 1f)
        params.x = Math.round(fx * maxX)
        params.y = Math.round(fy * maxY)
    }

    /** The switches changed (temperatures / FPS on or off): show the right pills. */
    fun refresh() {
        main.post {
            applyStyle()
            render()
            root?.post { settle() }
        }
    }

    fun onConfigurationChanged() {
        val v = root ?: return
        applyStyle()
        render()
        // Placed once the new layout has its size (the old orientation's size gave the wrong spot);
        // again a little later in case the window metrics were still the old orientation's.
        v.post { settle() }
        v.postDelayed({ settle() }, 400)
    }

    // Kept as a field: SharedPreferences holds listeners weakly.
    private val styleListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        applyStyle()
        render()
        root?.post { settle() } // a bigger pill must still fit on screen
    }

    private fun ensureChildOrder(wantCameraOrder: Boolean) {
        val box = root ?: return
        val fv = fpsView ?: return
        val tv = tempView ?: return
        val lv = loadView ?: return
        val sp = cutoutSpacer ?: return
        if (cameraOrder == wantCameraOrder) return
        cameraOrder = wantCameraOrder
        box.removeAllViews()
        for (pill in listOf(fv, tv, lv)) pill.blurApplied = false
        if (wantCameraOrder) {
            // Left of camera cutout: FPS + Load · Right of camera cutout: Temperatures
            box.addView(fv)
            box.addView(lv)
            box.addView(sp)
            box.addView(tv)
        } else {
            // Standard order: FPS, Temperatures, Load
            box.addView(fv)
            box.addView(tv)
            box.addView(lv)
            box.addView(sp)
        }
    }

    /** Applies size, background opacity, orientation layout, and fixed non-blinking pill geometry. */
    private fun applyStyle() {
        val box = root ?: return
        val tv = tempView ?: return
        val lv = loadView ?: return
        val fv = fpsView ?: return
        val sp = cutoutSpacer ?: return
        lastTempKey = null
        lastFpsText = null
        lastFpsThreeDigits = null
        lastLoadKey = null
        val p = Style.prefs(ctx)
        val scale = p.getInt(Style.KEY_SIZE, Style.DEFAULT_SIZE) / 100f
        val opacity = p.getInt(Style.KEY_BG_OPACITY, Style.DEFAULT_BG_OPACITY)
        val baseColor = if (p.getBoolean(Style.KEY_GRAY, false)) 0xFFA0A0A0.toInt() else 0xFFFFFFFF.toInt()

        val screenPortrait = isPortrait()
        styledPortrait = screenPortrait
        val hidden = screenPortrait && Style.hidePortrait(ctx)
        hiddenInPortrait = hidden
        box.visibility = if (hidden) View.GONE else View.VISIBLE

        val stacked = isStacked(screenPortrait)
        val cameraSplit = isCameraSplit(screenPortrait)
        val batOnly = Style.batteryOnly(ctx)
        ensureChildOrder(cameraSplit)

        val hPad = dp((if (stacked) 6f else 10f) * scale).toInt()
        val vPad = dp((if (stacked) 9f else 4f) * scale).toInt()
        val blur = Style.blur(ctx)
        val radius = dp(100f)
        val stroke = dp(1f * scale).coerceAtLeast(dp(0.8f))

        for (pill in listOf(fv, tv, lv)) {
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f * scale)
            pill.setTextColor(baseColor)
            pill.setPadding(hPad, vPad, hPad, vPad)
            pill.gravity = Gravity.CENTER
            pill.setLineSpacing(if (stacked) dp(3f * scale) else 0f, 1f)
            val wantBlur = blur && pill.isAttachedToWindow && setMaterialMethod != null
            if (wantBlur && !pill.blurApplied) {
                val ok = runCatching {
                    val applied = setMaterialMethod!!.invoke(pill, -2, 0) as? Boolean ?: false
                    if (applied) {
                        setCornerMethod?.invoke(pill, radius)
                        setCustomMethod?.invoke(
                            pill,
                            0.75f, 25.0f,
                            0x24262C, 0f, 1,
                            0, 0f, 0,
                            1.0f, 0,
                        )
                    }
                    applied && pill.background != null
                }.getOrDefault(false)
                pill.blurApplied = ok
                if (!ok) {
                    runCatching { clearMaterialMethod?.invoke(pill) }
                    pill.background = null
                }
            } else if (!wantBlur && pill.blurApplied) {
                runCatching { clearMaterialMethod?.invoke(pill) }
                pill.background = null
                pill.blurApplied = false
            }
            val blurred = pill.blurApplied
            val fillAlpha = Math.round((if (blurred) (opacity / 100f) * 0.22f else opacity / 100f) * 255f).coerceIn(0, 255)
            val fillRgb = if (blurred) 0x22242A else 0x505050
            pill.fillColor = (fillAlpha shl 24) or fillRgb
            pill.glass3d = true
            pill.strokePx = stroke
            pill.invalidate()
        }

        val tempOn = Components.enabled(ctx, Components.KEY_TEMP)
        val loadOn = tempOn && Style.showLoad(ctx)
        val fpsOnNow = Style.showFps(ctx)
        tv.visibility = if (tempOn) View.VISIBLE else View.GONE
        lv.visibility = if (loadOn) View.VISIBLE else View.GONE
        fv.visibility = if (fpsOnNow) View.VISIBLE else View.GONE

        // Lock exact pixel widths & row height so number updates NEVER trigger requestLayout()
        // or resize the WindowManager surface (which caused vivo's blur backdrop to blink).
        val fm = tv.paint.fontMetricsInt
        val lineH = (fm.bottom - fm.top).coerceAtLeast(1)
        val singleRowH = lineH + vPad * 2

        val tempW = when {
            batOnly -> fixedTextWidth(tv, "88", "--")
            stacked -> fixedTextWidth(tv, "88", "--")
            else -> fixedTextWidth(tv, "88 88 88", "-- -- --")
        }
        val threeDigits = (fps ?: 0) >= 100
        lastFpsThreeDigits = threeDigits
        val fpsW = computeFpsPillWidth(fv, threeDigits, stacked, tempOn, tempW)
        val loadTextW = if (stacked) fixedTextWidth(lv, "88", "--") else fixedTextWidth(lv, "88 88", "-- --")

        lv.barRefHeightPx = lineH
        lv.barScale = scale
        lv.barMode = Style.loadBars(ctx)
        lv.vertical = stacked && lv.barMode
        if (lv.vertical || lv.barMode) lv.text = ""

        val loadW = when {
            stacked && tempOn -> tempW
            lv.vertical -> hPad * 2 + (dp(3.5f * scale) * 2f + dp(4f * scale)).toInt()
            lv.barMode -> hPad * 2 + dp(34f * scale).toInt()
            else -> loadTextW
        }

        val gap = dp(4f * scale).toInt()

        box.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        box.gravity = if (stacked) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL

        val fp = fv.layoutParams as LinearLayout.LayoutParams
        fp.width = fpsW
        fp.height = singleRowH
        fp.leftMargin = 0
        fp.topMargin = 0
        fp.rightMargin = when {
            stacked -> 0
            cameraSplit -> if (loadOn) gap else 0
            else -> if (tempOn || loadOn) gap else 0
        }
        fp.bottomMargin = when {
            !stacked -> 0
            cameraSplit -> if (loadOn) gap else 0
            else -> if (tempOn || loadOn) gap else 0
        }
        fv.maxLines = 1
        fv.layoutParams = fp

        val tp = tv.layoutParams as LinearLayout.LayoutParams
        tp.width = tempW
        tp.height = if (stacked) LinearLayout.LayoutParams.WRAP_CONTENT else singleRowH
        tp.leftMargin = 0
        tp.topMargin = 0
        tp.rightMargin = 0
        tp.bottomMargin = 0
        tv.maxLines = if (stacked && !batOnly) 3 else 1
        tv.layoutParams = tp

        val lp = lv.layoutParams as LinearLayout.LayoutParams
        lp.width = loadW
        lp.height = if (stacked) LinearLayout.LayoutParams.WRAP_CONTENT else singleRowH
        lp.leftMargin = when {
            stacked -> 0
            cameraSplit -> 0
            else -> if (tempOn) gap else 0
        }
        lp.topMargin = when {
            !stacked -> 0
            cameraSplit -> 0
            else -> if (tempOn) gap else 0
        }
        lp.rightMargin = 0
        lp.bottomMargin = 0
        lv.maxLines = if (stacked) 2 else 1
        lv.layoutParams = lp

        val needSpacer = cameraSplit && (fpsOnNow || loadOn) && tempOn
        if (needSpacer) {
            val spLp = sp.layoutParams as LinearLayout.LayoutParams
            if (screenPortrait) {
                val cutout = portraitCutoutRect()
                spLp.width = (cutout.width() + dp(12f)).toInt().coerceAtLeast(dp(16f).toInt())
                spLp.height = 1
            } else {
                val cutout = landscapeCutoutRect()
                spLp.width = 1
                spLp.height = (cutout.height() + dp(12f)).toInt().coerceAtLeast(dp(16f).toInt())
            }
            sp.layoutParams = spLp
            sp.visibility = View.VISIBLE
        } else {
            sp.visibility = View.GONE
        }
    }

    private fun computeFpsPillWidth(
        fv: PillView,
        threeDigits: Boolean,
        stacked: Boolean,
        tempOn: Boolean,
        tempW: Int,
    ): Int {
        val textW = if (threeDigits) fixedTextWidth(fv, "888", "120") else fixedTextWidth(fv, "88", "--")
        return maxOf(textW, if (stacked && tempOn) tempW else 0)
    }

    private fun updateFpsPillWidth(threeDigits: Boolean) {
        val fv = fpsView ?: return
        val tv = tempView ?: return
        val lp = fv.layoutParams as? LinearLayout.LayoutParams ?: return
        val stacked = isStacked()
        val tempOn = tv.visibility == View.VISIBLE
        val tempW = (tv.layoutParams as? LinearLayout.LayoutParams)?.width?.takeIf { it > 0 } ?: tv.width
        val newW = computeFpsPillWidth(fv, threeDigits, stacked, tempOn, tempW)
        if (lp.width != newW) {
            lp.width = newW
            fv.layoutParams = lp
            fv.requestLayout()
        }
    }
}
