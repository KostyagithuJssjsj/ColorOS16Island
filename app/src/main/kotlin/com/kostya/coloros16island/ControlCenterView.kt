package com.kostya.coloros16island

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ControlCenterState(
    val wifiOn: Boolean = false,
    val bluetoothOn: Boolean = false,
    val mobileDataOn: Boolean = false,
    val airplaneOn: Boolean = false,
    val hotspotOn: Boolean = false,
    val rotationLocked: Boolean = false,
    val darkModeOn: Boolean = true,
    val dndOn: Boolean = false,
    val torchOn: Boolean = false,
    val lowPowerOn: Boolean = false,
    val ringerMode: Int = 2, // 0=Silent, 1=Vibrate, 2=Normal
    val brightness: Float = 0.5f, // 0..1
    val volume: Float = 0.5f,     // 0..1
    val batteryPct: Int = 85,
    val charging: Boolean = false,
    val mediaTitle: String = "",
    val mediaArtist: String = "",
    val mediaPlaying: Boolean = false,
    val mediaArtwork: Bitmap? = null
)

/**
 * Samsung One UI 8 Quick Panel (Android 16 / API 36 SystemUI port):
 *  - Все 30 векторных иконок извлечены напрямую из Samsung One UI 8 SystemUI (res/drawable/oneui8_ic_*.xml).
 *  - Точные токены из resources.arsc Samsung One UI 8:
 *      panel_bar_corner_radius = 34dp
 *      panel_bar_corner_stroke_width = 1dp
 *      qs_tile_container_bg = #3D000000 (+ мягкая подложка поверх системного блюра)
 *      qs_tile_container_bg_border_color = #0DFFFFFF
 *      qs_tile_round_background_on = #FFFAFAFA, icon_on = #FF252528
 *      qs_tile_round_background_off = #26FFFFFF, icon_off = #CCFFFFFF
 *      qs_tile_label = #CCFFFAFF
 *      tw_progress_color = #FF0381FE (Samsung Blue)
 *      brightness_slider_height = 42dp, track = #26FFFFFF, active = #FFFFFFFF
 */
class ControlCenterView(context: Context) : View(context) {

    companion object {
        private const val TAG = "OneUI8QuickPanel"

        // Точные цвета Samsung One UI 8 из resources.arsc
        private const val ONEUI_SCRIM = 0x9E000000.toInt()
        private const val ONEUI_CARD_BG = 0x7A16181D           // #3D000000 + лёгкая глубина поверх blur
        private const val ONEUI_CARD_BORDER = 0x12FFFFFF       // qs_tile_container_bg_border_color (#0DFFFFFF)
        private const val ONEUI_BLUE = 0xFF0381FE.toInt()      // tw_progress_color
        private const val ONEUI_TILE_ON_BG = 0xFFFAFAFA.toInt()// qs_tile_round_background_on
        private const val ONEUI_TILE_ON_ICON = 0xFF252528.toInt() // subscreen_qs_tile_icon_on_color
        private const val ONEUI_TILE_OFF_BG = 0x26FFFFFF       // qs_tile_round_background_off (night)
        private const val ONEUI_TILE_OFF_ICON = 0xD9FFFFFF.toInt()
        private const val ONEUI_LABEL_COLOR = 0xCCFFFAFF.toInt() // qs_tile_label
        private const val ONEUI_SLIDER_TRACK = 0x26FFFFFF      // tw_progress_color_control_normal
        private const val ONEUI_SLIDER_FILL = 0xFFFFFFFF.toInt() // tw_progress_color_control_activated
        private const val ONEUI_GREEN = 0xFF34C759.toInt()

        private const val HIT_NONE = -1
        private const val HIT_POWER = 1
        private const val HIT_SETTINGS = 2
        private const val HIT_WIFI = 3
        private const val HIT_BLUETOOTH = 4
        private const val HIT_TILE_BASE = 10 // 10..21 (12 плиток 4×3)
        private const val HIT_BRIGHTNESS = 30
        private const val HIT_VOLUME = 31
        private const val HIT_SMART_VIEW = 40
        private const val HIT_MODES = 41
        private const val HIT_MEDIA_CARD = 50
        private const val HIT_MEDIA_PREV = 51
        private const val HIT_MEDIA_PLAY = 52
        private const val HIT_MEDIA_NEXT = 53
    }

    // Callbacks (100% совместимость с ControlCenterWindowManager)
    var onBlurProgressChanged: ((Float) -> Unit)? = null
    var onClosing: (() -> Unit)? = null
    var onDismissed: (() -> Unit)? = null
    var onToggleAirplane: (() -> Unit)? = null
    var onToggleMobileData: (() -> Unit)? = null
    var onToggleWifi: (() -> Unit)? = null
    var onToggleBluetooth: (() -> Unit)? = null
    var onOpenHotspotSettings: (() -> Unit)? = null
    var onToggleRotationLock: (() -> Unit)? = null
    var onToggleDarkMode: (() -> Unit)? = null
    var onToggleDnd: (() -> Unit)? = null
    var onToggleRinger: (() -> Unit)? = null
    var onToggleTorch: (() -> Unit)? = null
    var onToggleLowPower: (() -> Unit)? = null
    var onOpenSoundSettings: (() -> Unit)? = null
    var onOpenModesSettings: (() -> Unit)? = null
    var onOpenCastSettings: (() -> Unit)? = null
    var onOpenTimer: (() -> Unit)? = null
    var onOpenCalculator: (() -> Unit)? = null
    var onOpenCamera: (() -> Unit)? = null
    var onOpenSettings: (() -> Unit)? = null
    var onOpenPowerMenu: (() -> Unit)? = null
    var onOpenMediaApp: (() -> Unit)? = null
    var onMediaPrev: (() -> Unit)? = null
    var onMediaPlayPause: (() -> Unit)? = null
    var onMediaNext: (() -> Unit)? = null
    var onBrightnessChanged: ((Float) -> Unit)? = null
    var onVolumeChanged: ((Float) -> Unit)? = null

    private val taptic = TapticEngine(context)
    private val density: Float get() = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun sp(v: Float): Float = v * density
    private var layoutVScale = 1f
    private fun vdp(v: Float): Float = v * density * layoutVScale

    private var state = ControlCenterState()

    // Пружинная физика (120Hz Choreographer)
    private val spOpen = SpringFloat(0f, stiffness = 340f, dampingRatio = 0.86f, epsilon = 0.002f)
    private val spDismissY = SpringFloat(0f, stiffness = 320f, dampingRatio = 0.86f, epsilon = 0.5f)
    private val spBrightFill = SpringFloat(0.5f, stiffness = 420f, dampingRatio = 0.88f, epsilon = 0.002f)
    private val spVolFill = SpringFloat(0.5f, stiffness = 420f, dampingRatio = 0.88f, epsilon = 0.002f)
    private var openTarget = false
    private var interactivePull = false
    private var lastBlurSent = -1f
    private val driver = SpringDriver(::onDriverTick)

    // Геометрия
    private val rectPower = RectF()
    private val rectSettings = RectF()
    private val rectWifi = RectF()
    private val rectBluetooth = RectF()
    private val rectGridCard = RectF()
    private val tileCircles = Array(12) { RectF() }
    private val tileHitBoxes = Array(12) { RectF() }
    private val rectSliderCard = RectF()
    private val sliderBright = RectF()
    private val sliderVol = RectF()
    private val rectSmartView = RectF()
    private val rectModes = RectF()
    private val rectMediaCard = RectF()
    private val rectMediaArt = RectF()
    private val rectMediaPrev = RectF()
    private val rectMediaPlay = RectF()
    private val rectMediaNext = RectF()
    private val panelBounds = RectF()
    private val tmpRect = RectF()

    // Touch state
    private val touchSlop: Float get() = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var activeHit = HIT_NONE
    private var pressedHit = HIT_NONE
    private var activeSlider = HIT_NONE
    private var downX = 0f
    private var downY = 0f
    private var draggingDismiss = false
    private var lastHapticStep = -1

    // Форматтеры времени и даты (синхронизируются с текущей TimeZone / Locale / 24h)
    private var timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var dateFmt = SimpleDateFormat("EEE, d MMM", Locale.getDefault())
    private var fmtLocale: Locale = Locale.getDefault()
    private var fmtIs24h: Boolean = true
    private val nowDate = Date()

    private val clockRefreshRunnable = object : Runnable {
        override fun run() {
            if (visibility == View.VISIBLE && isOpenOrOpening()) {
                syncDateTimeFormatters()
                invalidate()
                scheduleMinuteClockTick()
            }
        }
    }

    private var backCallbackRegistered = false
    private val backCallback = OnBackInvokedCallback {
        if (isOpenOrOpening()) close()
    }

    // Paints
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var cachedArtBitmap: Bitmap? = null
    private var cachedArtShader: BitmapShader? = null
    private val artMatrix = Matrix()

    private val tpTime = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val tpDate = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val tpPillTitle = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val tpPillSub = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3FFFFFF.toInt()
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val tpTileLabel = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ONEUI_LABEL_COLOR
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
    }
    private val tpBatPct = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF101216.toInt()
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    init {
        isClickable = true
        isFocusable = true
        visibility = View.GONE
        ColorOSAssets.loadFromModule(context)
    }

    // ── Публичный API для ControlCenterWindowManager ─────────────────────────

    fun updateState(next: ControlCenterState) {
        val prev = state
        state = next
        if (activeSlider != HIT_BRIGHTNESS) {
            spBrightFill.target = next.brightness.coerceIn(0f, 1f)
            if (visibility != View.VISIBLE) spBrightFill.snapTo(spBrightFill.target)
        }
        if (activeSlider != HIT_VOLUME) {
            spVolFill.target = next.volume.coerceIn(0f, 1f)
            if (visibility != View.VISIBLE) spVolFill.snapTo(spVolFill.target)
        }
        if (prev.mediaArtwork !== next.mediaArtwork) {
            cachedArtBitmap = null
            cachedArtShader = null
        }
        if (visibility == View.VISIBLE) {
            driver.wake()
            invalidate()
        }
    }

    fun isOpenOrOpening(): Boolean =
        openTarget || interactivePull || (visibility == View.VISIBLE && spOpen.value > 0.02f)

    private fun syncDateTimeFormatters() {
        val loc = Locale.getDefault()
        val is24 = runCatching { DateFormat.is24HourFormat(context) }.getOrDefault(true)
        if (loc != fmtLocale || is24 != fmtIs24h) {
            fmtLocale = loc
            fmtIs24h = is24
            timeFmt = SimpleDateFormat(if (is24) "HH:mm" else "h:mm", loc)
            dateFmt = SimpleDateFormat("EEE, d MMM", loc)
        }
        val tz = TimeZone.getDefault()
        if (timeFmt.timeZone != tz) timeFmt.timeZone = tz
        if (dateFmt.timeZone != tz) dateFmt.timeZone = tz
    }

    private fun scheduleMinuteClockTick() {
        removeCallbacks(clockRefreshRunnable)
        if (visibility != View.VISIBLE) return
        val now = System.currentTimeMillis()
        val delay = (60_000L - (now % 60_000L)).coerceIn(1000L, 60_000L)
        postDelayed(clockRefreshRunnable, delay)
    }

    private fun clearTransientTouchState() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        activeHit = HIT_NONE
        pressedHit = HIT_NONE
        activeSlider = HIT_NONE
        draggingDismiss = false
        lastHapticStep = -1
    }

    private fun releaseArtworkCache() {
        cachedArtBitmap = null
        cachedArtShader = null
        if (state.mediaArtwork != null) {
            state = state.copy(mediaArtwork = null)
        }
    }

    fun open() {
        syncDateTimeFormatters()
        clearTransientTouchState()
        interactivePull = false
        openTarget = true
        visibility = View.VISIBLE
        spOpen.target = 1f
        spDismissY.target = 0f
        spBrightFill.snapTo(state.brightness.coerceIn(0f, 1f))
        spVolFill.snapTo(state.volume.coerceIn(0f, 1f))
        driver.wake()
        scheduleMinuteClockTick()
        invalidate()
    }

    fun close() {
        val wasOpen = openTarget || interactivePull || visibility == View.VISIBLE
        interactivePull = false
        openTarget = false
        clearTransientTouchState()
        removeCallbacks(clockRefreshRunnable)
        spOpen.target = 0f
        spDismissY.target = 0f
        if (wasOpen) onClosing?.invoke()
        driver.wake()
        invalidate()
    }

    fun closeImmediate() {
        driver.stop()
        removeCallbacks(clockRefreshRunnable)
        interactivePull = false
        openTarget = false
        clearTransientTouchState()
        spOpen.snapTo(0f)
        spDismissY.snapTo(0f)
        releaseArtworkCache()
        notifyBlur(0f)
        visibility = View.GONE
        onClosing?.invoke()
        onDismissed?.invoke()
    }

    fun startInteractivePull(progress: Float) {
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0f
        interactivePull = true
        openTarget = false
        if (visibility != View.VISIBLE) {
            syncDateTimeFormatters()
            visibility = View.VISIBLE
            spBrightFill.snapTo(state.brightness.coerceIn(0f, 1f))
            spVolFill.snapTo(state.volume.coerceIn(0f, 1f))
            scheduleMinuteClockTick()
        }
        spOpen.snapTo(p)
        spDismissY.snapTo(0f)
        notifyBlur(p)
        invalidate()
    }

    fun finishInteractivePull(shouldOpen: Boolean) {
        interactivePull = false
        openTarget = shouldOpen
        if (shouldOpen) {
            spOpen.target = 1f
            spDismissY.target = 0f
            taptic.tap()
        } else {
            clearTransientTouchState()
            removeCallbacks(clockRefreshRunnable)
            spOpen.target = 0f
            spDismissY.target = 0f
            onClosing?.invoke()
        }
        driver.wake()
        invalidate()
    }

    private fun notifyBlur(p: Float) {
        if (!p.isFinite()) return
        val clamped = p.coerceIn(0f, 1f)
        if (abs(clamped - lastBlurSent) >= 0.04f || clamped == 0f || clamped == 1f) {
            lastBlurSent = clamped
            onBlurProgressChanged?.invoke(clamped)
        }
    }

    private fun onDriverTick(dt: Float, @Suppress("UNUSED_PARAMETER") elapsed: Float): Boolean {
        return try {
            val s1 = spOpen.step(dt)
            val s2 = spDismissY.step(dt)
            val s3 = spBrightFill.step(dt)
            val s4 = spVolFill.step(dt)
            val busy = s1 || s2 || s3 || s4

            if (!openTarget && !interactivePull && spOpen.value <= 0.01f && !busy) {
                spOpen.snapTo(0f)
                spDismissY.snapTo(0f)
                removeCallbacks(clockRefreshRunnable)
                releaseArtworkCache()
                notifyBlur(0f)
                visibility = View.GONE
                onDismissed?.invoke()
                return false
            }

            notifyBlur(spOpen.value)
            invalidate()
            busy
        } catch (err: Throwable) {
            Log.e(TAG, "OneUI8 QuickPanel onDriverTick caught", err)
            if (!openTarget && !interactivePull) {
                removeCallbacks(clockRefreshRunnable)
                spOpen.snapTo(0f)
                spDismissY.snapTo(0f)
                releaseArtworkCache()
                notifyBlur(0f)
                visibility = View.GONE
                onDismissed?.invoke()
            }
            false
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !backCallbackRegistered) {
            runCatching {
                findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    backCallback
                )
                backCallbackRegistered = true
            }
        }
    }

    override fun onDetachedFromWindow() {
        driver.stop()
        removeCallbacks(clockRefreshRunnable)
        releaseArtworkCache()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
            runCatching {
                findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(backCallback)
            }
            backCallbackRegistered = false
        }
        super.onDetachedFromWindow()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && isOpenOrOpening()) {
            if (event.action == KeyEvent.ACTION_UP) {
                close()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        syncDateTimeFormatters()
        if (width > 0 && height > 0) {
            computeLayout(width.toFloat(), height.toFloat())
            invalidate()
        }
    }

    // ── Геометрия Samsung One UI 8 Quick Panel ───────────────────────────────

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) computeLayout(w.toFloat(), h.toFloat())
    }

    private fun computeLayout(w: Float, h: Float) {
        val sidePad = dp(16f)
        val maxContentW = if (w > h) dp(440f) else (w - sidePad * 2f)
        val contentW = min(w - sidePad * 2f, maxContentW).coerceAtLeast(dp(260f))
        val left = (w - contentW) * 0.5f
        val right = left + contentW

        // Fit vertically on landscape & compact screens without clipping Media Card
        val nominalNeedH = dp(788f)
        layoutVScale = (h / nominalNeedH).coerceIn(0.46f, 1f)
        val cardGap = vdp(12f)

        val topInset = if (w > h) max(dp(12f), h * 0.03f) else max(dp(44f), h * 0.052f)
        val headerH = vdp(42f)
        val headerCy = topInset + headerH * 0.5f

        val hdrBtnSize = vdp(36f)
        rectSettings.set(
            right - hdrBtnSize,
            headerCy - hdrBtnSize * 0.5f,
            right,
            headerCy + hdrBtnSize * 0.5f
        )
        rectPower.set(
            rectSettings.left - dp(8f) - hdrBtnSize,
            headerCy - hdrBtnSize * 0.5f,
            rectSettings.left - dp(8f),
            headerCy + hdrBtnSize * 0.5f
        )

        var y = topInset + headerH + vdp(14f)

        // Ряд 1: Wi-Fi + Bluetooth (2 крупные капсулы)
        val pillH = vdp(68f)
        val halfW = (contentW - cardGap) * 0.5f
        rectWifi.set(left, y, left + halfW, y + pillH)
        rectBluetooth.set(left + halfW + cardGap, y, right, y + pillH)
        y += pillH + cardGap

        // Ряд 2: Карточка Quick Settings 4×3 (12 круглых плиток)
        val gridPadX = dp(12f)
        val gridPadTop = vdp(18f)
        val gridPadBot = vdp(14f)
        val rowH = vdp(78f)
        val circleD = min(vdp(50f), (contentW - gridPadX * 2f) / 4f - dp(14f))
        val gridH = gridPadTop + rowH * 3f + gridPadBot
        rectGridCard.set(left, y, right, y + gridH)

        val cellW = (contentW - gridPadX * 2f) / 4f
        for (i in 0 until 12) {
            val row = i / 4
            val col = i % 4
            val cellL = left + gridPadX + col * cellW
            val cellT = y + gridPadTop + row * rowH
            val cx = cellL + cellW * 0.5f
            val cy = cellT + circleD * 0.5f
            tileCircles[i].set(cx - circleD * 0.5f, cy - circleD * 0.5f, cx + circleD * 0.5f, cy + circleD * 0.5f)
            tileHitBoxes[i].set(cellL, cellT - vdp(4f), cellL + cellW, cellT + rowH)
        }
        y += gridH + cardGap

        // Ряд 3: Единая карточка слайдеров (brightness_slider_height = 42dp)
        val sliderPadX = dp(16f)
        val sliderPadY = vdp(16f)
        val sliderH = vdp(42f)
        val sliderInnerGap = vdp(12f)
        val sliderCardH = sliderPadY * 2f + sliderH * 2f + sliderInnerGap
        rectSliderCard.set(left, y, right, y + sliderCardH)
        sliderBright.set(left + sliderPadX, y + sliderPadY, right - sliderPadX, y + sliderPadY + sliderH)
        sliderVol.set(left + sliderPadX, sliderBright.bottom + sliderInnerGap, right - sliderPadX, sliderBright.bottom + sliderInnerGap + sliderH)
        y += sliderCardH + cardGap

        // Ряд 4: Smart View + Режимы (2 капсулы)
        val actionH = vdp(56f)
        rectSmartView.set(left, y, left + halfW, y + actionH)
        rectModes.set(left + halfW + cardGap, y, right, y + actionH)
        y += actionH + cardGap

        // Ряд 5: Карточка Media Output / Now Playing
        val mediaH = vdp(82f)
        rectMediaCard.set(left, y, right, y + mediaH)
        val artSize = vdp(48f)
        val mediaCy = rectMediaCard.centerY()
        rectMediaArt.set(left + dp(16f), mediaCy - artSize * 0.5f, left + dp(16f) + artSize, mediaCy + artSize * 0.5f)
        val btnW = dp(38f)
        val btnH = vdp(44f)
        rectMediaNext.set(right - dp(14f) - btnW, mediaCy - btnH * 0.5f, right - dp(14f), mediaCy + btnH * 0.5f)
        rectMediaPlay.set(rectMediaNext.left - dp(2f) - btnW, mediaCy - btnH * 0.5f, rectMediaNext.left - dp(2f), mediaCy + btnH * 0.5f)
        rectMediaPrev.set(rectMediaPlay.left - dp(2f) - btnW, mediaCy - btnH * 0.5f, rectMediaPlay.left - dp(2f), mediaCy + btnH * 0.5f)
        y += mediaH

        panelBounds.set(left, topInset, right, y + vdp(14f))

        val textScale = layoutVScale.coerceIn(0.75f, 1f)
        tpTime.textSize = sp(22f) * textScale
        tpDate.textSize = sp(13f) * textScale
        tpPillTitle.textSize = sp(14.5f) * textScale
        tpPillSub.textSize = sp(12f) * textScale
        tpTileLabel.textSize = sp(11.5f) * textScale
        tpBatPct.textSize = sp(10.5f) * textScale
    }

    // ── Отрисовка Samsung One UI 8 Quick Panel ───────────────────────────────

    override fun onDraw(canvas: Canvas) {
        try {
            onDrawInternal(canvas)
        } catch (t: Throwable) {
            Log.e(TAG, "OneUI8 QuickPanel onDraw caught", t)
        }
    }

    private fun onDrawInternal(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val rawP = spOpen.value
        if (!rawP.isFinite()) return
        val p = rawP.coerceIn(0f, 1.05f)
        if (p <= 0.004f) return

        val alphaF = p.coerceIn(0f, 1f)
        val alpha = (alphaF * 255f).roundToInt().coerceIn(0, 255)

        // Полупрозрачный One UI 8 scrim поверх системного blur
        fillPaint.color = mulAlpha(ONEUI_SCRIM, alphaF)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fillPaint)

        val dismissY = if (spDismissY.value.isFinite()) spDismissY.value else 0f
        val slideY = -(1f - alphaF) * dp(44f) + dismissY
        val scale = 0.94f + 0.06f * alphaF
        canvas.save()
        canvas.translate(0f, slideY)
        canvas.scale(scale, scale, width * 0.5f, panelBounds.top + dp(100f))

        drawHeader(canvas, alphaF, alpha)
        drawTopConnectivityPills(canvas, alphaF, alpha)
        drawQuickTilesCard(canvas, alphaF, alpha)
        drawSlidersCard(canvas, alphaF, alpha)
        drawBottomActionPills(canvas, alphaF, alpha)
        drawMediaCard(canvas, alphaF, alpha)
        drawBottomHandle(canvas, alphaF)

        canvas.restore()
    }

    private fun drawOneUiCard(canvas: Canvas, rect: RectF, bgColor: Int, alphaF: Float, customRadius: Float = -1f) {
        val r = if (customRadius > 0f) customRadius else min(dp(34f), rect.height() * 0.45f)
        fillPaint.color = mulAlpha(bgColor, alphaF)
        canvas.drawRoundRect(rect, r, r, fillPaint)
        strokePaint.strokeWidth = dp(1f)
        strokePaint.color = mulAlpha(ONEUI_CARD_BORDER, alphaF)
        canvas.drawRoundRect(rect, r, r, strokePaint)
    }

    /**
     * Рисует оригинальный Samsung One UI 8 VectorDrawable из res/drawable/oneui8_ic_*.xml
     * с точным центрированием и tint-окрашиванием.
     */
    private fun drawOneUi8Icon(
        canvas: Canvas,
        resName: String,
        cx: Float,
        cy: Float,
        sizePx: Float,
        tintColor: Int,
        alpha: Int,
        slotKey: String = resName
    ) {
        val d = ColorOSAssets.getOneUi8Icon(resName, context, slotKey) ?: return
        val half = (sizePx * 0.5f).roundToInt()
        val icx = cx.roundToInt()
        val icy = cy.roundToInt()
        d.setTint(tintColor)
        d.alpha = alpha
        d.setBounds(icx - half, icy - half, icx + half, icy + half)
        d.draw(canvas)
    }

    private fun drawHeader(canvas: Canvas, alphaF: Float, alpha: Int) {
        nowDate.time = System.currentTimeMillis()
        val timeStr = timeFmt.format(nowDate)
        val dateStr = dateFmt.format(nowDate).replaceFirstChar { it.uppercase() }

        val left = panelBounds.left + dp(6f)
        val cy = rectSettings.centerY()

        // Фирменная капсула батареи Samsung One UI 8 с % внутри
        val batW = dp(38f)
        val batH = vdp(19f)
        val batRight = rectPower.left - dp(12f)
        val batLeft = batRight - batW
        val batTop = cy - batH * 0.5f
        tmpRect.set(batLeft, batTop, batRight, batTop + batH)

        tpTime.color = mulAlpha(Color.WHITE, alphaF)
        val timeY = cy + vdp(4f)
        canvas.drawText(timeStr, left, timeY, tpTime)
        val timeW = tpTime.measureText(timeStr)

        val dateX = left + timeW + dp(10f)
        val maxDateW = (batLeft - dp(8f) - dateX).coerceAtLeast(0f)
        if (maxDateW > dp(16f)) {
            tpDate.color = mulAlpha(0xCCFFFFFF.toInt(), alphaF)
            val dateEllip = TextUtils.ellipsize(dateStr, tpDate, maxDateW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(dateEllip, dateX, timeY - dp(1f), tpDate)
        }

        val batBg = when {
            state.charging -> ONEUI_GREEN
            state.batteryPct <= 15 -> 0xFFFF453A.toInt()
            else -> 0xE6FFFFFF.toInt()
        }
        fillPaint.color = mulAlpha(batBg, alphaF)
        canvas.drawRoundRect(tmpRect, batH * 0.5f, batH * 0.5f, fillPaint)

        // Носик батареи
        fillPaint.color = mulAlpha(0xB3FFFFFF.toInt(), alphaF)
        canvas.drawRoundRect(
            batRight + dp(1.5f),
            cy - dp(3.5f),
            batRight + dp(3.5f),
            cy + dp(3.5f),
            dp(1f),
            dp(1f),
            fillPaint
        )

        val batFm = tpBatPct.fontMetrics
        val batTextBaseline = cy - (batFm.ascent + batFm.descent) * 0.5f
        if (state.charging) {
            val boltSize = min(dp(11f), batH * 0.68f)
            drawOneUi8Icon(canvas, "oneui8_ic_battery_bolt", batLeft + dp(8.5f), cy, boltSize, 0xFF0B140E.toInt(), alpha)
            tpBatPct.color = 0xFF0B140E.toInt()
            tpBatPct.alpha = alpha
            canvas.drawText("${state.batteryPct}", batLeft + batW * 0.62f, batTextBaseline, tpBatPct)
        } else {
            tpBatPct.color = if (state.batteryPct <= 15) Color.WHITE else 0xFF101216.toInt()
            tpBatPct.alpha = alpha
            canvas.drawText("${state.batteryPct}", tmpRect.centerX(), batTextBaseline, tpBatPct)
        }

        // Кнопка Питание (Samsung ic_settings_power)
        drawHeaderCircleBtn(canvas, rectPower, "oneui8_ic_power", pressedHit == HIT_POWER, alphaF, alpha)
        // Кнопка Настройки (Samsung ic_settings_24dp)
        drawHeaderCircleBtn(canvas, rectSettings, "oneui8_ic_settings", pressedHit == HIT_SETTINGS, alphaF, alpha)
    }

    private fun drawHeaderCircleBtn(
        canvas: Canvas,
        rect: RectF,
        iconRes: String,
        pressed: Boolean,
        alphaF: Float,
        alpha: Int
    ) {
        val bg = if (pressed) 0x4DFFFFFF else 0x1EFFFFFF
        fillPaint.color = mulAlpha(bg, alphaF)
        canvas.drawCircle(rect.centerX(), rect.centerY(), rect.width() * 0.5f, fillPaint)
        val iconSz = min(dp(20f), rect.height() * 0.58f)
        drawOneUi8Icon(canvas, iconRes, rect.centerX(), rect.centerY(), iconSz, Color.WHITE, alpha)
    }

    private fun drawTopConnectivityPills(canvas: Canvas, alphaF: Float, alpha: Int) {
        drawConnectivityPill(
            canvas, rectWifi,
            title = "Wi-Fi",
            subtitle = if (state.wifiOn) "Вкл." else "Выкл.",
            active = state.wifiOn,
            pressed = pressedHit == HIT_WIFI,
            iconRes = "oneui8_ic_wifi",
            alphaF = alphaF,
            alpha = alpha
        )
        drawConnectivityPill(
            canvas, rectBluetooth,
            title = "Bluetooth",
            subtitle = if (state.bluetoothOn) "Вкл." else "Выкл.",
            active = state.bluetoothOn,
            pressed = pressedHit == HIT_BLUETOOTH,
            iconRes = "oneui8_ic_bluetooth",
            alphaF = alphaF,
            alpha = alpha
        )
    }

    private fun drawConnectivityPill(
        canvas: Canvas,
        rect: RectF,
        title: String,
        subtitle: String,
        active: Boolean,
        pressed: Boolean,
        iconRes: String,
        alphaF: Float,
        alpha: Int
    ) {
        val scale = if (pressed) 0.96f else 1f
        canvas.save()
        if (scale != 1f) canvas.scale(scale, scale, rect.centerX(), rect.centerY())

        val bg = if (active) ONEUI_BLUE else ONEUI_CARD_BG
        drawOneUiCard(canvas, rect, bg, alphaF, customRadius = rect.height() * 0.5f)

        val badgeR = min(dp(20f), rect.height() * 0.36f)
        val badgeCx = rect.left + vdp(14f).coerceAtLeast(dp(8f)) + badgeR
        val badgeCy = rect.centerY()
        fillPaint.color = mulAlpha(if (active) 0x33FFFFFF else ONEUI_TILE_OFF_BG, alphaF)
        canvas.drawCircle(badgeCx, badgeCy, badgeR, fillPaint)

        // Оригинальная 42dp Samsung One UI 8 иконка Wi-Fi / Bluetooth
        val iconSz = min(dp(26f), badgeR * 1.35f)
        drawOneUi8Icon(canvas, iconRes, badgeCx, badgeCy, iconSz, Color.WHITE, alpha)

        val textLeft = badgeCx + badgeR + dp(10f)
        val maxTextW = (rect.right - dp(12f) - textLeft).coerceAtLeast(dp(40f))

        val tFm = tpPillTitle.fontMetrics
        val sFm = tpPillSub.fontMetrics
        val tH = tFm.descent - tFm.ascent
        val sH = sFm.descent - sFm.ascent
        val lineGap = vdp(2f)
        val totalH = tH + lineGap + sH
        val blockTop = badgeCy - totalH * 0.5f

        tpPillTitle.color = mulAlpha(Color.WHITE, alphaF)
        val tEllip = TextUtils.ellipsize(title, tpPillTitle, maxTextW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(tEllip, textLeft, blockTop - tFm.ascent, tpPillTitle)

        tpPillSub.color = mulAlpha(if (active) 0xE6FFFFFF.toInt() else 0xA6FFFFFF.toInt(), alphaF)
        val sEllip = TextUtils.ellipsize(subtitle, tpPillSub, maxTextW, TextUtils.TruncateAt.END).toString()
        canvas.drawText(sEllip, textLeft, blockTop + tH + lineGap - sFm.ascent, tpPillSub)

        canvas.restore()
    }

    private fun drawQuickTilesCard(canvas: Canvas, alphaF: Float, alpha: Int) {
        drawOneUiCard(canvas, rectGridCard, ONEUI_CARD_BG, alphaF)

        val soundLabel = when (state.ringerMode) {
            0 -> "Тихо"
            1 -> "Вибро"
            else -> "Звук"
        }
        val soundIcon = when (state.ringerMode) {
            0 -> "oneui8_ic_sound_mute"
            1 -> "oneui8_ic_sound_vibrate"
            else -> "oneui8_ic_sound"
        }

        for (i in 0 until 12) {
            val active = when (i) {
                0 -> state.ringerMode != 0
                1 -> state.mobileDataOn
                2 -> !state.rotationLocked
                3 -> state.torchOn
                4 -> state.airplaneOn
                5 -> state.lowPowerOn
                6 -> state.darkModeOn
                7 -> state.dndOn
                8 -> state.hotspotOn
                else -> false
            }
            val label = when (i) {
                0 -> soundLabel
                1 -> "Данные"
                2 -> if (state.rotationLocked) "Портрет" else "Поворот"
                3 -> "Фонарик"
                4 -> "Полёт"
                5 -> "Энергия"
                6 -> "Тёмная"
                7 -> "Не бесп."
                8 -> "Точка"
                9 -> "Таймер"
                10 -> "Кальк."
                else -> "Камера"
            }
            val iconRes = when (i) {
                0 -> soundIcon
                1 -> "oneui8_ic_mobile_data"
                2 -> if (state.rotationLocked) "oneui8_ic_rotation_off" else "oneui8_ic_rotation_on"
                3 -> if (state.torchOn) "oneui8_ic_flashlight_on" else "oneui8_ic_flashlight_off"
                4 -> "oneui8_ic_airplane"
                5 -> "oneui8_ic_power_saver"
                6 -> "oneui8_ic_dark_mode"
                7 -> "oneui8_ic_dnd"
                8 -> "oneui8_ic_hotspot"
                9 -> "oneui8_ic_timer"
                10 -> "oneui8_ic_smart_capture"
                else -> "oneui8_ic_camera"
            }
            val is42Viewport = i in listOf(0, 1, 7, 8, 10, 11)
            val circle = tileCircles[i]
            val iconSize = if (is42Viewport) {
                min(dp(28f), circle.width() * 0.58f)
            } else {
                min(dp(23f), circle.width() * 0.48f)
            }
            val pressed = pressedHit == HIT_TILE_BASE + i
            val scale = if (pressed) 0.90f else 1f
            canvas.save()
            if (scale != 1f) canvas.scale(scale, scale, circle.centerX(), circle.centerY())

            // One UI 8: активный круг = #FFFAFAFA (белый) с тёмной иконкой #FF252528; неактивный = #26FFFFFF
            val circleBg = if (active) ONEUI_TILE_ON_BG else ONEUI_TILE_OFF_BG
            val iconTint = if (active) ONEUI_TILE_ON_ICON else ONEUI_TILE_OFF_ICON
            fillPaint.color = mulAlpha(circleBg, alphaF)
            canvas.drawCircle(circle.centerX(), circle.centerY(), circle.width() * 0.5f, fillPaint)

            drawOneUi8Icon(canvas, iconRes, circle.centerX(), circle.centerY(), iconSize, iconTint, alpha)

            tpTileLabel.color = mulAlpha(ONEUI_LABEL_COLOR, alphaF)
            val maxW = tileHitBoxes[i].width() - dp(4f)
            val ellip = TextUtils.ellipsize(label, tpTileLabel, maxW, TextUtils.TruncateAt.END).toString()
            canvas.drawText(ellip, circle.centerX(), circle.bottom + vdp(15f), tpTileLabel)

            canvas.restore()
        }
    }

    private fun drawSlidersCard(canvas: Canvas, alphaF: Float, alpha: Int) {
        drawOneUiCard(canvas, rectSliderCard, ONEUI_CARD_BG, alphaF)
        drawHorizontalOneUiSlider(canvas, sliderBright, spBrightFill.value, isBrightness = true, active = activeSlider == HIT_BRIGHTNESS, alphaF = alphaF, alpha = alpha)
        drawHorizontalOneUiSlider(canvas, sliderVol, spVolFill.value, isBrightness = false, active = activeSlider == HIT_VOLUME, alphaF = alphaF, alpha = alpha)
    }

    private fun drawHorizontalOneUiSlider(
        canvas: Canvas,
        rect: RectF,
        value: Float,
        isBrightness: Boolean,
        active: Boolean,
        alphaF: Float,
        alpha: Int
    ) {
        val v = value.coerceIn(0f, 1f)
        val r = rect.height() * 0.5f

        // Трек (tw_progress_color_control_normal = #26FFFFFF)
        fillPaint.color = mulAlpha(ONEUI_SLIDER_TRACK, alphaF)
        canvas.drawRoundRect(rect, r, r, fillPaint)

        // Заливка (tw_progress_color_control_activated = #FFFFFFFF)
        val minFillW = rect.height()
        val fillW = minFillW + (rect.width() - minFillW) * v
        tmpRect.set(rect.left, rect.top, rect.left + fillW, rect.bottom)
        fillPaint.color = mulAlpha(if (active) ONEUI_SLIDER_FILL else 0xF2FFFFFF.toInt(), alphaF)
        canvas.drawRoundRect(tmpRect, r, r, fillPaint)

        // Оригинальная Samsung иконка слева внутри белой капсулы
        val iconCx = rect.left + rect.height() * 0.5f
        val iconCy = rect.centerY()
        val iconRes = when {
            isBrightness -> "oneui8_ic_brightness"
            v <= 0.01f -> "oneui8_ic_volume_mute"
            else -> "oneui8_ic_volume"
        }
        val iconSize = if (isBrightness) {
            min(dp(26f), rect.height() * 0.64f)
        } else {
            min(dp(21f), rect.height() * 0.54f)
        }
        drawOneUi8Icon(canvas, iconRes, iconCx, iconCy, iconSize, ONEUI_TILE_ON_ICON, alpha)

        // Процент справа
        val pctStr = "${(v * 100f).roundToInt()}%"
        tpPillSub.textAlign = Paint.Align.RIGHT
        val overFill = fillW > rect.width() - dp(38f)
        tpPillSub.color = mulAlpha(if (overFill) ONEUI_TILE_ON_ICON else 0xCCFFFFFF.toInt(), alphaF)
        canvas.drawText(pctStr, rect.right - dp(14f), iconCy + vdp(4f), tpPillSub)
        tpPillSub.textAlign = Paint.Align.LEFT
    }

    private fun drawBottomActionPills(canvas: Canvas, alphaF: Float, alpha: Int) {
        drawActionPill(canvas, rectSmartView, "Smart View", "oneui8_ic_device_control", pressedHit == HIT_SMART_VIEW, alphaF, alpha)
        drawActionPill(canvas, rectModes, "Режимы", "oneui8_ic_modes", pressedHit == HIT_MODES, alphaF, alpha)
    }

    private fun drawActionPill(
        canvas: Canvas,
        rect: RectF,
        title: String,
        iconRes: String,
        pressed: Boolean,
        alphaF: Float,
        alpha: Int
    ) {
        val scale = if (pressed) 0.96f else 1f
        canvas.save()
        if (scale != 1f) canvas.scale(scale, scale, rect.centerX(), rect.centerY())

        drawOneUiCard(canvas, rect, ONEUI_CARD_BG, alphaF, customRadius = rect.height() * 0.5f)
        val iconSz = min(dp(26f), rect.height() * 0.52f)
        val iconCx = rect.left + vdp(28f).coerceAtLeast(iconSz * 0.75f)
        val iconCy = rect.centerY()
        drawOneUi8Icon(canvas, iconRes, iconCx, iconCy, iconSz, Color.WHITE, alpha)

        tpPillTitle.color = Color.WHITE
        tpPillTitle.alpha = alpha
        val textL = iconCx + iconSz * 0.5f + dp(8f)
        val maxW = (rect.right - dp(12f) - textL).coerceAtLeast(dp(40f))
        val ellip = TextUtils.ellipsize(title, tpPillTitle, maxW, TextUtils.TruncateAt.END).toString()
        val fm = tpPillTitle.fontMetrics
        canvas.drawText(ellip, textL, iconCy - (fm.ascent + fm.descent) * 0.5f, tpPillTitle)

        canvas.restore()
    }

    private fun drawMediaCard(canvas: Canvas, alphaF: Float, alpha: Int) {
        drawOneUiCard(canvas, rectMediaCard, ONEUI_CARD_BG, alphaF)

        val artR = vdp(14f)
        val bmp = state.mediaArtwork
        var drewArt = false
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0 &&
            (canvas.isHardwareAccelerated || bmp.config != Bitmap.Config.HARDWARE)
        ) {
            runCatching {
                if (cachedArtBitmap !== bmp) {
                    cachedArtBitmap = bmp
                    cachedArtShader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                }
                cachedArtShader?.let { shader ->
                    val sx = rectMediaArt.width() / bmp.width.coerceAtLeast(1)
                    val sy = rectMediaArt.height() / bmp.height.coerceAtLeast(1)
                    val s = max(sx, sy)
                    val dx = rectMediaArt.left + (rectMediaArt.width() - bmp.width * s) * 0.5f
                    val dy = rectMediaArt.top + (rectMediaArt.height() - bmp.height * s) * 0.5f
                    artMatrix.setScale(s, s)
                    artMatrix.postTranslate(dx, dy)
                    shader.setLocalMatrix(artMatrix)
                    artPaint.shader = shader
                    artPaint.alpha = alpha
                    canvas.drawRoundRect(rectMediaArt, artR, artR, artPaint)
                    artPaint.shader = null
                    drewArt = true
                }
            }.onFailure {
                artPaint.shader = null
                cachedArtBitmap = null
                cachedArtShader = null
            }
        }
        if (!drewArt) {
            fillPaint.color = mulAlpha(0x28FFFFFF, alphaF)
            canvas.drawRoundRect(rectMediaArt, artR, artR, fillPaint)
            drawOneUi8Icon(
                canvas, "oneui8_ic_media_play",
                rectMediaArt.centerX(), rectMediaArt.centerY(), vdp(22f),
                0xCCFFFFFF.toInt(), alpha, slotKey = "oneui8_ic_media_play#placeholder"
            )
        }

        val textL = rectMediaArt.right + dp(12f)
        val maxW = (rectMediaPrev.left - dp(8f) - textL).coerceAtLeast(dp(50f))
        val cy = rectMediaCard.centerY()

        val title = state.mediaTitle.ifBlank { "Медиа не воспроизводится" }
        val artist = state.mediaArtist.ifBlank { "Нажмите, чтобы открыть плеер" }

        tpPillTitle.color = mulAlpha(Color.WHITE, alphaF)
        canvas.drawText(
            TextUtils.ellipsize(title, tpPillTitle, maxW, TextUtils.TruncateAt.END).toString(),
            textL,
            cy - vdp(3f),
            tpPillTitle
        )

        tpPillSub.color = mulAlpha(0xA6FFFFFF.toInt(), alphaF)
        canvas.drawText(
            TextUtils.ellipsize(artist, tpPillSub, maxW, TextUtils.TruncateAt.END).toString(),
            textL,
            cy + vdp(14f),
            tpPillSub
        )

        // Оригинальные Samsung кнопки плеера (sec_media_preview / player / pause / next)
        drawOneUi8Icon(canvas, "oneui8_ic_media_prev", rectMediaPrev.centerX(), cy, vdp(22f), Color.WHITE, alpha)
        val playIcon = if (state.mediaPlaying) "oneui8_ic_media_pause" else "oneui8_ic_media_play"
        drawOneUi8Icon(canvas, playIcon, rectMediaPlay.centerX(), cy, vdp(26f), Color.WHITE, alpha, slotKey = "$playIcon#btn")
        drawOneUi8Icon(canvas, "oneui8_ic_media_next", rectMediaNext.centerX(), cy, vdp(22f), Color.WHITE, alpha)
    }

    private fun drawBottomHandle(canvas: Canvas, alphaF: Float) {
        val barW = dp(42f)
        val barH = dp(4.5f)
        val cx = width * 0.5f
        val cy = min(height - dp(22f), panelBounds.bottom + dp(18f))
        fillPaint.color = mulAlpha(0x66FFFFFF, alphaF)
        canvas.drawRoundRect(cx - barW * 0.5f, cy - barH * 0.5f, cx + barW * 0.5f, cy + barH * 0.5f, barH * 0.5f, barH * 0.5f, fillPaint)
    }

    // ── Обработка касаний и жестов ───────────────────────────────────────────

    private fun hitTest(x: Float, y: Float): Int {
        if (rectPower.contains(x, y)) return HIT_POWER
        if (rectSettings.contains(x, y)) return HIT_SETTINGS
        if (rectWifi.contains(x, y)) return HIT_WIFI
        if (rectBluetooth.contains(x, y)) return HIT_BLUETOOTH
        if (sliderBright.contains(x, y)) return HIT_BRIGHTNESS
        if (sliderVol.contains(x, y)) return HIT_VOLUME
        if (rectSmartView.contains(x, y)) return HIT_SMART_VIEW
        if (rectModes.contains(x, y)) return HIT_MODES
        if (rectMediaPrev.contains(x, y)) return HIT_MEDIA_PREV
        if (rectMediaPlay.contains(x, y)) return HIT_MEDIA_PLAY
        if (rectMediaNext.contains(x, y)) return HIT_MEDIA_NEXT
        if (rectMediaCard.contains(x, y)) return HIT_MEDIA_CARD
        for (i in 0 until 12) {
            if (tileHitBoxes[i].contains(x, y)) return HIT_TILE_BASE + i
        }
        return HIT_NONE
    }

    private fun updateSliderFromTouch(sliderHit: Int, touchX: Float) {
        val rect = if (sliderHit == HIT_BRIGHTNESS) sliderBright else sliderVol
        val pad = rect.height() * 0.5f
        val usable = (rect.width() - pad * 2f).coerceAtLeast(1f)
        val frac = ((touchX - (rect.left + pad)) / usable).coerceIn(0f, 1f)
        val step = (frac * 20f).roundToInt()
        if (step != lastHapticStep) {
            lastHapticStep = step
            taptic.tap()
        }
        if (sliderHit == HIT_BRIGHTNESS) {
            spBrightFill.snapTo(frac)
            state = state.copy(brightness = frac)
            onBrightnessChanged?.invoke(frac)
        } else {
            spVolFill.snapTo(frac)
            state = state.copy(volume = frac)
            onVolumeChanged?.invoke(frac)
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || !openTarget || interactivePull) return false
        return try {
            handleTouchEvent(event)
        } catch (t: Throwable) {
            Log.e(TAG, "OneUI8 QuickPanel onTouchEvent caught", t)
            false
        }
    }

    private fun handleTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                val x = event.x
                val y = event.y
                downX = x
                downY = y
                draggingDismiss = false
                lastHapticStep = -1
                activeHit = hitTest(x, y)
                pressedHit = activeHit
                if (activeHit == HIT_BRIGHTNESS || activeHit == HIT_VOLUME) {
                    activeSlider = activeHit
                    updateSliderFromTouch(activeSlider, x)
                } else {
                    activeSlider = HIT_NONE
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> return true

            MotionEvent.ACTION_MOVE -> {
                val pIdx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    event.findPointerIndex(activePointerId)
                } else 0
                if (pIdx < 0) return true
                val x = event.getX(pIdx)
                val y = event.getY(pIdx)
                if (activeSlider != HIT_NONE) {
                    updateSliderFromTouch(activeSlider, x)
                    return true
                }
                val dx = x - downX
                val dy = y - downY
                if (!draggingDismiss && dy < -touchSlop && abs(dy) > abs(dx) * 1.15f) {
                    draggingDismiss = true
                    pressedHit = HIT_NONE
                    activeHit = HIT_NONE
                }
                if (draggingDismiss) {
                    val dragY = dy.coerceAtMost(0f)
                    val denom = (height * 0.42f).coerceAtLeast(1f)
                    val rawP = 1f + dragY / denom
                    val p = if (rawP.isFinite()) rawP.coerceIn(0.15f, 1f) else 1f
                    spDismissY.snapTo(dragY * 0.85f)
                    spOpen.snapTo(p)
                    notifyBlur(p)
                    invalidate()
                } else if (pressedHit != HIT_NONE) {
                    if (abs(dx) > touchSlop * 1.5f || abs(dy) > touchSlop * 1.5f) {
                        pressedHit = HIT_NONE
                        invalidate()
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == activePointerId) {
                    val newIdx = if (idx == 0) 1 else 0
                    if (newIdx < event.pointerCount) {
                        activePointerId = event.getPointerId(newIdx)
                        downX = event.getX(newIdx)
                        downY = event.getY(newIdx)
                    } else {
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val pIdx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    event.findPointerIndex(activePointerId)
                } else 0
                val x = if (pIdx >= 0) event.getX(pIdx) else event.x
                val y = if (pIdx >= 0) event.getY(pIdx) else event.y
                activePointerId = MotionEvent.INVALID_POINTER_ID

                if (activeSlider != HIT_NONE) {
                    activeSlider = HIT_NONE
                    pressedHit = HIT_NONE
                    invalidate()
                    return true
                }
                if (draggingDismiss) {
                    draggingDismiss = false
                    if (y - downY < -dp(80f) || !openTarget) {
                        close()
                    } else {
                        spOpen.target = 1f
                        spDismissY.target = 0f
                        driver.wake()
                    }
                    return true
                }
                val hit = pressedHit
                pressedHit = HIT_NONE
                activeHit = HIT_NONE
                if (hit != HIT_NONE && hitTest(x, y) == hit) {
                    dispatchHit(hit)
                } else if (!panelBounds.contains(x, y)) {
                    close()
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                activeSlider = HIT_NONE
                pressedHit = HIT_NONE
                activeHit = HIT_NONE
                if (draggingDismiss) {
                    draggingDismiss = false
                    spOpen.target = if (openTarget) 1f else 0f
                    spDismissY.target = 0f
                    driver.wake()
                }
                invalidate()
                return true
            }
        }
        return true
    }

    private fun dispatchHit(hit: Int) {
        taptic.tap()
        when (hit) {
            HIT_POWER -> { closeImmediate(); onOpenPowerMenu?.invoke() }
            HIT_SETTINGS -> { close(); onOpenSettings?.invoke() }
            HIT_WIFI -> onToggleWifi?.invoke()
            HIT_BLUETOOTH -> onToggleBluetooth?.invoke()
            HIT_TILE_BASE + 0 -> onToggleRinger?.invoke()
            HIT_TILE_BASE + 1 -> onToggleMobileData?.invoke()
            HIT_TILE_BASE + 2 -> onToggleRotationLock?.invoke()
            HIT_TILE_BASE + 3 -> onToggleTorch?.invoke()
            HIT_TILE_BASE + 4 -> onToggleAirplane?.invoke()
            HIT_TILE_BASE + 5 -> onToggleLowPower?.invoke()
            HIT_TILE_BASE + 6 -> onToggleDarkMode?.invoke()
            HIT_TILE_BASE + 7 -> onToggleDnd?.invoke()
            HIT_TILE_BASE + 8 -> { close(); onOpenHotspotSettings?.invoke() }
            HIT_TILE_BASE + 9 -> { close(); onOpenTimer?.invoke() }
            HIT_TILE_BASE + 10 -> { close(); onOpenCalculator?.invoke() }
            HIT_TILE_BASE + 11 -> { close(); onOpenCamera?.invoke() }
            HIT_SMART_VIEW -> { close(); onOpenCastSettings?.invoke() }
            HIT_MODES -> { close(); (onOpenModesSettings ?: onOpenSoundSettings)?.invoke() }
            HIT_MEDIA_PREV -> onMediaPrev?.invoke()
            HIT_MEDIA_PLAY -> onMediaPlayPause?.invoke()
            HIT_MEDIA_NEXT -> onMediaNext?.invoke()
            HIT_MEDIA_CARD -> { close(); onOpenMediaApp?.invoke() }
        }
    }

    private fun mulAlpha(color: Int, factor: Float): Int {
        val a = ((Color.alpha(color) * factor).roundToInt()).coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }
}
