package com.kostya.coloros16island

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class ControlCenterState(
    val wifiOn: Boolean = false,
    val bluetoothOn: Boolean = false,
    val mobileDataOn: Boolean = false,
    val airplaneOn: Boolean = false,
    val rotationLocked: Boolean = false,
    val dndOn: Boolean = false,
    val torchOn: Boolean = false,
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
 * Нативный iOS 18 Пункт управления (Control Center) на 120 Гц с пружинной физикой SpringFloat,
 * Taptic Engine и поддержкой живого системного размытия Android 12+ (blurBehindRadius).
 */
class ControlCenterView(context: Context) : View(context) {

    companion object {
        private const val TAG = "FluidCloud16"

        private const val TILE_AIRPLANE = 1
        private const val TILE_MOBILE = 2
        private const val TILE_WIFI = 3
        private const val TILE_BT = 4
        private const val TILE_MEDIA_CARD = 5
        private const val TILE_MEDIA_PREV = 6
        private const val TILE_MEDIA_PLAY = 7
        private const val TILE_MEDIA_NEXT = 8
        private const val TILE_ROTATION = 9
        private const val TILE_DND = 10
        private const val TILE_RINGER = 11
        private const val TILE_TORCH = 12
        private const val TILE_TIMER = 13
        private const val TILE_CALC = 14
        private const val TILE_CAMERA = 15
        private const val TILE_BRIGHTNESS = 16
        private const val TILE_VOLUME = 17
        private const val TILE_SETTINGS = 18
    }

    var onBlurProgressChanged: ((Float) -> Unit)? = null
    var onDismissed: (() -> Unit)? = null
    var onToggleAirplane: (() -> Unit)? = null
    var onToggleMobileData: (() -> Unit)? = null
    var onToggleWifi: (() -> Unit)? = null
    var onToggleBluetooth: (() -> Unit)? = null
    var onToggleRotationLock: (() -> Unit)? = null
    var onToggleDnd: (() -> Unit)? = null
    var onToggleRinger: (() -> Unit)? = null
    var onToggleTorch: (() -> Unit)? = null
    var onOpenTimer: (() -> Unit)? = null
    var onOpenCalculator: (() -> Unit)? = null
    var onOpenCamera: (() -> Unit)? = null
    var onOpenSettings: (() -> Unit)? = null
    var onOpenMediaApp: (() -> Unit)? = null
    var onMediaPrev: (() -> Unit)? = null
    var onMediaPlayPause: (() -> Unit)? = null
    var onMediaNext: (() -> Unit)? = null
    var onBrightnessChanged: ((Float) -> Unit)? = null
    var onVolumeChanged: ((Float) -> Unit)? = null

    private val density: Float get() = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(22f)
    private val taptic = TapticEngine(context)

    private var state = ControlCenterState()
    private var openTarget = false
    private var interactiveDragging = false
    private var lastBlurSent = -1f

    // Пружина открытия (0 = закрыт, 1 = полностью открыт) + пружина свайпа вверх для закрытия
    private val spOpen = SpringFloat(0f, 340f, 0.80f, epsilon = 0.003f)
    private val spDismissY = SpringFloat(0f, 420f, 0.84f, epsilon = 0.5f)
    private val driver = SpringDriver(::onDriverTick)

    // Геометрия плиток и хитбоксы (0 аллокаций в onDraw)
    private val cardConn = RectF()
    private val cardMedia = RectF()
    private val btnAirplane = RectF()
    private val btnMobile = RectF()
    private val btnWifi = RectF()
    private val btnBt = RectF()
    private val btnMediaPrev = RectF()
    private val btnMediaPlay = RectF()
    private val btnMediaNext = RectF()
    private val btnRotation = RectF()
    private val btnDnd = RectF()
    private val btnRinger = RectF()
    private val sliderBright = RectF()
    private val sliderVol = RectF()
    private val btnTorch = RectF()
    private val btnTimer = RectF()
    private val btnCalc = RectF()
    private val btnCamera = RectF()
    private val btnSettings = RectF()
    private val contentBounds = RectF()
    private val tmpRect = RectF()
    private val clipPath = Path()
    private val glyphPath = Path()

    // Кэш обложки медиа-плитки
    private var artBmpCached: Bitmap? = null
    private var artShaderCached: BitmapShader? = null
    private val artMatrix = Matrix()
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // Кисти iOS 18 Glass
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val sfGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        pathEffect = CornerPathEffect(dp(2.4f))
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorOSAssets.COLOR_TEXT_SECONDARY }

    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    // Состояние жестов внутри панели
    private var downX = 0f
    private var downY = 0f
    private var pressedTile = 0
    private var activeSlider = 0 // TILE_BRIGHTNESS или TILE_VOLUME
    private var sliderEdgeHapticFired = false
    private var dismissingSwipe = false

    fun updateState(next: ControlCenterState) {
        state = next
        if (visibility == View.VISIBLE) {
            invalidate()
        }
    }

    fun isOpenOrOpening(): Boolean = openTarget || spOpen.value > 0.02f

    fun startInteractivePull(progress: Float) {
        refreshFonts()
        interactiveDragging = true
        openTarget = true
        val p = progress.coerceIn(0f, 1.08f)
        spDismissY.snapTo(0f)
        spOpen.configure(460f, 0.88f)
        spOpen.target = p
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        driver.wake()
        invalidate()
    }

    fun finishInteractivePull(shouldOpen: Boolean) {
        interactiveDragging = false
        if (shouldOpen) {
            open()
        } else {
            close()
        }
    }

    fun open() {
        refreshFonts()
        interactiveDragging = false
        openTarget = true
        spDismissY.target = 0f
        spOpen.configure(330f, 0.77f)
        spOpen.target = 1f
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        taptic.expand()
        driver.wake()
        invalidate()
    }

    fun close() {
        interactiveDragging = false
        if (!openTarget && spOpen.value <= 0.01f) {
            notifyBlur(0f)
            visibility = View.GONE
            onDismissed?.invoke()
            return
        }
        openTarget = false
        spDismissY.target = 0f
        spOpen.configure(420f, 0.90f)
        spOpen.target = 0f
        taptic.collapse()
        driver.wake()
        invalidate()
    }

    private fun refreshFonts() {
        titlePaint.typeface = ColorOSAssets.sansBold
        subPaint.typeface = ColorOSAssets.sansMedium
    }

    private fun notifyBlur(progress: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        if (abs(clamped - lastBlurSent) >= 0.025f || (clamped == 0f && lastBlurSent != 0f) || (clamped == 1f && lastBlurSent != 1f)) {
            lastBlurSent = clamped
            onBlurProgressChanged?.invoke(clamped)
        }
    }

    private fun onDriverTick(dt: Float, @Suppress("UNUSED_PARAMETER") t: Float): Boolean {
        return try {
            var busy = false
            busy = spOpen.step(dt) or busy
            busy = spDismissY.step(dt) or busy
            notifyBlur(spOpen.value)
            invalidate()

            if (!busy && !openTarget && !interactiveDragging && spOpen.value <= 0.01f) {
                spOpen.snapTo(0f)
                notifyBlur(0f)
                visibility = View.GONE
                onDismissed?.invoke()
                return false
            }
            busy
        } catch (err: Throwable) {
            Log.e(TAG, "ControlCenter onDriverTick caught", err)
            false
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        driver.stop()
    }

    private fun layoutGrid(w: Float, h: Float) {
        val maxGridW = min(w - dp(36f), dp(374f))
        val left = (w - maxGridW) * 0.5f
        val gap = dp(14f)
        val halfW = (maxGridW - gap) * 0.5f
        val tileSz = (halfW - gap) * 0.5f

        val topStart = max(dp(58f), h * 0.085f)

        // Заголовок сверху (кнопка настроек справа сверху)
        btnSettings.set(left + maxGridW - dp(36f), topStart - dp(38f), left + maxGridW, topStart - dp(2f))

        // Ряд 1: 2x2 Connectivity (слева) + 2x2 Media (справа)
        val row1H = halfW
        cardConn.set(left, topStart, left + halfW, topStart + row1H)
        cardMedia.set(left + halfW + gap, topStart, left + maxGridW, topStart + row1H)

        // 4 круглые кнопки внутри Connectivity
        val cPad = dp(14f)
        val cGap = dp(12f)
        val cDia = ((halfW - cPad * 2f - cGap) * 0.5f).coerceAtLeast(dp(36f))
        val cTopY = cardConn.top + (row1H - (cDia * 2f + cGap)) * 0.5f
        btnAirplane.set(cardConn.left + cPad, cTopY, cardConn.left + cPad + cDia, cTopY + cDia)
        btnMobile.set(cardConn.left + cPad + cDia + cGap, cTopY, cardConn.left + cPad + cDia * 2f + cGap, cTopY + cDia)
        btnWifi.set(cardConn.left + cPad, cTopY + cDia + cGap, cardConn.left + cPad + cDia, cTopY + cDia * 2f + cGap)
        btnBt.set(cardConn.left + cPad + cDia + cGap, cTopY + cDia + cGap, cardConn.left + cPad + cDia * 2f + cGap, cTopY + cDia * 2f + cGap)

        // Кнопки управления плеером внутри Media
        val mCtrlY = cardMedia.bottom - dp(30f)
        val mCx = cardMedia.centerX()
        val mStep = dp(44f)
        val mHit = dp(22f)
        btnMediaPrev.set(mCx - mStep - mHit, mCtrlY - mHit, mCx - mStep + mHit, mCtrlY + mHit)
        btnMediaPlay.set(mCx - mHit, mCtrlY - mHit, mCx + mHit, mCtrlY + mHit)
        btnMediaNext.set(mCx + mStep - mHit, mCtrlY - mHit, mCx + mStep + mHit, mCtrlY + mHit)

        // Ряд 2: Слева (Rotation + DND сверху, Ringer pill снизу), Справа (2 вертикальных iOS-слайдера)
        val row2Top = topStart + row1H + gap
        val row2H = tileSz * 2f + gap

        btnRotation.set(left, row2Top, left + tileSz, row2Top + tileSz)
        btnDnd.set(left + tileSz + gap, row2Top, left + halfW, row2Top + tileSz)
        btnRinger.set(left, row2Top + tileSz + gap, left + halfW, row2Top + row2H)

        val slLeft = left + halfW + gap
        sliderBright.set(slLeft, row2Top, slLeft + tileSz, row2Top + row2H)
        sliderVol.set(slLeft + tileSz + gap, row2Top, left + maxGridW, row2Top + row2H)

        // Ряд 3: 4 нижних iOS-кнопки (Фонарик, Таймер, Калькулятор, Камера)
        val row3Top = row2Top + row2H + gap
        btnTorch.set(left, row3Top, left + tileSz, row3Top + tileSz)
        btnTimer.set(left + tileSz + gap, row3Top, left + tileSz * 2f + gap, row3Top + tileSz)
        btnCalc.set(slLeft, row3Top, slLeft + tileSz, row3Top + tileSz)
        btnCamera.set(slLeft + tileSz + gap, row3Top, left + maxGridW, row3Top + tileSz)

        contentBounds.set(left - dp(10f), topStart - dp(44f), left + maxGridW + dp(10f), row3Top + tileSz + dp(16f))
    }

    override fun onDraw(canvas: Canvas) {
        try {
            onDrawInternal(canvas)
        } catch (err: Throwable) {
            Log.e(TAG, "ControlCenter onDraw safely caught", err)
        }
    }

    private fun onDrawInternal(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val p = spOpen.value.coerceIn(0f, 1.08f)
        val alphaF = p.coerceIn(0f, 1f)
        if (alphaF <= 0.005f) return

        layoutGrid(w, h)

        // 1. Полупрозрачный тёмный iOS-фон (работает поверх нативного Android 12+ BlurBehind)
        scrimPaint.color = Color.argb((148f * alphaF).toInt().coerceIn(0, 175), 10, 10, 14)
        canvas.drawRect(0f, 0f, w, h, scrimPaint)

        // 2. Пружинная трансформация всей сетки Control Center (масштаб + мягкий выезд сверху)
        val slideY = -(1f - alphaF) * dp(54f) + spDismissY.value
        val scale = 0.90f + 0.10f * alphaF
        val save = canvas.save()
        canvas.translate(0f, slideY)
        canvas.scale(scale, scale, w * 0.5f, contentBounds.top + dp(40f))

        val a = (alphaF * 255f).toInt().coerceIn(0, 255)
        val cardRad = dp(26f)

        // Верхняя минималистичная строка статуса iOS (время + заряд + кнопка настроек)
        drawHeaderBar(canvas, a)

        // Левый блок 2x2: Connectivity (Авиа, Мобильные данные, Wi-Fi, Bluetooth)
        drawGlassCard(canvas, cardConn, cardRad, a, pressed = false)
        drawCircleToggle(canvas, btnAirplane, state.airplaneOn, ColorOSAssets.COLOR_TIMER_ORANGE, a, pressedTile == TILE_AIRPLANE) { cx, cy, r, col ->
            drawAirplaneGlyph(canvas, cx, cy, r, col, a)
        }
        drawCircleToggle(canvas, btnMobile, state.mobileDataOn, ColorOSAssets.COLOR_SUPERVOOC, a, pressedTile == TILE_MOBILE) { cx, cy, r, col ->
            drawAntennaGlyph(canvas, cx, cy, r, col, a)
        }
        drawCircleToggle(canvas, btnWifi, state.wifiOn, ColorOSAssets.COLOR_BT_BLUE, a, pressedTile == TILE_WIFI) { cx, cy, r, col ->
            drawWifiGlyph(canvas, cx, cy, r, col, a)
        }
        drawCircleToggle(canvas, btnBt, state.bluetoothOn, ColorOSAssets.COLOR_BT_BLUE, a, pressedTile == TILE_BT) { cx, cy, r, col ->
            drawBtGlyph(canvas, cx, cy, r, col, a)
        }

        // Правый блок 2x2: Now Playing Media Card
        drawMediaCard(canvas, cardMedia, cardRad, a)

        // Средний левый блок: Блокировка поворота + Фокус (Не беспокоить) + Звук/Без звука
        drawSquircleToggle(
            canvas, btnRotation, dp(24f),
            active = state.rotationLocked,
            activeBg = Color.WHITE,
            activeIconCol = ColorOSAssets.COLOR_CALL_RED,
            alpha = a,
            pressed = pressedTile == TILE_ROTATION
        ) { cx, cy, r, col -> drawRotationLockGlyph(canvas, cx, cy, r, col, a) }

        drawSquircleToggle(
            canvas, btnDnd, dp(24f),
            active = state.dndOn,
            activeBg = Color.WHITE,
            activeIconCol = 0xFF5E5CE6.toInt(),
            alpha = a,
            pressed = pressedTile == TILE_DND
        ) { cx, cy, r, col -> drawMoonGlyph(canvas, cx, cy, r, col, a) }

        drawRingerWidePill(canvas, btnRinger, dp(24f), a)

        // Средний правый блок: 2 культовых вертикальных iOS-слайдера (Яркость и Громкость)
        drawVerticalPillSlider(canvas, sliderBright, dp(26f), state.brightness, isBrightness = true, alpha = a)
        drawVerticalPillSlider(canvas, sliderVol, dp(26f), state.volume, isBrightness = false, alpha = a)

        // Нижний ряд: 4 быстрых действия (Фонарик, Таймер, Калькулятор, Камера)
        drawSquircleToggle(
            canvas, btnTorch, dp(24f),
            active = state.torchOn,
            activeBg = Color.WHITE,
            activeIconCol = ColorOSAssets.COLOR_BT_BLUE,
            alpha = a,
            pressed = pressedTile == TILE_TORCH
        ) { cx, cy, r, col -> drawFlashlightGlyph(canvas, cx, cy, r, col, a) }

        drawSquircleToggle(
            canvas, btnTimer, dp(24f),
            active = false,
            activeBg = Color.WHITE,
            activeIconCol = Color.WHITE,
            alpha = a,
            pressed = pressedTile == TILE_TIMER
        ) { cx, cy, r, col -> drawClockGlyph(canvas, cx, cy, r, col, a) }

        drawSquircleToggle(
            canvas, btnCalc, dp(24f),
            active = false,
            activeBg = Color.WHITE,
            activeIconCol = Color.WHITE,
            alpha = a,
            pressed = pressedTile == TILE_CALC
        ) { cx, cy, r, col -> drawCalculatorGlyph(canvas, cx, cy, r, col, a) }

        drawSquircleToggle(
            canvas, btnCamera, dp(24f),
            active = false,
            activeBg = Color.WHITE,
            activeIconCol = Color.WHITE,
            alpha = a,
            pressed = pressedTile == TILE_CAMERA
        ) { cx, cy, r, col -> drawCameraGlyph(canvas, cx, cy, r, col, a) }

        canvas.restoreToCount(save)

        // Нижняя полоска-индикатор свайпа вверх (iOS Home Indicator)
        val indW = dp(134f)
        val indH = dp(5f)
        val indY = h - dp(16f)
        fillPaint.color = Color.argb((125f * alphaF).toInt().coerceIn(0, 255), 255, 255, 255)
        tmpRect.set((w - indW) * 0.5f, indY, (w + indW) * 0.5f, indY + indH)
        canvas.drawRoundRect(tmpRect, indH * 0.5f, indH * 0.5f, fillPaint)
    }

    private fun drawHeaderBar(canvas: Canvas, alpha: Int) {
        val left = cardConn.left + dp(6f)
        val cy = btnSettings.centerY()

        titlePaint.color = Color.WHITE
        titlePaint.alpha = alpha
        titlePaint.textSize = dp(15f)
        titlePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(timeFmt.format(Date()), left, cy + dp(5.5f), titlePaint)

        // Заряд батареи рядом с кнопкой настроек
        val batW = dp(24f)
        val batH = dp(11.5f)
        val batX = btnSettings.left - dp(12f) - batW
        drawMiniBattery(canvas, batX, cy - batH * 0.5f, batW, batH, state.batteryPct, state.charging, alpha)

        subPaint.color = Color.argb((alpha * 0.85f).toInt(), 255, 255, 255)
        subPaint.textSize = dp(12.5f)
        subPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("${state.batteryPct}%", batX - dp(6f), cy + dp(4.5f), subPaint)
        subPaint.textAlign = Paint.Align.LEFT

        // Круглая кнопка настроек справа сверху
        fillPaint.color = Color.argb(((if (pressedTile == TILE_SETTINGS) 95 else 54) * alpha / 255f).toInt(), 255, 255, 255)
        canvas.drawCircle(btnSettings.centerX(), btnSettings.centerY(), dp(15f), fillPaint)
        drawGearGlyph(canvas, btnSettings.centerX(), btnSettings.centerY(), dp(7.5f), Color.WHITE, alpha)
    }

    private fun drawGlassCard(canvas: Canvas, r: RectF, rad: Float, alpha: Int, pressed: Boolean) {
        val sc = if (pressed) 0.96f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, r.centerX(), r.centerY()) } else -1
        fillPaint.color = Color.argb(((if (pressed) 212 else 188) * alpha / 255f).toInt().coerceIn(0, 255), 32, 32, 36)
        canvas.drawRoundRect(r, rad, rad, fillPaint)
        rimPaint.color = Color.argb((38 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(r, rad, rad, rimPaint)
        if (save != -1) canvas.restoreToCount(save)
    }

    private fun drawCircleToggle(
        canvas: Canvas,
        r: RectF,
        active: Boolean,
        activeColor: Int,
        alpha: Int,
        pressed: Boolean,
        drawGlyph: (Float, Float, Float, Int) -> Unit
    ) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f * (if (pressed) 0.92f else 1f)
        if (active) {
            fillPaint.color = activeColor
            fillPaint.alpha = alpha
        } else {
            fillPaint.color = Color.argb((52 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        canvas.drawCircle(cx, cy, rad, fillPaint)
        drawGlyph(cx, cy, rad * 0.48f, Color.WHITE)
    }

    private fun drawSquircleToggle(
        canvas: Canvas,
        r: RectF,
        rad: Float,
        active: Boolean,
        activeBg: Int,
        activeIconCol: Int,
        alpha: Int,
        pressed: Boolean,
        drawGlyph: (Float, Float, Float, Int) -> Unit
    ) {
        val sc = if (pressed) 0.93f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, r.centerX(), r.centerY()) } else -1
        if (active) {
            fillPaint.color = activeBg
            fillPaint.alpha = (alpha * 0.96f).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(r, rad, rad, fillPaint)
        } else {
            fillPaint.color = Color.argb((188 * alpha / 255f).toInt().coerceIn(0, 255), 32, 32, 36)
            canvas.drawRoundRect(r, rad, rad, fillPaint)
            rimPaint.color = Color.argb((38 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRoundRect(r, rad, rad, rimPaint)
        }
        val iconCol = if (active) activeIconCol else Color.WHITE
        drawGlyph(r.centerX(), r.centerY(), min(r.width(), r.height()) * 0.23f, iconCol)
        if (save != -1) canvas.restoreToCount(save)
    }

    private fun drawRingerWidePill(canvas: Canvas, r: RectF, rad: Float, alpha: Int) {
        val isSilent = (state.ringerMode == 0)
        val isVibrate = (state.ringerMode == 1)
        val pressed = (pressedTile == TILE_RINGER)
        val sc = if (pressed) 0.96f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, r.centerX(), r.centerY()) } else -1

        if (isSilent) {
            fillPaint.color = Color.argb((235 * alpha / 255f).toInt(), 255, 255, 255)
            canvas.drawRoundRect(r, rad, rad, fillPaint)
        } else {
            fillPaint.color = Color.argb((188 * alpha / 255f).toInt(), 32, 32, 36)
            canvas.drawRoundRect(r, rad, rad, fillPaint)
            rimPaint.color = Color.argb((38 * alpha / 255f).toInt(), 255, 255, 255)
            canvas.drawRoundRect(r, rad, rad, rimPaint)
        }

        val iconR = dp(18f)
        val iconCx = r.left + dp(14f) + iconR
        val cy = r.centerY()
        fillPaint.color = when {
            isSilent -> ColorOSAssets.COLOR_CALL_RED
            isVibrate -> ColorOSAssets.COLOR_TIMER_ORANGE
            else -> Color.argb((50 * alpha / 255f).toInt(), 255, 255, 255)
        }
        if (isSilent || isVibrate) fillPaint.alpha = alpha
        canvas.drawCircle(iconCx, cy, iconR, fillPaint)
        drawBellGlyph(canvas, iconCx, cy, dp(8.5f), isSilent, Color.WHITE, alpha)

        val tx = iconCx + iconR + dp(10f)
        val maxW = (r.right - dp(12f) - tx).coerceAtLeast(dp(24f))
        titlePaint.color = if (isSilent) Color.parseColor("#1C1C1E") else Color.WHITE
        titlePaint.alpha = alpha
        titlePaint.textSize = dp(13.5f)
        val titleStr = when {
            isSilent -> "Без звука"
            isVibrate -> "Вибрация"
            else -> "Звук"
        }
        val tShown = TextUtils.ellipsize(titleStr, titlePaint, maxW, TextUtils.TruncateAt.END)
        canvas.drawText(tShown, 0, tShown.length, tx, cy - dp(1.5f), titlePaint)

        subPaint.color = if (isSilent) ColorOSAssets.COLOR_CALL_RED else ColorOSAssets.COLOR_TEXT_SECONDARY
        subPaint.alpha = alpha
        subPaint.textSize = dp(11.5f)
        val subStr = if (isSilent) "Вкл." else if (isVibrate) "Вибро" else "Обычный"
        val sShown = TextUtils.ellipsize(subStr, subPaint, maxW, TextUtils.TruncateAt.END)
        canvas.drawText(sShown, 0, sShown.length, tx, cy + dp(13.5f), subPaint)

        if (save != -1) canvas.restoreToCount(save)
    }

    private fun drawMediaCard(canvas: Canvas, r: RectF, rad: Float, alpha: Int) {
        drawGlassCard(canvas, r, rad, alpha, pressed = (pressedTile == TILE_MEDIA_CARD))

        val pad = dp(14f)
        val artSz = dp(42f)
        val artL = r.left + pad
        val artT = r.top + pad
        tmpRect.set(artL, artT, artL + artSz, artT + artSz)

        val bmp = state.mediaArtwork
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            val sh = if (artBmpCached === bmp && artShaderCached != null) {
                artShaderCached!!
            } else {
                BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).also {
                    artBmpCached = bmp
                    artShaderCached = it
                }
            }
            val s = max(artSz / bmp.width.toFloat(), artSz / bmp.height.toFloat())
            artMatrix.setScale(s, s)
            artMatrix.postTranslate(artL + (artSz - bmp.width * s) * 0.5f, artT + (artSz - bmp.height * s) * 0.5f)
            sh.setLocalMatrix(artMatrix)
            artPaint.shader = sh
            artPaint.alpha = alpha
            canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), artPaint)
            artPaint.shader = null
        } else {
            fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), 255, 255, 255)
            canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), fillPaint)
            drawNoteGlyph(canvas, artL + artSz * 0.5f, artT + artSz * 0.5f, dp(9f), Color.WHITE, (alpha * 0.7f).toInt())
        }

        // Текст трека и исполнителя
        val textY = artT + artSz + dp(20f)
        val maxW = (r.width() - pad * 2f).coerceAtLeast(dp(40f))
        val titleStr = state.mediaTitle.ifBlank { "Медиа" }
        val artistStr = state.mediaArtist.ifBlank { if (state.mediaPlaying) "Воспроизведение" else "На паузе" }

        titlePaint.color = Color.WHITE
        titlePaint.alpha = alpha
        titlePaint.textSize = dp(14.5f)
        titlePaint.textAlign = Paint.Align.LEFT
        val tShown = TextUtils.ellipsize(titleStr, titlePaint, maxW, TextUtils.TruncateAt.END)
        canvas.drawText(tShown, 0, tShown.length, r.left + pad, textY, titlePaint)

        subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
        subPaint.alpha = alpha
        subPaint.textSize = dp(12.5f)
        val sShown = TextUtils.ellipsize(artistStr, subPaint, maxW, TextUtils.TruncateAt.END)
        canvas.drawText(sShown, 0, sShown.length, r.left + pad, textY + dp(17f), subPaint)

        // SF Symbols кнопки управления: backward / play-pause / forward
        drawSkipGlyph(canvas, btnMediaPrev.centerX(), btnMediaPrev.centerY(), next = false, alpha = alpha, pressed = (pressedTile == TILE_MEDIA_PREV))
        drawPlayPauseGlyph(canvas, btnMediaPlay.centerX(), btnMediaPlay.centerY(), playing = state.mediaPlaying, alpha = alpha, pressed = (pressedTile == TILE_MEDIA_PLAY))
        drawSkipGlyph(canvas, btnMediaNext.centerX(), btnMediaNext.centerY(), next = true, alpha = alpha, pressed = (pressedTile == TILE_MEDIA_NEXT))
    }

    private fun drawVerticalPillSlider(
        canvas: Canvas,
        r: RectF,
        rad: Float,
        value: Float,
        isBrightness: Boolean,
        alpha: Int
    ) {
        val v = value.coerceIn(0f, 1f)
        val isActive = (activeSlider == (if (isBrightness) TILE_BRIGHTNESS else TILE_VOLUME))
        val scX = if (isActive) 1.035f else 1f
        val save = canvas.save()
        if (isActive) canvas.scale(scX, 1.015f, r.centerX(), r.centerY())

        // Скруглённая клип-маска капсулы слайдера
        clipPath.reset()
        clipPath.addRoundRect(r, rad, rad, Path.Direction.CW)
        canvas.clipPath(clipPath)

        // Тёмная стеклянная подложка
        fillPaint.color = Color.argb((192 * alpha / 255f).toInt(), 30, 30, 34)
        canvas.drawRect(r, fillPaint)

        // Чисто белая заливка уровня снизу вверх (как в iOS 18)
        val fillTop = r.bottom - r.height() * v
        if (v > 0.005f) {
            fillPaint.color = Color.argb((248 * alpha / 255f).toInt(), 255, 255, 255)
            canvas.drawRect(r.left, fillTop, r.right, r.bottom, fillPaint)
        }

        // Иконка внизу слайдера: автоматически темнеет (#1C1C1E), когда белая полоса её накрывает!
        val iconCy = r.bottom - dp(24f)
        val iconCovered = (fillTop < iconCy + dp(6f))
        val iconCol = if (iconCovered) Color.parseColor("#1C1C1E") else Color.WHITE
        if (isBrightness) {
            drawSunGlyph(canvas, r.centerX(), iconCy, dp(9.5f), iconCol, alpha)
        } else {
            drawVolumeGlyph(canvas, r.centerX(), iconCy, dp(9.5f), v, iconCol, alpha)
        }

        canvas.restoreToCount(save)

        // Тонкий стеклянный контур
        rimPaint.color = Color.argb((40 * alpha / 255f).toInt(), 255, 255, 255)
        canvas.drawRoundRect(r, rad, rad, rimPaint)
    }

    // ── SF Symbols векторные глифы ───────────────────────────────────────────

    private fun drawAirplaneGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        val save = canvas.save()
        canvas.rotate(-45f, cx, cy)
        glyphPath.reset()
        glyphPath.moveTo(cx, cy - r * 0.95f)
        glyphPath.lineTo(cx + r * 0.18f, cy - r * 0.25f)
        glyphPath.lineTo(cx + r * 0.92f, cy + r * 0.12f)
        glyphPath.lineTo(cx + r * 0.92f, cy + r * 0.34f)
        glyphPath.lineTo(cx + r * 0.18f, cy + r * 0.15f)
        glyphPath.lineTo(cx + r * 0.16f, cy + r * 0.65f)
        glyphPath.lineTo(cx + r * 0.45f, cy + r * 0.85f)
        glyphPath.lineTo(cx + r * 0.45f, cy + r * 0.98f)
        glyphPath.lineTo(cx, cy + r * 0.84f)
        glyphPath.lineTo(cx - r * 0.45f, cy + r * 0.98f)
        glyphPath.lineTo(cx - r * 0.45f, cy + r * 0.85f)
        glyphPath.lineTo(cx - r * 0.16f, cy + r * 0.65f)
        glyphPath.lineTo(cx - r * 0.18f, cy + r * 0.15f)
        glyphPath.lineTo(cx - r * 0.92f, cy + r * 0.34f)
        glyphPath.lineTo(cx - r * 0.92f, cy + r * 0.12f)
        glyphPath.lineTo(cx - r * 0.18f, cy - r * 0.25f)
        glyphPath.close()
        canvas.drawPath(glyphPath, fillPaint)
        canvas.restoreToCount(save)
    }

    private fun drawAntennaGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.0f)
        canvas.drawLine(cx, cy - r * 0.25f, cx, cy + r * 0.85f, strokePaint)
        fillPaint.color = color
        fillPaint.alpha = alpha
        canvas.drawCircle(cx, cy - r * 0.25f, dp(2.3f), fillPaint)

        for (k in floatArrayOf(0.55f, 0.92f)) {
            val rad = r * k
            tmpRect.set(cx - rad, cy - r * 0.25f - rad, cx + rad, cy - r * 0.25f + rad)
            canvas.drawArc(tmpRect, -42f, 84f, false, strokePaint)
            canvas.drawArc(tmpRect, 138f, 84f, false, strokePaint)
        }
    }

    private fun drawWifiGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.1f)
        val baseCy = cy + r * 0.48f
        for (k in floatArrayOf(0.50f, 0.88f, 1.24f)) {
            val rad = r * k
            tmpRect.set(cx - rad, baseCy - rad, cx + rad, baseCy + rad)
            canvas.drawArc(tmpRect, -132f, 84f, false, strokePaint)
        }
        fillPaint.color = color
        fillPaint.alpha = alpha
        canvas.drawCircle(cx, baseCy, dp(2.2f), fillPaint)
    }

    private fun drawBtGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.0f)
        val dx = r * 0.44f
        val dy = r * 0.78f
        canvas.drawLine(cx, cy - dy, cx, cy + dy, strokePaint)
        canvas.drawLine(cx, cy - dy, cx + dx, cy - dy * 0.44f, strokePaint)
        canvas.drawLine(cx + dx, cy - dy * 0.44f, cx - dx, cy + dy * 0.44f, strokePaint)
        canvas.drawLine(cx, cy + dy, cx + dx, cy + dy * 0.44f, strokePaint)
        canvas.drawLine(cx + dx, cy + dy * 0.44f, cx - dx, cy - dy * 0.44f, strokePaint)
    }

    private fun drawRotationLockGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.1f)
        tmpRect.set(cx - r * 0.88f, cy - r * 0.88f, cx + r * 0.88f, cy + r * 0.88f)
        canvas.drawArc(tmpRect, -45f, 295f, false, strokePaint)
        // Замок внутри
        fillPaint.color = color
        fillPaint.alpha = alpha
        tmpRect.set(cx - r * 0.34f, cy - r * 0.04f, cx + r * 0.34f, cy + r * 0.48f)
        canvas.drawRoundRect(tmpRect, dp(2f), dp(2f), fillPaint)
        tmpRect.set(cx - r * 0.22f, cy - r * 0.42f, cx + r * 0.22f, cy + r * 0.05f)
        canvas.drawArc(tmpRect, 180f, 180f, false, strokePaint)
    }

    private fun drawMoonGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        glyphPath.reset()
        glyphPath.moveTo(cx + r * 0.15f, cy - r * 0.88f)
        glyphPath.cubicTo(cx - r * 0.85f, cy - r * 0.72f, cx - r * 0.92f, cy + r * 0.72f, cx + r * 0.20f, cy + r * 0.88f)
        glyphPath.cubicTo(cx + r * 0.62f, cy + r * 0.84f, cx + r * 0.88f, cy + r * 0.48f, cx + r * 0.88f, cy + r * 0.26f)
        glyphPath.cubicTo(cx + r * 0.24f, cy + r * 0.45f, cx - r * 0.22f, cy - r * 0.18f, cx + r * 0.15f, cy - r * 0.88f)
        glyphPath.close()
        canvas.drawPath(glyphPath, fillPaint)
    }

    private fun drawBellGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, slashed: Boolean, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        glyphPath.reset()
        glyphPath.moveTo(cx, cy - r * 0.95f)
        glyphPath.cubicTo(cx - r * 0.72f, cy - r * 0.90f, cx - r * 0.74f, cy - r * 0.10f, cx - r * 0.95f, cy + r * 0.50f)
        glyphPath.lineTo(cx + r * 0.95f, cy + r * 0.50f)
        glyphPath.cubicTo(cx + r * 0.74f, cy - r * 0.10f, cx + r * 0.72f, cy - r * 0.90f, cx, cy - r * 0.95f)
        glyphPath.close()
        canvas.drawPath(glyphPath, fillPaint)
        canvas.drawCircle(cx, cy + r * 0.72f, r * 0.26f, fillPaint)
        if (slashed) {
            strokePaint.color = color
            strokePaint.alpha = alpha
            strokePaint.strokeWidth = dp(1.9f)
            canvas.drawLine(cx - r * 1.0f, cy - r * 0.88f, cx + r * 1.0f, cy + r * 0.88f, strokePaint)
        }
    }

    private fun drawSunGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        canvas.drawCircle(cx, cy, r * 0.46f, fillPaint)
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(1.8f)
        for (i in 0 until 8) {
            val ang = i * (Math.PI / 4.0)
            val c = cos(ang).toFloat()
            val s = sin(ang).toFloat()
            canvas.drawLine(cx + c * r * 0.72f, cy + s * r * 0.72f, cx + c * r * 1.02f, cy + s * r * 1.02f, strokePaint)
        }
    }

    private fun drawVolumeGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, level: Float, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        val sx = cx - r * 0.26f
        glyphPath.reset()
        glyphPath.moveTo(sx - r * 0.52f, cy - r * 0.28f)
        glyphPath.lineTo(sx - r * 0.15f, cy - r * 0.28f)
        glyphPath.lineTo(sx + r * 0.25f, cy - r * 0.65f)
        glyphPath.lineTo(sx + r * 0.25f, cy + r * 0.65f)
        glyphPath.lineTo(sx - r * 0.15f, cy + r * 0.28f)
        glyphPath.lineTo(sx - r * 0.52f, cy + r * 0.28f)
        glyphPath.close()
        canvas.drawPath(glyphPath, fillPaint)

        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(1.7f)
        if (level <= 0.02f) {
            canvas.drawLine(sx + r * 0.48f, cy - r * 0.26f, sx + r * 0.96f, cy + r * 0.26f, strokePaint)
            canvas.drawLine(sx + r * 0.96f, cy - r * 0.26f, sx + r * 0.48f, cy + r * 0.26f, strokePaint)
        } else {
            val waves = when {
                level > 0.66f -> 3
                level > 0.30f -> 2
                else -> 1
            }
            for (wIdx in 1..waves) {
                val wr = r * (0.28f + wIdx * 0.26f)
                tmpRect.set(sx + r * 0.10f - wr, cy - wr, sx + r * 0.10f + wr, cy + wr)
                canvas.drawArc(tmpRect, -42f, 84f, false, strokePaint)
            }
        }
    }

    private fun drawFlashlightGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        glyphPath.reset()
        glyphPath.moveTo(cx - r * 0.44f, cy - r * 0.86f)
        glyphPath.lineTo(cx + r * 0.44f, cy - r * 0.86f)
        glyphPath.lineTo(cx + r * 0.24f, cy - r * 0.18f)
        glyphPath.lineTo(cx + r * 0.24f, cy + r * 0.88f)
        glyphPath.lineTo(cx - r * 0.24f, cy + r * 0.88f)
        glyphPath.lineTo(cx - r * 0.24f, cy - r * 0.18f)
        glyphPath.close()
        canvas.drawPath(glyphPath, fillPaint)
    }

    private fun drawClockGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.0f)
        canvas.drawCircle(cx, cy + r * 0.08f, r * 0.78f, strokePaint)
        canvas.drawLine(cx - r * 0.28f, cy - r * 0.90f, cx + r * 0.28f, cy - r * 0.90f, strokePaint)
        canvas.drawLine(cx, cy + r * 0.08f, cx, cy - r * 0.36f, strokePaint)
        canvas.drawLine(cx, cy + r * 0.08f, cx + r * 0.34f, cy + r * 0.24f, strokePaint)
    }

    private fun drawCalculatorGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(1.9f)
        tmpRect.set(cx - r * 0.72f, cy - r * 0.88f, cx + r * 0.72f, cy + r * 0.88f)
        canvas.drawRoundRect(tmpRect, dp(4f), dp(4f), strokePaint)
        fillPaint.color = color
        fillPaint.alpha = alpha
        tmpRect.set(cx - r * 0.44f, cy - r * 0.58f, cx + r * 0.44f, cy - r * 0.26f)
        canvas.drawRoundRect(tmpRect, dp(2f), dp(2f), fillPaint)
        for (ry in floatArrayOf(0.12f, 0.50f)) {
            for (rx in floatArrayOf(-0.34f, 0f, 0.34f)) {
                canvas.drawCircle(cx + r * rx, cy + r * ry, dp(1.7f), fillPaint)
            }
        }
    }

    private fun drawCameraGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.0f)
        tmpRect.set(cx - r * 0.88f, cy - r * 0.54f, cx + r * 0.88f, cy + r * 0.66f)
        canvas.drawRoundRect(tmpRect, dp(5f), dp(5f), strokePaint)
        canvas.drawCircle(cx, cy + r * 0.08f, r * 0.34f, strokePaint)
        fillPaint.color = color
        fillPaint.alpha = alpha
        tmpRect.set(cx - r * 0.32f, cy - r * 0.82f, cx + r * 0.32f, cy - r * 0.54f)
        canvas.drawRoundRect(tmpRect, dp(2f), dp(2f), fillPaint)
    }

    private fun drawGearGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(1.9f)
        canvas.drawCircle(cx, cy, r * 0.62f, strokePaint)
        for (i in 0 until 6) {
            val ang = i * (Math.PI / 3.0)
            val c = cos(ang).toFloat()
            val s = sin(ang).toFloat()
            canvas.drawLine(cx + c * r * 0.72f, cy + s * r * 0.72f, cx + c * r * 1.05f, cy + s * r * 1.05f, strokePaint)
        }
    }

    private fun drawNoteGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.1f)
        canvas.drawLine(cx - r * 0.25f, cy + r * 0.45f, cx - r * 0.25f, cy - r * 0.65f, strokePaint)
        canvas.drawLine(cx + r * 0.55f, cy + r * 0.32f, cx + r * 0.55f, cy - r * 0.78f, strokePaint)
        canvas.drawLine(cx - r * 0.25f, cy - r * 0.65f, cx + r * 0.55f, cy - r * 0.78f, strokePaint)
        fillPaint.color = color
        fillPaint.alpha = alpha
        canvas.drawCircle(cx - r * 0.44f, cy + r * 0.48f, r * 0.28f, fillPaint)
        canvas.drawCircle(cx + r * 0.36f, cy + r * 0.35f, r * 0.28f, fillPaint)
    }

    private fun drawMiniBattery(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, pct: Int, charging: Boolean, alpha: Int) {
        val nubW = dp(2f)
        val bodyW = w - nubW - dp(1.2f)
        strokePaint.color = Color.argb((170 * alpha / 255f).toInt(), 255, 255, 255)
        strokePaint.strokeWidth = dp(1.2f)
        tmpRect.set(x, y, x + bodyW, y + h)
        canvas.drawRoundRect(tmpRect, h * 0.28f, h * 0.28f, strokePaint)
        fillPaint.color = Color.argb((170 * alpha / 255f).toInt(), 255, 255, 255)
        tmpRect.set(x + bodyW + dp(1f), y + h * 0.30f, x + w, y + h * 0.70f)
        canvas.drawRoundRect(tmpRect, dp(1f), dp(1f), fillPaint)
        val inset = dp(1.8f)
        val innerW = (bodyW - inset * 2f).coerceAtLeast(1f)
        val fillW = (innerW * (pct.coerceIn(5, 100) / 100f)).coerceAtLeast(dp(2f))
        fillPaint.color = if (charging) ColorOSAssets.COLOR_SUPERVOOC else if (pct <= 20) ColorOSAssets.COLOR_CALL_RED else Color.WHITE
        fillPaint.alpha = alpha
        tmpRect.set(x + inset, y + inset, x + inset + fillW, y + h - inset)
        canvas.drawRoundRect(tmpRect, dp(1.5f), dp(1.5f), fillPaint)
    }

    private fun drawPlayPauseGlyph(canvas: Canvas, cx: Float, cy: Float, playing: Boolean, alpha: Int, pressed: Boolean) {
        val sc = if (pressed) 0.85f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1
        if (playing) {
            fillPaint.color = Color.WHITE
            fillPaint.alpha = alpha
            val bw = dp(4.5f)
            val bh = dp(16.5f)
            val gap = dp(3.8f)
            tmpRect.set(cx - gap * 0.5f - bw, cy - bh * 0.5f, cx - gap * 0.5f, cy + bh * 0.5f)
            canvas.drawRoundRect(tmpRect, dp(1.8f), dp(1.8f), fillPaint)
            tmpRect.set(cx + gap * 0.5f, cy - bh * 0.5f, cx + gap * 0.5f + bw, cy + bh * 0.5f)
            canvas.drawRoundRect(tmpRect, dp(1.8f), dp(1.8f), fillPaint)
        } else {
            sfGlyphPaint.color = Color.WHITE
            sfGlyphPaint.alpha = alpha
            val rx = dp(8f)
            val ry = dp(9.5f)
            glyphPath.reset()
            glyphPath.moveTo(cx - rx * 0.65f, cy - ry)
            glyphPath.lineTo(cx + rx * 1.1f, cy)
            glyphPath.lineTo(cx - rx * 0.65f, cy + ry)
            glyphPath.close()
            canvas.drawPath(glyphPath, sfGlyphPaint)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    private fun drawSkipGlyph(canvas: Canvas, cx: Float, cy: Float, next: Boolean, alpha: Int, pressed: Boolean) {
        val sc = if (pressed) 0.85f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1
        sfGlyphPaint.color = Color.WHITE
        sfGlyphPaint.alpha = alpha
        val dir = if (next) 1f else -1f
        val triW = dp(8.5f)
        val triH = dp(6.5f)
        val shift = dp(3.8f)

        val x1 = cx - shift * dir
        glyphPath.reset()
        glyphPath.moveTo(x1 - triW * 0.5f * dir, cy - triH)
        glyphPath.lineTo(x1 + triW * 0.65f * dir, cy)
        glyphPath.lineTo(x1 - triW * 0.5f * dir, cy + triH)
        glyphPath.close()
        canvas.drawPath(glyphPath, sfGlyphPaint)

        val x2 = cx + shift * dir
        glyphPath.reset()
        glyphPath.moveTo(x2 - triW * 0.5f * dir, cy - triH)
        glyphPath.lineTo(x2 + triW * 0.65f * dir, cy)
        glyphPath.lineTo(x2 - triW * 0.5f * dir, cy + triH)
        glyphPath.close()
        canvas.drawPath(glyphPath, sfGlyphPaint)
        if (save != -1) canvas.restoreToCount(save)
    }

    private fun hitTestTile(x: Float, y: Float): Int = when {
        btnAirplane.contains(x, y) -> TILE_AIRPLANE
        btnMobile.contains(x, y) -> TILE_MOBILE
        btnWifi.contains(x, y) -> TILE_WIFI
        btnBt.contains(x, y) -> TILE_BT
        btnMediaPrev.contains(x, y) -> TILE_MEDIA_PREV
        btnMediaPlay.contains(x, y) -> TILE_MEDIA_PLAY
        btnMediaNext.contains(x, y) -> TILE_MEDIA_NEXT
        cardMedia.contains(x, y) -> TILE_MEDIA_CARD
        btnRotation.contains(x, y) -> TILE_ROTATION
        btnDnd.contains(x, y) -> TILE_DND
        btnRinger.contains(x, y) -> TILE_RINGER
        sliderBright.contains(x, y) -> TILE_BRIGHTNESS
        sliderVol.contains(x, y) -> TILE_VOLUME
        btnTorch.contains(x, y) -> TILE_TORCH
        btnTimer.contains(x, y) -> TILE_TIMER
        btnCalc.contains(x, y) -> TILE_CALC
        btnCamera.contains(x, y) -> TILE_CAMERA
        btnSettings.contains(x, y) -> TILE_SETTINGS
        else -> 0
    }

    private fun updateSliderFromY(tile: Int, y: Float) {
        val r = if (tile == TILE_BRIGHTNESS) sliderBright else sliderVol
        val frac = ((r.bottom - y) / r.height().coerceAtLeast(1f)).coerceIn(0f, 1f)
        if ((frac <= 0.01f || frac >= 0.99f) && !sliderEdgeHapticFired) {
            sliderEdgeHapticFired = true
            taptic.tap()
        } else if (frac in 0.05f..0.95f) {
            sliderEdgeHapticFired = false
        }
        if (tile == TILE_BRIGHTNESS) {
            state = state.copy(brightness = frac)
            onBrightnessChanged?.invoke(frac)
        } else {
            state = state.copy(volume = frac)
            onVolumeChanged?.invoke(frac)
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return try {
            onTouchEventInternal(event)
        } catch (err: Throwable) {
            Log.e(TAG, "ControlCenter onTouchEvent safely caught", err)
            true
        }
    }

    private fun onTouchEventInternal(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                dismissingSwipe = false
                activeSlider = 0
                sliderEdgeHapticFired = false
                pressedTile = hitTestTile(x, y)
                if (pressedTile == TILE_BRIGHTNESS || pressedTile == TILE_VOLUME) {
                    activeSlider = pressedTile
                    taptic.tap()
                    updateSliderFromY(activeSlider, y)
                } else if (pressedTile != 0) {
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeSlider != 0) {
                    updateSliderFromY(activeSlider, y)
                    return true
                }
                val dy = y - downY
                val dx = x - downX
                if (abs(dy) > touchSlop || abs(dx) > touchSlop) {
                    if (pressedTile != 0) {
                        pressedTile = 0
                        invalidate()
                    }
                    if (dy < -touchSlop && abs(dy) > abs(dx)) {
                        dismissingSwipe = true
                        spDismissY.target = (dy * 0.65f).coerceIn(-dp(180f), 0f)
                        val p = (1f + dy / dp(240f)).coerceIn(0.25f, 1f)
                        spOpen.target = p
                        driver.wake()
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressedTile = 0
                activeSlider = 0
                dismissingSwipe = false
                spDismissY.target = 0f
                if (openTarget) spOpen.target = 1f
                driver.wake()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (activeSlider != 0) {
                    activeSlider = 0
                    pressedTile = 0
                    invalidate()
                    return true
                }
                val dy = y - downY
                val dx = x - downX
                val hit = pressedTile
                pressedTile = 0
                invalidate()

                if (dismissingSwipe) {
                    dismissingSwipe = false
                    if (dy < -dp(64f)) {
                        close()
                    } else {
                        spDismissY.target = 0f
                        spOpen.target = 1f
                        driver.wake()
                    }
                    return true
                }

                if (abs(dx) <= touchSlop && abs(dy) <= touchSlop) {
                    if (hit == 0 && !cardConn.contains(x, y)) {
                        close()
                        return true
                    }
                    dispatchTileClick(hit)
                }
                return true
            }
        }
        return true
    }

    private fun dispatchTileClick(tile: Int) {
        if (tile == 0) return
        taptic.impact()
        when (tile) {
            TILE_AIRPLANE -> onToggleAirplane?.invoke()
            TILE_MOBILE -> onToggleMobileData?.invoke()
            TILE_WIFI -> onToggleWifi?.invoke()
            TILE_BT -> onToggleBluetooth?.invoke()
            TILE_MEDIA_PREV -> onMediaPrev?.invoke()
            TILE_MEDIA_PLAY -> onMediaPlayPause?.invoke()
            TILE_MEDIA_NEXT -> onMediaNext?.invoke()
            TILE_MEDIA_CARD -> {
                onOpenMediaApp?.invoke()
                close()
            }
            TILE_ROTATION -> onToggleRotationLock?.invoke()
            TILE_DND -> onToggleDnd?.invoke()
            TILE_RINGER -> onToggleRinger?.invoke()
            TILE_TORCH -> onToggleTorch?.invoke()
            TILE_TIMER -> {
                onOpenTimer?.invoke()
                close()
            }
            TILE_CALC -> {
                onOpenCalculator?.invoke()
                close()
            }
            TILE_CAMERA -> {
                onOpenCamera?.invoke()
                close()
            }
            TILE_SETTINGS -> {
                onOpenSettings?.invoke()
                close()
            }
        }
    }
}
