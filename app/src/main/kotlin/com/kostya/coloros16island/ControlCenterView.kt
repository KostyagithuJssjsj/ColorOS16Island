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
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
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
 * 1:1 порт оригинального iOS 18 Control Center (дамп 24C69 / iPhone15,2):
 *  - Пропорции сетки 14:4:32 и радиусы (cornerRadius = tileSz/2 — круглые 1x1, капсульные 2x1/1x2,
 *    концентрические squircle 2x2) напрямую из ControlCenter-PressToExpand~iphone.ca/main.caml.
 *  - Материалы platter plusD (0 0 0, opacity 0.4) + slider fill plusL (1 1 1, opacity 0.68)
 *    поверх живого системного размытия Android 12+ (blurBehindRadius).
 *  - Группа Connectivity 2x2 с 3 крупными кругами + 2x2 мини-кластером и пружинным раскрытием
 *    детальной панели связей (как в iOS 18).
 *  - Живые нативные Apple CoreAnimation (.ca/main.caml) модули:
 *    StyleMode.ca (Dark Mode), BrightnessGlyph.ca (Sun), VolumeGlyph.ca (Speaker),
 *    SpatialAudio.ca, Flashlight-Leading-D83.ca, Ringer-Leading-D83.ca, lpm-asset-v1.ca, AirPlay-D73.ca.
 */
class ControlCenterView(context: Context) : View(context) {

    companion object {
        private const val TAG = "FluidCloud16"

        // Точные цвета Apple iOS 18 из ControlCenter-PressToExpand~iphone.ca/main.caml
        private const val APPLE_BLUE = 0xFF0A84FF.toInt()   // 0.03922 0.5176 1
        private const val APPLE_GREEN = 0xFF30D158.toInt()  // 0.1882 0.8196 0.3451
        private const val APPLE_ORANGE = 0xFFFF9F0A.toInt() // Airplane / Timer
        private const val APPLE_INDIGO = 0xFF5E5CE6.toInt() // Focus / DND
        private const val APPLE_RED = 0xFFFF3B30.toInt()    // Rotation Lock / Silent
        private const val APPLE_YELLOW = 0xFFFFCC00.toInt() // 1 0.8 0 (Brightness / LPM)
        private const val APPLE_CYAN = 0xFF55BEF0.toInt()   // 0.3333 0.7451 0.9412 (Volume)

        private const val TILE_AIRPLANE = 1
        private const val TILE_MOBILE = 2
        private const val TILE_WIFI = 3
        private const val TILE_CONN_CLUSTER = 4
        private const val TILE_MEDIA_CARD = 5
        private const val TILE_MEDIA_PREV = 6
        private const val TILE_MEDIA_PLAY = 7
        private const val TILE_MEDIA_NEXT = 8
        private const val TILE_MEDIA_AIRPLAY = 9
        private const val TILE_ROTATION = 10
        private const val TILE_DARK_MODE = 11
        private const val TILE_DND = 12
        private const val TILE_BRIGHTNESS = 13
        private const val TILE_VOLUME = 14
        private const val TILE_TORCH = 15
        private const val TILE_RINGER = 16
        private const val TILE_LPM = 17
        private const val TILE_SPATIAL = 18
        private const val TILE_TIMER = 19
        private const val TILE_CALC = 20
        private const val TILE_CAMERA = 21
        private const val TILE_CAST = 22
        private const val TILE_ADD_SETTINGS = 23
        private const val TILE_POWER = 24

        // Кнопки внутри раскрытой панели Connectivity (iOS 18)
        private const val EXP_AIRPLANE = 101
        private const val EXP_MOBILE = 102
        private const val EXP_WIFI = 103
        private const val EXP_BT = 104
        private const val EXP_HOTSPOT = 105
        private const val EXP_NET_SETTINGS = 106
    }

    var onBlurProgressChanged: ((Float) -> Unit)? = null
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

    private val density: Float get() = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(22f)
    private val taptic = TapticEngine(context)

    private var state = ControlCenterState()
    private var openTarget = false
    private var interactiveDragging = false
    private var connExpanded = false
    private var lastBlurSent = -1f

    // Пружины Apple Control Center (открытие, свайп вверх, раскрытие Connectivity 2x2)
    private val spOpen = SpringFloat(0f, 340f, 0.80f, epsilon = 0.003f)
    private val spDismissY = SpringFloat(0f, 420f, 0.84f, epsilon = 0.5f)
    private val spConnExpand = SpringFloat(0f, 380f, 0.82f, epsilon = 0.004f)
    private val spBrightOver = SpringFloat(0f, 480f, 0.78f, epsilon = 0.002f)
    private val spVolOver = SpringFloat(0f, 480f, 0.78f, epsilon = 0.002f)
    private val driver = SpringDriver(::onDriverTick)

    // Живые Apple CoreAnimation (.ca/main.caml) модули Control Center
    private var camlInitialized = false
    private var styleModeCaml: AppleCamlEngine.CamlInstance? = null
    private var brightnessCaml: AppleCamlEngine.CamlInstance? = null
    private var volumeCaml: AppleCamlEngine.CamlInstance? = null
    private var spatialAudioCaml: AppleCamlEngine.CamlInstance? = null
    private var flashlightCaml: AppleCamlEngine.CamlInstance? = null
    private var ringerCaml: AppleCamlEngine.CamlInstance? = null
    private var lpmCaml: AppleCamlEngine.CamlInstance? = null
    private var airplayCaml: AppleCamlEngine.CamlInstance? = null
    private var orientationLockCaml: AppleCamlEngine.CamlInstance? = null
    private var timerCaml: AppleCamlEngine.CamlInstance? = null
    private var replayKitCaml: AppleCamlEngine.CamlInstance? = null
    private val sliderDarkTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        colorFilter = PorterDuffColorFilter(Color.rgb(82, 82, 88), PorterDuff.Mode.SRC_IN)
    }

    // Геометрия сетки Control Center (0 аллокаций в onDraw)
    private val btnTopAdd = RectF()
    private val btnTopPower = RectF()
    private val cardConn = RectF()
    private val cardMedia = RectF()
    private val btnAirplane = RectF()
    private val btnMobile = RectF()
    private val btnWifi = RectF()
    private val btnConnCluster = RectF()
    private val miniHotspot = RectF()
    private val miniBt = RectF()
    private val miniAirDrop = RectF()
    private val miniVpn = RectF()

    private val btnMediaAirplay = RectF()
    private val btnMediaPrev = RectF()
    private val btnMediaPlay = RectF()
    private val btnMediaNext = RectF()

    private val btnRotation = RectF()
    private val btnDarkMode = RectF()
    private val btnDnd = RectF()
    private val sliderBright = RectF()
    private val sliderVol = RectF()

    private val btnTorch = RectF()
    private val btnRinger = RectF()
    private val btnLpm = RectF()
    private val btnSpatial = RectF()

    private val btnTimer = RectF()
    private val btnCalc = RectF()
    private val btnCamera = RectF()
    private val btnCast = RectF()

    // Геометрия раскрытой панели Connectivity (iOS 18)
    private val cardConnExpanded = RectF()
    private val expBtnAirplane = RectF()
    private val expBtnMobile = RectF()
    private val expBtnWifi = RectF()
    private val expBtnBt = RectF()
    private val expBtnHotspot = RectF()
    private val expBtnNetSettings = RectF()

    private val contentBounds = RectF()
    private val tmpRect = RectF()
    private val camlRect = RectF()
    private val clipPath = Path()
    private val squirclePath = Path()
    private val glyphPath = Path()

    // Кэш обложки Now Playing
    private var artBmpCached: Bitmap? = null
    private var artShaderCached: BitmapShader? = null
    private val artMatrix = Matrix()
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // Кисти iOS 18 Platter (plusD 0.4 + specular hairline)
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.15f
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val sfGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        pathEffect = CornerPathEffect(dp(2.2f))
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorOSAssets.COLOR_TEXT_SECONDARY }

    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    // Состояние касаний
    private var downX = 0f
    private var downY = 0f
    private var pressedTile = 0
    private var activeSlider = 0
    private var sliderEdgeHapticFired = false
    private var dismissingSwipe = false

    private fun ensureCamlInstances() {
        if (camlInitialized) return
        camlInitialized = true
        styleModeCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_STYLE_MODE, context)
        brightnessCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_BRIGHTNESS, context)
            ?: ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_BRIGHTNESS_GLYPH, context)
        volumeCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_VOLUME_GLYPH, context)
        spatialAudioCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_SPATIAL_AUDIO, context)
        orientationLockCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_ORIENTATION_LOCK, context)
        flashlightCaml = ColorOSAssets.createCamlInstance(ColorOSAssets.CA_FLASHLIGHT_LEADING, context)
        ringerCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_MUTE, context)
            ?: ColorOSAssets.createCamlInstance(ColorOSAssets.CA_RINGER_LEADING_D83, context)
        lpmCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_LOW_POWER, context)
            ?: ColorOSAssets.createCamlInstance(ColorOSAssets.CA_LPM, context)
        timerCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_TIMER, context)
        replayKitCaml = ColorOSAssets.createControlCenterCamlInstance(ColorOSAssets.CA_CC_REPLAYKIT_RECORDING, context)
        airplayCaml = ColorOSAssets.createCamlInstance(ColorOSAssets.CA_AIRPLAY, context)
        syncAllCamlStates(animated = false)
    }

    private fun syncAllCamlStates(animated: Boolean) {
        if (!camlInitialized) return
        val wantDarkState = if (state.darkModeOn) "dark" else "light"
        if (styleModeCaml?.currentState != wantDarkState) {
            styleModeCaml?.setState(wantDarkState, animated)
        }

        val wantFlashState = if (state.torchOn) "ON" else "OFF"
        if (flashlightCaml?.currentState != wantFlashState) {
            flashlightCaml?.setState(wantFlashState, animated)
        }

        val wantRingerState = if (state.ringerMode == 0) "silent" else "ringer"
        if (ringerCaml?.currentState != wantRingerState) {
            ringerCaml?.setState(wantRingerState, animated)
        }

        val wantLpmState = if (state.lowPowerOn) "enabled" else ""
        if (lpmCaml?.currentState != wantLpmState) {
            lpmCaml?.setState(wantLpmState, animated)
        }

        val wantRotState = if (state.rotationLocked) "locked" else "unlocked"
        if (orientationLockCaml?.currentState != wantRotState) {
            orientationLockCaml?.setState(wantRotState, animated)
        }

        val wantSpatialState = if (state.mediaPlaying) "animating" else "on"
        if (spatialAudioCaml?.currentState != wantSpatialState) {
            spatialAudioCaml?.setState(wantSpatialState, animated)
        }

        if (airplayCaml?.currentState != "breathe") {
            airplayCaml?.setState("breathe", animated = false)
        }

        val bState = brightnessStateFor(state.brightness)
        if (brightnessCaml?.currentState != bState) {
            brightnessCaml?.setState(bState, animated)
        }

        if (replayKitCaml?.currentState != "disabled") {
            replayKitCaml?.setState("disabled", animated = false)
        }
        val vState = if (state.volume > 0.16f) "dark" else "light"
        if (volumeCaml?.currentState != vState) {
            volumeCaml?.setState(vState, animated = false)
        }
    }

    private fun brightnessStateFor(v: Float): String = when {
        v < 0.25f -> "min"
        v < 0.62f -> "mid"
        v < 0.96f -> "full"
        else -> "max"
    }

    fun updateState(next: ControlCenterState) {
        val prev = state
        state = next
        if (camlInitialized) {
            val anim = visibility == View.VISIBLE && spOpen.value > 0.25f &&
                (prev.darkModeOn != next.darkModeOn ||
                    prev.torchOn != next.torchOn ||
                    prev.ringerMode != next.ringerMode ||
                    prev.lowPowerOn != next.lowPowerOn ||
                    prev.mediaPlaying != next.mediaPlaying)
            syncAllCamlStates(animated = anim)
            if (anim) driver.wake()
        }
        if (visibility == View.VISIBLE) {
            invalidate()
        }
    }

    fun isOpenOrOpening(): Boolean = openTarget || spOpen.value > 0.02f

    fun startInteractivePull(progress: Float) {
        refreshFonts()
        ensureCamlInstances()
        interactiveDragging = true
        openTarget = true
        connExpanded = false
        spConnExpand.snapTo(0f)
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
        ensureCamlInstances()
        syncAllCamlStates(animated = false)
        interactiveDragging = false
        openTarget = true
        spDismissY.target = 0f
        spOpen.configure(330f, 0.78f)
        spOpen.target = 1f
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
        taptic.expand()
        driver.wake()
        invalidate()
    }

    fun close() {
        interactiveDragging = false
        connExpanded = false
        spConnExpand.target = 0f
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

    private fun setConnectivityExpanded(expand: Boolean) {
        if (connExpanded == expand) return
        connExpanded = expand
        spConnExpand.target = if (expand) 1f else 0f
        if (expand) taptic.expand() else taptic.collapse()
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
            var springsBusy = false
            springsBusy = spOpen.step(dt) or springsBusy
            springsBusy = spDismissY.step(dt) or springsBusy
            springsBusy = spConnExpand.step(dt) or springsBusy
            springsBusy = spBrightOver.step(dt) or springsBusy
            springsBusy = spVolOver.step(dt) or springsBusy

            // Завершаем закрытие независимо от бесконечных CAML-циклов (AirPlay/SpatialAudio)
            if (!springsBusy && !openTarget && !interactiveDragging && spOpen.value <= 0.01f) {
                spOpen.snapTo(0f)
                notifyBlur(0f)
                visibility = View.GONE
                onDismissed?.invoke()
                return false
            }

            // Шаг всех живых Apple CAML пакетов на 120 Гц только пока панель видима и не закрыта
            var camlBusy = false
            if (camlInitialized && visibility == View.VISIBLE && (openTarget || spOpen.value > 0.01f)) {
                camlBusy = (styleModeCaml?.step(dt) == true) or camlBusy
                camlBusy = (brightnessCaml?.step(dt) == true) or camlBusy
                camlBusy = (orientationLockCaml?.step(dt) == true) or camlBusy
                camlBusy = (flashlightCaml?.step(dt) == true) or camlBusy
                camlBusy = (ringerCaml?.step(dt) == true) or camlBusy
                camlBusy = (lpmCaml?.step(dt) == true) or camlBusy
                camlBusy = (timerCaml?.step(dt) == true) or camlBusy
                camlBusy = (replayKitCaml?.step(dt) == true) or camlBusy
                if (state.mediaPlaying) {
                    camlBusy = (spatialAudioCaml?.step(dt) == true) or camlBusy
                    camlBusy = (airplayCaml?.step(dt) == true) or camlBusy
                }
            }

            notifyBlur(spOpen.value)
            invalidate()
            springsBusy || camlBusy
        } catch (err: Throwable) {
            Log.e(TAG, "ControlCenter onDriverTick caught", err)
            false
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        driver.stop()
    }

    /**
     * Точная геометрия из Apple ControlCenter-PressToExpand~iphone.ca/main.caml:
     * 1x1 круг = 14 ед., промежуток = 4 ед., 2x2 группа = 32 ед., 4 колонки = 68 ед.
     * Все радиусы (cornerRadius) = 7 ед. = tileSz * 0.5f.
     */
    private fun layoutGrid(w: Float, h: Float) {
        val sidePad = dp(24f)
        val maxGridW = min(w - sidePad * 2f, dp(352f))
        val left = (w - maxGridW) * 0.5f

        // Точное соотношение 14 : 4 из Apple CAML (4*14 + 3*4 = 68)
        val unit = maxGridW / 68f
        val tileSz = unit * 14f
        val gap = unit * 4f
        val card2x2 = tileSz * 2f + gap // 32 * unit

        val topStart = max(dp(92f), h * 0.112f)

        // Верхняя панель iOS 18: "+" слева, статус по центру/справа, кнопка питания справа
        val topBtnSz = dp(34f)
        val topBtnY = topStart - dp(46f)
        btnTopAdd.set(left, topBtnY, left + topBtnSz, topBtnY + topBtnSz)
        btnTopPower.set(left + maxGridW - topBtnSz, topBtnY, left + maxGridW, topBtnY + topBtnSz)

        // Ряд 1: Connectivity 2x2 (слева) + Now Playing 2x2 (справа)
        cardConn.set(left, topStart, left + card2x2, topStart + card2x2)
        cardMedia.set(left + card2x2 + gap, topStart, left + maxGridW, topStart + card2x2)

        // Внутри Connectivity 2x2 — точные координаты из ControlCenter-PressToExpand~iphone.ca (32x32):
        // oval1 (9,9) dia=10 -> Airplane, oval2 (23,9) dia=10 -> Cellular, oval3 (9,23) dia=10 -> Wi-Fi
        // Bottom-right 2x2 mini-cluster (4x4 круги в (20,20), (26,20), (20,26), (26,26))
        val cu = card2x2 / 32f
        fun setCircle(dst: RectF, cxU: Float, cyU: Float, diaU: Float) {
            val cx = cardConn.left + cxU * cu
            val cy = cardConn.top + cyU * cu
            val r = diaU * 0.5f * cu
            dst.set(cx - r, cy - r, cx + r, cy + r)
        }
        setCircle(btnAirplane, 9f, 9f, 10.6f)
        setCircle(btnMobile, 23f, 9f, 10.6f)
        setCircle(btnWifi, 9f, 23f, 10.6f)
        setCircle(btnConnCluster, 23f, 23f, 11.8f)

        // 4 мини-круга внутри нижнего-правого кластера (точные позиции 20/26, 20/26)
        setCircle(miniHotspot, 20.1f, 20.1f, 4.3f)
        setCircle(miniBt, 25.9f, 20.1f, 4.3f)
        setCircle(miniAirDrop, 20.1f, 25.9f, 4.3f)
        setCircle(miniVpn, 25.9f, 25.9f, 4.3f)

        // Внутри Now Playing 2x2: AirPlay справа сверху + транспорт снизу
        val airSz = dp(28f)
        btnMediaAirplay.set(
            cardMedia.right - dp(12f) - airSz,
            cardMedia.top + dp(12f),
            cardMedia.right - dp(12f),
            cardMedia.top + dp(12f) + airSz
        )
        val mCtrlY = cardMedia.bottom - dp(28f)
        val mCx = cardMedia.centerX()
        val mStep = card2x2 * 0.28f
        val mHit = dp(22f)
        btnMediaPrev.set(mCx - mStep - mHit, mCtrlY - mHit, mCx - mStep + mHit, mCtrlY + mHit)
        btnMediaPlay.set(mCx - mHit, mCtrlY - mHit, mCx + mHit, mCtrlY + mHit)
        btnMediaNext.set(mCx + mStep - mHit, mCtrlY - mHit, mCx + mStep + mHit, mCtrlY + mHit)

        // Ряд 2 (точные позиции из Apple CAML):
        // Слева сверху: Rotation Lock (14x14 круг) + Dark Mode StyleMode.ca (14x14 круг)
        // Слева снизу: Focus / Не беспокоить (32x14 капсула)
        // Справа: Яркость (14x32 капсула) + Громкость (14x32 капсула)
        val row2Top = topStart + card2x2 + gap
        val row2H = card2x2
        btnRotation.set(left, row2Top, left + tileSz, row2Top + tileSz)
        btnDarkMode.set(left + tileSz + gap, row2Top, left + card2x2, row2Top + tileSz)
        btnDnd.set(left, row2Top + tileSz + gap, left + card2x2, row2Top + row2H)

        val col3Left = left + card2x2 + gap
        val col4Left = col3Left + tileSz + gap
        sliderBright.set(col3Left, row2Top, col3Left + tileSz, row2Top + row2H)
        sliderVol.set(col4Left, row2Top, left + maxGridW, row2Top + row2H)

        // Ряд 3: 4 круглые кнопки 1x1 на живых Apple CAML (Фонарик, Без звука, Энергосбережение, Spatial Audio)
        val row3Top = row2Top + row2H + gap
        btnTorch.set(left, row3Top, left + tileSz, row3Top + tileSz)
        btnRinger.set(left + tileSz + gap, row3Top, left + card2x2, row3Top + tileSz)
        btnLpm.set(col3Left, row3Top, col3Left + tileSz, row3Top + tileSz)
        btnSpatial.set(col4Left, row3Top, left + maxGridW, row3Top + tileSz)

        // Ряд 4: 4 круглые кнопки 1x1 из дампа ControlCenter/Bundles (Будильник/Таймер, Калькулятор, Камера, Повтор экрана)
        val row4Top = row3Top + tileSz + gap
        btnTimer.set(left, row4Top, left + tileSz, row4Top + tileSz)
        btnCalc.set(left + tileSz + gap, row4Top, left + card2x2, row4Top + tileSz)
        btnCamera.set(col3Left, row4Top, col3Left + tileSz, row4Top + tileSz)
        btnCast.set(col4Left, row4Top, left + maxGridW, row4Top + tileSz)

        // Раскрытая панель Connectivity (iOS 18) — 2 колонки × 3 ряда крупных кругов с подписями
        val expW = min(maxGridW, dp(328f))
        val expH = dp(356f)
        val expL = (w - expW) * 0.5f
        val expT = max(topStart + dp(20f), (h - expH) * 0.42f)
        cardConnExpanded.set(expL, expT, expL + expW, expT + expH)
        val eBtnDia = dp(60f)
        val eCol1X = expL + expW * 0.28f
        val eCol2X = expL + expW * 0.72f
        val eRow1Y = expT + dp(68f)
        val eRowStep = dp(104f)
        fun setExpCircle(dst: RectF, cx: Float, cy: Float) {
            val r = eBtnDia * 0.5f
            dst.set(cx - r, cy - r, cx + r, cy + r)
        }
        setExpCircle(expBtnAirplane, eCol1X, eRow1Y)
        setExpCircle(expBtnMobile, eCol2X, eRow1Y)
        setExpCircle(expBtnWifi, eCol1X, eRow1Y + eRowStep)
        setExpCircle(expBtnBt, eCol2X, eRow1Y + eRowStep)
        setExpCircle(expBtnHotspot, eCol1X, eRow1Y + eRowStep * 2f)
        setExpCircle(expBtnNetSettings, eCol2X, eRow1Y + eRowStep * 2f)

        contentBounds.set(left - dp(10f), topBtnY - dp(8f), left + maxGridW + dp(10f), row4Top + tileSz + dp(16f))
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

        ensureCamlInstances()
        layoutGrid(w, h)

        val tileSz = btnRotation.width()
        val platterRad = tileSz * 0.5f // Точно cornerRadius=7 из 14 в Apple CAML

        // 1. Полупрозрачный тёмный фон iOS 18 поверх нативного Android 12+ blurBehindRadius
        val expP = spConnExpand.value.coerceIn(0f, 1f)
        val scrimBase = 114f + expP * 48f
        scrimPaint.color = Color.argb((scrimBase * alphaF).toInt().coerceIn(0, 195), 10, 10, 16)
        canvas.drawRect(0f, 0f, w, h, scrimPaint)

        // 2. Пружинная анимация сетки Control Center
        val slideY = -(1f - alphaF) * dp(54f) + spDismissY.value
        val gridFade = (1f - expP * 0.85f).coerceIn(0f, 1f)
        val scale = (0.91f + 0.09f * alphaF) * (1f - expP * 0.06f)

        if (gridFade > 0.02f) {
            val save = canvas.save()
            canvas.translate(0f, slideY)
            canvas.scale(scale, scale, w * 0.5f, contentBounds.top + dp(40f))

            val a = (alphaF * gridFade * 255f).toInt().coerceIn(0, 255)

            // Верхняя строка iOS 18 ("+", статус-индикаторы, кнопка питания)
            drawHeaderBar(canvas, a)

            // ── Ряд 1: Connectivity 2x2 + Now Playing 2x2 ──
            drawConnectivityCard(canvas, cardConn, platterRad, a)
            drawMediaCard(canvas, cardMedia, platterRad, a)

            // ── Ряд 2: OrientationLock.ca + StyleMode.ca + Focus Pill + Sliders ──
            drawOrientationLockTile(canvas, btnRotation, a)

            drawStyleModeTile(canvas, btnDarkMode, a)

            drawFocusPill(canvas, btnDnd, platterRad, a)

            drawAppleSlider(canvas, sliderBright, platterRad, state.brightness, isBrightness = true, over = spBrightOver.value, alpha = a)
            drawAppleSlider(canvas, sliderVol, platterRad, state.volume, isBrightness = false, over = spVolOver.value, alpha = a)

            // ── Ряд 3: 4 круглые кнопки на реальных Apple .ca пакетах ──
            drawFlashlightTile(canvas, btnTorch, a)
            drawRingerTile(canvas, btnRinger, a)
            drawLpmTile(canvas, btnLpm, a)
            drawSpatialAudioTile(canvas, btnSpatial, a)

            // ── Ряд 4: 4 круглые кнопки из Apple ControlCenter/Bundles ──
            drawTimerTile(canvas, btnTimer, a)

            drawCircleTile(
                canvas, btnCalc,
                active = false, activeBg = Color.WHITE, activeIconCol = Color.WHITE,
                alpha = a, pressed = pressedTile == TILE_CALC
            ) { cx, cy, r, col -> drawCalculatorGlyph(canvas, cx, cy, r, col, a) }

            drawCircleTile(
                canvas, btnCamera,
                active = false, activeBg = Color.WHITE, activeIconCol = Color.WHITE,
                alpha = a, pressed = pressedTile == TILE_CAMERA
            ) { cx, cy, r, col -> drawCameraGlyph(canvas, cx, cy, r, col, a) }

            drawReplayKitTile(canvas, btnCast, a)

            // Правый вертикальный индикатор страниц iOS 18 Control Center
            drawRightPageRail(canvas, w, cardConn.top + dp(34f), a)

            canvas.restoreToCount(save)
        }

        // 3. Раскрытая панель Connectivity 2x2 (iOS 18 spring overlay)
        if (expP > 0.02f) {
            drawExpandedConnectivityOverlay(canvas, expP * alphaF)
        }

        // 4. Нижняя полоска-индикатор свайпа вверх (iOS Home Bar из ControlCenter-PressToExpand~iphone.ca)
        val indW = dp(134f)
        val indH = dp(5f)
        val indY = h - dp(16f)
        fillPaint.color = Color.argb((150f * alphaF).toInt().coerceIn(0, 255), 255, 255, 255)
        tmpRect.set((w - indW) * 0.5f, indY, (w + indW) * 0.5f, indY + indH)
        canvas.drawRoundRect(tmpRect, indH * 0.5f, indH * 0.5f, fillPaint)
    }

    // ── Верхняя панель iOS 18 Control Center ─────────────────────────────────

    private fun drawHeaderBar(canvas: Canvas, alpha: Int) {
        val cy = btnTopAdd.centerY()

        // Кнопка "+" слева (открывает настройки)
        val addSc = if (pressedTile == TILE_ADD_SETTINGS) 0.90f else 1f
        val s1 = if (addSc != 1f) canvas.save().also { canvas.scale(addSc, addSc, btnTopAdd.centerX(), cy) } else -1
        drawPlatterCircle(canvas, btnTopAdd.centerX(), cy, dp(16f), alpha, pressedTile == TILE_ADD_SETTINGS)
        strokePaint.color = Color.WHITE
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.0f)
        val pr = dp(6.2f)
        canvas.drawLine(btnTopAdd.centerX() - pr, cy, btnTopAdd.centerX() + pr, cy, strokePaint)
        canvas.drawLine(btnTopAdd.centerX(), cy - pr, btnTopAdd.centerX(), cy + pr, strokePaint)
        if (s1 != -1) canvas.restoreToCount(s1)

        // Время рядом с "+"
        titlePaint.color = Color.WHITE
        titlePaint.alpha = alpha
        titlePaint.textSize = dp(15f)
        titlePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(timeFmt.format(Date()), btnTopAdd.right + dp(12f), cy + dp(5.5f), titlePaint)

        // Заряд батареи слева от кнопки питания
        val batW = dp(24f)
        val batH = dp(11.5f)
        val batX = btnTopPower.left - dp(12f) - batW
        drawMiniBattery(canvas, batX, cy - batH * 0.5f, batW, batH, state.batteryPct, state.charging, alpha)

        subPaint.color = Color.argb((alpha * 0.88f).toInt(), 255, 255, 255)
        subPaint.textSize = dp(12.5f)
        subPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("${state.batteryPct}%", batX - dp(6f), cy + dp(4.5f), subPaint)
        subPaint.textAlign = Paint.Align.LEFT

        // Кнопка питания справа (как в iOS 18 Control Center)
        val pwrSc = if (pressedTile == TILE_POWER) 0.90f else 1f
        val s2 = if (pwrSc != 1f) canvas.save().also { canvas.scale(pwrSc, pwrSc, btnTopPower.centerX(), cy) } else -1
        drawPlatterCircle(canvas, btnTopPower.centerX(), cy, dp(16f), alpha, pressedTile == TILE_POWER)
        drawPowerGlyph(canvas, btnTopPower.centerX(), cy, dp(6.8f), Color.WHITE, alpha)
        if (s2 != -1) canvas.restoreToCount(s2)
    }

    // ── Apple iOS 18 Platter primitives (plusD 0.4 black + subtle rim) ───────

    private fun drawAppleSquirclePlatter(canvas: Canvas, r: RectF, rad: Float, alpha: Int, pressed: Boolean) {
        val sc = if (pressed) 0.965f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, r.centerX(), r.centerY()) } else -1
        TapasDeviceProfile.buildIosSquirclePath(squirclePath, r.left, r.top, r.right, r.bottom, rad)
        fillPaint.color = Color.argb(((if (pressed) 182 else 150) * alpha / 255f).toInt().coerceIn(0, 255), 18, 18, 24)
        canvas.drawPath(squirclePath, fillPaint)
        rimPaint.color = Color.argb((34 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawPath(squirclePath, rimPaint)
        if (save != -1) canvas.restoreToCount(save)
    }

    private fun drawPlatterCircle(canvas: Canvas, cx: Float, cy: Float, rad: Float, alpha: Int, pressed: Boolean) {
        fillPaint.color = Color.argb(((if (pressed) 185 else 150) * alpha / 255f).toInt().coerceIn(0, 255), 18, 18, 24)
        canvas.drawCircle(cx, cy, rad, fillPaint)
        rimPaint.color = Color.argb((34 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawCircle(cx, cy, rad, rimPaint)
    }

    // ── Connectivity 2x2 (1:1 из ControlCenter-PressToExpand~iphone.ca) ──────

    private fun drawConnectivityCard(canvas: Canvas, r: RectF, rad: Float, alpha: Int) {
        drawAppleSquirclePlatter(canvas, r, rad, alpha, pressed = false)

        // Top-Left (oval1): Airplane
        drawConnectivityCircle(canvas, btnAirplane, state.airplaneOn, APPLE_ORANGE, alpha, pressedTile == TILE_AIRPLANE) { cx, cy, gr, col ->
            drawAirplaneGlyph(canvas, cx, cy, gr, col, alpha)
        }
        // Top-Right (oval2): Cellular / Mobile Data (Apple green 0.1882 0.8196 0.3451)
        drawConnectivityCircle(canvas, btnMobile, state.mobileDataOn, APPLE_GREEN, alpha, pressedTile == TILE_MOBILE) { cx, cy, gr, col ->
            drawAntennaGlyph(canvas, cx, cy, gr, col, alpha)
        }
        // Bottom-Left (oval3): Wi-Fi (Apple blue 0.03922 0.5176 1)
        drawConnectivityCircle(canvas, btnWifi, state.wifiOn, APPLE_BLUE, alpha, pressedTile == TILE_WIFI) { cx, cy, gr, col ->
            drawWifiGlyph(canvas, cx, cy, gr, col, alpha)
        }

        // Bottom-Right: iOS 18 2x2 мини-кластер (oval4=green, oval5=blue, oval7/oval6=white 0.2)
        val cSc = if (pressedTile == TILE_CONN_CLUSTER) 0.90f else 1f
        val save = if (cSc != 1f) canvas.save().also { canvas.scale(cSc, cSc, btnConnCluster.centerX(), btnConnCluster.centerY()) } else -1

        drawMiniClusterDot(canvas, miniHotspot, state.hotspotOn, APPLE_GREEN, alpha) { cx, cy, gr ->
            drawHotspotMiniGlyph(canvas, cx, cy, gr, Color.WHITE, alpha)
        }
        drawMiniClusterDot(canvas, miniBt, state.bluetoothOn, APPLE_BLUE, alpha) { cx, cy, gr ->
            drawBtGlyph(canvas, cx, cy, gr * 0.92f, Color.WHITE, alpha)
        }
        drawMiniClusterDot(canvas, miniAirDrop, false, APPLE_BLUE, alpha) { cx, cy, gr ->
            drawAirDropMiniGlyph(canvas, cx, cy, gr, Color.WHITE, alpha)
        }
        drawMiniClusterDot(canvas, miniVpn, false, APPLE_BLUE, alpha) { cx, cy, gr ->
            drawDotsMiniGlyph(canvas, cx, cy, gr, Color.WHITE, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    private fun drawConnectivityCircle(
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
        val rad = min(r.width(), r.height()) * 0.5f * (if (pressed) 0.91f else 1f)
        if (active) {
            fillPaint.color = activeColor
            fillPaint.alpha = alpha
        } else {
            // Точно white opacity 0.2 из ControlCenter-PressToExpand~iphone.ca
            fillPaint.color = Color.argb((54 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        canvas.drawCircle(cx, cy, rad, fillPaint)
        drawGlyph(cx, cy, rad * 0.48f, Color.WHITE)
    }

    private fun drawMiniClusterDot(
        canvas: Canvas,
        r: RectF,
        active: Boolean,
        activeColor: Int,
        alpha: Int,
        drawMiniGlyph: (Float, Float, Float) -> Unit
    ) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        if (active) {
            fillPaint.color = activeColor
            fillPaint.alpha = alpha
        } else {
            fillPaint.color = Color.argb((54 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        canvas.drawCircle(cx, cy, rad, fillPaint)
        drawMiniGlyph(cx, cy, rad * 0.56f)
    }

    private fun drawExpandedConnectivityOverlay(canvas: Canvas, progress: Float) {
        val a = (progress * 255f).toInt().coerceIn(0, 255)
        val sc = 0.86f + 0.14f * progress
        val save = canvas.save()
        canvas.scale(sc, sc, cardConnExpanded.centerX(), cardConnExpanded.centerY())

        drawAppleSquirclePlatter(canvas, cardConnExpanded, dp(36f), a, pressed = false)

        drawExpandedConnItem(canvas, expBtnAirplane, "Авиарежим", if (state.airplaneOn) "Вкл." else "Выкл.", state.airplaneOn, APPLE_ORANGE, a, pressedTile == EXP_AIRPLANE) { cx, cy, r, col ->
            drawAirplaneGlyph(canvas, cx, cy, r, col, a)
        }
        drawExpandedConnItem(canvas, expBtnMobile, "Сотовая связь", if (state.mobileDataOn) "Вкл." else "Выкл.", state.mobileDataOn, APPLE_GREEN, a, pressedTile == EXP_MOBILE) { cx, cy, r, col ->
            drawAntennaGlyph(canvas, cx, cy, r, col, a)
        }
        drawExpandedConnItem(canvas, expBtnWifi, "Wi-Fi", if (state.wifiOn) "Вкл." else "Выкл.", state.wifiOn, APPLE_BLUE, a, pressedTile == EXP_WIFI) { cx, cy, r, col ->
            drawWifiGlyph(canvas, cx, cy, r, col, a)
        }
        drawExpandedConnItem(canvas, expBtnBt, "Bluetooth", if (state.bluetoothOn) "Вкл." else "Выкл.", state.bluetoothOn, APPLE_BLUE, a, pressedTile == EXP_BT) { cx, cy, r, col ->
            drawBtGlyph(canvas, cx, cy, r, col, a)
        }
        drawExpandedConnItem(canvas, expBtnHotspot, "Режим модема", if (state.hotspotOn) "Вкл." else "Выкл.", state.hotspotOn, APPLE_GREEN, a, pressedTile == EXP_HOTSPOT) { cx, cy, r, col ->
            drawHotspotMiniGlyph(canvas, cx, cy, r, col, a)
        }
        drawExpandedConnItem(canvas, expBtnNetSettings, "Настройки", "Сеть", false, APPLE_BLUE, a, pressedTile == EXP_NET_SETTINGS) { cx, cy, r, col ->
            drawGearGlyph(canvas, cx, cy, r, col, a)
        }

        canvas.restoreToCount(save)
    }

    private fun drawExpandedConnItem(
        canvas: Canvas,
        r: RectF,
        label: String,
        sub: String,
        active: Boolean,
        activeColor: Int,
        alpha: Int,
        pressed: Boolean,
        drawGlyph: (Float, Float, Float, Int) -> Unit
    ) {
        drawConnectivityCircle(canvas, r, active, activeColor, alpha, pressed, drawGlyph)
        titlePaint.color = Color.WHITE
        titlePaint.alpha = alpha
        titlePaint.textSize = dp(12.5f)
        titlePaint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, r.centerX(), r.bottom + dp(16f), titlePaint)
        subPaint.color = Color.argb((alpha * 0.72f).toInt(), 255, 255, 255)
        subPaint.textSize = dp(11f)
        subPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(sub, r.centerX(), r.bottom + dp(30f), subPaint)
        titlePaint.textAlign = Paint.Align.LEFT
        subPaint.textAlign = Paint.Align.LEFT
    }

    // ── Now Playing 2x2 с нативным Apple AirPlay-D73.ca ──────────────────────

    private fun drawMediaCard(canvas: Canvas, r: RectF, rad: Float, alpha: Int) {
        drawAppleSquirclePlatter(canvas, r, rad, alpha, pressed = (pressedTile == TILE_MEDIA_CARD))

        val pad = dp(14f)
        val artSz = dp(44f)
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
            fillPaint.color = Color.argb((44 * alpha / 255f).toInt(), 255, 255, 255)
            canvas.drawRoundRect(tmpRect, dp(10f), dp(10f), fillPaint)
            drawNoteGlyph(canvas, artL + artSz * 0.5f, artT + artSz * 0.5f, dp(9.5f), Color.WHITE, (alpha * 0.72f).toInt())
        }

        // Кнопка AirPlay справа сверху (оригинальный Apple AirPlay-D73.ca)
        val apCx = btnMediaAirplay.centerX()
        val apCy = btnMediaAirplay.centerY()
        fillPaint.color = Color.argb(((if (pressedTile == TILE_MEDIA_AIRPLAY) 95 else 46) * alpha / 255f).toInt(), 255, 255, 255)
        canvas.drawCircle(apCx, apCy, dp(14f), fillPaint)
        val apCaml = airplayCaml
        if (apCaml != null) {
            camlRect.set(apCx - dp(8.5f), apCy - dp(8.5f), apCx + dp(8.5f), apCy + dp(8.5f))
            apCaml.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawAirDropMiniGlyph(canvas, apCx, apCy, dp(7f), Color.WHITE, alpha)
        }

        // Трек и исполнитель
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

        subPaint.color = Color.argb((alpha * 0.68f).toInt(), 255, 255, 255)
        subPaint.textSize = dp(12.5f)
        val sShown = TextUtils.ellipsize(artistStr, subPaint, maxW, TextUtils.TruncateAt.END)
        canvas.drawText(sShown, 0, sShown.length, r.left + pad, textY + dp(17f), subPaint)

        // SF Symbols транспорт
        drawSkipGlyph(canvas, btnMediaPrev.centerX(), btnMediaPrev.centerY(), next = false, alpha = alpha, pressed = (pressedTile == TILE_MEDIA_PREV))
        drawPlayPauseGlyph(canvas, btnMediaPlay.centerX(), btnMediaPlay.centerY(), playing = state.mediaPlaying, alpha = alpha, pressed = (pressedTile == TILE_MEDIA_PLAY))
        drawSkipGlyph(canvas, btnMediaNext.centerX(), btnMediaNext.centerY(), next = true, alpha = alpha, pressed = (pressedTile == TILE_MEDIA_NEXT))
    }

    // ── Круглые 1x1 iOS 18 кнопки (cornerRadius = tileSz/2 из Apple CAML) ────

    private fun drawCircleTile(
        canvas: Canvas,
        r: RectF,
        active: Boolean,
        activeBg: Int,
        activeIconCol: Int,
        alpha: Int,
        pressed: Boolean,
        drawGlyph: (Float, Float, Float, Int) -> Unit
    ) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        if (active) {
            fillPaint.color = activeBg
            fillPaint.alpha = (alpha * 0.92f).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, rad, fillPaint)
        } else {
            drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)
        }
        val iconCol = if (active) activeIconCol else Color.WHITE
        drawGlyph(cx, cy, rad * 0.46f, iconCol)
        if (save != -1) canvas.restoreToCount(save)
    }

    /** Orientation Lock — 100% нативный Apple OrientationLockModule.bundle/OrientationLock.ca! */
    private fun drawOrientationLockTile(canvas: Canvas, r: RectF, alpha: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val pressed = (pressedTile == TILE_ROTATION)
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        if (state.rotationLocked) {
            fillPaint.color = Color.argb((235 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(cx, cy, rad, fillPaint)
        } else {
            drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)
        }

        val ol = orientationLockCaml
        if (ol != null) {
            val sz = rad * 0.96f
            camlRect.set(cx - sz, cy - sz, cx + sz, cy + sz)
            ol.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawRotationLockGlyph(canvas, cx, cy, rad * 0.44f, if (state.rotationLocked) APPLE_RED else Color.WHITE, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    /** Timer — 100% нативный Apple TimerModule.bundle/Timer.ca! */
    private fun drawTimerTile(canvas: Canvas, r: RectF, alpha: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val pressed = (pressedTile == TILE_TIMER)
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)

        val tm = timerCaml
        if (tm != null) {
            val sz = rad * 0.96f
            camlRect.set(cx - sz, cy - sz, cx + sz, cy + sz)
            tm.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawTimerGlyph(canvas, cx, cy, rad * 0.44f, Color.WHITE, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    /** Screen Recording / Mirroring — 100% нативный Apple ReplayKitModule.bundle/replaykit-recording-v3.ca! */
    private fun drawReplayKitTile(canvas: Canvas, r: RectF, alpha: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val pressed = (pressedTile == TILE_CAST)
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)

        val rk = replayKitCaml
        if (rk != null) {
            val sz = rad * 0.96f
            camlRect.set(cx - sz, cy - sz, cx + sz, cy + sz)
            rk.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawScreenMirrorGlyph(canvas, cx, cy, rad * 0.44f, Color.WHITE, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    /** Dark Mode — 100% нативный Apple AppearanceModule.bundle/StyleMode.ca! */
    private fun drawStyleModeTile(canvas: Canvas, r: RectF, alpha: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val pressed = (pressedTile == TILE_DARK_MODE)
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        // В StyleMode.ca состояние "light" рисует чёрный глиф (для светлой кнопки), "dark" — белый глиф (для тёмной кнопки)
        if (!state.darkModeOn) {
            fillPaint.color = Color.WHITE
            fillPaint.alpha = (alpha * 0.92f).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, rad, fillPaint)
        } else {
            drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)
        }

        val sm = styleModeCaml
        if (sm != null) {
            val sz = rad * 1.18f
            camlRect.set(cx - sz, cy - sz, cx + sz, cy + sz)
            sm.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawMoonGlyph(canvas, cx, cy, rad * 0.44f, if (state.darkModeOn) Color.WHITE else Color.BLACK, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    /** Flashlight — 100% нативный Apple Flashlight-Leading-D83.ca! */
    private fun drawFlashlightTile(canvas: Canvas, r: RectF, alpha: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val pressed = (pressedTile == TILE_TORCH)
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        if (state.torchOn) {
            fillPaint.color = Color.argb((235 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(cx, cy, rad, fillPaint)
        } else {
            drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)
        }

        val fl = flashlightCaml
        if (fl != null) {
            val sz = rad * 0.88f
            camlRect.set(cx - sz, cy - sz, cx + sz, cy + sz)
            fl.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawFlashlightGlyph(canvas, cx, cy, rad * 0.46f, if (state.torchOn) APPLE_BLUE else Color.WHITE, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    /** Silent / Ringer — 100% нативный Apple Ringer-Leading-D83.ca! */
    private fun drawRingerTile(canvas: Canvas, r: RectF, alpha: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val isSilent = state.ringerMode == 0
        val pressed = (pressedTile == TILE_RINGER)
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        if (isSilent) {
            fillPaint.color = Color.argb((235 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(cx, cy, rad, fillPaint)
        } else {
            drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)
        }

        val rg = ringerCaml
        if (rg != null) {
            val sz = rad * 0.96f
            camlRect.set(cx - sz, cy - sz, cx + sz, cy + sz)
            rg.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawBellGlyph(canvas, cx, cy, rad * 0.42f, isSilent, if (isSilent) APPLE_RED else Color.WHITE, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    /** Low Power Mode — 100% нативный Apple lpm-asset-v1.ca! */
    private fun drawLpmTile(canvas: Canvas, r: RectF, alpha: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val pressed = (pressedTile == TILE_LPM)
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        if (state.lowPowerOn) {
            fillPaint.color = Color.argb((235 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(cx, cy, rad, fillPaint)
        } else {
            drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)
        }

        val lpm = lpmCaml
        if (lpm != null) {
            val sz = rad * 0.96f
            camlRect.set(cx - sz, cy - sz, cx + sz, cy + sz)
            lpm.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawMiniBattery(canvas, cx - rad * 0.46f, cy - rad * 0.24f, rad * 0.92f, rad * 0.48f, state.batteryPct, false, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    /** Spatial Audio — 100% нативный Apple AudioConferenceControlCenterModule.bundle/SpatialAudio.ca! */
    private fun drawSpatialAudioTile(canvas: Canvas, r: RectF, alpha: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = min(r.width(), r.height()) * 0.5f
        val pressed = (pressedTile == TILE_SPATIAL)
        val sc = if (pressed) 0.92f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1

        if (state.mediaPlaying) {
            fillPaint.color = Color.argb((215 * alpha / 255f).toInt().coerceIn(0, 255), 10, 132, 255)
            canvas.drawCircle(cx, cy, rad, fillPaint)
        } else {
            drawPlatterCircle(canvas, cx, cy, rad, alpha, pressed)
        }

        val sa = spatialAudioCaml
        if (sa != null) {
            val sz = rad * 0.68f
            camlRect.set(cx - sz, cy - sz, cx + sz, cy + sz)
            sa.draw(canvas, camlRect, alpha / 255f)
        } else {
            drawNoteGlyph(canvas, cx, cy, rad * 0.44f, Color.WHITE, alpha)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    // ── Focus / Не беспокоить 2x1 капсула (32x14, cornerRadius=7 из Apple CAML) ─

    private fun drawFocusPill(canvas: Canvas, r: RectF, rad: Float, alpha: Int) {
        val active = state.dndOn
        val pressed = (pressedTile == TILE_DND)
        val sc = if (pressed) 0.95f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, r.centerX(), r.centerY()) } else -1

        if (active) {
            fillPaint.color = Color.argb((235 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRoundRect(r, rad, rad, fillPaint)
        } else {
            fillPaint.color = Color.argb((150 * alpha / 255f).toInt().coerceIn(0, 255), 18, 18, 24)
            canvas.drawRoundRect(r, rad, rad, fillPaint)
            rimPaint.color = Color.argb((34 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRoundRect(r, rad, rad, rimPaint)
        }

        val iconR = (r.height() * 0.34f).coerceAtLeast(dp(16f))
        val iconCx = r.left + r.height() * 0.5f
        val cy = r.centerY()
        fillPaint.color = if (active) {
            Color.argb(alpha, Color.red(APPLE_INDIGO), Color.green(APPLE_INDIGO), Color.blue(APPLE_INDIGO))
        } else {
            Color.argb((54 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        canvas.drawCircle(iconCx, cy, iconR, fillPaint)
        drawMoonGlyph(canvas, iconCx, cy, iconR * 0.50f, Color.WHITE, alpha)

        val tx = iconCx + iconR + dp(10f)
        val maxW = (r.right - dp(14f) - tx).coerceAtLeast(dp(24f))
        titlePaint.color = if (active) Color.parseColor("#1C1C1E") else Color.WHITE
        titlePaint.alpha = alpha
        titlePaint.textSize = dp(13.5f)
        titlePaint.textAlign = Paint.Align.LEFT
        val titleStr = if (active) "Не беспокоить" else "Фокусир."
        val tShown = TextUtils.ellipsize(titleStr, titlePaint, maxW, TextUtils.TruncateAt.END)
        canvas.drawText(tShown, 0, tShown.length, tx, if (active) cy - dp(1.5f) else cy + dp(4.8f), titlePaint)

        if (active) {
            subPaint.color = APPLE_INDIGO
            subPaint.alpha = alpha
            subPaint.textSize = dp(11.5f)
            val sShown = TextUtils.ellipsize("Вкл.", subPaint, maxW, TextUtils.TruncateAt.END)
            canvas.drawText(sShown, 0, sShown.length, tx, cy + dp(13.5f), subPaint)
        }

        if (save != -1) canvas.restoreToCount(save)
    }

    // ── Вертикальные капсульные слайдеры (14x32, cornerRadius=7 + точные Apple CAML пути!) ──

    private fun drawAppleSlider(
        canvas: Canvas,
        r: RectF,
        rad: Float,
        value: Float,
        isBrightness: Boolean,
        over: Float,
        alpha: Int
    ) {
        val v = value.coerceIn(0f, 1f)
        val isActive = (activeSlider == (if (isBrightness) TILE_BRIGHTNESS else TILE_VOLUME))
        val stretchY = 1f + abs(over) * 0.055f + (if (isActive) 0.015f else 0f)
        val stretchX = (if (isActive) 1.032f else 1f) - abs(over) * 0.028f
        val pivotY = if (over > 0f) r.bottom else if (over < 0f) r.top else r.centerY()

        val save = canvas.save()
        if (isActive || abs(over) > 0.002f) {
            canvas.scale(stretchX, stretchY, r.centerX(), pivotY)
        }

        // Капсульная клип-маска (cornerRadius = tileSz/2, точно как в Apple CAML)
        clipPath.reset()
        clipPath.addRoundRect(r, rad, rad, Path.Direction.CW)
        canvas.clipPath(clipPath)

        // Platter (plusD 0.4)
        fillPaint.color = Color.argb((154 * alpha / 255f).toInt().coerceIn(0, 255), 18, 18, 24)
        canvas.drawRect(r, fillPaint)

        // Fill (plusL 0.68 -> светлая полупрозрачная белая заливка снизу вверх)
        val fillTop = r.bottom - r.height() * v
        if (v > 0.004f) {
            fillPaint.color = Color.argb((232 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawRect(r.left, fillTop, r.right, r.bottom, fillPaint)
        }

        // Оригинальный векторный CAShapeLayer из ControlCenter-PressToExpand~iphone.ca!
        val iconCy = r.bottom - r.width() * 0.50f
        val iconCovered = (fillTop < iconCy + dp(5f))
        val targetState = if (iconCovered) "dark" else "light"
        val glyphHalf = r.width() * 0.25f

        if (isBrightness) {
            val bCaml = brightnessCaml
            if (bCaml != null) {
                val bState = brightnessStateFor(v)
                if (bCaml.currentState != bState) {
                    bCaml.setState(bState, animated = true)
                    driver.start()
                }
                val bHalf = r.width() * 0.34f
                camlRect.set(r.centerX() - bHalf, iconCy - bHalf, r.centerX() + bHalf, iconCy + bHalf)
                if (iconCovered) {
                    sliderDarkTintPaint.alpha = alpha
                    val tSave = canvas.saveLayer(camlRect, sliderDarkTintPaint)
                    bCaml.draw(canvas, camlRect, 1f)
                    canvas.restoreToCount(tSave)
                } else {
                    bCaml.draw(canvas, camlRect, alpha / 255f)
                }
            } else {
                drawSunGlyph(canvas, r.centerX(), iconCy, dp(10f), if (iconCovered) Color.parseColor("#1C1C1E") else APPLE_YELLOW, alpha)
            }
        } else {
            val vCaml = volumeCaml
            if (vCaml != null) {
                if (vCaml.currentState != targetState) vCaml.setState(targetState, animated = false)
                val vw = glyphHalf * 1.08f
                val vh = vw * (5.9033f / 8.6463f)
                camlRect.set(r.centerX() - vw, iconCy - vh, r.centerX() + vw, iconCy + vh)
                vCaml.draw(canvas, camlRect, alpha / 255f)
            } else {
                drawVolumeGlyph(canvas, r.centerX(), iconCy, dp(10f), v, if (iconCovered) Color.parseColor("#1C1C1E") else APPLE_CYAN, alpha)
            }
        }

        canvas.restoreToCount(save)

        // Стеклянный hairline контур
        rimPaint.color = Color.argb((36 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
        canvas.drawRoundRect(r, rad, rad, rimPaint)
    }

    /** Вертикальная полоска страниц справа (характерный элемент iOS 18 Control Center). */
    private fun drawRightPageRail(canvas: Canvas, w: Float, topY: Float, alpha: Int) {
        val railX = w - dp(10f)
        val dotR = dp(2.4f)
        val step = dp(12f)
        for (i in 0..2) {
            val aDot = if (i == 0) (210 * alpha / 255f).toInt() else (78 * alpha / 255f).toInt()
            fillPaint.color = Color.argb(aDot.coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(railX, topY + i * step, if (i == 0) dotR * 1.15f else dotR, fillPaint)
        }
    }

    // ── Векторные SF Symbols глифы ───────────────────────────────────────────

    private fun drawPowerGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.0f)
        tmpRect.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(tmpRect, -55f, 290f, false, strokePaint)
        canvas.drawLine(cx, cy - r * 1.15f, cx, cy - r * 0.15f, strokePaint)
    }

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
        canvas.drawCircle(cx, cy - r * 0.25f, dp(2.2f), fillPaint)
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
        strokePaint.strokeWidth = max(dp(1.3f), r * 0.22f)
        val dx = r * 0.44f
        val dy = r * 0.78f
        canvas.drawLine(cx, cy - dy, cx, cy + dy, strokePaint)
        canvas.drawLine(cx, cy - dy, cx + dx, cy - dy * 0.44f, strokePaint)
        canvas.drawLine(cx + dx, cy - dy * 0.44f, cx - dx, cy + dy * 0.44f, strokePaint)
        canvas.drawLine(cx, cy + dy, cx + dx, cy + dy * 0.44f, strokePaint)
        canvas.drawLine(cx + dx, cy + dy * 0.44f, cx - dx, cy - dy * 0.44f, strokePaint)
    }

    private fun drawHotspotMiniGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = max(dp(1.25f), r * 0.22f)
        val linkR = r * 0.48f
        val shift = r * 0.34f
        canvas.drawCircle(cx - shift, cy, linkR, strokePaint)
        canvas.drawCircle(cx + shift, cy, linkR, strokePaint)
    }

    private fun drawAirDropMiniGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = max(dp(1.2f), r * 0.20f)
        for (k in floatArrayOf(0.45f, 0.88f)) {
            val rad = r * k
            tmpRect.set(cx - rad, cy - rad, cx + rad, cy + rad)
            canvas.drawArc(tmpRect, 130f, 280f, false, strokePaint)
        }
    }

    private fun drawDotsMiniGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        val d = max(dp(1.1f), r * 0.24f)
        canvas.drawCircle(cx - r * 0.55f, cy, d, fillPaint)
        canvas.drawCircle(cx, cy, d, fillPaint)
        canvas.drawCircle(cx + r * 0.55f, cy, d, fillPaint)
    }

    private fun drawRotationLockGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.1f)
        tmpRect.set(cx - r * 0.88f, cy - r * 0.88f, cx + r * 0.88f, cy + r * 0.88f)
        canvas.drawArc(tmpRect, -45f, 295f, false, strokePaint)
        fillPaint.color = color
        fillPaint.alpha = alpha
        tmpRect.set(cx - r * 0.34f, cy - r * 0.04f, cx + r * 0.34f, cy + r * 0.48f)
        canvas.drawRoundRect(tmpRect, dp(2f), dp(2f), fillPaint)
        tmpRect.set(cx - r * 0.22f, cy - r * 0.42f, cx + r * 0.22f, cy + r * 0.05f)
        canvas.drawArc(tmpRect, 180f, 180f, false, strokePaint)
    }

    private fun drawScreenMirrorGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(1.9f)
        tmpRect.set(cx - r * 0.82f, cy - r * 0.68f, cx + r * 0.32f, cy + r * 0.22f)
        canvas.drawRoundRect(tmpRect, dp(3f), dp(3f), strokePaint)
        tmpRect.set(cx - r * 0.32f, cy - r * 0.22f, cx + r * 0.82f, cy + r * 0.68f)
        canvas.drawRoundRect(tmpRect, dp(3f), dp(3f), strokePaint)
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

    private fun drawTimerGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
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
        canvas.drawCircle(cx, cy, r * 0.58f, strokePaint)
        for (i in 0 until 6) {
            val ang = i * (Math.PI / 3.0)
            val c = cos(ang).toFloat()
            val s = sin(ang).toFloat()
            canvas.drawLine(cx + c * r * 0.68f, cy + s * r * 0.68f, cx + c * r * 1.0f, cy + s * r * 1.0f, strokePaint)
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
        strokePaint.color = Color.argb((175 * alpha / 255f).toInt(), 255, 255, 255)
        strokePaint.strokeWidth = dp(1.2f)
        tmpRect.set(x, y, x + bodyW, y + h)
        canvas.drawRoundRect(tmpRect, h * 0.28f, h * 0.28f, strokePaint)
        fillPaint.color = Color.argb((175 * alpha / 255f).toInt(), 255, 255, 255)
        tmpRect.set(x + bodyW + dp(1f), y + h * 0.30f, x + w, y + h * 0.70f)
        canvas.drawRoundRect(tmpRect, dp(1f), dp(1f), fillPaint)
        val inset = dp(1.8f)
        val innerW = (bodyW - inset * 2f).coerceAtLeast(1f)
        val fillW = (innerW * (pct.coerceIn(5, 100) / 100f)).coerceAtLeast(dp(2f))
        fillPaint.color = if (charging) APPLE_GREEN else if (state.lowPowerOn) APPLE_YELLOW else if (pct <= 20) APPLE_RED else Color.WHITE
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

    // ── Обработка касаний и жестов ───────────────────────────────────────────

    private fun hitTestTile(x: Float, y: Float): Int {
        if (connExpanded) {
            return when {
                expBtnAirplane.contains(x, y) -> EXP_AIRPLANE
                expBtnMobile.contains(x, y) -> EXP_MOBILE
                expBtnWifi.contains(x, y) -> EXP_WIFI
                expBtnBt.contains(x, y) -> EXP_BT
                expBtnHotspot.contains(x, y) -> EXP_HOTSPOT
                expBtnNetSettings.contains(x, y) -> EXP_NET_SETTINGS
                else -> 0
            }
        }
        return when {
            btnTopAdd.contains(x, y) -> TILE_ADD_SETTINGS
            btnTopPower.contains(x, y) -> TILE_POWER
            btnAirplane.contains(x, y) -> TILE_AIRPLANE
            btnMobile.contains(x, y) -> TILE_MOBILE
            btnWifi.contains(x, y) -> TILE_WIFI
            btnConnCluster.contains(x, y) -> TILE_CONN_CLUSTER
            btnMediaAirplay.contains(x, y) -> TILE_MEDIA_AIRPLAY
            btnMediaPrev.contains(x, y) -> TILE_MEDIA_PREV
            btnMediaPlay.contains(x, y) -> TILE_MEDIA_PLAY
            btnMediaNext.contains(x, y) -> TILE_MEDIA_NEXT
            cardMedia.contains(x, y) -> TILE_MEDIA_CARD
            btnRotation.contains(x, y) -> TILE_ROTATION
            btnDarkMode.contains(x, y) -> TILE_DARK_MODE
            btnDnd.contains(x, y) -> TILE_DND
            sliderBright.contains(x, y) -> TILE_BRIGHTNESS
            sliderVol.contains(x, y) -> TILE_VOLUME
            btnTorch.contains(x, y) -> TILE_TORCH
            btnRinger.contains(x, y) -> TILE_RINGER
            btnLpm.contains(x, y) -> TILE_LPM
            btnSpatial.contains(x, y) -> TILE_SPATIAL
            btnTimer.contains(x, y) -> TILE_TIMER
            btnCalc.contains(x, y) -> TILE_CALC
            btnCamera.contains(x, y) -> TILE_CAMERA
            btnCast.contains(x, y) -> TILE_CAST
            else -> 0
        }
    }

    private fun updateSliderFromY(tile: Int, y: Float) {
        val r = if (tile == TILE_BRIGHTNESS) sliderBright else sliderVol
        val raw = (r.bottom - y) / r.height().coerceAtLeast(1f)
        val frac = raw.coerceIn(0f, 1f)
        val over = when {
            raw > 1f -> (raw - 1f).coerceAtMost(0.45f)
            raw < 0f -> raw.coerceAtLeast(-0.45f)
            else -> 0f
        }
        if ((frac <= 0.01f || frac >= 0.99f) && !sliderEdgeHapticFired) {
            sliderEdgeHapticFired = true
            taptic.tap()
        } else if (frac in 0.05f..0.95f) {
            sliderEdgeHapticFired = false
        }
        if (tile == TILE_BRIGHTNESS) {
            state = state.copy(brightness = frac)
            spBrightOver.target = over
            onBrightnessChanged?.invoke(frac)
        } else {
            state = state.copy(volume = frac)
            spVolOver.target = over
            onVolumeChanged?.invoke(frac)
        }
        driver.wake()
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
                if (!connExpanded && (pressedTile == TILE_BRIGHTNESS || pressedTile == TILE_VOLUME)) {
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
                    if (!connExpanded && dy < -touchSlop && abs(dy) > abs(dx)) {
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
                spBrightOver.target = 0f
                spVolOver.target = 0f
                if (openTarget) spOpen.target = 1f
                driver.wake()
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (activeSlider != 0) {
                    activeSlider = 0
                    pressedTile = 0
                    spBrightOver.target = 0f
                    spVolOver.target = 0f
                    driver.wake()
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
                    if (connExpanded) {
                        if (hit == 0 && !cardConnExpanded.contains(x, y)) {
                            setConnectivityExpanded(false)
                            return true
                        }
                        dispatchTileClick(hit)
                        return true
                    }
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
            TILE_AIRPLANE, EXP_AIRPLANE -> onToggleAirplane?.invoke()
            TILE_MOBILE, EXP_MOBILE -> onToggleMobileData?.invoke()
            TILE_WIFI, EXP_WIFI -> onToggleWifi?.invoke()
            EXP_BT -> onToggleBluetooth?.invoke()
            EXP_HOTSPOT -> {
                onOpenHotspotSettings?.invoke()
                close()
            }
            EXP_NET_SETTINGS -> {
                onOpenSettings?.invoke()
                close()
            }
            TILE_CONN_CLUSTER -> setConnectivityExpanded(true)
            TILE_MEDIA_AIRPLAY -> {
                onOpenSoundSettings?.invoke()
                close()
            }
            TILE_MEDIA_PREV -> onMediaPrev?.invoke()
            TILE_MEDIA_PLAY -> onMediaPlayPause?.invoke()
            TILE_MEDIA_NEXT -> onMediaNext?.invoke()
            TILE_MEDIA_CARD -> {
                onOpenMediaApp?.invoke()
                close()
            }
            TILE_ROTATION -> onToggleRotationLock?.invoke()
            TILE_DARK_MODE -> {
                // Оптимистично запускаем реальную анимацию StyleMode.ca
                state = state.copy(darkModeOn = !state.darkModeOn)
                syncAllCamlStates(animated = true)
                driver.wake()
                onToggleDarkMode?.invoke()
            }
            TILE_DND -> onToggleDnd?.invoke()
            TILE_TORCH -> {
                state = state.copy(torchOn = !state.torchOn)
                syncAllCamlStates(animated = true)
                driver.wake()
                onToggleTorch?.invoke()
            }
            TILE_RINGER -> {
                val nextMode = when (state.ringerMode) {
                    2 -> 0
                    0 -> 1
                    else -> 2
                }
                state = state.copy(ringerMode = nextMode)
                syncAllCamlStates(animated = true)
                driver.wake()
                onToggleRinger?.invoke()
            }
            TILE_LPM -> {
                state = state.copy(lowPowerOn = !state.lowPowerOn)
                syncAllCamlStates(animated = true)
                driver.wake()
                onToggleLowPower?.invoke()
            }
            TILE_SPATIAL -> {
                onOpenSoundSettings?.invoke()
                close()
            }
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
            TILE_CAST -> {
                onOpenCastSettings?.invoke()
                close()
            }
            TILE_ADD_SETTINGS -> {
                onOpenSettings?.invoke()
                close()
            }
            TILE_POWER -> {
                onOpenPowerMenu?.invoke()
                close()
            }
        }
    }
}
