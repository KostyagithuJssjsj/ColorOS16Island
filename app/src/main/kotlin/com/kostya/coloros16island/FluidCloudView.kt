package com.kostya.coloros16island

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Shader
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class FluidCloudView(context: Context) : View(context) {

    companion object {
        private const val TAG = "FluidCloud16"

        private val canUseInternalInsets: Boolean by lazy {
            runCatching {
                val listenerCls = Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
                val infoCls = Class.forName("android.view.ViewTreeObserver\$InternalInsetsInfo")
                infoCls.getField("touchableRegion")
                infoCls.getMethod("setTouchableInsets", Int::class.javaPrimitiveType)
                infoCls.getField("TOUCHABLE_INSETS_REGION")
                ViewTreeObserver::class.java.getMethod("addOnComputeInternalInsetsListener", listenerCls)
                true
            }.getOrDefault(false)
        }
    }

    var onRequestWindowBounds: ((w: Int, h: Int, watchOutside: Boolean, touchable: Boolean) -> Unit)? = null
    var onVisibilityActiveChanged: ((active: Boolean) -> Unit)? = null
    var onMediaPlayPause: (() -> Unit)? = null
    var onMediaPrev: (() -> Unit)? = null
    var onMediaNext: (() -> Unit)? = null
    var onMediaSeek: ((Long) -> Unit)? = null
    var onOpenEvent: ((FluidEvent) -> Unit)? = null
    var onDismissEvent: ((FluidEvent) -> Unit)? = null
    var onTriggerAction: ((FluidEvent, FluidAction) -> Unit)? = null
    var onCycleLiveActivity: ((delta: Int) -> Unit)? = null
    var onSwapSecondary: (() -> Unit)? = null
    var onSelectStacked: ((key: String) -> Unit)? = null

    private val screenW: Int
        get() = resources.displayMetrics.widthPixels

    private val portraitRefW: Int
        get() = min(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)

    private val density: Float
        get() = resources.displayMetrics.density

    private fun dp(v: Float): Float = v * density

    private val touchSlop: Float
        get() = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(dp(8f))

    private val cameraDia: Float get() = dp(18f)
    private val cameraHalfClear: Float get() = dp(13.5f) // Компактный зазор под небольшой вырез камеры Redmi Note 12 4G
    private val dropletGap: Float get() = dp(5.5f)       // Пропорциональный iOS-промежуток до отделённой капли

    private val taptic = TapticEngine(context)
    private var privacyCameraActive = false
    private var privacyMicActive = false

    private var cfg = FluidConfig.current
    private var mode = FluidMode.HIDDEN
    private var idlePillAllowed = false
    private val showIdlePillNow: Boolean
        get() = cfg.enabled && cfg.alwaysShowIdlePill && idlePillAllowed
    private val idlePillWidth: Float
        get() = TapasDeviceProfile.ptToPx(58f, portraitRefW)
    private var active: FluidEvent? = null
    private var renderEvent: FluidEvent? = null
    private var secondary: FluidEvent? = null
    private var renderSecondary: FluidEvent? = null
    private var stackedOthers: List<FluidEvent> = emptyList()
    private var hidingFromExpanded = false
    private var visibilityReported = false
    private var liveCount = 0
    private var liveIndex = 0

    // Динамический регион касаний (без ресайза окна и без рывков влево)
    private var touchableRegionSupported = canUseInternalInsets
    private var insetsListenerProxy: Any? = null
    private var insetsListenerClass: Class<*>? = null
    private val touchableRect = Rect()
    private val nextTouchRect = Rect()
    private val winLoc = IntArray(2)

    // Пружины 120 Гц (включая жидкое отделение капли spDrop и мягкую балансировку spShiftX)
    private val spW = SpringFloat(cameraDia, 340f, 0.80f)
    private val spH = SpringFloat(cameraDia, 340f, 0.80f)
    private val spTop = SpringFloat(cfg.centerYPx - cameraDia / 2f, 380f, 0.86f)
    private val spRad = SpringFloat(cameraDia / 2f, 340f, 0.82f)
    private val spAlpha = SpringFloat(0f, 440f, 0.94f, epsilon = 0.005f)
    private val spExp = SpringFloat(0f, 320f, 0.84f, epsilon = 0.004f)
    private val spDragX = SpringFloat(0f, 460f, 0.82f)
    private val spDragY = SpringFloat(0f, 460f, 0.80f)
    private val spDrop = SpringFloat(0f, 300f, 0.78f, epsilon = 0.004f)
    private val spShiftX = SpringFloat(0f, 320f, 0.84f, epsilon = 0.3f)
    // iOS Dynamic Island: упругий тактильный преднатяг и Jindo-отскок при касании
    private val spPressScale = SpringFloat(1f, 520f, 0.62f, epsilon = 0.002f)

    // Опциональные внутренние состояния (в чистом iOS-режиме всегда неактивны)
    private var touchDownActive = false
    private var touchGlowX = 0f
    private var touchGlowY = 0f
    private var touchGlowAlpha = 0f
    private var cachedTouchCol = 0
    private var cachedTouchGrad: RadialGradient? = null
    private val touchMatrix = Matrix()

    private var waveRippleActive = false
    private var waveRippleX = 0f
    private var waveRippleY = 0f
    private var waveRippleProg = 0f
    private var waveRippleColor = Color.WHITE

    private var animTime = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var moved = false
    private var touchOnDroplet = false
    private var downOnSlider = false
    private var longPressTriggered = false
    private var shrinkOnSettle = false
    private var pressedCtrl = 0 // 1=prev, 2=play, 3=next
    private var pressedActionIdx = -1

    private val longPressExpandTask = Runnable {
        if (dragging && !moved && mode == FluidMode.COMPACT && !touchOnDroplet) {
            val ev = active
            if (ev != null && ev.type != FluidType.RINGER && ev.type != FluidType.UNLOCK) {
                dragging = false
                spPressScale.target = 1f
                spDragX.target = 0f
                spDragY.target = 0f
                setExpanded(true)
                // Ставим флаг ПОСЛЕ setExpanded(true), т.к. setExpanded вызывает resetTouchState()
                longPressTriggered = true
            }
        }
    }

    private val bodyRect = RectF()
    private val compactHitRect = RectF()
    private val dropletRect = RectF()
    private val dropletHitRect = RectF()
    private val tmpRect = RectF()
    private val camlRect = RectF()
    private val bodySquirclePath = Path()
    private val clipPath = Path()
    private val artPath = Path()
    private val liquidPath = Path()

    // Автоматически измеренный аппаратный вырез камеры Redmi Note 12 4G (tapas)
    private var measuredCutoutY = -1f
    private fun effectiveCenterY(): Float =
        if (cfg.autoCutoutAlign && measuredCutoutY > 0f) measuredCutoutY else cfg.centerYPx.toFloat()

    // Портированные живые экземпляры Apple CoreAnimation (.ca/main.caml) из iOS 24C69 (D73/D83)
    private var caBattery: AppleCamlEngine.CamlInstance? = null
    private var caBatteryMinimal: AppleCamlEngine.CamlInstance? = null
    private var caLpm: AppleCamlEngine.CamlInstance? = null
    private var caRingerLeading: AppleCamlEngine.CamlInstance? = null
    private var caRingerMinimal: AppleCamlEngine.CamlInstance? = null
    private var caFlashlightLeading: AppleCamlEngine.CamlInstance? = null
    private var caFlashlightExpanded: AppleCamlEngine.CamlInstance? = null
    private var caInCall: AppleCamlEngine.CamlInstance? = null
    private var caVideoCall: AppleCamlEngine.CamlInstance? = null
    private var caAudioRecording: AppleCamlEngine.CamlInstance? = null
    private var caNavigation: AppleCamlEngine.CamlInstance? = null
    private var caTethering: AppleCamlEngine.CamlInstance? = null
    private var caAirPlay: AppleCamlEngine.CamlInstance? = null
    private var caLock: AppleCamlEngine.CamlInstance? = null
    private var caFaceId: AppleCamlEngine.CamlInstance? = null
    private var lastRingerModeForCa = -1
    private var unlockOpenedForCurrent = false
    private val unlockSleepTask = Runnable {
        caLock?.setState("Sleep", animated = true)
        wakeDriverIfInteractive()
    }

    // Официальные Lottie-анимации ColorOS 16 Fluid Cloud (из ColorOS16_SystemUI.apk)
    private var cosVoiceprint: ColorOSLottieEngine.LottiePlayer? = null
    private var cosPlayTrans: ColorOSLottieEngine.LottiePlayer? = null
    private var cosPauseTrans: ColorOSLottieEngine.LottiePlayer? = null
    private var cosNextAnim: ColorOSLottieEngine.LottiePlayer? = null
    private var cosPrevAnim: ColorOSLottieEngine.LottiePlayer? = null
    private var cosRing: ColorOSLottieEngine.LottiePlayer? = null
    private var cosSilence: ColorOSLottieEngine.LottiePlayer? = null
    private var cosVibrate: ColorOSLottieEngine.LottiePlayer? = null
    private var cosFlashlight: ColorOSLottieEngine.LottiePlayer? = null
    private var cosHotspot: ColorOSLottieEngine.LottiePlayer? = null
    private var lastMediaPlayingForLottie: Boolean? = null
    private var torchLottieTriggered: Boolean = false
    private var hotspotLottieTriggered: Boolean = false
    private var shadeExpansionNow: Float = 0f
    private var shadeHidden: Boolean = false
    private val drawableTintCache = HashMap<String, Int>(12)

    private var screenInteractive = true
    private var windowVisibleNow = true
    private var sliderBarL = 0f
    private var sliderBarR = 0f
    private var scrubPreviewFrac = -1f
    private var lastClockFmtSec = -1L
    private var lastClockFmtStr = "00:00"
    private var lastElapsedFmtSec = -1L
    private var lastElapsedFmtStr = "0:00"
    private var lastRemainFmtSec = -1L
    private var lastRemainFmtStr = "0:00"
    private val voiceprintBandOrder = intArrayOf(1, 0, 2, 3, 4, 2)
    private val voiceprintEnvelope = floatArrayOf(0.62f, 0.90f, 1.0f, 0.94f, 0.78f, 0.56f)

    private fun wakeDriverIfInteractive() {
        if (screenInteractive && windowVisibleNow && !shadeHidden) {
            driver.wake()
        }
    }

    private fun stopAllColorOsLotties() {
        cosVoiceprint?.stopAt(0f)
        cosPlayTrans?.stopAt(1f)
        cosPauseTrans?.stopAt(1f)
        cosNextAnim?.stopAt(1f)
        cosPrevAnim?.stopAt(1f)
        cosRing?.stopAt(1f)
        cosSilence?.stopAt(1f)
        cosVibrate?.stopAt(1f)
        cosFlashlight?.stopAt(1f)
        cosHotspot?.stopAt(1f)
    }

    fun setScreenInteractive(interactive: Boolean) {
        if (screenInteractive == interactive) return
        screenInteractive = interactive
        if (!interactive) {
            driver.stop()
            stopClockTicker()
        } else if (!shadeHidden && (mode != FluidMode.HIDDEN || showIdlePillNow || renderEvent != null || spAlpha.value > 0.01f)) {
            syncClockTicker()
            wakeDriverIfInteractive()
            invalidate()
        }
    }

    /** Плавное скрытие ColorOS 16 Fluid Cloud при вытягивании шторки на разблокированном экране. */
    fun setShadeExpansion(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val isBoundary = (clamped == 0f && shadeExpansionNow != 0f) || (clamped == 1f && shadeExpansionNow != 1f)
        if (!isBoundary && abs(shadeExpansionNow - clamped) < 0.005f) return
        shadeExpansionNow = clamped
        val visFactor = (1f - ((clamped - 0.06f) / 0.28f)).coerceIn(0f, 1f)
        alpha = visFactor
        scaleX = 0.92f + 0.08f * visFactor
        scaleY = 0.92f + 0.08f * visFactor
        pivotX = (if (width > 0) width else screenW) * 0.5f
        pivotY = effectiveCenterY()

        val nextHidden = (visFactor <= 0.01f)
        if (nextHidden != shadeHidden) {
            shadeHidden = nextHidden
            if (nextHidden) {
                if (mode == FluidMode.EXPANDED) {
                    setExpanded(false)
                }
                resetTouchState()
                driver.stop()
                stopClockTicker()
                updateTouchableRegion(forceLayout = true)
                syncWindowBounds()
            } else {
                updateTouchableRegion(forceLayout = true)
                syncWindowBounds()
                if (screenInteractive && windowVisibleNow &&
                    (mode != FluidMode.HIDDEN || showIdlePillNow || renderEvent != null || spAlpha.value > 0.01f)
                ) {
                    syncClockTicker()
                    wakeDriverIfInteractive()
                    invalidate()
                }
            }
        }
    }

    override fun onScreenStateChanged(screenState: Int) {
        super.onScreenStateChanged(screenState)
        setScreenInteractive(screenState == View.SCREEN_STATE_ON)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        windowVisibleNow = (visibility == View.VISIBLE)
        if (!windowVisibleNow) {
            driver.stop()
            stopClockTicker()
        } else if (screenInteractive && !shadeHidden && (mode != FluidMode.HIDDEN || showIdlePillNow || renderEvent != null || spAlpha.value > 0.01f)) {
            syncClockTicker()
            wakeDriverIfInteractive()
            invalidate()
        }
    }

    private fun resetTouchState() {
        removeCallbacks(longPressExpandTask)
        dragging = false
        moved = false
        touchOnDroplet = false
        downOnSlider = false
        scrubPreviewFrac = -1f
        longPressTriggered = false
        touchDownActive = false
        pressedCtrl = 0
        pressedActionIdx = -1
        spPressScale.target = 1f
        spDragX.target = 0f
        spDragY.target = 0f
    }

    private fun obtainColorOsLottie(
        current: ColorOSLottieEngine.LottiePlayer?,
        assetPath: String,
        loop: Boolean = false,
        setter: (ColorOSLottieEngine.LottiePlayer?) -> Unit
    ): ColorOSLottieEngine.LottiePlayer? {
        if (current != null) return current
        val created = ColorOSAssets.createColorOsLottie(assetPath, loop = loop, fallbackContext = context)
        setter(created)
        return created
    }

    private fun drawColorOsDrawable(
        canvas: Canvas,
        resName: String,
        cx: Float,
        cy: Float,
        size: Float,
        tint: Int,
        alpha: Int
    ): Boolean {
        val slot = "fluid_$resName"
        val d = ColorOSAssets.getOneUi8Icon(resName, context, slot) ?: return false
        val half = (size * 0.5f).toInt().coerceAtLeast(4)
        val ix = cx.toInt()
        val iy = cy.toInt()
        if (drawableTintCache[slot] != tint) {
            d.setTint(tint)
            drawableTintCache[slot] = tint
        }
        val clampedAlpha = alpha.coerceIn(0, 255)
        if (d.alpha != clampedAlpha) d.alpha = clampedAlpha
        val l = ix - half
        val t = iy - half
        val r = ix + half
        val b = iy + half
        val cur = d.bounds
        if (cur.left != l || cur.top != t || cur.right != r || cur.bottom != b) {
            d.setBounds(l, t, r, b)
        }
        d.draw(canvas)
        return true
    }

    private fun obtainCaml(
        current: AppleCamlEngine.CamlInstance?,
        pkgName: String,
        initialState: String? = null,
        initialAnimated: Boolean = false,
        setter: (AppleCamlEngine.CamlInstance?) -> Unit
    ): AppleCamlEngine.CamlInstance? {
        if (current != null) return current
        val created = ColorOSAssets.createCamlInstance(pkgName, context)
        if (created != null && !initialState.isNullOrEmpty()) {
            created.setState(initialState, animated = initialAnimated)
        }
        setter(created)
        return created
    }

    private fun syncCamlForEvent(ev: FluidEvent?) {
        if (ev == null) return
        when (ev.type) {
            FluidType.CHARGING -> {
                val pct = ev.batteryPct.coerceIn(1, 100)
                val st = when {
                    ev.isLowPowerMode -> "yellow"
                    pct <= 10 -> "red-low"
                    pct <= 20 -> "red"
                    else -> "green"
                }
                obtainCaml(caBattery, ColorOSAssets.CA_BATTERY, null) { caBattery = it }?.let { inst ->
                    if (inst.currentState != st) inst.setState(st, animated = true)
                    inst.setDynamicValue("Fill", "bounds.size.width", 103.5f * (pct.coerceAtLeast(6) / 100f))
                }
                obtainCaml(caBatteryMinimal, ColorOSAssets.CA_BATTERY_MINIMAL, null) { caBatteryMinimal = it }?.let { inst ->
                    if (inst.currentState != st) inst.setState(st, animated = true)
                    // Battery-Minimal-D73 mask body starts at x=19.5 (width 85.5), map pct cleanly onto visible range
                    inst.setDynamicValue("Fill", "bounds.size.width", 19.5f + 85.5f * (pct.coerceAtLeast(6) / 100f))
                    inst.setDynamicValue("battery percentage", "string", "$pct")
                }
            }
            FluidType.LOW_BATTERY -> {
                val inst = obtainCaml(caLpm, ColorOSAssets.CA_LPM, null) { caLpm = it }
                if (ev.isLowPowerMode) {
                    if (inst?.currentState != "lpm") inst?.setState("lpm", animated = true)
                } else if (inst != null && inst.currentState == "lpm") {
                    inst.setState("lowbattery", animated = true)
                }
            }
            FluidType.RINGER -> {
                val isMuted = (ev.ringerMode != android.media.AudioManager.RINGER_MODE_NORMAL)
                val targetSt = if (isMuted) "silent" else "ringer"
                val initSt = if (isMuted) "ringer" else "silent"
                val lead = obtainCaml(caRingerLeading, ColorOSAssets.CA_RINGER_LEADING_D83, initSt) { caRingerLeading = it }
                val mini = obtainCaml(caRingerMinimal, ColorOSAssets.CA_RINGER_MINIMAL, initSt) { caRingerMinimal = it }
                val cosPlayer = when (ev.ringerMode) {
                    android.media.AudioManager.RINGER_MODE_SILENT ->
                        obtainColorOsLottie(cosSilence, ColorOSAssets.COS16_LOTTIE_SILENCE, loop = false) { cosSilence = it }
                    android.media.AudioManager.RINGER_MODE_VIBRATE ->
                        obtainColorOsLottie(cosVibrate, ColorOSAssets.COS16_LOTTIE_VIBRATE, loop = false) { cosVibrate = it }
                    else ->
                        obtainColorOsLottie(cosRing, ColorOSAssets.COS16_LOTTIE_RING, loop = false) { cosRing = it }
                }
                if (lastRingerModeForCa != ev.ringerMode) {
                    lastRingerModeForCa = ev.ringerMode
                    cosPlayer?.playFromStart(looping = false, playbackSpeed = 1.15f)
                    lead?.setState(initSt, animated = false)
                    lead?.setState(targetSt, animated = true)
                    mini?.setState(initSt, animated = false)
                    mini?.setState(targetSt, animated = true)
                }
            }
            FluidType.TORCH -> {
                val fl = obtainColorOsLottie(cosFlashlight, ColorOSAssets.COS16_LOTTIE_FLASHLIGHT, loop = false) { cosFlashlight = it }
                if (fl != null && !torchLottieTriggered) {
                    torchLottieTriggered = true
                    fl.playFromStart(looping = false, playbackSpeed = 1.1f)
                }
                val lead = obtainCaml(caFlashlightLeading, ColorOSAssets.CA_FLASHLIGHT_LEADING, "OFF") { caFlashlightLeading = it }
                if (lead != null && lead.currentState != "ON") lead.setState("ON", animated = true)
                val exp = obtainCaml(caFlashlightExpanded, ColorOSAssets.CA_FLASHLIGHT_EXPANDED, "OFF") { caFlashlightExpanded = it }
                if (exp != null && exp.currentState != "ON") exp.setState("ON", animated = true)
            }
            FluidType.CALL -> {
                if (ev.isVideoCall) {
                    obtainCaml(caVideoCall, ColorOSAssets.CA_VIDEO_CALL, "breathe", initialAnimated = true) { caVideoCall = it }
                } else {
                    obtainCaml(caInCall, ColorOSAssets.CA_IN_CALL, "breathe", initialAnimated = true) { caInCall = it }
                }
            }
            FluidType.RECORDING -> {
                if (ev.isVoiceRecording) {
                    obtainCaml(caAudioRecording, ColorOSAssets.CA_AUDIO_RECORDING, "breathe", initialAnimated = true) { caAudioRecording = it }
                }
            }
            FluidType.NAVIGATION -> {
                obtainCaml(caNavigation, ColorOSAssets.CA_NAVIGATION, "breathe", initialAnimated = true) { caNavigation = it }
            }
            FluidType.HOTSPOT -> {
                val hs = obtainColorOsLottie(cosHotspot, ColorOSAssets.COS16_LOTTIE_HOTSPOT, loop = false) { cosHotspot = it }
                if (hs != null && !hotspotLottieTriggered) {
                    hotspotLottieTriggered = true
                    hs.playFromStart(looping = false, playbackSpeed = 1.0f)
                }
                obtainCaml(caTethering, ColorOSAssets.CA_TETHERING, "breathe", initialAnimated = true) { caTethering = it }
            }
            FluidType.MEDIA -> {
                val vp = obtainColorOsLottie(cosVoiceprint, ColorOSAssets.COS16_LOTTIE_VOICEPRINT, loop = true) { cosVoiceprint = it }
                if (ev.isPlaying) vp?.ensurePlaying(looping = true, playbackSpeed = 1.05f) else vp?.stopAt(0f)
                val prevPlaying = lastMediaPlayingForLottie
                if (prevPlaying != null && prevPlaying != ev.isPlaying) {
                    if (ev.isPlaying) {
                        cosPlayTrans?.stopAt(1f)
                        obtainColorOsLottie(cosPauseTrans, ColorOSAssets.COS16_LOTTIE_PAUSE_TRANS, loop = false) { cosPauseTrans = it }
                            ?.playFromStart(looping = false, playbackSpeed = 1.25f)
                    } else {
                        cosPauseTrans?.stopAt(1f)
                        obtainColorOsLottie(cosPlayTrans, ColorOSAssets.COS16_LOTTIE_PLAY_TRANS, loop = false) { cosPlayTrans = it }
                            ?.playFromStart(looping = false, playbackSpeed = 1.25f)
                    }
                }
                lastMediaPlayingForLottie = ev.isPlaying
                if (ColorOSAssets.getOneUi8Icon("cos16_ic_devices", context, "fluid_cos16_ic_devices") == null) {
                    obtainCaml(caAirPlay, ColorOSAssets.CA_AIRPLAY, "breathe", initialAnimated = true) { caAirPlay = it }
                }
            }
            FluidType.UNLOCK -> {
                val lockInst = obtainCaml(caLock, ColorOSAssets.CA_LOCK, "Locked") { caLock = it }
                val faceInst = obtainCaml(caFaceId, ColorOSAssets.CA_FACE_ID, "Faceid") { caFaceId = it }
                if (!ev.isUnlocked) {
                    // На экране блокировки (ДО разблокировки): замок закрыт, Face ID сканирует
                    removeCallbacks(unlockSleepTask)
                    if (unlockOpenedForCurrent || lockInst?.currentState != "Locked") {
                        lockInst?.setState("Locked", animated = false)
                    }
                    if (unlockOpenedForCurrent || faceInst?.currentState != "Faceid") {
                        faceInst?.setState("Faceid", animated = false)
                    }
                    unlockOpenedForCurrent = false
                } else if (!unlockOpenedForCurrent) {
                    // Момент разблокировки: сразу пружинно открываем дужку замка и подтверждаем Face ID
                    unlockOpenedForCurrent = true
                    removeCallbacks(unlockSleepTask)
                    if (lockInst != null && lockInst.currentState != "Locked") {
                        lockInst.setState("Locked", animated = false)
                    }
                    if (faceInst != null && faceInst.currentState != "Faceid") {
                        faceInst.setState("Faceid", animated = false)
                    }
                    lockInst?.setState("Unlocked", animated = true)
                    faceInst?.setState("success", animated = true)
                    taptic.tap()
                    postDelayed(unlockSleepTask, 460L)
                }
            }
            else -> {}
        }
    }

    private fun stepActiveCaml(dt: Float): Boolean {
        var any = false
        val ev = active ?: renderEvent
        val sec = secondary ?: renderSecondary
        fun tickFor(e: FluidEvent?) {
            if (e == null) return
            when (e.type) {
                FluidType.CHARGING -> {
                    if (caBattery?.step(dt) == true) any = true
                    if (caBatteryMinimal?.step(dt) == true) any = true
                }
                FluidType.LOW_BATTERY -> if (caLpm?.step(dt) == true) any = true
                FluidType.RINGER -> {
                    if (cosRing?.step(dt) == true) any = true
                    if (cosSilence?.step(dt) == true) any = true
                    if (cosVibrate?.step(dt) == true) any = true
                    if (caRingerLeading?.step(dt) == true) any = true
                    if (caRingerMinimal?.step(dt) == true) any = true
                }
                FluidType.TORCH -> {
                    if (cosFlashlight?.step(dt) == true) any = true
                    if (caFlashlightLeading?.step(dt) == true) any = true
                    if (caFlashlightExpanded?.step(dt) == true) any = true
                }
                FluidType.CALL -> {
                    if (mode == FluidMode.COMPACT) {
                        if (e.isVideoCall) {
                            if (caVideoCall?.step(dt) == true) any = true
                        } else {
                            if (caInCall?.step(dt) == true) any = true
                        }
                    }
                }
                FluidType.RECORDING -> {
                    if (!e.isPaused && e.isVoiceRecording && caAudioRecording?.step(dt) == true) any = true
                }
                FluidType.NAVIGATION -> if (caNavigation?.step(dt) == true) any = true
                FluidType.HOTSPOT -> {
                    if (cosHotspot?.step(dt) == true) any = true
                    if (caTethering?.step(dt) == true) any = true
                }
                FluidType.MEDIA -> {
                    if (e === ev && e.isPlaying && smoothAudioEnergy < 0.04f && cosVoiceprint?.step(dt) == true) any = true
                    if (cosPlayTrans?.step(dt) == true) any = true
                    if (cosPauseTrans?.step(dt) == true) any = true
                    if (cosNextAnim?.step(dt) == true) any = true
                    if (cosPrevAnim?.step(dt) == true) any = true
                    if (mode == FluidMode.EXPANDED && e.isPlaying && caAirPlay != null && caAirPlay?.step(dt) == true) any = true
                }
                FluidType.UNLOCK -> {
                    if (caLock?.step(dt) == true) any = true
                    if (caFaceId?.step(dt) == true) any = true
                }
                else -> {}
            }
        }
        tickFor(ev)
        if (mode == FluidMode.COMPACT && sec != null && (sec.type != ev?.type || sec.isVideoCall != ev.isVideoCall)) {
            tickFor(sec)
        }
        return any
    }

    // Hit-зоны в раскрытой карточке
    private val btnPrev = RectF()
    private val btnPlay = RectF()
    private val btnNext = RectF()
    private val btnOpen = RectF()
    private val sliderHit = RectF()
    private val cardHeaderHit = RectF()
    private val actionRects = Array(3) { RectF() }
    private val activeActionsBuf = arrayOfNulls<FluidAction>(3)
    private var activeActionsCount = 0
    private val chipRects = Array(3) { RectF() }
    private var chipEvents: List<FluidEvent> = emptyList()

    // Единичные кэшированные шейдеры + Matrix (0 аллокаций LinearGradient/RadialGradient во время анимаций!)
    private var cachedGradAccent = 0
    private var cachedGradExpStep = -1
    private var cachedGrad: LinearGradient? = null
    private val gradMatrix = Matrix()

    private val unitSheenGrad = LinearGradient(
        0f, 0f, 0f, 1f,
        intArrayOf(
            Color.argb(30, 255, 255, 255),
            Color.argb(9, 255, 255, 255),
            Color.argb(0, 255, 255, 255)
        ),
        floatArrayOf(0f, 0.42f, 1f),
        Shader.TileMode.CLAMP
    )
    private val sheenMatrix = Matrix()

    // 2-слотовый кэш BitmapShader для обложек (основной остров + капля) — 0 вложенных clipPath!
    private var artBmp0: Bitmap? = null
    private var artShader0: BitmapShader? = null
    private var artBmp1: Bitmap? = null
    private var artShader1: BitmapShader? = null
    private val artMatrix = Matrix()
    private val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private var cachedSubText: String? = null
    private var cachedSubMaxW = -1
    private var cachedSubLayout: StaticLayout? = null

    // Умный тикер для таймеров/секундомеров (1000 мс для таймеров, 150 мс только для раскрытого секундомера)
    private var clockTicking = false
    private val clockTicker = object : Runnable {
        override fun run() {
            val ev = active
            if (!screenInteractive || !windowVisibleNow || shadeHidden || mode == FluidMode.HIDDEN || ev == null || !ev.chronometerEnabled) {
                clockTicking = false
                return
            }
            invalidate()
            postDelayed(this, 1000L)
        }
    }

    // Аудиоспектр (5 полос) + длинные чёрно-белые кометы в стиле X (Twitter) — batch GPU, 0 аллокаций!
    private class XComet {
        var active = false
        var age = 0f
        var life = 0.86f
        var x = 0f
        var y = 0f
        var vx = 0f
        var vy = 220f
        var tailTime = 0.48f
        var width = 3.2f
        var bright = 1f
    }

    private val targetBands = FloatArray(5)
    private val smoothBands = FloatArray(5)
    private var targetAudioEnergy = 0f
    private var smoothAudioEnergy = 0f
    private var cometDriftAccum = 0f
    private var beatSideFlip = false
    private var hasActiveFibers = false
    private val comets = Array(6) { XComet() }

    // Предвыделенные батч-буферы для 4 быстрых вызовов canvas.drawLines() (0 GC, <0.15 мс на Adreno 610)
    private val cometShadowLines = FloatArray(6 * 4)
    private val cometFarLines = FloatArray(6 * 4)
    private val cometMidLines = FloatArray(6 * 4)
    private val cometHotLines = FloatArray(6 * 4)

    private val fiberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val rng = Random()

    // Плавная окраска корпуса острова под цвет обложки играющего трека / активной карточки
    private var curTintR = 56f
    private var curTintG = 189f
    private var curTintB = 248f
    private var curTintMix = 0f
    private var tintInitialized = false
    private var tintAnimating = false

    // Кисти (100% чистый OLED #000000 как на iPhone 15 Pro / 16 Pro + мягкий SF CornerPathEffect)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sfGlyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        pathEffect = CornerPathEffect(dp(2.6f))
    }
    private val sfPlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        pathEffect = CornerPathEffect(dp(3.8f))
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorOSAssets.COLOR_TEXT_PRIMARY
    }
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorOSAssets.COLOR_TEXT_SECONDARY
    }
    private val chargePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ColorOSAssets.COLOR_SUPERVOOC
    }

    private val driver: SpringDriver = SpringDriver(::onDriverTick)

    private fun onDriverTick(dt: Float, t: Float): Boolean {
        return try {
            onDriverTickInternal(dt, t)
        } catch (err: Throwable) {
            Log.e(TAG, "onDriverTick safely caught", err)
            false
        }
    }

    private fun onDriverTickInternal(dt: Float, t: Float): Boolean {
        animTime = t
        var busy = false
        busy = spW.step(dt) or busy
        busy = spH.step(dt) or busy
        busy = spTop.step(dt) or busy
        busy = spRad.step(dt) or busy
        busy = spAlpha.step(dt) or busy
        busy = spExp.step(dt) or busy
        busy = spDragX.step(dt) or busy
        busy = spDragY.step(dt) or busy
        busy = spDrop.step(dt) or busy
        busy = spShiftX.step(dt) or busy
        busy = spPressScale.step(dt) or busy
        stepAudioAndFibers(dt)
        val camlBusy = if (mode != FluidMode.HIDDEN) stepActiveCaml(dt) else false
        invalidate()

        if (secondary == null && spDrop.value <= 0.01f) {
            renderSecondary = null
            dropletRect.setEmpty()
            dropletHitRect.setEmpty()
        }

        val fxBusy = hasActiveFibers || touchGlowAlpha > 0.01f || waveRippleActive || tintAnimating
        if (!busy && !fxBusy) {
            if (mode == FluidMode.HIDDEN) {
                renderEvent = null
                renderSecondary = null
                hidingFromExpanded = false
                artBmp0 = null
                artShader0 = null
                artBmp1 = null
                artShader1 = null
                cachedSubLayout = null
                cachedSubText = null
                stopClockTicker()
                if (!showIdlePillNow && visibility != View.INVISIBLE) {
                    visibility = View.INVISIBLE
                }
                if (shrinkOnSettle) {
                    shrinkOnSettle = false
                    syncWindowBounds()
                }
            } else if (shrinkOnSettle) {
                shrinkOnSettle = false
                syncWindowBounds()
            }
        }
        val ev = active
        val sec = secondary
        val liveAnim = screenInteractive && windowVisibleNow && !shadeHidden && mode != FluidMode.HIDDEN && (
            camlBusy ||
            (ev != null && (
                (ev.type == FluidType.MEDIA && ev.isPlaying) ||
                    (ev.type == FluidType.CALL && (mode == FluidMode.COMPACT || ev.isIncomingCall)) ||
                    ev.type == FluidType.UNLOCK ||
                    ev.type == FluidType.LOW_BATTERY ||
                    (ev.type == FluidType.RECORDING && !ev.isPaused)
                )) ||
                (mode == FluidMode.COMPACT && sec != null && (
                    (sec.type == FluidType.MEDIA && sec.isPlaying) ||
                        sec.type == FluidType.CALL ||
                        (sec.type == FluidType.RECORDING && !sec.isPaused)
                    ))
            )

        // Адаптивный FPS: 120 Гц для пружин/жестов/волн, 60 Гц для CAML-анимаций и комет, 30 Гц для фонового эквалайзера
        driver.minFrameIntervalNs = when {
            busy || dragging || touchGlowAlpha > 0.01f || waveRippleActive -> 0L
            camlBusy || hasActiveFibers -> 16_000_000L
            liveAnim -> 32_000_000L
            else -> 0L
        }
        return screenInteractive && windowVisibleNow && !shadeHidden && (busy || liveAnim || fxBusy)
    }

    fun isTouchableRegionSupported(): Boolean = touchableRegionSupported

    fun setPrivacyIndicators(cameraActive: Boolean, micActive: Boolean) {
        if (privacyCameraActive == cameraActive && privacyMicActive == micActive) return
        privacyCameraActive = cameraActive
        privacyMicActive = micActive
        if (mode != FluidMode.HIDDEN) {
            wakeDriverIfInteractive()
            invalidate()
        }
    }

    fun recommendedWindowHeight(): Int {
        val topBase = (effectiveCenterY().toInt() - cfg.pillHeightPx / 2).coerceAtLeast(8)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(dp(240f).toInt())
        return min(screenH, topBase + dp(210f).toInt())
    }

    private fun triggerWaveRipple(x: Float, y: Float, color: Int) {
        if (!cfg.liquidGlass || mode == FluidMode.HIDDEN) return
        waveRippleActive = true
        waveRippleX = x
        waveRippleY = y
        waveRippleProg = 0f
        waveRippleColor = color
        driver.minFrameIntervalNs = 0L
        wakeDriverIfInteractive()
    }

    /** Обновление реального FFT-спектра и импульсов удара от AudioSpectrumEngine. */
    fun updateAudioSpectrum(bands: FloatArray, energy: Float, beatImpulse: Float, trebleSpark: Float) {
        val n = min(bands.size, targetBands.size)
        for (i in 0 until n) {
            targetBands[i] = bands[i].coerceIn(0f, 1f)
        }
        targetAudioEnergy = energy.coerceIn(0f, 1f)

        if (cfg.showMusicFireworks && mode != FluidMode.HIDDEN && spAlpha.value > 0.25f) {
            val musicEv = active?.takeIf { it.type == FluidType.MEDIA && it.isPlaying }
            val dropMusicEv = if (musicEv == null && mode == FluidMode.COMPACT) {
                secondary?.takeIf { it.type == FluidType.MEDIA && it.isPlaying }
            } else null

            val hostRect = when {
                musicEv != null && !bodyRect.isEmpty -> bodyRect
                dropMusicEv != null && !dropletRect.isEmpty -> dropletRect
                else -> null
            }
            val sourceEv = musicEv ?: dropMusicEv
            val fromDroplet = (musicEv == null && dropMusicEv != null)

            if (hostRect != null && sourceEv != null && beatImpulse > 0.24f) {
                // В такт музыке вылетают 1–2 длинные чёрно-белые кометы в стиле X
                val count = if (beatImpulse >= 0.62f) 2 else 1
                spawnXCometBurst(hostRect, count, beatImpulse, fromDroplet = fromDroplet)
            }
        }
        if (mode != FluidMode.HIDDEN) {
            wakeDriverIfInteractive()
        }
    }

    private fun stepAudioAndFibers(dt: Float) {
        val ev = active
        val sec = secondary
        val musicPlaying = mode != FluidMode.HIDDEN && (
            (ev != null && ev.type == FluidType.MEDIA && ev.isPlaying) ||
                (mode == FluidMode.COMPACT && sec != null && sec.type == FluidType.MEDIA && sec.isPlaying)
            )

        // ColorOS 17: плавный Touch-Contour Glow и Wave Ripple
        val glowTarget = if (touchDownActive && cfg.liquidGlass) 1f else 0f
        val glowK = 1f - exp(-dt * (if (touchDownActive) 18f else 8.5f))
        touchGlowAlpha += (glowTarget - touchGlowAlpha) * glowK
        if (touchGlowAlpha < 0.005f && !touchDownActive) touchGlowAlpha = 0f

        if (waveRippleActive) {
            waveRippleProg += dt * 1.95f
            if (waveRippleProg >= 1f) {
                waveRippleProg = 1f
                waveRippleActive = false
            }
        }

        // Быстрая атака под удар + плавный спад эквалайзера
        val attackK = 1f - exp(-dt * 26f)
        val decayK = 1f - exp(-dt * 11f)
        for (i in 0 until 5) {
            val tgt = if (musicPlaying) targetBands[i] else 0f
            val cur = smoothBands[i]
            val k = if (tgt > cur) attackK else decayK
            smoothBands[i] = cur + (tgt - cur) * k
        }
        val tgtE = if (musicPlaying) targetAudioEnergy else 0f
        val ek = if (tgtE > smoothAudioEnergy) attackK else decayK
        smoothAudioEnergy += (tgtE - smoothAudioEnergy) * ek

        // Редкая одиночная длинная комета в спокойных местах трека
        if (musicPlaying && cfg.showMusicFireworks && smoothAudioEnergy > 0.14f && spAlpha.value > 0.35f) {
            val interval = (1.15f - smoothAudioEnergy * 0.35f).coerceIn(0.78f, 1.15f)
            cometDriftAccum += dt
            if (cometDriftAccum >= interval) {
                cometDriftAccum = 0f
                val primaryMusic = ev?.takeIf { it.type == FluidType.MEDIA && it.isPlaying }
                val dropMusic = if (primaryMusic == null && mode == FluidMode.COMPACT) {
                    sec?.takeIf { it.type == FluidType.MEDIA && it.isPlaying }
                } else null
                val rect = if (primaryMusic != null) bodyRect else dropletRect
                val src = primaryMusic ?: dropMusic
                if (src != null && !rect.isEmpty) {
                    spawnXComet(rect, strength = 0.42f, fromDroplet = (primaryMusic == null), preferRight = null)
                }
            }
        } else {
            cometDriftAccum = 0f
        }

        // В стандартном 1:1 режиме iPhone корпус всегда чисто чёрный (#000000); цветная окраска только если включён опциональный акрил
        if (!cfg.liquidGlass) {
            curTintMix = 0f
            tintAnimating = false
        } else {
            val tintEv = active ?: renderEvent
            val wantMediaTint = tintEv != null && tintEv.type == FluidType.MEDIA
            val wantGlassAccent = tintEv != null && (
                tintEv.type == FluidType.LIVE_UPDATE ||
                    tintEv.type == FluidType.HOTSPOT ||
                    tintEv.type == FluidType.CALL ||
                    tintEv.type == FluidType.CHARGING ||
                    tintEv.type == FluidType.NAVIGATION ||
                    tintEv.type == FluidType.PRIVACY
                )
            val tintK = 1f - exp(-dt * 9.5f)
            val tgtMix = when {
                wantMediaTint -> 1f
                wantGlassAccent -> 0.42f * spExp.value.coerceIn(0f, 1f) + 0.18f
                else -> 0f
            }
            curTintMix += (tgtMix - curTintMix) * tintK
            var tintMoving = abs(tgtMix - curTintMix) > 0.012f
            if (wantMediaTint || wantGlassAccent) {
                val acc = tintEv.accentColor
                val tr = Color.red(acc).toFloat()
                val tg = Color.green(acc).toFloat()
                val tb = Color.blue(acc).toFloat()
                if (!tintInitialized) {
                    curTintR = tr
                    curTintG = tg
                    curTintB = tb
                    tintInitialized = true
                } else {
                    curTintR += (tr - curTintR) * tintK
                    curTintG += (tg - curTintG) * tintK
                    curTintB += (tb - curTintB) * tintK
                    if (abs(tr - curTintR) > 1.5f || abs(tg - curTintG) > 1.5f || abs(tb - curTintB) > 1.5f) {
                        tintMoving = true
                    }
                }
            }
            tintAnimating = tintMoving
        }

        // Лёгкая физика длинных X-комет (стремительный диагональный полёт + плавное затухание)
        var anyAlive = false
        val drag = exp(-dt * 0.95f)
        for (c in comets) {
            if (!c.active) continue
            c.age += dt
            if (c.age >= c.life) {
                c.active = false
                continue
            }
            c.vx *= drag
            c.vy = c.vy * drag + 42f * dt
            c.x += c.vx * dt
            c.y += c.vy * dt
            anyAlive = true
        }
        hasActiveFibers = anyAlive
    }

    private fun spawnXCometBurst(
        rect: RectF,
        count: Int,
        strength: Float,
        fromDroplet: Boolean
    ) {
        val clamped = count.coerceIn(1, 2)
        if (clamped == 2) {
            spawnXComet(rect, strength, fromDroplet, preferRight = false)
            spawnXComet(rect, strength, fromDroplet, preferRight = true)
        } else {
            beatSideFlip = !beatSideFlip
            spawnXComet(rect, strength, fromDroplet, preferRight = beatSideFlip)
        }
    }

    private fun spawnXComet(
        rect: RectF,
        strength: Float,
        fromDroplet: Boolean,
        preferRight: Boolean?
    ) {
        var slot: XComet? = null
        var oldest = comets[0]
        for (c in comets) {
            if (!c.active) {
                slot = c
                break
            }
            if (c.age / c.life > oldest.age / oldest.life) oldest = c
        }
        val st = slot ?: oldest

        val rightSide = preferRight ?: rng.nextBoolean()
        val padX = (rect.width() * 0.14f).coerceAtLeast(10f)
        val halfSpan = (rect.width() * 0.5f - padX).coerceAtLeast(8f)
        val startX = if (fromDroplet) {
            rect.centerX() + (if (rightSide) 1f else -1f) * rng.nextFloat() * (rect.width() * 0.35f)
        } else if (rightSide) {
            rect.centerX() + rng.nextFloat() * halfSpan
        } else {
            rect.centerX() - rng.nextFloat() * halfSpan
        }
        val startY = rect.bottom - 5f

        val scale = when {
            fromDroplet -> 0.70f
            mode == FluidMode.EXPANDED -> 1.12f
            else -> 1.0f
        }
        val dirSign = if (rightSide) 1f else -1f
        val speedBoost = 0.90f + 0.35f * strength.coerceIn(0f, 1f)

        st.active = true
        st.age = 0f
        st.life = 0.72f + rng.nextFloat() * 0.34f
        st.x = startX
        st.y = startY
        // Стремительный длинный диагональный полёт кометы в стиле X (чёрно-белый монохром)
        st.vx = dirSign * (115f + rng.nextFloat() * 105f) * scale * speedBoost
        st.vy = (210f + rng.nextFloat() * 115f) * scale * speedBoost
        // Длинный грациозный хвост (~180–340 px)
        st.tailTime = (0.44f + rng.nextFloat() * 0.18f) * scale
        st.width = (2.8f + rng.nextFloat() * 1.1f) * (if (fromDroplet) 0.85f else 1f)
        st.bright = 0.88f + 0.12f * strength.coerceIn(0f, 1f)
        hasActiveFibers = true
    }

    /**
     * Длинные чёрно-белые кометы в палитре X (Twitter): #000000 контрастная подложка,
     * #71767B → #E7E9EA → #FFFFFF длинный угасающий шлейф.
     * Рисуется батчами через drawLines() — минимум вызовов GPU, 0 аллокаций, без лагов.
     */
    private fun drawXComets(canvas: Canvas, masterAlpha: Float) {
        if (!hasActiveFibers || masterAlpha <= 0.01f) return

        var count = 0
        var envSum = 0f
        var avgWidth = 0f

        val viewH = height.toFloat().coerceAtLeast(600f)
        for (st in comets) {
            if (!st.active) continue
            val u = (st.age / st.life).coerceIn(0f, 1f)
            val fadeIn = (u / 0.09f).coerceIn(0f, 1f)
            val inv = (1f - u).coerceIn(0f, 1f)
            val fadeOut = inv * inv * (0.40f + 0.60f * inv)
            // Плавное затухание у нижней границы окна, чтобы хвосты комет НИКОГДА не обрезались резко
            val edgeFade = ((viewH - 24f - st.y) / 110f).coerceIn(0f, 1f)
            val env = fadeIn * fadeOut * edgeFade * st.bright * masterAlpha
            if (env <= 0.015f) continue

            // Хвост постепенно вытягивается в начале и мягко тает в конце полёта
            val stretch = (0.35f + 0.65f * (u * 3.2f).coerceIn(0f, 1f)) * (0.42f + 0.58f * inv)
            val tailFactor = st.tailTime * stretch
            val tx = st.vx * tailFactor
            val ty = st.vy * tailFactor

            val x0 = st.x
            val y0 = st.y.coerceAtMost(viewH - 12f)
            val x1 = x0 - tx * 0.24f
            val y1 = (y0 - ty * 0.24f).coerceAtMost(viewH - 12f)
            val x2 = x0 - tx * 0.58f
            val y2 = (y0 - ty * 0.58f).coerceAtMost(viewH - 12f)
            val x3 = x0 - tx
            val y3 = (y0 - ty).coerceAtMost(viewH - 12f)

            val base = count shl 2
            // 1) Контрастная чёрная X-подложка под передней частью кометы (чтобы сияла даже на белом фоне!)
            cometShadowLines[base] = x2
            cometShadowLines[base + 1] = y2
            cometShadowLines[base + 2] = x0
            cometShadowLines[base + 3] = y0

            // 2) Дальний длинный серый шлейф (#71767B)
            cometFarLines[base] = x3
            cometFarLines[base + 1] = y3
            cometFarLines[base + 2] = x2
            cometFarLines[base + 3] = y2

            // 3) Средний серебристый шлейф (#E7E9EA)
            cometMidLines[base] = x2
            cometMidLines[base + 1] = y2
            cometMidLines[base + 2] = x1
            cometMidLines[base + 3] = y1

            // 4) Ослепительная чисто-белая передняя часть (#FFFFFF)
            cometHotLines[base] = x1
            cometHotLines[base + 1] = y1
            cometHotLines[base + 2] = x0
            cometHotLines[base + 3] = y0

            envSum += env
            avgWidth += st.width
            count++
        }

        if (count == 0) return
        val pts = count shl 2
        val meanEnv = (envSum / count).coerceIn(0f, 1f)
        val wBase = avgWidth / count

        // Батч 1: глубокая чёрная X-тень вдоль головы и середины шлейфа (высокий контраст X B&W)
        fiberPaint.color = ColorOSAssets.COLOR_X_BLACK
        fiberPaint.alpha = (meanEnv * 145f).toInt().coerceIn(0, 255)
        fiberPaint.strokeWidth = wBase * 2.15f
        canvas.drawLines(cometShadowLines, 0, pts, fiberPaint)

        // Батч 2: дальний длинный угасающий шлейф (X Gray #71767B)
        fiberPaint.color = ColorOSAssets.COLOR_X_GRAY
        fiberPaint.alpha = (meanEnv * 110f).toInt().coerceIn(0, 255)
        fiberPaint.strokeWidth = wBase * 0.45f
        canvas.drawLines(cometFarLines, 0, pts, fiberPaint)

        // Батч 3: средний серебристый шлейф (X Silver #E7E9EA)
        fiberPaint.color = ColorOSAssets.COLOR_X_SILVER
        fiberPaint.alpha = (meanEnv * 195f).toInt().coerceIn(0, 255)
        fiberPaint.strokeWidth = wBase * 0.78f
        canvas.drawLines(cometMidLines, 0, pts, fiberPaint)

        // Батч 4: ярко-белый сердечник кометы (X White #FFFFFF)
        fiberPaint.color = ColorOSAssets.COLOR_X_WHITE
        fiberPaint.alpha = (meanEnv * 255f).toInt().coerceIn(0, 255)
        fiberPaint.strokeWidth = wBase * 1.12f
        canvas.drawLines(cometHotLines, 0, pts, fiberPaint)

        // Яркие чисто-белые головки комет с плавным затуханием
        for (st in comets) {
            if (!st.active) continue
            val u = (st.age / st.life).coerceIn(0f, 1f)
            val fadeIn = (u / 0.09f).coerceIn(0f, 1f)
            val inv = (1f - u).coerceIn(0f, 1f)
            val edgeFade = ((viewH - 24f - st.y) / 110f).coerceIn(0f, 1f)
            val env = fadeIn * (inv * inv * (0.40f + 0.60f * inv)) * edgeFade * st.bright * masterAlpha
            if (env <= 0.015f) continue
            val headR = st.width * (0.55f + 0.50f * inv)
            fillPaint.color = ColorOSAssets.COLOR_X_WHITE
            fillPaint.alpha = (env * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(st.x, st.y.coerceAtMost(viewH - 12f), headR, fillPaint)
        }
    }

    private fun notifyVisibility(activeNow: Boolean) {
        if (visibilityReported == activeNow) return
        visibilityReported = activeNow
        onVisibilityActiveChanged?.invoke(activeNow)
    }

    fun setStackState(sec: FluidEvent?, others: List<FluidEvent>, count: Int, index: Int) {
        val prevSec = secondary
        secondary = sec
        if (sec != null) {
            renderSecondary = sec
            syncCamlForEvent(sec)
        }
        stackedOthers = others
        liveCount = count
        liveIndex = index

        val wantDrop = (mode == FluidMode.COMPACT && sec != null)
        spDrop.target = if (wantDrop) 1f else 0f
        spShiftX.target = if (wantDrop) -(cfg.pillHeightPx * 0.24f) else 0f

        if ((prevSec == null) != (sec == null) && mode == FluidMode.COMPACT) {
            spW.target = compactWidthFor(active)
            updateTouchableRegion()
            syncWindowBounds()
        }
        if (mode != FluidMode.HIDDEN) {
            wakeDriverIfInteractive()
            invalidate()
        }
    }

    private fun syncClockTicker() {
        val ev = active
        val needTick = screenInteractive && windowVisibleNow && !shadeHidden && mode != FluidMode.HIDDEN && ev != null && ev.chronometerEnabled
        if (needTick && !clockTicking) {
            clockTicking = true
            removeCallbacks(clockTicker)
            postDelayed(clockTicker, 1000L)
        } else if (!needTick && clockTicking) {
            stopClockTicker()
        }
    }

    private fun stopClockTicker() {
        clockTicking = false
        removeCallbacks(clockTicker)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        touchableRegionSupported = installTouchableInsetsListener()
        measureHardwareCutout()
        updateTouchableRegion(forceLayout = true)
        syncWindowBounds()
        syncClockTicker()
    }

    override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
        val res = super.onApplyWindowInsets(insets)
        val m = TapasDeviceProfile.measureCutout(insets.displayCutout, screenW, cfg.centerYPx)
        if (!m.detected && measuredCutoutY > 0f) {
            measuredCutoutY = -1f
            if (cfg.autoCutoutAlign) {
                if (mode != FluidMode.HIDDEN || showIdlePillNow) applyTargets(previousMode = mode)
                else spTop.snapTo(effectiveCenterY() - cameraDia / 2f)
                updateTouchableRegion(forceLayout = true)
            }
        } else if (m.detected && abs(measuredCutoutY - m.centerYPx) > 0.5f) {
            measuredCutoutY = m.centerYPx
            if (cfg.autoCutoutAlign) {
                if (mode != FluidMode.HIDDEN || showIdlePillNow) applyTargets(previousMode = mode)
                else spTop.snapTo(effectiveCenterY() - cameraDia / 2f)
                updateTouchableRegion(forceLayout = true)
            }
        }
        return res
    }

    private fun measureHardwareCutout() {
        runCatching {
            val m = TapasDeviceProfile.measureCutout(rootWindowInsets?.displayCutout, screenW, cfg.centerYPx)
            if (m.detected) {
                measuredCutoutY = m.centerYPx
                Log.i(TAG, "Tapas cutout auto-aligned: centerY=${m.centerYPx}px (cutout=${m.cutoutWidthPx}x${m.cutoutHeightPx})")
            }
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        resetTouchState()
        removeCallbacks(unlockSleepTask)
        unlockOpenedForCurrent = false
        lastRingerModeForCa = -1
        lastMediaPlayingForLottie = null
        torchLottieTriggered = false
        hotspotLottieTriggered = false
        stopAllColorOsLotties()
        artBmp0 = null
        artShader0 = null
        artBmp1 = null
        artShader1 = null
        cachedSubLayout = null
        cachedSubText = null
        driver.stop()
        stopClockTicker()
        removeTouchableInsetsListener()
    }

    fun setIdlePillAllowed(allowed: Boolean) {
        if (idlePillAllowed == allowed) return
        idlePillAllowed = allowed
        if (mode == FluidMode.HIDDEN) {
            if (showIdlePillNow) {
                if (visibility != View.VISIBLE) visibility = View.VISIBLE
                if (spAlpha.value <= 0.02f) {
                    spW.snapTo(cameraDia)
                    spH.snapTo(cameraDia)
                    spTop.snapTo(effectiveCenterY() - cameraDia / 2f)
                    spRad.snapTo(cameraDia / 2f)
                    spAlpha.snapTo(0f)
                }
            }
            updateTouchableRegion()
            syncWindowBounds()
            applyTargets(previousMode = FluidMode.HIDDEN)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) {
            cachedGrad = null
            cachedTouchGrad = null
            updateTouchableRegion(forceLayout = false)
            if (mode != FluidMode.HIDDEN || renderEvent != null || showIdlePillNow) {
                invalidate()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        cachedGrad = null
        cachedTouchGrad = null
        cachedSubLayout = null
        updateTouchableRegion(forceLayout = true)
        syncWindowBounds()
        if (mode != FluidMode.HIDDEN || showIdlePillNow) {
            applyTargets(previousMode = mode)
        }
    }

    private fun installTouchableInsetsListener(): Boolean {
        if (!canUseInternalInsets) return false
        removeTouchableInsetsListener()
        return runCatching {
            val vto = viewTreeObserver
            val listenerCls = Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
            val infoCls = Class.forName("android.view.ViewTreeObserver\$InternalInsetsInfo")
            val touchableRegionField = infoCls.getField("touchableRegion")
            val setTouchableInsetsMethod = infoCls.getMethod("setTouchableInsets", Int::class.javaPrimitiveType)
            val touchableInsetsRegionConst = infoCls.getField("TOUCHABLE_INSETS_REGION").getInt(null)

            val proxy = Proxy.newProxyInstance(
                listenerCls.classLoader,
                arrayOf(listenerCls)
            ) { proxyObj, method, args ->
                when (method.name) {
                    "onComputeInternalInsets" -> {
                        if (args != null && args.isNotEmpty()) {
                            val info = args[0]
                            val region = touchableRegionField.get(info) as? Region
                            if (region != null) {
                                if (touchableRect.isEmpty) {
                                    region.setEmpty()
                                } else {
                                    region.set(touchableRect)
                                }
                                setTouchableInsetsMethod.invoke(info, touchableInsetsRegionConst)
                            }
                        }
                        null
                    }
                    "equals" -> proxyObj === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "toString" -> "FluidCloudInsetsListener"
                    else -> null
                }
            }

            val addMethod = ViewTreeObserver::class.java.getMethod("addOnComputeInternalInsetsListener", listenerCls)
            addMethod.invoke(vto, proxy)
            insetsListenerProxy = proxy
            insetsListenerClass = listenerCls
            Log.i(TAG, "OnComputeInternalInsetsListener active (zero-resize mode)")
            true
        }.onFailure {
            Log.w(TAG, "OnComputeInternalInsetsListener failed, falling back to layout bounds: ${it.message}")
        }.getOrDefault(false)
    }

    private fun removeTouchableInsetsListener() {
        val proxy = insetsListenerProxy ?: return
        val cls = insetsListenerClass ?: return
        runCatching {
            val rm = ViewTreeObserver::class.java.getMethod("removeOnComputeInternalInsetsListener", cls)
            rm.invoke(viewTreeObserver, proxy)
        }
        insetsListenerProxy = null
        insetsListenerClass = null
    }

    private fun updateTouchableRegion(forceLayout: Boolean = false) {
        if (shadeHidden) {
            nextTouchRect.setEmpty()
            if (touchableRect != nextTouchRect || forceLayout) {
                touchableRect.setEmpty()
                if (touchableRegionSupported && isAttachedToWindow) {
                    requestLayout()
                }
            }
            return
        }
        val centerX = (if (width > 0) width else screenW) / 2f
        val compactH = cfg.pillHeightPx.toFloat()
        val topBase = (effectiveCenterY() - compactH / 2f).coerceAtLeast(dp(6f))

        when (mode) {
            FluidMode.HIDDEN -> {
                if (showIdlePillNow) {
                    val w = idlePillWidth
                    nextTouchRect.set(
                        (centerX - w / 2f - dp(6f)).toInt().coerceAtLeast(0),
                        (topBase - dp(4f)).toInt().coerceAtLeast(0),
                        (centerX + w / 2f + dp(6f)).toInt().coerceAtMost(screenW),
                        (topBase + compactH + dp(8f)).toInt()
                    )
                } else {
                    nextTouchRect.setEmpty()
                }
            }
            FluidMode.COMPACT -> {
                val w = compactWidthFor(active)
                val hasDrop = (secondary != null)
                val shift = if (hasDrop) -(compactH * 0.24f) else 0f
                val extraRight = if (hasDrop) (dropletGap + compactH + dp(12f)) else dp(10f)
                nextTouchRect.set(
                    (centerX + shift - w / 2f - dp(10f)).toInt().coerceAtLeast(0),
                    (topBase - dp(6f)).toInt().coerceAtLeast(0),
                    (centerX + shift + w / 2f + extraRight).toInt().coerceAtMost(screenW),
                    (topBase + compactH + dp(12f)).toInt()
                )
            }
            FluidMode.EXPANDED -> {
                val w = expandedWidthPx()
                val h = expandedHeightFor(active)
                nextTouchRect.set(
                    (centerX - w / 2f - dp(6f)).toInt().coerceAtLeast(0),
                    (topBase - dp(6f)).toInt().coerceAtLeast(0),
                    (centerX + w / 2f + dp(6f)).toInt().coerceAtMost(screenW),
                    (topBase + h + dp(12f)).toInt()
                )
            }
        }

        if (touchableRect != nextTouchRect || forceLayout) {
            touchableRect.set(nextTouchRect)
            if (touchableRegionSupported && isAttachedToWindow) {
                requestLayout()
            }
        }
    }

    fun applyConfig(next: FluidConfig) {
        cfg = next
        if (!next.showMusicFireworks) {
            for (c in comets) c.active = false
            hasActiveFibers = false
        }
        refreshFonts()
        cachedGrad = null
        cachedTouchGrad = null
        cachedSubLayout = null
        if (mode == FluidMode.HIDDEN && showIdlePillNow && visibility != View.VISIBLE) {
            visibility = View.VISIBLE
        }
        updateTouchableRegion(forceLayout = true)
        syncWindowBounds()
        if (mode != FluidMode.HIDDEN || showIdlePillNow) {
            applyTargets(previousMode = mode)
        } else {
            spTop.snapTo(effectiveCenterY() - cameraDia / 2f)
        }
    }

    fun refreshFonts() {
        titlePaint.typeface = ColorOSAssets.sansBold
        titlePaint.letterSpacing = -0.015f
        subPaint.typeface = ColorOSAssets.sansMedium
        subPaint.fontFeatureSettings = "tnum"
        chargePaint.typeface = ColorOSAssets.chargeFont
        chargePaint.fontFeatureSettings = "tnum"
    }

    fun bind(event: FluidEvent?, expand: Boolean = false) {
        refreshFonts()
        val prevMode = mode
        val canExpand = event != null && event.type != FluidType.RINGER && event.type != FluidType.UNLOCK
        val nextMode = when {
            event == null -> FluidMode.HIDDEN
            expand && canExpand -> FluidMode.EXPANDED
            else -> FluidMode.COMPACT
        }

        if (nextMode == FluidMode.HIDDEN) {
            stopClockTicker()
            resetTouchState()
            removeCallbacks(unlockSleepTask)
            unlockOpenedForCurrent = false
            lastRingerModeForCa = -1
            lastMediaPlayingForLottie = null
            torchLottieTriggered = false
            hotspotLottieTriggered = false
            stopAllColorOsLotties()
            caFlashlightLeading?.let { if (it.currentState != "OFF") it.setState("OFF", animated = false) }
            caFlashlightExpanded?.let { if (it.currentState != "OFF") it.setState("OFF", animated = false) }
            notifyVisibility(false)
            if (prevMode == FluidMode.HIDDEN && renderEvent == null && !showIdlePillNow && spAlpha.value <= 0.01f) {
                active = null
                if (visibility != View.INVISIBLE) visibility = View.INVISIBLE
                return
            }
            hidingFromExpanded = (prevMode == FluidMode.EXPANDED || spExp.value > 0.35f)
            active = null
            mode = FluidMode.HIDDEN
            if (!showIdlePillNow) {
                bodyRect.setEmpty()
                compactHitRect.setEmpty()
            } else if (visibility != View.VISIBLE) {
                visibility = View.VISIBLE
            }
            dropletRect.setEmpty()
            dropletHitRect.setEmpty()
            shrinkOnSettle = !touchableRegionSupported && !showIdlePillNow
            updateTouchableRegion()
            val touchNow = !shadeHidden && showIdlePillNow
            if (touchableRegionSupported) {
                onRequestWindowBounds?.invoke(screenW, recommendedWindowHeight(), false, touchNow)
            } else if (showIdlePillNow) {
                syncWindowBounds()
            } else {
                onRequestWindowBounds?.invoke(width.coerceAtLeast(2), height.coerceAtLeast(2), false, false)
            }
            if (!screenInteractive || !windowVisibleNow || shadeHidden) {
                // Если экран выключен/шторка открыта — не оставляем пружины на полпути
                if (!showIdlePillNow) {
                    spAlpha.snapTo(0f)
                    spExp.snapTo(0f)
                    spDrop.snapTo(0f)
                    renderEvent = null
                    renderSecondary = null
                    hidingFromExpanded = false
                    visibility = View.INVISIBLE
                    if (shrinkOnSettle) {
                        shrinkOnSettle = false
                        syncWindowBounds()
                    }
                } else {
                    val compactH = cfg.pillHeightPx.toFloat()
                    val compactTop = (effectiveCenterY() - compactH / 2f).coerceAtLeast(dp(6f))
                    spW.snapTo(idlePillWidth)
                    spH.snapTo(compactH)
                    spTop.snapTo(compactTop)
                    spRad.snapTo(compactH / 2f)
                    spAlpha.snapTo(1f)
                    spExp.snapTo(0f)
                    spDrop.snapTo(0f)
                    spShiftX.snapTo(0f)
                    renderEvent = null
                    renderSecondary = null
                }
                invalidate()
            } else {
                applyTargets(previousMode = prevMode)
            }
            return
        }

        val prevEv = active
        resetTouchState()
        val wasFullyHidden = (prevMode == FluidMode.HIDDEN && !showIdlePillNow && (renderEvent == null || spAlpha.value <= 0.02f))
        if (wasFullyHidden) {
            spW.snapTo(cameraDia)
            spH.snapTo(cameraDia)
            spTop.snapTo(effectiveCenterY() - cameraDia / 2f)
            spRad.snapTo(cameraDia / 2f)
            spAlpha.snapTo(0f)
            spExp.snapTo(0f)
            spDragX.snapTo(0f)
            spDragY.snapTo(0f)
            spDrop.snapTo(0f)
            spShiftX.snapTo(0f)
            spPressScale.snapTo(1f)
            if (cfg.liquidGlass && event != null && event.type == FluidType.MEDIA) {
                curTintR = Color.red(event.accentColor).toFloat()
                curTintG = Color.green(event.accentColor).toFloat()
                curTintB = Color.blue(event.accentColor).toFloat()
                curTintMix = 1f
                tintInitialized = true
            }
        }

        if (event?.type != FluidType.UNLOCK && secondary?.type != FluidType.UNLOCK && unlockOpenedForCurrent) {
            removeCallbacks(unlockSleepTask)
            unlockOpenedForCurrent = false
        }
        if (event?.type != FluidType.RINGER && secondary?.type != FluidType.RINGER) {
            lastRingerModeForCa = -1
        }
        if (event?.type != FluidType.MEDIA && secondary?.type != FluidType.MEDIA) {
            lastMediaPlayingForLottie = null
            cosVoiceprint?.stopAt(0f)
            cosPlayTrans?.stopAt(1f)
            cosPauseTrans?.stopAt(1f)
        }
        if (event?.type != FluidType.TORCH && secondary?.type != FluidType.TORCH) {
            torchLottieTriggered = false
            if (prevEv?.type == FluidType.TORCH) {
                caFlashlightLeading?.let { if (it.currentState != "OFF") it.setState("OFF", animated = false) }
                caFlashlightExpanded?.let { if (it.currentState != "OFF") it.setState("OFF", animated = false) }
            }
        }
        if (event?.type != FluidType.HOTSPOT && secondary?.type != FluidType.HOTSPOT) {
            hotspotLottieTriggered = false
        }
        active = event
        renderEvent = event
        syncCamlForEvent(event)
        syncCamlForEvent(secondary)
        hidingFromExpanded = false
        mode = nextMode
        shrinkOnSettle = false
        if (visibility != View.VISIBLE) {
            visibility = View.VISIBLE
        }
        notifyVisibility(true)
        updateTouchableRegion()
        syncWindowBounds()
        syncClockTicker()
        applyTargets(previousMode = prevMode)
        if (!wasFullyHidden && event != null && prevEv != null && event.type == FluidType.MEDIA && prevEv.title != event.title && !bodyRect.isEmpty) {
            triggerWaveRipple(bodyRect.centerX(), bodyRect.centerY(), event.accentColor)
        }
    }

    fun updateInPlace(event: FluidEvent) {
        val prevTitle = active?.title
        val prevAccent = active?.accentColor
        active = event
        renderEvent = event
        syncCamlForEvent(event)
        syncCamlForEvent(secondary)
        if (prevTitle != null && prevTitle != event.title && event.type == FluidType.MEDIA && !bodyRect.isEmpty) {
            triggerWaveRipple(bodyRect.centerX(), bodyRect.centerY(), event.accentColor)
        }
        if (mode == FluidMode.COMPACT) {
            val nextW = compactWidthFor(event)
            if (abs(spW.target - nextW) > 1f) {
                spW.target = nextW
                updateTouchableRegion()
                syncWindowBounds()
            }
        } else if (mode == FluidMode.EXPANDED) {
            val nextH = expandedHeightFor(event)
            val nextRad = expandedRadiusFor(event, nextH)
            if (abs(spH.target - nextH) > 1f || abs(spRad.target - nextRad) > 1f) {
                spH.target = nextH
                spRad.target = nextRad
                updateTouchableRegion()
                syncWindowBounds()
            }
        }
        syncClockTicker()
        if (prevAccent != null && prevAccent != event.accentColor) {
            driver.minFrameIntervalNs = 0L
        }
        wakeDriverIfInteractive()
        invalidate()
    }

    fun setExpanded(expand: Boolean) {
        val ev = active ?: return
        if (expand && (ev.type == FluidType.RINGER || ev.type == FluidType.UNLOCK)) return
        val next = if (expand) FluidMode.EXPANDED else FluidMode.COMPACT
        if (mode == next) return
        val prevMode = mode
        mode = next
        hidingFromExpanded = false
        resetTouchState()
        Log.i(TAG, "setExpanded($expand) key=${ev.key} type=${ev.type}")
        updateTouchableRegion()
        if (touchableRegionSupported) {
            shrinkOnSettle = false
            syncWindowBounds()
        } else if (expand) {
            shrinkOnSettle = false
            syncWindowBounds()
        } else {
            shrinkOnSettle = true
        }
        syncClockTicker()
        if (expand) taptic.expand() else taptic.collapse()
        applyTargets(previousMode = prevMode)
    }

    fun currentMode(): FluidMode = mode
    fun currentEvent(): FluidEvent? = active

    private fun compactWidthFor(ev: FluidEvent?): Float {
        val hideSb = cfg.hideStatusBarIcons
        val hasDrop = (secondary != null)
        val refW = portraitRefW
        // Компактные пропорции под небольшой вырез Redmi Note 12 4G (tapas, 1080x2400), стабильны в landscape
        val raw = if (hideSb) {
            when (ev?.type) {
                FluidType.PRIVACY -> TapasDeviceProfile.ptToPx(74f, refW)
                FluidType.UNLOCK -> TapasDeviceProfile.ptToPx(112f, refW)
                FluidType.TORCH -> TapasDeviceProfile.ptToPx(146f, refW)
                FluidType.MEDIA -> TapasDeviceProfile.ptToPx(160f, refW)
                FluidType.TIMER -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.RECORDING -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.HOTSPOT -> TapasDeviceProfile.ptToPx(160f, refW)
                FluidType.PROGRESS -> TapasDeviceProfile.ptToPx(160f, refW)
                FluidType.BLUETOOTH -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.RINGER -> TapasDeviceProfile.ptToPx(170f, refW)
                FluidType.LOW_BATTERY -> TapasDeviceProfile.ptToPx(178f, refW)
                FluidType.CHARGING -> TapasDeviceProfile.ptToPx(178f, refW)
                FluidType.CALL -> TapasDeviceProfile.ptToPx(180f, refW)
                FluidType.NAVIGATION -> TapasDeviceProfile.ptToPx(176f, refW)
                FluidType.LIVE_UPDATE -> TapasDeviceProfile.ptToPx(176f, refW)
                FluidType.NOTIFICATION -> if (hasDrop) TapasDeviceProfile.ptToPx(182f, refW) else TapasDeviceProfile.ptToPx(206f, refW)
                null -> cameraDia
            }
        } else {
            when (ev?.type) {
                FluidType.PRIVACY -> TapasDeviceProfile.ptToPx(70f, refW)
                FluidType.UNLOCK -> TapasDeviceProfile.ptToPx(102f, refW)
                FluidType.TORCH -> TapasDeviceProfile.ptToPx(138f, refW)
                FluidType.MEDIA -> TapasDeviceProfile.ptToPx(148f, refW)
                FluidType.TIMER -> TapasDeviceProfile.ptToPx(150f, refW)
                FluidType.RECORDING -> TapasDeviceProfile.ptToPx(150f, refW)
                FluidType.HOTSPOT -> TapasDeviceProfile.ptToPx(150f, refW)
                FluidType.PROGRESS -> TapasDeviceProfile.ptToPx(150f, refW)
                FluidType.BLUETOOTH -> TapasDeviceProfile.ptToPx(152f, refW)
                FluidType.RINGER -> TapasDeviceProfile.ptToPx(158f, refW)
                FluidType.LOW_BATTERY -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.CHARGING -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.CALL -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.NAVIGATION -> TapasDeviceProfile.ptToPx(162f, refW)
                FluidType.LIVE_UPDATE -> TapasDeviceProfile.ptToPx(162f, refW)
                FluidType.NOTIFICATION -> TapasDeviceProfile.ptToPx(180f, refW)
                null -> cameraDia
            }
        }
        val cap = when {
            hideSb && hasDrop -> (screenW - cfg.pillHeightPx - dp(44f)).coerceAtMost(dp(194f))
            hideSb -> (screenW - dp(44f)).coerceAtMost(dp(228f))
            ev?.type == FluidType.NOTIFICATION -> (screenW - dp(76f)).coerceIn(dp(160f), dp(218f))
            else -> (screenW * 0.44f).coerceAtMost(dp(174f))
        }
        return raw.coerceAtMost(cap)
    }

    private fun expandedWidthPx(): Float =
        min(screenW - dp(22f), TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_EXPANDED_WIDTH_PT, portraitRefW))

    private fun expandedHeightFor(ev: FluidEvent?): Float = when (ev?.type) {
        FluidType.MEDIA -> dp(172f)
        FluidType.NOTIFICATION -> dp(140f)
        FluidType.NAVIGATION -> dp(138f)
        FluidType.LIVE_UPDATE -> dp(150f)
        FluidType.PROGRESS -> dp(146f)
        FluidType.HOTSPOT -> dp(86f)
        FluidType.CALL -> dp(86f)
        FluidType.TIMER -> dp(86f)
        FluidType.RECORDING -> dp(86f)
        FluidType.BLUETOOTH -> dp(84f)
        FluidType.TORCH -> dp(86f)
        FluidType.LOW_BATTERY -> dp(82f)
        FluidType.UNLOCK -> dp(80f)
        FluidType.PRIVACY -> dp(80f)
        FluidType.CHARGING -> dp(74f)
        else -> dp(86f)
    }

    private fun expandedRadiusFor(ev: FluidEvent?, expH: Float): Float {
        return when (ev?.type) {
            FluidType.CALL,
            FluidType.TIMER,
            FluidType.RECORDING,
            FluidType.BLUETOOTH,
            FluidType.TORCH,
            FluidType.HOTSPOT,
            FluidType.LOW_BATTERY,
            FluidType.UNLOCK,
            FluidType.PRIVACY,
            FluidType.CHARGING -> min(expH * 0.5f, TapasDeviceProfile.ptToPx(44f, portraitRefW))
            else -> TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_EXPANDED_CORNER_RADIUS_PT, portraitRefW)
        }
    }

    private fun syncWindowBounds() {
        val maxH = recommendedWindowHeight()
        if (shadeHidden) {
            if (touchableRegionSupported) {
                onRequestWindowBounds?.invoke(screenW, maxH, false, false)
            } else {
                onRequestWindowBounds?.invoke(2, 2, false, false)
            }
            return
        }
        if (touchableRegionSupported) {
            when (mode) {
                FluidMode.HIDDEN -> onRequestWindowBounds?.invoke(screenW, maxH, false, showIdlePillNow)
                FluidMode.COMPACT -> onRequestWindowBounds?.invoke(screenW, maxH, false, true)
                FluidMode.EXPANDED -> onRequestWindowBounds?.invoke(screenW, maxH, true, true)
            }
            return
        }

        val topBase = (effectiveCenterY().toInt() - cfg.pillHeightPx / 2).coerceAtLeast(8)
        when (mode) {
            FluidMode.HIDDEN -> {
                if (showIdlePillNow) {
                    val w = (idlePillWidth + dp(20f)).toInt().coerceAtMost(screenW)
                    val h = topBase + cfg.pillHeightPx + dp(16f).toInt()
                    onRequestWindowBounds?.invoke(w, h, false, true)
                } else {
                    onRequestWindowBounds?.invoke(2, 2, false, false)
                }
            }
            FluidMode.COMPACT -> {
                val dropExtra = if (secondary != null) (dropletGap + cfg.pillHeightPx + dp(16f)) else 0f
                val w = (compactWidthFor(active) + dp(28f) + dropExtra).toInt().coerceAtMost(screenW)
                val h = topBase + cfg.pillHeightPx + dp(20f).toInt()
                onRequestWindowBounds?.invoke(w, h, false, true)
            }
            FluidMode.EXPANDED -> {
                val h = topBase + expandedHeightFor(active).toInt() + dp(30f).toInt()
                onRequestWindowBounds?.invoke(screenW, h, true, true)
            }
        }
    }

    private fun applyTargets(previousMode: FluidMode = mode) {
        val compactH = cfg.pillHeightPx.toFloat()
        val cyHardware = effectiveCenterY()
        val compactTop = (cyHardware - compactH / 2f).coerceAtLeast(dp(6f))

        when (mode) {
            FluidMode.HIDDEN -> {
                if (showIdlePillNow) {
                    // 1:1 iPhone Dynamic Island: упругое сворачивание обратно в постоянную чёрную капсулу
                    spW.configure(390f, 0.75f)
                    spH.configure(390f, 0.77f)
                    spTop.configure(410f, 0.84f)
                    spRad.configure(390f, 0.78f)
                    spExp.configure(460f, 0.90f)
                    spAlpha.configure(460f, 0.95f)
                    spDragX.configure(520f, 0.82f)
                    spDragY.configure(520f, 0.82f)
                    spDrop.configure(440f, 0.90f)
                    spShiftX.configure(420f, 0.88f)

                    spW.target = idlePillWidth
                    spH.target = compactH
                    spTop.target = compactTop
                    spRad.target = compactH / 2f
                    spAlpha.target = 1f
                    spExp.target = 0f
                    spDragX.target = 0f
                    spDragY.target = 0f
                    spDrop.target = 0f
                    spShiftX.target = 0f
                } else {
                    spW.configure(460f, 0.94f)
                    spH.configure(460f, 0.94f)
                    spTop.configure(460f, 0.95f)
                    spRad.configure(460f, 0.94f)
                    spExp.configure(500f, 0.96f)
                    spAlpha.configure(380f, 1.0f)
                    spDragX.configure(520f, 0.92f)
                    spDragY.configure(520f, 0.92f)
                    spDrop.configure(460f, 0.94f)
                    spShiftX.configure(460f, 0.94f)

                    spW.target = cameraDia
                    spH.target = cameraDia
                    spTop.target = cyHardware - cameraDia / 2f
                    spRad.target = cameraDia / 2f
                    spAlpha.target = 0f
                    spExp.target = 0f
                    spDragX.target = 0f
                    spDragY.target = 0f
                    spDrop.target = 0f
                    spShiftX.target = 0f
                }
            }
            FluidMode.COMPACT -> {
                // Фирменная упругая пружина Apple Dynamic Island (лёгкий органический отскок)
                if (previousMode == FluidMode.EXPANDED) {
                    spW.configure(410f, 0.79f)
                    spH.configure(410f, 0.79f)
                    spTop.configure(420f, 0.84f)
                    spRad.configure(410f, 0.80f)
                    spExp.configure(440f, 0.86f)
                } else {
                    spW.configure(370f, 0.72f)
                    spH.configure(370f, 0.74f)
                    spTop.configure(400f, 0.80f)
                    spRad.configure(370f, 0.76f)
                    spExp.configure(380f, 0.80f)
                }
                spAlpha.configure(500f, 0.95f)
                spDragX.configure(480f, 0.74f)
                spDragY.configure(480f, 0.72f)
                spDrop.configure(320f, 0.72f)
                spShiftX.configure(340f, 0.78f)

                val wantDrop = (secondary != null)
                spW.target = compactWidthFor(active)
                spH.target = compactH
                spTop.target = compactTop
                spRad.target = compactH / 2f
                spAlpha.target = 1f
                spExp.target = 0f
                spDrop.target = if (wantDrop) 1f else 0f
                spShiftX.target = if (wantDrop) -(compactH * 0.24f) else 0f
            }
            FluidMode.EXPANDED -> {
                // Мягкое «жидкое» раскрытие iPhone Dynamic Island (dampingRatio 0.73)
                spW.configure(340f, 0.73f)
                spH.configure(340f, 0.73f)
                spTop.configure(390f, 0.84f)
                spRad.configure(340f, 0.76f)
                spExp.configure(330f, 0.78f)
                spAlpha.configure(500f, 0.95f)
                spDragX.configure(480f, 0.74f)
                spDragY.configure(480f, 0.72f)
                spDrop.configure(440f, 0.88f)
                spShiftX.configure(390f, 0.84f)

                val expH = expandedHeightFor(active)
                spW.target = expandedWidthPx()
                spH.target = expH
                spTop.target = compactTop
                spRad.target = expandedRadiusFor(active, expH)
                spAlpha.target = 1f
                spExp.target = 1f
                spDrop.target = 0f
                spShiftX.target = 0f
            }
        }
        driver.minFrameIntervalNs = 0L
        wakeDriverIfInteractive()
    }

    private fun liveClockText(ev: FluidEvent): String {
        if (ev.chronometerEnabled && ev.chronometerBaseEpochMs > 0L) {
            val now = System.currentTimeMillis()
            val ms = if (ev.chronometerCountDown) {
                (ev.chronometerBaseEpochMs - now).coerceAtLeast(0L)
            } else {
                (now - ev.chronometerBaseEpochMs).coerceAtLeast(0L)
            }
            return formatClock(ms)
        }
        if (ev.badge.isNotBlank()) return ev.badge
        return if (ev.isPaused) "Пауза" else "00:00"
    }

    override fun onDraw(canvas: Canvas) {
        try {
            onDrawInternal(canvas)
        } catch (err: Throwable) {
            Log.e(TAG, "onDraw safely caught (prevented SystemUI crash)", err)
        }
    }

    private fun onDrawInternal(canvas: Canvas) {
        if (width <= 0) return
        val ev = active ?: renderEvent
        if (ev == null && !showIdlePillNow) return
        val a = spAlpha.value.coerceIn(0f, 1f)

        val curW = spW.value.coerceAtLeast(cameraDia)
        val curH = (spH.value + spDragY.value).coerceAtLeast(cameraDia)
        val sizeDelta = max(curW - cameraDia, curH - cameraDia)

        if (mode == FluidMode.HIDDEN && !showIdlePillNow && sizeDelta <= 0.4f && a <= 0.01f) return
        if ((mode != FluidMode.HIDDEN || showIdlePillNow) && a <= 0.01f) return

        val bodyA = if (mode == FluidMode.HIDDEN && !showIdlePillNow) {
            val t = (sizeDelta / 28f).coerceIn(0f, 1f)
            t * t * (3f - 2f * t)
        } else {
            (a * 1.6f).coerceIn(0f, 1f)
        }
        if (bodyA <= 0.005f) return

        val chromeA = min(bodyA, a)

        val screenCx = if (touchableRegionSupported) {
            width / 2f
        } else {
            getLocationOnScreen(winLoc)
            screenW / 2f - winLoc[0]
        }
        val cameraCx = screenCx + spDragX.value
        val cx = cameraCx + spShiftX.value

        val top = spTop.value
        val rad = spRad.value.coerceAtMost(min(curW, curH) / 2f)
        val exp = spExp.value.coerceIn(0f, 1f)

        bodyRect.set(cx - curW / 2f, top, cx + curW / 2f, top + curH)
        if (mode != FluidMode.HIDDEN || showIdlePillNow) {
            compactHitRect.set(
                bodyRect.left - 18f,
                (bodyRect.top - 12f).coerceAtLeast(0f),
                bodyRect.right + 12f,
                bodyRect.bottom + 28f
            )
        }

        val tintMix = curTintMix.coerceIn(0f, 1f)
        val trackAccent = Color.rgb(
            curTintR.toInt().coerceIn(0, 255),
            curTintG.toInt().coerceIn(0, 255),
            curTintB.toInt().coerceIn(0, 255)
        )

        // 0. Опциональные кометы (выключены по умолчанию для 1:1 iOS Dynamic Island)
        if (cfg.showMusicFireworks) {
            drawXComets(canvas, chromeA)
        }

        // Упругий тактильный микро-отклик при нажатии пальцем на остров (как на iPhone)
        val pressS = spPressScale.value.coerceIn(0.94f, 1.04f)
        val needJellyScale = abs(pressS - 1f) > 0.0015f
        val jellySave = if (needJellyScale) {
            canvas.save().also {
                canvas.scale(pressS, pressS, bodyRect.centerX(), bodyRect.centerY())
            }
        } else -1

        // 0б. Деликатная мягкая тень под раскрытым iOS Dynamic Island (визуальная глубина на светлых обоях)
        if (exp > 0.06f) {
            val shA = (46f * exp * bodyA).toInt().coerceIn(0, 60)
            shadowPaint.color = Color.argb(shA, 0, 0, 0)
            tmpRect.set(
                bodyRect.left + dp(2f),
                bodyRect.top + dp(5f) * exp,
                bodyRect.right - dp(2f),
                bodyRect.bottom + dp(8f) * exp
            )
            canvas.drawRoundRect(tmpRect, rad, rad, shadowPaint)
        }

        // 1. Жидкая отделяемая капля + чисто чёрный корпус iOS Dynamic Island (#000000)
        val dropP = spDrop.value.coerceIn(0f, 1.18f)
        val secEv = secondary ?: renderSecondary
        val dropVis = (1f - exp * 2.2f).coerceIn(0f, 1f)
        val drawDroplet = (secEv != null && dropP > 0.01f && dropVis > 0.01f)

        val glassOn = cfg.liquidGlass
        if (glassOn && (tintMix > 0.02f || exp > 0.05f)) {
            val expStep = (exp * 12f).toInt()
            val quantAccent = (Color.red(trackAccent) / 10 shl 16) or
                (Color.green(trackAccent) / 10 shl 8) or
                (Color.blue(trackAccent) / 10) or
                ((tintMix * 12f).toInt() shl 24) or 1
            if (cachedGrad == null || cachedGradAccent != quantAccent || cachedGradExpStep != expStep) {
                val baseDark = if (exp > 0.1f) 0xFF10131A.toInt() else 0xFF0A0B0F.toInt()
                val cStart = blendColor(baseDark, trackAccent, (0.48f + 0.12f * exp) * tintMix)
                val cMid = blendColor(baseDark, trackAccent, (0.30f + 0.08f * exp) * tintMix)
                val cEnd = blendColor(ColorOSAssets.COLOR_BG_AMOLED, trackAccent, (0.16f + 0.06f * exp) * tintMix)
                cachedGrad = LinearGradient(
                    0f, 0f, 1f, 1f,
                    intArrayOf(cStart, cMid, cEnd),
                    floatArrayOf(0f, 0.52f, 1f),
                    Shader.TileMode.CLAMP
                )
                cachedGradAccent = quantAccent
                cachedGradExpStep = expStep
            }
            val grad = cachedGrad!!
            gradMatrix.setScale(bodyRect.width().coerceAtLeast(1f), bodyRect.height().coerceAtLeast(1f))
            gradMatrix.postTranslate(bodyRect.left, bodyRect.top)
            grad.setLocalMatrix(gradMatrix)
            bodyPaint.shader = grad
            bodyPaint.color = Color.WHITE
        } else {
            // 1:1 iPhone 15 Pro / 16 Pro: 100% глубокий OLED чёрный (#000000)
            bodyPaint.shader = null
            bodyPaint.color = ColorOSAssets.COLOR_BG_AMOLED
        }
        val acrylicAlpha = if (glassOn) (255f - 14f * exp) else 255f
        bodyPaint.alpha = (acrylicAlpha * bodyA).toInt().coerceIn(0, 255)
        // Оригинальная кривизна Apple cornerCurve="continuous" (G2 squircle)
        TapasDeviceProfile.buildIosSquirclePath(bodySquirclePath, bodyRect.left, bodyRect.top, bodyRect.right, bodyRect.bottom, rad)
        canvas.drawPath(bodySquirclePath, bodyPaint)
        bodyPaint.shader = null

        if (drawDroplet) {
            drawLiquidDroplet(canvas, bodyRect, curH, dropP, bodyA * dropVis, a * dropVis, secEv)
        } else {
            dropletRect.setEmpty()
            dropletHitRect.setEmpty()
        }

        val widthFade = ((curW - (cameraDia + dp(16f))) / dp(36f)).coerceIn(0f, 1f)
        val wantSheen = glassOn && (exp > 0.05f || tintMix > 0.12f)
        val wantTouchGlow = glassOn && touchGlowAlpha > 0.01f
        val wantWave = glassOn && waveRippleActive
        val needOuterClip = (exp > 0.02f || widthFade < 0.99f || wantSheen || wantTouchGlow || wantWave)

        val clipSave = if (needOuterClip) {
            canvas.save().also {
                canvas.clipPath(bodySquirclePath)
            }
        } else -1

        // 2а–2в. Опциональные эффекты акрила (в чистом iOS-режиме не рисуются)
        if (wantSheen) {
            val sheenH = max(32f, bodyRect.height() * 0.38f)
            sheenMatrix.setScale(1f, sheenH)
            sheenMatrix.postTranslate(0f, bodyRect.top)
            unitSheenGrad.setLocalMatrix(sheenMatrix)
            bodyPaint.shader = unitSheenGrad
            bodyPaint.color = Color.WHITE
            bodyPaint.alpha = (chromeA * (110f + 95f * exp)).toInt().coerceIn(0, 255)
            tmpRect.set(bodyRect.left, bodyRect.top, bodyRect.right, bodyRect.top + sheenH)
            canvas.drawRect(tmpRect, bodyPaint)
            bodyPaint.shader = null
        }

        if (wantTouchGlow) {
            val glowR = max(bodyRect.width() * 0.42f, 130f)
            val glowCol = if (tintMix > 0.15f) blendColor(trackAccent, Color.WHITE, 0.55f) else Color.WHITE
            if (cachedTouchGrad == null || cachedTouchCol != glowCol) {
                cachedTouchGrad = RadialGradient(
                    0f, 0f, 1f,
                    intArrayOf(
                        Color.argb(54, Color.red(glowCol), Color.green(glowCol), Color.blue(glowCol)),
                        Color.argb(18, Color.red(glowCol), Color.green(glowCol), Color.blue(glowCol)),
                        Color.argb(0, Color.red(glowCol), Color.green(glowCol), Color.blue(glowCol))
                    ),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP
                )
                cachedTouchCol = glowCol
            }
            val tg = cachedTouchGrad!!
            touchMatrix.setScale(glowR, glowR)
            touchMatrix.postTranslate(touchGlowX, touchGlowY)
            tg.setLocalMatrix(touchMatrix)
            bodyPaint.shader = tg
            bodyPaint.color = Color.WHITE
            bodyPaint.alpha = (255f * touchGlowAlpha * chromeA).toInt().coerceIn(0, 255)
            canvas.drawRect(bodyRect, bodyPaint)
            bodyPaint.shader = null
        }

        if (wantWave) {
            val p = waveRippleProg.coerceIn(0f, 1f)
            val ease = 1f - (1f - p) * (1f - p)
            val maxR = max(bodyRect.width(), bodyRect.height()) * 0.92f
            val curR = 24f + maxR * ease
            val inv = 1f - p
            val rc = blendColor(waveRippleColor, Color.WHITE, 0.45f)
            fillPaint.color = Color.argb((28f * inv * inv * chromeA).toInt().coerceIn(0, 255), Color.red(rc), Color.green(rc), Color.blue(rc))
            canvas.drawCircle(waveRippleX, waveRippleY, curR, fillPaint)
            strokePaint.color = Color.argb((95f * inv * chromeA).toInt().coerceIn(0, 255), Color.red(rc), Color.green(rc), Color.blue(rc))
            strokePaint.strokeWidth = 3f + 4f * inv
            canvas.drawCircle(waveRippleX, waveRippleY, curR, strokePaint)
        }

        val contentPresence = if (mode == FluidMode.HIDDEN && showIdlePillNow) {
            // При возврате в idle-капсулу плавно гасим содержимое по мере сужения к idlePillWidth
            ((curW - idlePillWidth - dp(4f)) / dp(28f)).coerceIn(0f, 1f)
        } else {
            widthFade
        }
        val compactA = if (ev == null || hidingFromExpanded) {
            0
        } else {
            ((1f - exp * 2.5f).coerceIn(0f, 1f) * contentPresence * a * 255f).toInt().coerceIn(0, 255)
        }
        val expandT = ((exp - 0.30f) / 0.70f).coerceIn(0f, 1f)
        val expandA = if (ev == null) {
            0
        } else {
            (expandT * expandT * (3f - 2f * expandT) * a * 255f).toInt().coerceIn(0, 255)
        }

        if (ev != null && compactA > 4) {
            val scale = (0.86f + 0.14f * contentPresence) * (1f + 0.16f * exp)
            if (abs(scale - 1f) > 0.002f) {
                canvas.save()
                canvas.scale(scale, scale, bodyRect.centerX(), bodyRect.centerY())
                drawCompact(canvas, bodyRect, cameraCx, ev, compactA)
                canvas.restore()
            } else {
                drawCompact(canvas, bodyRect, cameraCx, ev, compactA)
            }
        }
        if (ev != null && expandA > 4) {
            val eScale = 0.86f + 0.14f * expandT
            if (eScale < 0.998f) {
                canvas.save()
                canvas.scale(eScale, eScale, bodyRect.centerX(), bodyRect.centerY())
                drawExpanded(canvas, bodyRect, ev, expandA)
                canvas.restore()
            } else {
                drawExpanded(canvas, bodyRect, ev, expandA)
            }
        }
        if (clipSave != -1) {
            canvas.restoreToCount(clipSave)
        }

        // 3. Деликатный 1px волосяной контур iOS (как в тёмной теме iPhone — еле заметный, без цветного неона!)
        val rimA = if (glassOn && tintMix > 0.15f) {
            (96f * max(exp, tintMix) * chromeA).toInt().coerceIn(0, 255)
        } else {
            ((24f + 12f * exp) * chromeA).toInt().coerceIn(0, 42)
        }
        if (rimA > 1) {
            val rimBase = if (glassOn && tintMix > 0.15f) blendColor(trackAccent, Color.WHITE, 0.35f) else Color.WHITE
            rimPaint.strokeWidth = if (glassOn && tintMix > 0.15f) 1.5f else 1.1f
            rimPaint.color = Color.argb(rimA, Color.red(rimBase), Color.green(rimBase), Color.blue(rimBase))
            tmpRect.set(bodyRect.left + 0.6f, bodyRect.top + 0.6f, bodyRect.right - 0.6f, bodyRect.bottom - 0.6f)
            TapasDeviceProfile.buildIosSquirclePath(clipPath, tmpRect.left, tmpRect.top, tmpRect.right, tmpRect.bottom, rad)
            canvas.drawPath(clipPath, rimPaint)
            if (drawDroplet && !dropletRect.isEmpty && dropP > 0.72f) {
                rimPaint.color = Color.argb((rimA * dropVis).toInt().coerceIn(0, 255), Color.red(rimBase), Color.green(rimBase), Color.blue(rimBase))
                canvas.drawCircle(dropletRect.centerX(), dropletRect.centerY(), (dropletRect.width() * 0.5f - 0.6f).coerceAtLeast(1f), rimPaint)
            }
        }

        if (jellySave != -1) {
            canvas.restoreToCount(jellySave)
        }
    }

    private fun drawLiquidDroplet(
        canvas: Canvas,
        mainRect: RectF,
        curH: Float,
        p: Float,
        bodyAlpha: Float,
        contentAlphaFactor: Float,
        sec: FluidEvent
    ) {
        val baseR = curH / 2f
        val dropR = baseR * (0.76f + 0.24f * p.coerceIn(0f, 1f))
        val anchorX = mainRect.right - baseR
        val targetDropCx = mainRect.right + dropletGap + baseR
        val dropCx = anchorX + (targetDropCx - anchorX) * p
        val dropCy = mainRect.centerY()

        dropletRect.set(dropCx - dropR, dropCy - dropR, dropCx + dropR, dropCy + dropR)
        if (mode == FluidMode.COMPACT) {
            dropletHitRect.set(
                dropletRect.left - dp(4f),
                (dropletRect.top - dp(4f)).coerceAtLeast(0f),
                dropletRect.right + dp(6f),
                dropletRect.bottom + dp(10f)
            )
        }

        bodyPaint.shader = null
        bodyPaint.color = ColorOSAssets.COLOR_BG_AMOLED
        bodyPaint.alpha = (255f * bodyAlpha).toInt().coerceIn(0, 255)

        // Жидкий метабол-перешеек при отделении и слиянии капли
        if (p in 0.04f..0.78f) {
            val t = ((p - 0.04f) / 0.74f).coerceIn(0f, 1f)
            val pinch = (1f - t) * (1f - t)
            val neckHalfH = (curH * 0.46f) * pinch
            val midX = (anchorX + dropCx) * 0.5f
            val x1 = anchorX + baseR * 0.22f
            val x2 = dropCx - dropR * 0.22f

            liquidPath.reset()
            liquidPath.moveTo(x1, dropCy - baseR)
            liquidPath.quadTo(midX, dropCy - neckHalfH, x2, dropCy - dropR)
            liquidPath.lineTo(x2, dropCy + dropR)
            liquidPath.quadTo(midX, dropCy + neckHalfH, x1, dropCy + baseR)
            liquidPath.close()
            canvas.drawPath(liquidPath, bodyPaint)
        }

        // Сама идеально круглая плоская AMOLED-капля
        canvas.drawCircle(dropCx, dropCy, dropR, bodyPaint)

        // Внутренний значок второго приложения в капле
        val iconA = (((p - 0.28f) / 0.55f).coerceIn(0f, 1f) * contentAlphaFactor * 255f).toInt().coerceIn(0, 255)
        if (iconA > 4) {
            val s = 0.78f + 0.22f * ((p - 0.28f) / 0.65f).coerceIn(0f, 1f)
            canvas.save()
            canvas.scale(s, s, dropCx, dropCy)
            drawMiniActivityGlyph(canvas, dropCx, dropCy, dropR * 0.62f, sec, iconA)
            canvas.restore()

            // Если в стеке 3+ активностей — аккуратный микро-индикатор «+N» в углу капли
            if (liveCount >= 3 && p > 0.72f) {
                val badgeR = dp(6.5f)
                val bx = dropCx + dropR * 0.72f
                val by = dropCy + dropR * 0.66f
                fillPaint.color = Color.argb(iconA, 28, 30, 36)
                canvas.drawCircle(bx, by, badgeR + dp(1f), fillPaint)
                fillPaint.color = Color.argb(iconA, 255, 255, 255)
                canvas.drawCircle(bx, by, badgeR, fillPaint)
                chargePaint.color = Color.BLACK
                chargePaint.alpha = iconA
                chargePaint.textSize = dp(8.5f)
                chargePaint.textAlign = Paint.Align.CENTER
                drawCenteredText(canvas, "+${liveCount - 2}", bx, by, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT
            }
        }
    }

    private fun drawMiniActivityGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, ev: FluidEvent, alpha: Int) {
        when (ev.type) {
            FluidType.MEDIA -> {
                val sz = r * 2f
                drawRoundedArtwork(canvas, ev, cx - r, cy - r, sz, r, alpha)
                if (ev.isPlaying) {
                    val pulse = 0.5f + 0.5f * sin((animTime * 5.0f).toDouble()).toFloat()
                    strokePaint.color = ev.accentColor
                    strokePaint.alpha = ((110f + 95f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
                    strokePaint.strokeWidth = 3f
                    canvas.drawCircle(cx, cy, r + 3.5f, strokePaint)
                }
            }
            FluidType.CALL -> {
                val ca = if (ev.isVideoCall) caVideoCall else caInCall
                if (ca != null) {
                    camlRect.set(cx - r, cy - r, cx + r, cy + r)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    val pulse = 0.5f + 0.5f * sin((animTime * 6.0f).toDouble()).toFloat()
                    drawPhoneBadge(canvas, cx, cy, r, ev.isIncomingCall, pulse, alpha)
                }
            }
            FluidType.RECORDING -> {
                val ca = if (ev.isVoiceRecording) caAudioRecording else null
                if (ca != null) {
                    camlRect.set(cx - r, cy - r, cx + r, cy + r)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    val pulse = if (ev.isPaused) 0.35f else (0.5f + 0.5f * sin((animTime * 5.2f).toDouble()).toFloat())
                    drawRecordDotIcon(canvas, cx, cy, r, pulse, alpha)
                }
            }
            FluidType.TIMER -> {
                drawTimerIcon(canvas, cx, cy, r, ev.isStopwatch, ev.accentColor, alpha)
            }
            FluidType.NAVIGATION -> {
                val ca = caNavigation
                if (ca != null) {
                    camlRect.set(cx - r, cy - r, cx + r, cy + r)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawNavigationIcon(canvas, cx, cy, r, ev.accentColor, alpha)
                }
            }
            FluidType.PROGRESS -> {
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0.25f
                drawProgressRing(canvas, cx, cy, r, frac, ev.accentColor, alpha)
            }
            FluidType.LIVE_UPDATE -> {
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0.5f
                drawProgressRing(canvas, cx, cy, r, frac, ev.accentColor, alpha)
                fillPaint.color = ev.accentColor
                fillPaint.alpha = alpha
                canvas.drawCircle(cx, cy, r * 0.28f, fillPaint)
            }
            FluidType.HOTSPOT -> {
                val ca = caTethering
                if (ca != null) {
                    camlRect.set(cx - r * 1.15f, cy - r * 1.15f, cx + r * 1.15f, cy + r * 1.15f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawHotspotIcon(canvas, cx, cy, r, ev.accentColor, alpha)
                }
            }
            FluidType.TORCH -> {
                val ca = caFlashlightLeading
                if (ca != null) {
                    camlRect.set(cx - r * 1.25f, cy - r * 1.25f, cx + r * 1.25f, cy + r * 1.25f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawTorchIcon(canvas, cx, cy, r, alpha)
                }
            }
            FluidType.BLUETOOTH -> {
                drawBluetoothIcon(canvas, cx, cy, r, alpha)
            }
            FluidType.CHARGING -> {
                val ca = caBatteryMinimal
                if (ca != null) {
                    camlRect.set(cx - r * 1.15f, cy - r * 1.15f, cx + r * 1.15f, cy + r * 1.15f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawBoltIcon(canvas, cx, cy, r * 0.85f, ColorOSAssets.COLOR_SUPERVOOC, alpha)
                }
            }
            FluidType.LOW_BATTERY -> {
                val ca = caLpm
                if (ca != null) {
                    camlRect.set(cx - r * 1.2f, cy - r * 0.9f, cx + r * 1.2f, cy + r * 0.9f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawBatteryGlyph(canvas, cx - r * 0.9f, cy - r * 0.45f, r * 1.8f, r * 0.9f, ev.batteryPct.coerceAtLeast(10), false, alpha)
                }
            }
            FluidType.UNLOCK -> {
                val ca = caLock
                if (ca != null) {
                    camlRect.set(cx - r * 0.85f, cy - r * 0.95f, cx + r * 0.85f, cy + r * 0.95f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    fillPaint.color = ColorOSAssets.COLOR_SUPERVOOC
                    fillPaint.alpha = alpha
                    canvas.drawCircle(cx, cy, r * 0.5f, fillPaint)
                }
            }
            FluidType.RINGER -> {
                val ca = caRingerMinimal
                if (ca != null) {
                    camlRect.set(cx - r * 1.15f, cy - r * 1.15f, cx + r * 1.15f, cy + r * 1.15f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawRingerIcon(canvas, cx, cy, r * 0.72f, ev.ringerMode, ev.accentColor, alpha)
                }
            }
            FluidType.NOTIFICATION -> {
                drawRoundedArtwork(canvas, ev, cx - r, cy - r, r * 2f, r, alpha)
            }
            FluidType.PRIVACY -> {
                val pulse = 0.5f + 0.5f * sin((animTime * 4.2f).toDouble()).toFloat()
                val col = ev.accentColor
                fillPaint.color = col
                fillPaint.alpha = ((48f + 42f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(cx, cy, r * (0.85f + 0.12f * pulse), fillPaint)
                fillPaint.alpha = alpha
                canvas.drawCircle(cx, cy, r * 0.46f, fillPaint)
            }
        }
    }

    private fun drawCompact(canvas: Canvas, r: RectF, cameraCx: Float, ev: FluidEvent, alpha: Int) {
        val cy = r.centerY()
        val pad = dp(6.5f)
        val iconSz = (r.height() - dp(9.5f)).coerceIn(dp(15.5f), dp(22f))
        val leftX = r.left + pad
        val iconTop = cy - iconSz / 2f
        val leftZoneEnd = cameraCx - cameraHalfClear
        val rightZoneStart = cameraCx + cameraHalfClear
        val rightZoneEnd = r.right - pad - dp(1.5f)

        when (ev.type) {
            FluidType.MEDIA -> {
                // 1:1 iPhone: скруглённая обложка слева + 6-полосный цветной iOS-эквалайзер справа
                drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, dp(5f), alpha)
                val wfW = dp(18.5f)
                drawVoiceprint(canvas, rightZoneEnd - wfW, cy, wfW, dp(12f), ev.accentColor, alpha, ev.isPlaying)
            }

            FluidType.CALL -> {
                // Порт Apple InCall-D73.ca / VideoCall-D73.ca + таймер слева, живая зелёная волна справа
                val ca = if (ev.isVideoCall) caVideoCall else caInCall
                if (ca != null) {
                    camlRect.set(leftX, cy - iconSz * 0.44f, leftX + iconSz * 0.90f, cy + iconSz * 0.44f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawPhoneHandsetGlyph(canvas, leftX + iconSz * 0.42f, cy, iconSz * 0.34f, ColorOSAssets.COLOR_CALL_GREEN, decline = false, alpha = alpha)
                }
                val leftTextX = leftX + iconSz * 0.92f + dp(3f)
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > dp(16f)) {
                    val leftTxt = if (ev.isIncomingCall) "Вызов" else liveClockText(ev)
                    chargePaint.color = ColorOSAssets.COLOR_CALL_GREEN
                    chargePaint.alpha = alpha
                    chargePaint.textSize = dp(12.5f)
                    chargePaint.textAlign = Paint.Align.LEFT
                    val shown = TextUtils.ellipsize(leftTxt, chargePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, leftTextX, cy + dp(4.5f), chargePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(18f)) {
                    val wfW = min(dp(22f), rightAvail)
                    drawVoiceprint(canvas, rightZoneEnd - wfW, cy, wfW, dp(13.5f), ColorOSAssets.COLOR_CALL_GREEN, alpha, true, useAudioSpectrum = false)
                }
            }

            FluidType.TIMER -> {
                // 1:1 iPhone: оранжевый кольцевой индикатор таймера слева + табулярный отсчёт справа
                drawTimerIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, ev.isStopwatch, ev.accentColor, alpha)

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(14f)) {
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = dp(13.5f)
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val txt = if (ev.isPaused) "Пауза" else liveClockText(ev)
                    val shown = TextUtils.ellipsize(txt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.8f), chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.RECORDING -> {
                val ca = if (ev.isVoiceRecording) caAudioRecording else null
                if (ca != null) {
                    camlRect.set(leftX, cy - iconSz * 0.46f, leftX + iconSz * 0.92f, cy + iconSz * 0.46f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    val pulse = if (ev.isPaused) 0.35f else (0.5f + 0.5f * sin((animTime * 5.2f).toDouble()).toFloat())
                    drawRecordDotIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, pulse, alpha)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(14f)) {
                    chargePaint.color = when {
                        ev.isPaused -> ColorOSAssets.COLOR_TIMER_ORANGE
                        ev.isVoiceRecording -> ColorOSAssets.COLOR_TIMER_ORANGE
                        else -> ColorOSAssets.COLOR_RECORD_RED
                    }
                    chargePaint.alpha = alpha
                    chargePaint.textSize = dp(13.5f)
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val txt = if (ev.isPaused) "Пауза" else liveClockText(ev)
                    val shown = TextUtils.ellipsize(txt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.8f), chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.NAVIGATION -> {
                // Порт Apple Navigation-D73.ca
                val ca = caNavigation
                if (ca != null) {
                    camlRect.set(leftX, cy - iconSz * 0.46f, leftX + iconSz * 0.92f, cy + iconSz * 0.46f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawNavigationIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.46f, ev.accentColor, alpha)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(14f)) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = dp(12.5f)
                    titlePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(ev.badge.ifBlank { ev.subtitle.ifBlank { ev.title } }, titlePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.5f), titlePaint)
                    titlePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.PROGRESS -> {
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0f
                drawProgressRing(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, frac, ev.accentColor, alpha)

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(14f)) {
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = dp(13f)
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val txt = ev.badge.ifBlank { "${(frac * 100f).toInt()}%" }
                    val shown = TextUtils.ellipsize(txt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.6f), chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.TORCH -> {
                // Официальная анимация ColorOS 16 Flashlight Lottie + #E7D38C (Flashlight.upk)
                val flLottie = cosFlashlight
                val ca = caFlashlightLeading
                if (flLottie != null) {
                    val sz = iconSz * 1.18f
                    flLottie.setTint(ColorOSAssets.COLOR_TORCH_AMBER)
                    camlRect.set(leftX - dp(1f), cy - sz * 0.5f, leftX - dp(1f) + sz, cy + sz * 0.5f)
                    flLottie.draw(canvas, camlRect, alpha / 255f)
                } else if (ca != null) {
                    val sz = iconSz * 1.24f
                    camlRect.set(leftX - dp(2f), cy - sz * 0.5f, leftX - dp(2f) + sz, cy + sz * 0.5f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawTorchIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.46f, alpha)
                }
                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(14f)) {
                    titlePaint.color = ColorOSAssets.COLOR_TORCH_AMBER
                    titlePaint.alpha = alpha
                    titlePaint.textSize = dp(12.5f)
                    titlePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize("Вкл", titlePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.5f), titlePaint)
                    titlePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.BLUETOOTH -> {
                drawHeadphonesGlyph(canvas, leftX + iconSz / 2f, cy, iconSz * 0.42f, Color.WHITE, alpha)
                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(16f)) {
                    if (ev.batteryPct > 0) {
                        val ringR = iconSz * 0.40f
                        drawProgressRing(canvas, rightZoneEnd - ringR, cy, ringR, ev.batteryPct / 100f, ColorOSAssets.COLOR_SUPERVOOC, alpha)
                    } else {
                        titlePaint.color = Color.WHITE
                        titlePaint.alpha = alpha
                        titlePaint.textSize = dp(12f)
                        titlePaint.textAlign = Paint.Align.RIGHT
                        val shown = TextUtils.ellipsize(ev.title.ifBlank { "BT" }, titlePaint, rightAvail, TextUtils.TruncateAt.END)
                        canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.2f), titlePaint)
                        titlePaint.textAlign = Paint.Align.LEFT
                    }
                }
            }

            FluidType.CHARGING -> {
                // Порт Apple Battery-D73.ca: "Зарядка" слева, "84%" + оригинальный CAML-аккумулятор справа
                val leftAvail = (leftZoneEnd - (leftX + dp(4f))).coerceAtLeast(0f)
                if (leftAvail > dp(18f)) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = dp(12.5f)
                    titlePaint.textAlign = Paint.Align.LEFT
                    val lbl = TextUtils.ellipsize("Зарядка", titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(lbl, 0, lbl.length, leftX + dp(4f), cy + dp(4.5f), titlePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                val batW = dp(28f)
                val batH = dp(14f)
                if (rightAvail >= batW + dp(4f)) {
                    val ca = caBattery
                    if (ca != null) {
                        camlRect.set(rightZoneEnd - batW, cy - batH / 2f, rightZoneEnd, cy + batH / 2f)
                        ca.draw(canvas, camlRect, alpha / 255f)
                    } else {
                        drawBatteryGlyph(canvas, rightZoneEnd - batW, cy - batH / 2f, batW, batH, ev.batteryPct, charging = true, alpha = alpha)
                    }
                    val pctAvail = (rightZoneEnd - batW - dp(5f) - rightZoneStart).coerceAtLeast(0f)
                    if (pctAvail > dp(14f)) {
                        chargePaint.color = when {
                            ev.isLowPowerMode -> ColorOSAssets.COLOR_TORCH_AMBER
                            ev.batteryPct <= 20 -> ColorOSAssets.COLOR_CALL_RED
                            else -> ColorOSAssets.COLOR_SUPERVOOC
                        }
                        chargePaint.alpha = alpha
                        chargePaint.textSize = dp(12.5f)
                        chargePaint.textAlign = Paint.Align.RIGHT
                        val pctTxt = TextUtils.ellipsize("${ev.batteryPct}%", chargePaint, pctAvail, TextUtils.TruncateAt.END)
                        canvas.drawText(pctTxt, 0, pctTxt.length, rightZoneEnd - batW - dp(5f), cy + dp(4.5f), chargePaint)
                        chargePaint.textAlign = Paint.Align.LEFT
                    }
                }
            }

            FluidType.LOW_BATTERY -> {
                // Порт Apple lpm-asset-v1.ca (пульсирующая батарея + расширяющееся кольцо)
                val leftAvail = (leftZoneEnd - (leftX + dp(4f))).coerceAtLeast(0f)
                if (leftAvail > dp(18f)) {
                    titlePaint.color = if (ev.isLowPowerMode) ColorOSAssets.COLOR_TORCH_AMBER else ColorOSAssets.COLOR_CALL_RED
                    titlePaint.alpha = alpha
                    titlePaint.textSize = dp(12f)
                    titlePaint.textAlign = Paint.Align.LEFT
                    val lbl = TextUtils.ellipsize(ev.title.ifBlank { "Заряд ${ev.batteryPct}%" }, titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(lbl, 0, lbl.length, leftX + dp(4f), cy + dp(4.5f), titlePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                val batW = dp(32f)
                val batH = dp(21f)
                if (rightAvail >= batW) {
                    val ca = caLpm
                    if (ca != null) {
                        camlRect.set(rightZoneEnd - batW, cy - batH / 2f, rightZoneEnd, cy + batH / 2f)
                        ca.draw(canvas, camlRect, alpha / 255f)
                    } else {
                        drawBatteryGlyph(canvas, rightZoneEnd - batW, cy - dp(6f), batW, dp(12f), ev.batteryPct.coerceAtLeast(10), false, alpha)
                    }
                }
            }

            FluidType.UNLOCK -> {
                // Порт Apple lock@3x-d73.ca (левый замок с морфом дужки) + FaceID-Trailing.ca (3D-кольца справа)
                val lockCa = caLock
                if (lockCa != null) {
                    val lh = iconSz * 0.88f
                    val lw = lh * (12f / 17f)
                    camlRect.set(leftX + dp(4f), cy - lh * 0.5f, leftX + dp(4f) + lw, cy + lh * 0.5f)
                    lockCa.draw(canvas, camlRect, alpha / 255f)
                }
                val faceCa = caFaceId
                if (faceCa != null) {
                    val fsz = iconSz * 1.05f
                    camlRect.set(rightZoneEnd - fsz, cy - fsz * 0.5f, rightZoneEnd, cy + fsz * 0.5f)
                    faceCa.draw(canvas, camlRect, alpha / 255f)
                }
            }

            FluidType.RINGER -> {
                // Официальная анимация ColorOS 16 RingModeTip.upk (op_ring / op_silence / op_vibrate)
                val isSilent = (ev.ringerMode == 0)
                val isVibrate = (ev.ringerMode == 1)
                val cosRinger = when {
                    isSilent -> cosSilence
                    isVibrate -> cosVibrate
                    else -> cosRing
                }
                val ca = caRingerLeading
                if (cosRinger != null) {
                    val sz = iconSz * 1.12f
                    val tint = when {
                        isSilent -> ColorOSAssets.COLOR_CALL_RED
                        isVibrate -> ColorOSAssets.COLOR_TIMER_ORANGE
                        else -> Color.WHITE
                    }
                    cosRinger.setTint(tint)
                    camlRect.set(leftX, cy - sz * 0.5f, leftX + sz, cy + sz * 0.5f)
                    cosRinger.draw(canvas, camlRect, alpha / 255f)
                } else if (ca != null) {
                    val sz = iconSz * 1.24f
                    camlRect.set(leftX, cy - sz * 0.5f, leftX + sz, cy + sz * 0.5f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    val badgeW = dp(28f)
                    val badgeH = dp(18f)
                    val bx = leftX + dp(2f)
                    fillPaint.color = if (isSilent) ColorOSAssets.COLOR_CALL_RED else ColorOSAssets.COLOR_IOS_BUTTON_DARK
                    fillPaint.alpha = alpha
                    tmpRect.set(bx, cy - badgeH / 2f, bx + badgeW, cy + badgeH / 2f)
                    canvas.drawRoundRect(tmpRect, badgeH / 2f, badgeH / 2f, fillPaint)
                    drawRingerIcon(canvas, bx + badgeW / 2f, cy, dp(5.5f), ev.ringerMode, Color.WHITE, alpha)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(14f)) {
                    titlePaint.color = if (isSilent) ColorOSAssets.COLOR_CALL_RED else Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = dp(12.5f)
                    titlePaint.textAlign = Paint.Align.RIGHT
                    val label = if (isSilent) "Бесшумно" else ev.title.ifBlank { "Звук" }
                    val shown = TextUtils.ellipsize(label, titlePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.5f), titlePaint)
                    titlePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.NOTIFICATION -> {
                drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, dp(6.5f), alpha)
                val leftTextX = leftX + iconSz + dp(6f)
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > dp(14f)) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = dp(12.5f)
                    val tShown = TextUtils.ellipsize(ev.title, titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(tShown, 0, tShown.length, leftTextX, cy + dp(4.5f), titlePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                val rightText = ev.subtitle.ifBlank { ev.title }
                if (rightAvail > dp(14f)) {
                    subPaint.color = Color.argb((alpha * 0.85f).toInt(), 235, 235, 245)
                    subPaint.textSize = dp(12f)
                    val sShown = TextUtils.ellipsize(rightText, subPaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(sShown, 0, sShown.length, rightZoneStart, cy + dp(4.3f), subPaint)
                }
            }

            FluidType.LIVE_UPDATE -> {
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0.4f
                if (ev.icon != null || (ev.artwork != null && !ev.artwork.isRecycled)) {
                    drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, dp(6.5f), alpha)
                } else {
                    drawProgressRing(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, frac, ev.accentColor, alpha)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(14f)) {
                    val label = ev.shortCriticalText.ifBlank {
                        ev.badge.ifBlank { if (ev.progressMax > 0) "${(frac * 100f).toInt()}%" else "Live" }
                    }
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = dp(12.5f)
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(label, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.5f), chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.HOTSPOT -> {
                // Официальная анимация ColorOS 16 Hotspot Lottie (с фолбэком на Tethering)
                val hsLottie = cosHotspot
                val ca = caTethering
                if (hsLottie != null) {
                    hsLottie.setTint(ColorOSAssets.COLOR_HOTSPOT_TEAL)
                    camlRect.set(leftX, cy - iconSz * 0.52f, leftX + iconSz * 1.04f, cy + iconSz * 0.52f)
                    hsLottie.draw(canvas, camlRect, alpha / 255f)
                } else if (ca != null) {
                    camlRect.set(leftX, cy - iconSz * 0.46f, leftX + iconSz * 0.96f, cy + iconSz * 0.46f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawHotspotIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.46f, ev.accentColor, alpha)
                }
                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > dp(14f)) {
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = dp(12.5f)
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val label = ev.badge.ifBlank { "Модем" }
                    val shown = TextUtils.ellipsize(label, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + dp(4.5f), chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.PRIVACY -> {
                val showCam = privacyCameraActive || ev.accentColor == ColorOSAssets.COLOR_PRIVACY_CAMERA
                val showMic = privacyMicActive || ev.accentColor == ColorOSAssets.COLOR_PRIVACY_MIC
                val primaryCol = if (showCam) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
                val dotR = dp(3.4f)
                val minDotX = cameraCx + cameraHalfClear + dp(2f)
                val maxDotX = r.right - pad - dp(4f)
                if (maxDotX >= minDotX) {
                    val dotCx = ((rightZoneStart + rightZoneEnd) * 0.5f).coerceIn(minDotX, maxDotX)
                    if (showCam && showMic && (rightZoneEnd - rightZoneStart) >= dp(14f)) {
                        fillPaint.color = ColorOSAssets.COLOR_PRIVACY_CAMERA
                        fillPaint.alpha = alpha
                        canvas.drawCircle(dotCx - dp(4.2f), cy, dotR, fillPaint)
                        fillPaint.color = ColorOSAssets.COLOR_PRIVACY_MIC
                        fillPaint.alpha = alpha
                        canvas.drawCircle(dotCx + dp(4.2f), cy, dotR, fillPaint)
                    } else {
                        fillPaint.color = primaryCol
                        fillPaint.alpha = alpha
                        canvas.drawCircle(dotCx, cy, dotR, fillPaint)
                    }
                }
            }
        }

        // Встроенная iOS-точка приватности внутри любой активной пилюли (правее выреза камеры, как на iPhone 15 Pro)
        if (ev.type != FluidType.PRIVACY && cfg.showPrivacyDots && (privacyCameraActive || privacyMicActive)) {
            val dotCol = if (privacyCameraActive) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
            val dotCx = (cameraCx + cameraHalfClear + dp(10f)).coerceAtMost(r.right - dp(10f))
            fillPaint.color = dotCol
            fillPaint.alpha = alpha
            canvas.drawCircle(dotCx, cy, dp(2.8f), fillPaint)
        }
    }

    private fun drawCenteredText(canvas: Canvas, text: CharSequence, x: Float, cy: Float, paint: Paint) {
        val fm = paint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(text, 0, text.length, x, baseline, paint)
    }

    private fun drawTwoLineCentered(
        canvas: Canvas,
        line1: CharSequence,
        paint1: TextPaint,
        line2: CharSequence,
        paint2: TextPaint,
        x: Float,
        cy: Float,
        maxW: Float,
        lineGap: Float = dp(2.5f)
    ) {
        val fm1 = paint1.fontMetrics
        val fm2 = paint2.fontMetrics
        val h1 = fm1.descent - fm1.ascent
        val h2 = fm2.descent - fm2.ascent
        val totalH = h1 + lineGap + h2
        val top = cy - totalH * 0.5f
        val shown1 = TextUtils.ellipsize(line1, paint1, maxW, TextUtils.TruncateAt.END)
        val shown2 = TextUtils.ellipsize(line2, paint2, maxW, TextUtils.TruncateAt.END)
        canvas.drawText(shown1, 0, shown1.length, x, top - fm1.ascent, paint1)
        canvas.drawText(shown2, 0, shown2.length, x, top + h1 + lineGap - fm2.ascent, paint2)
    }

    private fun drawExpandedStackChips(canvas: Canvas, r: RectF, alpha: Int) {
        // 1:1 iOS Dynamic Island: раскрытые карточки не рисуют перекрывающиеся мини-чипы поверх кнопок и таймеров.
        // Переключение между активностями в раскрытом виде работает плавным горизонтальным свайпом.
        for (cr in chipRects) cr.setEmpty()
        chipEvents = emptyList()
    }

    private fun drawExpanded(canvas: Canvas, r: RectF, ev: FluidEvent, alpha: Int) {
        val pad = dp(22f)
        // Зазор сверху: аккуратно огибаем физический вырез камеры с симметричными полями
        val camClearY = (effectiveCenterY() + dp(8f) - r.top).coerceIn(dp(20f), dp(26f))
        val topY = r.top + camClearY

        btnPrev.setEmpty()
        btnPlay.setEmpty()
        btnNext.setEmpty()
        btnOpen.setEmpty()
        sliderHit.setEmpty()
        cardHeaderHit.setEmpty()
        for (ar in actionRects) ar.setEmpty()
        activeActionsCount = 0
        for (i in activeActionsBuf.indices) activeActionsBuf[i] = null

        drawExpandedStackChips(canvas, r, alpha)

        when (ev.type) {
            FluidType.MEDIA -> {
                // ── ColorOS 16 Fluid Cloud Media Card (MediaControl.upk: #8affffff, #26ffffff, Lottie + SVG) ──
                // Мягкое фирменное свечение акцента обложки ColorOS 16 поверх AMOLED-корпуса
                val ambientA = (24 * alpha / 255f).toInt().coerceIn(0, 28)
                if (ambientA > 1) {
                    fillPaint.color = Color.argb(ambientA, Color.red(ev.accentColor), Color.green(ev.accentColor), Color.blue(ev.accentColor))
                    canvas.drawRect(r.left, r.top, r.right, r.bottom, fillPaint)
                }

                val artSz = dp(56f)
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, artSz, dp(15f), alpha)
                // Фирменный бейдж иконки плеера в правом нижнем углу обложки (MediaControl.upk level 0-1:A1*)
                val appIcon = ev.icon
                if (appIcon != null && ev.artwork != null && !ev.artwork.isRecycled) {
                    val badgeDia = dp(18f)
                    val bx = r.left + pad + artSz - badgeDia * 0.42f
                    val by = topY + artSz - badgeDia * 0.42f
                    fillPaint.color = Color.argb(alpha, 0, 0, 0)
                    canvas.drawCircle(bx, by, badgeDia * 0.58f, fillPaint)
                    val iconR = badgeDia * 0.48f
                    val half = iconR.toInt().coerceAtLeast(4)
                    val saveIcon = canvas.save()
                    try {
                        artPath.reset()
                        artPath.addCircle(bx, by, iconR, Path.Direction.CW)
                        canvas.clipPath(artPath)
                        appIcon.alpha = alpha
                        appIcon.setBounds(bx.toInt() - half, by.toInt() - half, bx.toInt() + half, by.toInt() + half)
                        appIcon.draw(canvas)
                    } catch (_: Throwable) {
                    } finally {
                        canvas.restoreToCount(saveIcon)
                    }
                }
                cardHeaderHit.set(r.left + pad, topY, r.right - pad - dp(34f), topY + artSz)

                val tx = r.left + pad + artSz + dp(13f)
                val eqW = dp(26f)
                val textMaxW = (r.right - pad - eqW - dp(12f) - tx).coerceAtLeast(dp(40f))

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(15.5f)
                titlePaint.textAlign = Paint.Align.LEFT

                subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
                subPaint.alpha = alpha
                subPaint.textSize = dp(14.5f)
                subPaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(
                    canvas,
                    ev.title, titlePaint,
                    ev.subtitle, subPaint,
                    tx, topY + artSz * 0.5f, textMaxW, dp(2f)
                )

                // Фирменный 6-полосный эквалайзер iOS (окрашен в яркий акцент обложки)
                drawVoiceprint(canvas, r.right - pad - eqW, topY + artSz * 0.5f, eqW, dp(18f), ev.accentColor, alpha, ev.isPlaying)

                // Фирменная строка прогресса iOS: "0:30  [====------]  -3:59" (таймкоды ПО БОКАМ!)
                val scrubCy = topY + artSz + dp(24f)
                val hasDur = ev.durationMs > 0L
                val displayPosMs = when {
                    downOnSlider && scrubPreviewFrac >= 0f && hasDur -> (ev.durationMs * scrubPreviewFrac.coerceIn(0f, 1f)).toLong()
                    else -> ev.positionMs
                }
                val elapsedStr = if (hasDur) formatMediaTime(displayPosMs, isRemaining = false) else "0:00"
                val remainMs = if (hasDur) (ev.durationMs - displayPosMs).coerceAtLeast(0L) else 0L
                val remainStr = if (hasDur) "-${formatMediaTime(remainMs, isRemaining = true)}" else "-0:00"

                subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
                subPaint.alpha = alpha
                subPaint.textSize = dp(11.5f)
                val leftTimeW = subPaint.measureText(elapsedStr)
                val rightTimeW = subPaint.measureText(remainStr)
                val timeSlotL = max(dp(34f), leftTimeW + dp(8f))
                val timeSlotR = max(dp(38f), rightTimeW + dp(8f))

                if (hasDur) {
                    subPaint.textAlign = Paint.Align.LEFT
                    drawCenteredText(canvas, elapsedStr, r.left + pad, scrubCy, subPaint)
                    subPaint.textAlign = Paint.Align.RIGHT
                    drawCenteredText(canvas, remainStr, r.right - pad, scrubCy, subPaint)
                    subPaint.textAlign = Paint.Align.LEFT
                }

                val barL = r.left + pad + (if (hasDur) timeSlotL else 0f)
                val barR = r.right - pad - (if (hasDur) timeSlotR else 0f)
                sliderBarL = barL
                sliderBarR = barR
                val barH = if (downOnSlider) dp(9f) else dp(6f)
                val barRRad = barH / 2f
                sliderHit.set(barL - dp(8f), scrubCy - dp(16f), barR + dp(8f), scrubCy + dp(16f))

                val progress = when {
                    downOnSlider && scrubPreviewFrac >= 0f -> scrubPreviewFrac.coerceIn(0f, 1f)
                    hasDur -> (ev.positionMs.toFloat() / ev.durationMs.toFloat()).coerceIn(0f, 1f)
                    else -> 0f
                }
                if (barR > barL) {
                    fillPaint.color = Color.argb(((if (downOnSlider) 72 else 52) * alpha / 255f).toInt(), 255, 255, 255)
                    tmpRect.set(barL, scrubCy - barRRad, barR, scrubCy + barRRad)
                    canvas.drawRoundRect(tmpRect, barRRad, barRRad, fillPaint)

                    val progW = (barR - barL) * progress
                    if (progW > 1f) {
                        fillPaint.color = Color.argb(alpha, 255, 255, 255)
                        tmpRect.set(barL, scrubCy - barRRad, (barL + max(barH, progW)).coerceAtMost(barR), scrubCy + barRRad)
                        canvas.drawRoundRect(tmpRect, barRRad, barRRad, fillPaint)
                    }
                }

                // Фирменные чистые белые SF Symbols кнопки управления iOS (БЕЗ кружков позади!) + AirPlay справа
                val ctrlY = scrubCy + dp(38f)
                val cx = r.centerX()
                val ctrlStep = dp(66f)
                val hitR = dp(26f)
                btnPrev.set(cx - ctrlStep - hitR, ctrlY - hitR, cx - ctrlStep + hitR, ctrlY + hitR)
                btnPlay.set(cx - hitR, ctrlY - hitR, cx + hitR, ctrlY + hitR)
                btnNext.set(cx + ctrlStep - hitR, ctrlY - hitR, cx + ctrlStep + hitR, ctrlY + hitR)

                val airX = r.right - pad - dp(11f)
                btnOpen.set(airX - dp(20f), ctrlY - dp(20f), airX + dp(20f), ctrlY + dp(20f))

                if (pressedCtrl in 1..3) {
                    val pr = when (pressedCtrl) { 1 -> btnPrev; 2 -> btnPlay; else -> btnNext }
                    fillPaint.color = Color.argb((38 * alpha / 255f).toInt(), 255, 255, 255)
                    canvas.drawCircle(pr.centerX(), pr.centerY(), dp(22f), fillPaint)
                }

                // Официальные анимированные кнопки ColorOS 16 Fluid Cloud (Lottie + SVG из MediaControl.upk)
                val prevScale = if (pressedCtrl == 1) 0.88f else 1f
                val playScale = if (pressedCtrl == 2) 0.88f else 1f
                val nextScale = if (pressedCtrl == 3) 0.88f else 1f
                val ctrlSz = dp(32f)
                val playSz = dp(36f)

                val pAnim = cosPrevAnim
                if (pAnim != null && pAnim.isPlaying) {
                    val s = ctrlSz * prevScale
                    camlRect.set(btnPrev.centerX() - s * 0.5f, ctrlY - s * 0.5f, btnPrev.centerX() + s * 0.5f, ctrlY + s * 0.5f)
                    pAnim.draw(canvas, camlRect, alpha / 255f)
                } else if (!drawColorOsDrawable(canvas, "cos16_ic_prev", btnPrev.centerX(), ctrlY, ctrlSz * prevScale, Color.WHITE, alpha)) {
                    drawSkipGlyph(canvas, btnPrev.centerX(), ctrlY, next = false, alpha = alpha, pressed = (pressedCtrl == 1))
                }

                val activePlayLottie = when {
                    cosPauseTrans?.isPlaying == true -> cosPauseTrans
                    cosPlayTrans?.isPlaying == true -> cosPlayTrans
                    else -> null
                }
                if (activePlayLottie != null) {
                    val s = playSz * playScale
                    camlRect.set(btnPlay.centerX() - s * 0.5f, ctrlY - s * 0.5f, btnPlay.centerX() + s * 0.5f, ctrlY + s * 0.5f)
                    activePlayLottie.draw(canvas, camlRect, alpha / 255f)
                } else {
                    val iconName = if (ev.isPlaying) "cos16_ic_pause" else "cos16_ic_play"
                    if (!drawColorOsDrawable(canvas, iconName, btnPlay.centerX(), ctrlY, playSz * playScale, Color.WHITE, alpha)) {
                        drawPlayPauseGlyph(canvas, btnPlay.centerX(), ctrlY, playing = ev.isPlaying, alpha = alpha, pressed = (pressedCtrl == 2))
                    }
                }

                val nAnim = cosNextAnim
                if (nAnim != null && nAnim.isPlaying) {
                    val s = ctrlSz * nextScale
                    camlRect.set(btnNext.centerX() - s * 0.5f, ctrlY - s * 0.5f, btnNext.centerX() + s * 0.5f, ctrlY + s * 0.5f)
                    nAnim.draw(canvas, camlRect, alpha / 255f)
                } else if (!drawColorOsDrawable(canvas, "cos16_ic_next", btnNext.centerX(), ctrlY, ctrlSz * nextScale, Color.WHITE, alpha)) {
                    drawSkipGlyph(canvas, btnNext.centerX(), ctrlY, next = true, alpha = alpha, pressed = (pressedCtrl == 3))
                }

                if (!drawColorOsDrawable(canvas, "cos16_ic_devices", airX, ctrlY, dp(23f), 0xE6FFFFFF.toInt(), alpha)) {
                    val airCa = caAirPlay
                    if (airCa != null) {
                        val asz = dp(21f)
                        camlRect.set(airX - asz * 0.5f, ctrlY - asz * 0.5f, airX + asz * 0.5f, ctrlY + asz * 0.5f)
                        airCa.draw(canvas, camlRect, alpha / 255f)
                    } else {
                        drawAirPlayGlyph(canvas, airX, ctrlY, dp(10.5f), alpha)
                    }
                }
            }

            FluidType.CALL -> {
                // ── 1:1 iPhone Dynamic Island Call Capsule (концентричная геометрия пилюли) ──
                val cy = r.centerY()
                val avSz = dp(48f)
                val endPad = ((r.height() - avSz) * 0.5f).coerceAtLeast(dp(16f))
                val avX = r.left + endPad
                val avY = cy - avSz / 2f
                val pulse = 0.5f + 0.5f * sin((animTime * 6.0f).toDouble()).toFloat()
                if (ev.icon != null || (ev.artwork != null && !ev.artwork.isRecycled)) {
                    drawRoundedArtwork(canvas, ev, avX, avY, avSz, avSz / 2f, alpha)
                } else {
                    drawPhoneBadge(canvas, avX + avSz / 2f, cy, avSz * 0.48f, ev.isIncomingCall, pulse, alpha)
                }

                val btnDia = dp(48f)
                val btnR = btnDia / 2f
                val btnGap = dp(10f)
                val rightEdge = r.right - endPad

                var rightReserved = endPad
                if (ev.actions.isNotEmpty()) {
                    // Выбираем до 2 кнопок по семантическому приоритету из ВСЕХ ev.actions (не теряя Hang Up на индексе 2!)
                    val acceptAct = ev.actions.firstOrNull { it.style == 1 }
                    val declineAct = ev.actions.firstOrNull { it.style == 2 }
                    val utilAct = ev.actions.firstOrNull { it.style != 1 && it.style != 2 }
                    val ordered0: FluidAction
                    val ordered1: FluidAction?
                    if (ev.isIncomingCall) {
                        ordered0 = declineAct ?: utilAct ?: ev.actions[0]
                        ordered1 = acceptAct ?: ev.actions.firstOrNull { it !== ordered0 }
                    } else {
                        ordered0 = utilAct ?: ev.actions.firstOrNull { it !== declineAct } ?: ev.actions[0]
                        ordered1 = declineAct ?: ev.actions.firstOrNull { it !== ordered0 }
                    }
                    val count = if (ordered1 != null && ordered1 !== ordered0) 2 else 1
                    activeActionsCount = count
                    activeActionsBuf[0] = ordered0
                    if (count > 1) activeActionsBuf[1] = ordered1

                    var cursorR = rightEdge
                    for (slot in count - 1 downTo 0) {
                        val act = activeActionsBuf[slot] ?: continue
                        val bx = cursorR - btnR
                        actionRects[slot].set(bx - btnR, cy - btnR, bx + btnR, cy + btnR)
                        val isAccept = (act.style == 1)
                        val isDecline = (act.style == 2 || (!isAccept && count == 1))
                        val bgCol = when {
                            isAccept -> ColorOSAssets.COLOR_CALL_GREEN
                            isDecline -> ColorOSAssets.COLOR_CALL_RED
                            else -> ColorOSAssets.COLOR_IOS_BUTTON_DARK
                        }
                        val pressK = if (pressedActionIdx == slot) 0.78f else 1f
                        fillPaint.color = bgCol
                        fillPaint.alpha = (alpha * pressK).toInt().coerceIn(0, 255)
                        canvas.drawCircle(bx, cy, btnR, fillPaint)
                        when {
                            isAccept -> drawPhoneHandsetGlyph(canvas, bx, cy, btnR * 0.44f, Color.WHITE, decline = false, alpha = alpha)
                            isDecline -> drawPhoneHandsetGlyph(canvas, bx, cy, btnR * 0.48f, Color.WHITE, decline = true, alpha = alpha)
                            else -> drawCallUtilityGlyph(canvas, bx, cy, btnR * 0.44f, act.label, Color.WHITE, alpha)
                        }
                        cursorR -= (btnDia + btnGap)
                    }
                    rightReserved = (r.right - cursorR) + dp(8f)
                } else {
                    val bx = rightEdge - btnR
                    btnOpen.set(bx - btnR, cy - btnR, bx + btnR, cy + btnR)
                    fillPaint.color = ColorOSAssets.COLOR_CALL_GREEN
                    fillPaint.alpha = alpha
                    canvas.drawCircle(bx, cy, btnR, fillPaint)
                    drawPhoneHandsetGlyph(canvas, bx, cy, btnR * 0.44f, Color.WHITE, decline = false, alpha = alpha)
                    rightReserved = btnDia + endPad + dp(8f)
                }

                val tx = avX + avSz + dp(12f)
                val textMaxW = (r.right - rightReserved - tx).coerceAtLeast(dp(40f))
                cardHeaderHit.set(avX, r.top, r.right - rightReserved, r.bottom)

                subPaint.color = if (ev.isIncomingCall) ColorOSAssets.COLOR_TEXT_SECONDARY else ColorOSAssets.COLOR_CALL_GREEN
                subPaint.alpha = alpha
                subPaint.textSize = dp(12.5f)
                subPaint.textAlign = Paint.Align.LEFT
                val subTxt = if (ev.isIncomingCall) "Входящий вызов" else liveClockText(ev)

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(16.5f)
                titlePaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(canvas, subTxt, subPaint, ev.title, titlePaint, tx, cy, textMaxW, dp(2f))
            }

            FluidType.TIMER -> {
                // ── 1:1 iPhone Dynamic Island Timer Capsule: [Pause ○] [✕ ○]   Таймер  04:58 ──
                val cy = r.centerY()
                val btnDia = dp(48f)
                val btnR = btnDia / 2f
                val leftPad = ((r.height() - btnDia) * 0.5f).coerceAtLeast(dp(16f))
                val btnGap = dp(10f)

                val acts = ev.actions
                var leftEndX = r.left + leftPad
                if (acts.isNotEmpty()) {
                    // Семантический выбор: слот 0 = пауза/продолжить (style 3/1), слот 1 = стоп/сброс (style 2)
                    val pauseAct = acts.firstOrNull { it.style == 3 || it.style == 1 }
                        ?: acts.firstOrNull { it.style != 2 }
                    val cancelAct = acts.firstOrNull { it.style == 2 }
                    val picked = ArrayList<FluidAction>(2)
                    if (pauseAct != null) picked.add(pauseAct)
                    if (cancelAct != null && cancelAct !== pauseAct) picked.add(cancelAct)
                    if (picked.isEmpty()) picked.add(acts[0])
                    val count = picked.size
                    activeActionsCount = count
                    for (i in 0 until count) {
                        val act = picked[i]
                        activeActionsBuf[i] = act
                        val bx = r.left + leftPad + btnR + i * (btnDia + btnGap)
                        actionRects[i].set(bx - btnR, cy - btnR, bx + btnR, cy + btnR)
                        val isCancel = (act.style == 2)
                        val pressK = if (pressedActionIdx == i) 0.78f else 1f
                        if (!isCancel) {
                            fillPaint.color = Color.argb((68 * alpha / 255f * pressK).toInt().coerceIn(0, 255), 255, 159, 10)
                            canvas.drawCircle(bx, cy, btnR, fillPaint)
                            drawMiniPausePlay(canvas, bx, cy, dp(8.5f), playing = !ev.isPaused, color = ev.accentColor, alpha = alpha)
                        } else {
                            fillPaint.color = Color.argb((255 * alpha / 255f * pressK).toInt().coerceIn(0, 255), 44, 44, 46)
                            canvas.drawCircle(bx, cy, btnR, fillPaint)
                            drawCloseXGlyph(canvas, bx, cy, dp(7.5f), Color.WHITE, alpha)
                        }
                        leftEndX = bx + btnR + dp(10f)
                    }
                } else {
                    val bx = r.left + leftPad + btnR
                    drawTimerIcon(canvas, bx, cy, btnR * 0.85f, ev.isStopwatch, ev.accentColor, alpha)
                    btnOpen.set(bx - btnR, cy - btnR, bx + btnR, cy + btnR)
                    leftEndX = bx + btnR + dp(10f)
                }

                val clockStr = liveClockText(ev)
                val rightEdge = r.right - dp(22f)
                chargePaint.color = ev.accentColor
                chargePaint.alpha = alpha
                chargePaint.textSize = dp(29f)
                chargePaint.textAlign = Paint.Align.RIGHT
                val clockW = chargePaint.measureText(clockStr)
                drawCenteredText(canvas, clockStr, rightEdge, cy, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val labelX = rightEdge - clockW - dp(8f)
                val labelAvail = (labelX - leftEndX).coerceAtLeast(0f)
                if (labelAvail > dp(24f)) {
                    subPaint.color = ev.accentColor
                    subPaint.alpha = (alpha * 0.88f).toInt()
                    subPaint.textSize = dp(13f)
                    subPaint.textAlign = Paint.Align.RIGHT
                    val lbl = TextUtils.ellipsize(ev.title, subPaint, labelAvail, TextUtils.TruncateAt.END)
                    drawCenteredText(canvas, lbl, labelX, cy + dp(2f), subPaint)
                    subPaint.textAlign = Paint.Align.LEFT
                }
                cardHeaderHit.set(leftEndX, r.top, r.right, r.bottom)
            }

            FluidType.RECORDING -> {
                // ── 1:1 iPhone Dynamic Island Voice/Screen Recording Capsule ──
                val cy = r.centerY()
                val pulse = if (ev.isPaused) 0.35f else (0.5f + 0.5f * sin((animTime * 5.2f).toDouble()).toFloat())
                val btnDia = dp(48f)
                val btnR = btnDia / 2f
                val leftPad = ((r.height() - btnDia) * 0.5f).coerceAtLeast(dp(16f))

                val bx = r.left + leftPad + btnR
                val btnGap = dp(10f)
                if (ev.actions.isNotEmpty()) {
                    val stopAct = ev.actions.firstOrNull { it.style == 2 } ?: ev.actions[0]
                    val pauseAct = ev.actions.firstOrNull { it !== stopAct }
                    activeActionsCount = if (pauseAct != null) 2 else 1
                    activeActionsBuf[0] = stopAct
                    actionRects[0].set(bx - btnR, cy - btnR, bx + btnR, cy + btnR)
                    if (pauseAct != null) {
                        val bx2 = bx + btnDia + btnGap
                        activeActionsBuf[1] = pauseAct
                        actionRects[1].set(bx2 - btnR, cy - btnR, bx2 + btnR, cy + btnR)
                        val pressK2 = if (pressedActionIdx == 1) 0.78f else 1f
                        fillPaint.color = Color.argb((255 * alpha / 255f * pressK2).toInt().coerceIn(0, 255), 44, 44, 46)
                        canvas.drawCircle(bx2, cy, btnR, fillPaint)
                        drawMiniPausePlay(canvas, bx2, cy, dp(8.5f), playing = !ev.isPaused, color = Color.WHITE, alpha = alpha)
                    }
                } else {
                    btnOpen.set(bx - btnR, cy - btnR, bx + btnR, cy + btnR)
                }
                val pressK0 = if (pressedActionIdx == 0) 0.78f else 1f
                fillPaint.color = Color.argb((64 * alpha / 255f * pressK0).toInt().coerceIn(0, 255), 255, 59, 48)
                canvas.drawCircle(bx, cy, btnR, fillPaint)
                drawRecordDotIcon(canvas, bx, cy, btnR * 0.62f, pulse, alpha)

                val clockStr = if (ev.isPaused) "Пауза" else liveClockText(ev)
                val rightEdge = r.right - dp(22f)
                chargePaint.color = if (ev.isPaused) ColorOSAssets.COLOR_TIMER_ORANGE else ColorOSAssets.COLOR_RECORD_RED
                chargePaint.alpha = alpha
                chargePaint.textSize = dp(23f)
                chargePaint.textAlign = Paint.Align.RIGHT
                val clockW = chargePaint.measureText(clockStr)
                drawCenteredText(canvas, clockStr, rightEdge, cy, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val lastBtnRight = if (activeActionsCount >= 2) (bx + btnDia + btnGap + btnR) else (bx + btnR)
                val tx = lastBtnRight + dp(12f)
                val maxW = (rightEdge - clockW - dp(12f) - tx).coerceAtLeast(dp(40f))
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(15.5f)
                titlePaint.textAlign = Paint.Align.LEFT

                subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
                subPaint.alpha = alpha
                subPaint.textSize = dp(13f)
                subPaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(canvas, ev.title, titlePaint, ev.subtitle, subPaint, tx, cy, maxW, dp(2f))
                cardHeaderHit.set(tx, r.top, r.right, r.bottom)
            }

            FluidType.CHARGING -> {
                // Порт Apple Battery-D73.ca в раскрытой капсуле зарядки
                val cy = r.centerY()
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(16f)
                titlePaint.textAlign = Paint.Align.LEFT
                drawCenteredText(canvas, ev.title.ifBlank { "Зарядка" }, r.left + dp(24f), cy, titlePaint)

                val batW = dp(38f)
                val batH = dp(19f)
                val batX = r.right - dp(24f) - batW
                val ca = caBattery
                if (ca != null) {
                    camlRect.set(batX, cy - batH / 2f, batX + batW, cy + batH / 2f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawBatteryGlyph(canvas, batX, cy - batH / 2f, batW, batH, ev.batteryPct, charging = true, alpha = alpha)
                }

                chargePaint.color = when {
                    ev.isLowPowerMode -> ColorOSAssets.COLOR_TORCH_AMBER
                    ev.batteryPct <= 20 -> ColorOSAssets.COLOR_CALL_RED
                    else -> ColorOSAssets.COLOR_SUPERVOOC
                }
                chargePaint.alpha = alpha
                chargePaint.textSize = dp(17f)
                chargePaint.textAlign = Paint.Align.RIGHT
                drawCenteredText(canvas, "${ev.batteryPct}%", batX - dp(8f), cy, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT
            }

            FluidType.LOW_BATTERY -> {
                // Порт Apple lpm-asset-v1.ca в раскрытой капсуле низкого заряда
                val cy = r.centerY()
                val batW = dp(50f)
                val batH = dp(32f)
                val batX = r.left + dp(20f)
                val ca = caLpm
                if (ca != null) {
                    camlRect.set(batX, cy - batH / 2f, batX + batW, cy + batH / 2f)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawBatteryGlyph(canvas, batX, cy - dp(9f), dp(36f), dp(18f), ev.batteryPct.coerceAtLeast(10), false, alpha)
                }

                val tx = batX + batW + dp(12f)
                val maxW = (r.right - dp(22f) - tx).coerceAtLeast(dp(40f))
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(15.5f)
                titlePaint.textAlign = Paint.Align.LEFT

                subPaint.color = if (ev.isLowPowerMode) ColorOSAssets.COLOR_TORCH_AMBER else ColorOSAssets.COLOR_CALL_RED
                subPaint.alpha = alpha
                subPaint.textSize = dp(13f)
                subPaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(
                    canvas,
                    ev.title.ifBlank { "Низкий заряд" }, titlePaint,
                    ev.subtitle.ifBlank { "Осталось ${ev.batteryPct}% заряда" }, subPaint,
                    tx, cy, maxW, dp(2f)
                )
            }

            FluidType.UNLOCK -> {}

            FluidType.BLUETOOTH -> {
                // ── 1:1 iPhone AirPods/BT Capsule: [🎧] Подключено / AirPods   (85%) ──
                val cy = r.centerY()
                val avDia = dp(48f)
                val avR = avDia / 2f
                val leftPad = ((r.height() - avDia) * 0.5f).coerceAtLeast(dp(16f))
                val avCx = r.left + leftPad + avR
                fillPaint.color = ColorOSAssets.COLOR_IOS_BUTTON_DARK
                fillPaint.alpha = alpha
                canvas.drawCircle(avCx, cy, avR, fillPaint)
                drawHeadphonesGlyph(canvas, avCx, cy, avR * 0.56f, Color.WHITE, alpha)

                val ringR = dp(21f)
                val rightPad = ((r.height() - ringR * 2f) * 0.5f).coerceAtLeast(dp(18f))
                val ringCx = r.right - rightPad - ringR
                var rightEdge = r.right - dp(22f)
                if (ev.batteryPct > 0) {
                    drawProgressRing(canvas, ringCx, cy, ringR, ev.batteryPct / 100f, ColorOSAssets.COLOR_SUPERVOOC, alpha)
                    chargePaint.color = Color.WHITE
                    chargePaint.alpha = alpha
                    chargePaint.textSize = dp(12f)
                    chargePaint.textAlign = Paint.Align.CENTER
                    drawCenteredText(canvas, "${ev.batteryPct}", ringCx, cy, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                    rightEdge = ringCx - ringR - dp(12f)
                }

                val tx = avCx + avR + dp(12f)
                val maxW = (rightEdge - tx).coerceAtLeast(dp(40f))
                subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
                subPaint.alpha = alpha
                subPaint.textSize = dp(12.5f)
                subPaint.textAlign = Paint.Align.LEFT

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(16f)
                titlePaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(canvas, ev.subtitle.ifBlank { "Подключено" }, subPaint, ev.title, titlePaint, tx, cy, maxW, dp(2f))
            }

            FluidType.TORCH -> {
                // Порт Apple Flashlight-Leading-Expanded-D83.ca (реальный baked glow + концентричная посадка)
                val cy = r.centerY()
                val btnDia = dp(50f)
                val btnR = btnDia / 2f
                val leftPad = ((r.height() - btnDia) * 0.5f).coerceAtLeast(dp(16f))
                val bx = r.left + leftPad + btnR
                val flLottie = cosFlashlight
                val ca = caFlashlightExpanded
                if (flLottie != null) {
                    fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), 231, 211, 140)
                    canvas.drawCircle(bx, cy, btnR, fillPaint)
                    flLottie.setTint(ColorOSAssets.COLOR_TORCH_AMBER)
                    val drawR = btnR * 0.88f
                    camlRect.set(bx - drawR, cy - drawR, bx + drawR, cy + drawR)
                    flLottie.draw(canvas, camlRect, alpha / 255f)
                } else if (ca != null) {
                    val drawR = btnR * 1.18f
                    camlRect.set(bx - drawR, cy - drawR, bx + drawR, cy + drawR)
                    ca.draw(canvas, camlRect, alpha / 255f)
                } else {
                    fillPaint.color = Color.argb((54 * alpha / 255f).toInt(), 231, 211, 140)
                    canvas.drawCircle(bx, cy, btnR, fillPaint)
                    drawTorchIcon(canvas, bx, cy, btnR * 0.85f, alpha)
                }

                val offH = dp(42f)
                val offW = dp(80f)
                val rightPad = ((r.height() - offH) * 0.5f).coerceAtLeast(dp(18f))
                val offX = r.right - rightPad - offW
                if (ev.actions.isNotEmpty()) {
                    activeActionsCount = 1
                    activeActionsBuf[0] = ev.actions[0]
                    actionRects[0].set(offX, cy - offH / 2f, offX + offW, cy + offH / 2f)
                } else {
                    btnOpen.set(offX, cy - offH / 2f, offX + offW, cy + offH / 2f)
                }
                val pressK = if (pressedActionIdx == 0) 0.78f else 1f
                fillPaint.color = ColorOSAssets.COLOR_IOS_BUTTON_DARK
                fillPaint.alpha = (alpha * pressK).toInt().coerceIn(0, 255)
                tmpRect.set(offX, cy - offH / 2f, offX + offW, cy + offH / 2f)
                canvas.drawRoundRect(tmpRect, offH / 2f, offH / 2f, fillPaint)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(14f)
                titlePaint.textAlign = Paint.Align.CENTER
                drawCenteredText(canvas, "Выкл", offX + offW / 2f, cy, titlePaint)
                titlePaint.textAlign = Paint.Align.LEFT

                val tx = bx + btnR + dp(12f)
                val maxW = (offX - dp(12f) - tx).coerceAtLeast(dp(40f))
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(16f)
                titlePaint.textAlign = Paint.Align.LEFT

                subPaint.color = ColorOSAssets.COLOR_TORCH_AMBER
                subPaint.alpha = alpha
                subPaint.textSize = dp(13f)
                subPaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(canvas, ev.title, titlePaint, "Включён", subPaint, tx, cy, maxW, dp(2f))
            }

            FluidType.PRIVACY -> {
                // ── 1:1 iPhone Privacy Capsule ──
                val cy = r.centerY()
                val col = ev.accentColor
                val badgeR = dp(22f)
                val leftPad = ((r.height() - badgeR * 2f) * 0.5f).coerceAtLeast(dp(16f))
                val badgeCx = r.left + leftPad + badgeR
                fillPaint.color = Color.argb((46 * alpha / 255f).toInt(), Color.red(col), Color.green(col), Color.blue(col))
                canvas.drawCircle(badgeCx, cy, badgeR, fillPaint)
                fillPaint.color = col
                fillPaint.alpha = alpha
                canvas.drawCircle(badgeCx, cy, dp(6.5f), fillPaint)

                val tx = badgeCx + badgeR + dp(12f)
                val maxW = (r.right - dp(22f) - tx).coerceAtLeast(dp(40f))
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(15.5f)
                titlePaint.textAlign = Paint.Align.LEFT

                subPaint.color = col
                subPaint.alpha = alpha
                subPaint.textSize = dp(12.5f)
                subPaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(canvas, ev.title, titlePaint, ev.subtitle, subPaint, tx, cy, maxW, dp(2f))
            }

            FluidType.NAVIGATION -> {
                val avSz = dp(44f)
                val navCa = caNavigation
                if (navCa != null) {
                    camlRect.set(r.left + pad, topY, r.left + pad + avSz, topY + avSz)
                    navCa.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawNavigationIcon(canvas, r.left + pad + avSz / 2f, topY + avSz / 2f, avSz * 0.48f, ev.accentColor, alpha)
                }
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz + dp(6f))

                val tx = r.left + pad + avSz + dp(12f)
                val settledMaxW = (expandedWidthPx() - pad * 2f - avSz - dp(12f)).toInt().coerceAtLeast(dp(40f).toInt())

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(16f)
                titlePaint.textAlign = Paint.Align.LEFT
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, settledMaxW.toFloat(), TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + dp(17f), titlePaint)

                drawMultilineSubtitle(canvas, ev.subtitle, tx, topY + dp(22f), settledMaxW, alpha)

                val btnTop = topY + avSz + dp(16f)
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть карту", alpha)
                }
            }

            FluidType.PROGRESS -> {
                val avSz = dp(40f)
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, dp(10f), alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz)

                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0f
                val pctStr = ev.badge.ifBlank { "${(frac * 100f).toInt()}%" }
                chargePaint.color = ev.accentColor
                chargePaint.alpha = alpha
                chargePaint.textSize = dp(17f)
                chargePaint.textAlign = Paint.Align.RIGHT
                val pctW = chargePaint.measureText(pctStr)
                drawCenteredText(canvas, pctStr, r.right - pad, topY + avSz * 0.5f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val tx = r.left + pad + avSz + dp(11f)
                val maxW = (r.right - pad - pctW - dp(10f) - tx).coerceAtLeast(dp(40f))
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(15f)
                titlePaint.textAlign = Paint.Align.LEFT

                subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
                subPaint.alpha = alpha
                subPaint.textSize = dp(12.5f)
                subPaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(canvas, ev.title, titlePaint, ev.subtitle, subPaint, tx, topY + avSz * 0.5f, maxW, dp(2f))

                val barY = topY + avSz + dp(14f)
                val barW = r.width() - pad * 2f
                val barH = dp(6f)
                if (barW > 1f) {
                    fillPaint.color = Color.argb((46 * alpha / 255f).toInt(), 255, 255, 255)
                    tmpRect.set(r.left + pad, barY, r.left + pad + barW, barY + barH)
                    canvas.drawRoundRect(tmpRect, barH / 2f, barH / 2f, fillPaint)

                    fillPaint.color = ev.accentColor
                    fillPaint.alpha = alpha
                    tmpRect.set(r.left + pad, barY, (r.left + pad + max(barH, barW * frac)).coerceAtMost(r.left + pad + barW), barY + barH)
                    canvas.drawRoundRect(tmpRect, barH / 2f, barH / 2f, fillPaint)
                }

                val btnTop = barY + dp(18f)
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть", alpha)
                }
            }

            FluidType.NOTIFICATION -> {
                val avSz = dp(46f)
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, dp(12f), alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz)

                val tx = r.left + pad + avSz + dp(12f)
                val settledMaxW = (expandedWidthPx() - pad * 2f - avSz - dp(12f)).toInt().coerceAtLeast(dp(40f).toInt())

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(15.5f)
                titlePaint.textAlign = Paint.Align.LEFT
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, settledMaxW.toFloat(), TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + dp(16f), titlePaint)

                drawMultilineSubtitle(canvas, ev.subtitle, tx, topY + dp(22f), settledMaxW, alpha)

                val btnTop = topY + avSz + dp(16f)
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть", alpha)
                }
            }

            FluidType.LIVE_UPDATE -> {
                val avSz = dp(42f)
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0.5f
                if (ev.icon != null || (ev.artwork != null && !ev.artwork.isRecycled)) {
                    drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, dp(11f), alpha)
                } else {
                    drawProgressRing(canvas, r.left + pad + avSz / 2f, topY + avSz / 2f, avSz * 0.46f, frac, ev.accentColor, alpha)
                }
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz)

                val chipTxt = ev.shortCriticalText.ifBlank {
                    ev.badge.ifBlank { "${(frac * 100f).toInt()}%" }
                }
                chargePaint.color = ev.accentColor
                chargePaint.alpha = alpha
                chargePaint.textSize = dp(13f)
                val chipTextW = chargePaint.measureText(chipTxt)
                val chipPadH = dp(10f)
                val chipW = chipTextW + chipPadH * 2f
                val chipH = dp(26f)
                val chipL = r.right - pad - chipW
                val chipT = topY + (avSz - chipH) * 0.5f
                fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), Color.red(ev.accentColor), Color.green(ev.accentColor), Color.blue(ev.accentColor))
                tmpRect.set(chipL, chipT, chipL + chipW, chipT + chipH)
                canvas.drawRoundRect(tmpRect, chipH / 2f, chipH / 2f, fillPaint)
                chargePaint.textAlign = Paint.Align.CENTER
                drawCenteredText(canvas, chipTxt, chipL + chipW / 2f, chipT + chipH * 0.5f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val tx = r.left + pad + avSz + dp(12f)
                val maxW = (chipL - dp(10f) - tx).coerceAtLeast(dp(40f))
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(15.5f)
                titlePaint.textAlign = Paint.Align.LEFT

                subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
                subPaint.alpha = alpha
                subPaint.textSize = dp(13f)
                subPaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(canvas, ev.title, titlePaint, ev.subtitle, subPaint, tx, topY + avSz * 0.5f, maxW, dp(2f))

                val barY = topY + avSz + dp(14f)
                val barW = r.width() - pad * 2f
                drawSegmentedJourneyBar(canvas, r.left + pad, barY, barW, ev, alpha)

                val btnTop = barY + dp(20f)
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть", alpha)
                }
            }

            FluidType.HOTSPOT -> {
                val cy = r.centerY()
                val iconR = dp(23f)
                val leftPad = ((r.height() - iconR * 2f) * 0.5f).coerceAtLeast(dp(16f))
                val iconCx = r.left + leftPad + iconR
                val hsLottie = cosHotspot
                val hsCa = caTethering
                if (hsLottie != null) {
                    fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), 0, 210, 106)
                    canvas.drawCircle(iconCx, cy, iconR, fillPaint)
                    hsLottie.setTint(ColorOSAssets.COLOR_HOTSPOT_TEAL)
                    camlRect.set(iconCx - iconR * 0.92f, cy - iconR * 0.92f, iconCx + iconR * 0.92f, cy + iconR * 0.92f)
                    hsLottie.draw(canvas, camlRect, alpha / 255f)
                } else if (hsCa != null) {
                    camlRect.set(iconCx - iconR * 1.1f, cy - iconR * 1.1f, iconCx + iconR * 1.1f, cy + iconR * 1.1f)
                    hsCa.draw(canvas, camlRect, alpha / 255f)
                } else {
                    drawHotspotIcon(canvas, iconCx, cy, iconR, ev.accentColor, alpha)
                }
                val rightEdge = r.right - dp(20f)
                var rightUsed = dp(20f)
                if (ev.actions.isNotEmpty()) {
                    val act = ev.actions[0]
                    activeActionsCount = 1
                    activeActionsBuf[0] = act
                    val btnR = dp(21f)
                    val bx = rightEdge - btnR
                    actionRects[0].set(bx - btnR, cy - btnR, bx + btnR, cy + btnR)
                    val pressK = if (pressedActionIdx == 0) 0.78f else 1f
                    fillPaint.color = if (act.style == 2) ColorOSAssets.COLOR_CALL_RED else ColorOSAssets.COLOR_IOS_BUTTON_DARK
                    fillPaint.alpha = (alpha * pressK).toInt().coerceIn(0, 255)
                    canvas.drawCircle(bx, cy, btnR, fillPaint)
                    drawCloseXGlyph(canvas, bx, cy, dp(7f), Color.WHITE, alpha)
                    rightUsed = (r.right - (bx - btnR)) + dp(10f)
                    cardHeaderHit.set(r.left + leftPad, r.top, bx - btnR - dp(6f), r.bottom)
                } else {
                    cardHeaderHit.set(r.left + leftPad, r.top, r.right - dp(16f), r.bottom)
                    val statusStr = ev.badge.ifBlank { "Активна" }
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = dp(14f)
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val statusW = chargePaint.measureText(statusStr)
                    drawCenteredText(canvas, statusStr, rightEdge, cy, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                    rightUsed = dp(20f) + statusW + dp(12f)
                }

                val tx = iconCx + iconR + dp(12f)
                val maxW = (r.right - rightUsed - tx).coerceAtLeast(dp(40f))
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = dp(15.5f)
                titlePaint.textAlign = Paint.Align.LEFT

                subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
                subPaint.alpha = alpha
                subPaint.textSize = dp(13f)
                subPaint.textAlign = Paint.Align.LEFT

                drawTwoLineCentered(canvas, ev.title, titlePaint, ev.subtitle, subPaint, tx, cy, maxW, dp(2f))
            }

            FluidType.RINGER -> {}
        }

        // Индикатор приватности аккуратно сверху правее выреза камеры (как на iPhone 15 Pro)
        if (ev.type != FluidType.PRIVACY && cfg.showPrivacyDots && (privacyCameraActive || privacyMicActive)) {
            val dotCol = if (privacyCameraActive) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
            fillPaint.color = dotCol
            fillPaint.alpha = alpha
            canvas.drawCircle(r.centerX() + dp(26f), r.top + dp(11f), dp(3f), fillPaint)
        }
    }

    private fun drawMultilineSubtitle(canvas: Canvas, text: String, x: Float, y: Float, maxW: Int, alpha: Int) {
        subPaint.color = Color.argb((alpha * 0.86f).toInt(), 235, 235, 245)
        subPaint.textSize = dp(13.5f)
        val layout = if (cachedSubLayout != null && cachedSubText == text && cachedSubMaxW == maxW) {
            cachedSubLayout!!
        } else {
            StaticLayout.Builder.obtain(text, 0, text.length, subPaint, maxW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
                .also {
                    cachedSubText = text
                    cachedSubMaxW = maxW
                    cachedSubLayout = it
                }
        }
        canvas.save()
        canvas.translate(x, y)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun drawSingleOpenButton(canvas: Canvas, r: RectF, btnTop: Float, label: String, alpha: Int) {
        val pad = dp(22f)
        val btnH = dp(38f)
        btnOpen.set(r.left + pad, btnTop, r.right - pad, btnTop + btnH)
        fillPaint.color = Color.argb((alpha * 0.92f).toInt(), 44, 44, 46)
        canvas.drawRoundRect(btnOpen, btnH / 2f, btnH / 2f, fillPaint)

        titlePaint.color = Color.WHITE
        titlePaint.alpha = alpha
        titlePaint.textSize = dp(14f)
        titlePaint.textAlign = Paint.Align.CENTER
        drawCenteredText(canvas, label, btnOpen.centerX(), btnOpen.centerY(), titlePaint)
        titlePaint.textAlign = Paint.Align.LEFT
    }

    private fun drawActionRow(canvas: Canvas, r: RectF, btnTop: Float, actions: List<FluidAction>, alpha: Int) {
        val count = actions.size.coerceAtMost(3)
        activeActionsCount = count
        if (count == 0) return

        val pad = dp(22f)
        val gap = dp(8f)
        val totalW = r.width() - pad * 2f
        val btnW = (totalW - gap * (count - 1)) / count
        val btnH = dp(38f)

        for (i in 0 until count) {
            val act = actions[i]
            activeActionsBuf[i] = act
            val bx = r.left + pad + i * (btnW + gap)
            val rect = actionRects[i]
            rect.set(bx, btnTop, bx + btnW, btnTop + btnH)

            val pressedBoost = if (pressedActionIdx == i) 0.78f else 1f
            val bgColor = when (act.style) {
                1 -> Color.argb((240 * alpha / 255f * pressedBoost).toInt().coerceIn(0, 255), 48, 209, 88)
                2 -> Color.argb((240 * alpha / 255f * pressedBoost).toInt().coerceIn(0, 255), 255, 59, 48)
                3 -> Color.argb((62 * alpha / 255f * pressedBoost).toInt().coerceIn(0, 255), 255, 159, 10)
                else -> Color.argb(((if (pressedActionIdx == i) 195 else 240) * alpha / 255f).toInt().coerceIn(0, 255), 44, 44, 46)
            }
            fillPaint.color = bgColor
            canvas.drawRoundRect(rect, btnH / 2f, btnH / 2f, fillPaint)

            titlePaint.color = if (act.style == 3) ColorOSAssets.COLOR_TIMER_ORANGE else Color.WHITE
            titlePaint.alpha = alpha
            titlePaint.textSize = if (count >= 3) dp(12.5f) else dp(13.5f)
            titlePaint.textAlign = Paint.Align.CENTER
            val shown = TextUtils.ellipsize(act.label, titlePaint, (btnW - dp(12f)).coerceAtLeast(dp(20f)), TextUtils.TruncateAt.END)
            drawCenteredText(canvas, shown, rect.centerX(), rect.centerY(), titlePaint)
            titlePaint.textAlign = Paint.Align.LEFT
        }
    }

    private fun obtainArtworkShader(bmp: Bitmap): BitmapShader {
        if (artBmp0 === bmp && artShader0 != null) return artShader0!!
        if (artBmp1 === bmp && artShader1 != null) return artShader1!!
        val sh = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        artBmp1 = artBmp0
        artShader1 = artShader0
        artBmp0 = bmp
        artShader0 = sh
        return sh
    }

    private fun drawRoundedArtwork(canvas: Canvas, ev: FluidEvent, x: Float, y: Float, size: Float, rad: Float, alpha: Int) {
        tmpRect.set(x, y, x + size, y + size)
        val bmp = ev.artwork
        val ic = ev.icon
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            // Быстрая GPU-отрисовка через BitmapShader + drawRoundRect без вложенного clipPath!
            val sh = obtainArtworkShader(bmp)
            val sx = size / bmp.width.toFloat()
            val sy = size / bmp.height.toFloat()
            val s = max(sx, sy)
            val dx = x + (size - bmp.width * s) * 0.5f
            val dy = y + (size - bmp.height * s) * 0.5f
            artMatrix.setScale(s, s)
            artMatrix.postTranslate(dx, dy)
            sh.setLocalMatrix(artMatrix)
            artPaint.shader = sh
            artPaint.alpha = alpha
            canvas.drawRoundRect(tmpRect, rad, rad, artPaint)
            artPaint.shader = null
        } else if (ic != null) {
            val save = canvas.save()
            try {
                artPath.reset()
                artPath.addRoundRect(tmpRect, rad, rad, Path.Direction.CW)
                canvas.clipPath(artPath)
                ic.setBounds(x.toInt(), y.toInt(), (x + size).toInt(), (y + size).toInt())
                ic.alpha = alpha
                ic.draw(canvas)
            } catch (_: Throwable) {
                fillPaint.color = ev.accentColor
                fillPaint.alpha = alpha
                canvas.drawRoundRect(tmpRect, rad, rad, fillPaint)
            } finally {
                canvas.restoreToCount(save)
            }
        } else {
            fillPaint.color = ev.accentColor
            fillPaint.alpha = alpha
            canvas.drawRoundRect(tmpRect, rad, rad, fillPaint)
        }
    }

    private fun drawPhoneBadge(canvas: Canvas, cx: Float, cy: Float, r: Float, incoming: Boolean, pulse: Float, alpha: Int) {
        if (incoming) {
            fillPaint.color = Color.argb(((34f + 56f * pulse) * alpha / 255f).toInt().coerceIn(0, 255), 48, 209, 88)
            canvas.drawCircle(cx, cy, r * (1.0f + 0.22f * pulse), fillPaint)
        }
        fillPaint.color = ColorOSAssets.COLOR_CALL_GREEN
        fillPaint.alpha = alpha
        canvas.drawCircle(cx, cy, r, fillPaint)
        drawPhoneHandsetGlyph(canvas, cx, cy, r * 0.48f, Color.WHITE, decline = false, alpha = alpha)
    }

    private fun drawTimerIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, isStopwatch: Boolean, color: Int, alpha: Int) {
        fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawCircle(cx, cy, r, fillPaint)

        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = (r * 0.16f).coerceIn(3f, 5.5f)
        val dialR = r * 0.62f
        canvas.drawCircle(cx, cy + (if (isStopwatch) r * 0.08f else 0f), dialR, strokePaint)
        if (isStopwatch) {
            canvas.drawLine(cx - r * 0.24f, cy - dialR - r * 0.12f, cx + r * 0.24f, cy - dialR - r * 0.12f, strokePaint)
            canvas.drawLine(cx, cy + r * 0.08f, cx + dialR * 0.48f, cy - dialR * 0.30f, strokePaint)
        } else {
            canvas.drawLine(cx, cy, cx, cy - dialR * 0.55f, strokePaint)
            canvas.drawLine(cx, cy, cx + dialR * 0.42f, cy + dialR * 0.22f, strokePaint)
        }
    }

    private fun drawRecordDotIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, pulse: Float, alpha: Int) {
        fillPaint.color = Color.argb(((32f + 48f * pulse) * alpha / 255f).toInt().coerceIn(0, 255), 255, 59, 48)
        canvas.drawCircle(cx, cy, r, fillPaint)
        strokePaint.color = Color.argb((180 * alpha / 255f).toInt(), 255, 59, 48)
        strokePaint.strokeWidth = (r * 0.13f).coerceIn(2.5f, 4.5f)
        canvas.drawCircle(cx, cy, r * 0.78f, strokePaint)
        fillPaint.color = ColorOSAssets.COLOR_RECORD_RED
        fillPaint.alpha = ((175f + 80f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, r * (0.40f + 0.08f * pulse), fillPaint)
    }

    private fun drawNavigationIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        canvas.drawCircle(cx, cy, r, fillPaint)

        fillPaint.color = Color.WHITE
        fillPaint.alpha = alpha
        artPath.reset()
        artPath.moveTo(cx, cy - r * 0.52f)
        artPath.lineTo(cx + r * 0.42f, cy + r * 0.44f)
        artPath.lineTo(cx, cy + r * 0.22f)
        artPath.lineTo(cx - r * 0.42f, cy + r * 0.44f)
        artPath.close()
        canvas.drawPath(artPath, fillPaint)
    }

    private fun drawProgressRing(canvas: Canvas, cx: Float, cy: Float, r: Float, frac: Float, color: Int, alpha: Int) {
        strokePaint.strokeWidth = (r * 0.22f).coerceIn(3.5f, 5.5f)
        strokePaint.color = Color.argb((56 * alpha / 255f).toInt(), 255, 255, 255)
        tmpRect.set(cx - r * 0.75f, cy - r * 0.75f, cx + r * 0.75f, cy + r * 0.75f)
        canvas.drawOval(tmpRect, strokePaint)

        strokePaint.color = color
        strokePaint.alpha = alpha
        canvas.drawArc(tmpRect, -90f, 360f * frac.coerceIn(0.05f, 1f), false, strokePaint)
    }

    private fun drawTorchIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
        fillPaint.color = Color.argb((48 * alpha / 255f).toInt(), 255, 214, 10)
        canvas.drawCircle(cx, cy, r, fillPaint)
        fillPaint.color = ColorOSAssets.COLOR_TORCH_AMBER
        fillPaint.alpha = alpha
        // Голова + рукоятка фонарика
        artPath.reset()
        artPath.moveTo(cx - r * 0.36f, cy - r * 0.44f)
        artPath.lineTo(cx + r * 0.36f, cy - r * 0.44f)
        artPath.lineTo(cx + r * 0.20f, cy - r * 0.08f)
        artPath.lineTo(cx + r * 0.20f, cy + r * 0.48f)
        artPath.lineTo(cx - r * 0.20f, cy + r * 0.48f)
        artPath.lineTo(cx - r * 0.20f, cy - r * 0.08f)
        artPath.close()
        canvas.drawPath(artPath, fillPaint)
    }

    private fun drawBluetoothIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
        fillPaint.color = Color.argb((54 * alpha / 255f).toInt(), 10, 132, 255)
        canvas.drawCircle(cx, cy, r, fillPaint)

        strokePaint.color = ColorOSAssets.COLOR_BT_BLUE
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = (r * 0.16f).coerceIn(3f, 5f)
        val dx = r * 0.30f
        val dy = r * 0.50f
        canvas.drawLine(cx, cy - dy, cx, cy + dy, strokePaint)
        canvas.drawLine(cx, cy - dy, cx + dx, cy - dy * 0.42f, strokePaint)
        canvas.drawLine(cx + dx, cy - dy * 0.42f, cx - dx, cy + dy * 0.42f, strokePaint)
        canvas.drawLine(cx, cy + dy, cx + dx, cy + dy * 0.42f, strokePaint)
        canvas.drawLine(cx + dx, cy + dy * 0.42f, cx - dx, cy - dy * 0.42f, strokePaint)
    }

    private fun drawHotspotIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        fillPaint.color = Color.argb((48 * alpha / 255f).toInt(), Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawCircle(cx, cy, r, fillPaint)

        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = (r * 0.14f).coerceIn(2.6f, 4.5f)
        // Внешние дуги раздачи Wi-Fi (слева и справа от точки)
        val rOut = r * 0.68f
        tmpRect.set(cx - rOut, cy - rOut, cx + rOut, cy + rOut)
        canvas.drawArc(tmpRect, -42f, 84f, false, strokePaint)
        canvas.drawArc(tmpRect, 138f, 84f, false, strokePaint)

        val rMid = r * 0.42f
        tmpRect.set(cx - rMid, cy - rMid, cx + rMid, cy + rMid)
        canvas.drawArc(tmpRect, -45f, 90f, false, strokePaint)
        canvas.drawArc(tmpRect, 135f, 90f, false, strokePaint)

        fillPaint.color = blendColor(color, Color.WHITE, 0.35f)
        fillPaint.alpha = alpha
        canvas.drawCircle(cx, cy, (r * 0.17f).coerceAtLeast(3.5f), fillPaint)
    }

    /** Сегментированная шкала маршрута Android 17 ProgressStyle (сегменты + milestone точки + светящийся трекер). */
    private fun drawSegmentedJourneyBar(
        canvas: Canvas,
        left: Float,
        barY: Float,
        totalW: Float,
        ev: FluidEvent,
        alpha: Int
    ) {
        val barH = dp(5f)
        val barR = barH / 2f
        val maxVal = ev.progressMax.coerceAtLeast(1)
        val curVal = ev.progress.coerceIn(0, maxVal)
        val frac = (curVal.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
        if (totalW <= 1f) return

        val segs = ev.progressSegments
        if (segs.isEmpty()) {
            fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), 255, 255, 255)
            tmpRect.set(left, barY, left + totalW, barY + barH)
            canvas.drawRoundRect(tmpRect, barR, barR, fillPaint)

            fillPaint.color = ev.accentColor
            fillPaint.alpha = alpha
            tmpRect.set(left, barY, (left + max(barH, totalW * frac)).coerceAtMost(left + totalW), barY + barH)
            canvas.drawRoundRect(tmpRect, barR, barR, fillPaint)
        } else {
            val sumLen = segs.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
            val gap = dp(2.5f)
            val usableW = (totalW - gap * (segs.size - 1)).coerceAtLeast(dp(12f))
            var cursorX = left
            var accumUnits = 0f

            for (seg in segs) {
                val segUnits = seg.length.coerceAtLeast(1).toFloat()
                val segW = usableW * (segUnits / sumLen.toFloat())
                val segColor = if (seg.color != 0) seg.color else ev.accentColor

                // Фон сегмента
                fillPaint.color = Color.argb((44 * alpha / 255f).toInt(), Color.red(segColor), Color.green(segColor), Color.blue(segColor))
                tmpRect.set(cursorX, barY, cursorX + segW, barY + barH)
                canvas.drawRoundRect(tmpRect, barR, barR, fillPaint)

                // Заполненная часть сегмента
                val segStartFrac = accumUnits / sumLen.toFloat()
                val segEndFrac = (accumUnits + segUnits) / sumLen.toFloat()
                val localFill = ((frac - segStartFrac) / (segEndFrac - segStartFrac).coerceAtLeast(0.001f)).coerceIn(0f, 1f)
                if (localFill > 0.01f) {
                    fillPaint.color = segColor
                    fillPaint.alpha = alpha
                    tmpRect.set(cursorX, barY, cursorX + max(barH, segW * localFill).coerceAtMost(segW), barY + barH)
                    canvas.drawRoundRect(tmpRect, barR, barR, fillPaint)
                }

                cursorX += segW + gap
                accumUnits += segUnits
            }
        }

        // Вехи-точки маршрута (progressPoints)
        val cy = barY + barH / 2f
        for (pt in ev.progressPoints) {
            val pf = (pt.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
            val px = left + totalW * pf
            val passed = pf <= frac + 0.005f
            fillPaint.color = if (passed) Color.argb(alpha, 255, 255, 255) else Color.argb((120 * alpha / 255f).toInt(), 255, 255, 255)
            canvas.drawCircle(px, cy, dp(2f), fillPaint)
        }

        // Светящийся бегунок текущего прогресса (безопасный диапазон без EmptyRange при сжатии)
        val padTrack = dp(3.5f)
        val loX = left + padTrack
        val hiX = max(loX, left + totalW - padTrack)
        val trackerX = (left + totalW * frac).coerceIn(loX, hiX)
        fillPaint.color = Color.argb((78 * alpha / 255f).toInt(), Color.red(ev.accentColor), Color.green(ev.accentColor), Color.blue(ev.accentColor))
        canvas.drawCircle(trackerX, cy, dp(5.8f), fillPaint)
        fillPaint.color = Color.argb(alpha, 255, 255, 255)
        canvas.drawCircle(trackerX, cy, dp(3.6f), fillPaint)
        fillPaint.color = ev.accentColor
        fillPaint.alpha = alpha
        canvas.drawCircle(trackerX, cy, dp(2f), fillPaint)
    }

    private fun drawVoiceprint(
        canvas: Canvas,
        x: Float,
        cy: Float,
        w: Float,
        maxH: Float,
        color: Int,
        alpha: Int,
        playing: Boolean,
        useAudioSpectrum: Boolean = true
    ) {
        // Официальный ColorOS 16 voiceprintDark.json для медиа при отсутствии живого FFT-спектра
        val vpLottie = cosVoiceprint
        if (playing && useAudioSpectrum && vpLottie != null && smoothAudioEnergy < 0.04f) {
            vpLottie.ensurePlaying(looping = true, playbackSpeed = 1.05f)
            vpLottie.setTint(color)
            val sz = max(w, maxH) * 1.08f
            val vcx = x + w * 0.5f
            camlRect.set(vcx - sz * 0.5f, cy - sz * 0.5f, vcx + sz * 0.5f, cy + sz * 0.5f)
            vpLottie.draw(canvas, camlRect, alpha / 255f)
            return
        }
        // Живой 6-полосный аудио-спектр с купольной огибающей
        val bars = 6
        val bandOrder = voiceprintBandOrder
        val envelope = voiceprintEnvelope
        val barW = w / (bars * 1.95f - 0.95f)
        val step = barW * 1.95f
        val altTint = blendColor(color, Color.WHITE, 0.28f)
        for (i in 0 until bars) {
            val level = when {
                !playing -> 0f
                useAudioSpectrum -> {
                    val base = smoothBands[bandOrder[i]].coerceIn(0f, 1f)
                    val shimmer = 0.08f * sin((animTime * 7.2f + i * 1.15f).toDouble()).toFloat()
                    (base + shimmer).coerceIn(0f, 1f)
                }
                else -> (0.5f + 0.5f * sin((animTime * 4.8f * (1.10f + i * 0.18f) + i * 1.1f).toDouble()).toFloat()).coerceIn(0f, 1f)
            }
            val f = if (playing) (0.16f + 0.84f * level * envelope[i]) else (0.18f * envelope[i] + 0.08f)
            val h = max(barW, maxH * f)
            val bx = x + i * step
            fillPaint.color = if (i % 2 == 1) altTint else color
            fillPaint.alpha = alpha
            tmpRect.set(bx, cy - h / 2f, bx + barW, cy + h / 2f)
            canvas.drawRoundRect(tmpRect, barW / 2f, barW / 2f, fillPaint)
        }
    }

    private fun drawPlayPauseGlyph(canvas: Canvas, cx: Float, cy: Float, playing: Boolean, alpha: Int, pressed: Boolean = false) {
        val sc = if (pressed) 0.86f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1
        if (playing) {
            // SF Symbol pause.fill (две гладкие скруглённые капсулы Apple)
            fillPaint.color = Color.WHITE
            fillPaint.alpha = alpha
            val bw = dp(5.8f)
            val bh = dp(22f)
            val gap = dp(4.8f)
            tmpRect.set(cx - gap / 2f - bw, cy - bh / 2f, cx - gap / 2f, cy + bh / 2f)
            canvas.drawRoundRect(tmpRect, dp(2.2f), dp(2.2f), fillPaint)
            tmpRect.set(cx + gap / 2f, cy - bh / 2f, cx + gap / 2f + bw, cy + bh / 2f)
            canvas.drawRoundRect(tmpRect, dp(2.2f), dp(2.2f), fillPaint)
        } else {
            // SF Symbol play.fill (мягкий скруглённый треугольник через CornerPathEffect)
            sfPlayPaint.color = Color.WHITE
            sfPlayPaint.alpha = alpha
            val rx = dp(10.5f)
            val ry = dp(12f)
            artPath.reset()
            artPath.moveTo(cx - rx * 0.72f, cy - ry)
            artPath.lineTo(cx + rx * 1.15f, cy)
            artPath.lineTo(cx - rx * 0.72f, cy + ry)
            artPath.close()
            canvas.drawPath(artPath, sfPlayPaint)
        }
        if (save != -1) canvas.restoreToCount(save)
    }

    private fun drawSkipGlyph(canvas: Canvas, cx: Float, cy: Float, next: Boolean, alpha: Int, pressed: Boolean = false) {
        // SF Symbol forward.fill / backward.fill (ДВА перекрывающихся скруглённых треугольника Apple!)
        val sc = if (pressed) 0.86f else 1f
        val save = if (pressed) canvas.save().also { canvas.scale(sc, sc, cx, cy) } else -1
        sfGlyphPaint.color = Color.WHITE
        sfGlyphPaint.alpha = alpha
        val dir = if (next) 1f else -1f
        val triW = dp(11.5f)
        val triH = dp(8.5f)
        val shift = dp(5.0f)

        // Задний треугольник
        val x1 = cx - shift * dir
        artPath.reset()
        artPath.moveTo(x1 - triW * 0.55f * dir, cy - triH)
        artPath.lineTo(x1 + triW * 0.65f * dir, cy)
        artPath.lineTo(x1 - triW * 0.55f * dir, cy + triH)
        artPath.close()
        canvas.drawPath(artPath, sfGlyphPaint)

        // Передний треугольник
        val x2 = cx + shift * dir
        artPath.reset()
        artPath.moveTo(x2 - triW * 0.55f * dir, cy - triH)
        artPath.lineTo(x2 + triW * 0.65f * dir, cy)
        artPath.lineTo(x2 - triW * 0.55f * dir, cy + triH)
        artPath.close()
        canvas.drawPath(artPath, sfGlyphPaint)

        if (save != -1) canvas.restoreToCount(save)
    }

    private fun drawAirPlayGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
        // SF Symbol airplayaudio (3 концентрические дуги + нижний скруглённый треугольник)
        strokePaint.color = Color.argb((195 * alpha / 255f).toInt(), 235, 235, 245)
        strokePaint.strokeWidth = dp(1.7f)
        val radii = floatArrayOf(r * 0.98f, r * 0.68f, r * 0.38f)
        for (rad in radii) {
            tmpRect.set(cx - rad, cy - rad - dp(1f), cx + rad, cy + rad - dp(1f))
            canvas.drawArc(tmpRect, 140f, 260f, false, strokePaint)
        }
        sfGlyphPaint.color = Color.argb((210 * alpha / 255f).toInt(), 235, 235, 245)
        artPath.reset()
        artPath.moveTo(cx, cy + r * 0.25f)
        artPath.lineTo(cx + r * 0.56f, cy + r * 0.96f)
        artPath.lineTo(cx - r * 0.56f, cy + r * 0.96f)
        artPath.close()
        canvas.drawPath(artPath, sfGlyphPaint)
    }

    private fun drawBatteryGlyph(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, pct: Int, charging: Boolean, alpha: Int) {
        // Оригинальная iOS-батарея: скруглённый контур + клемма справа + зелёное заполнение + молния
        val nubW = dp(2.2f)
        val bodyW = w - nubW - dp(1.4f)
        val rad = h * 0.28f

        strokePaint.color = Color.argb((150 * alpha / 255f).toInt(), 255, 255, 255)
        strokePaint.strokeWidth = dp(1.3f)
        tmpRect.set(x, y, x + bodyW, y + h)
        canvas.drawRoundRect(tmpRect, rad, rad, strokePaint)

        // Правый контакт батареи
        fillPaint.color = Color.argb((150 * alpha / 255f).toInt(), 255, 255, 255)
        tmpRect.set(x + bodyW + dp(1.2f), y + h * 0.30f, x + w, y + h * 0.70f)
        canvas.drawRoundRect(tmpRect, dp(1f), dp(1f), fillPaint)

        // Заполнение пропорционально проценту заряда
        val inset = dp(2.0f)
        val innerW = (bodyW - inset * 2f).coerceAtLeast(1f)
        val fillW = (innerW * (pct.coerceIn(5, 100) / 100f)).coerceAtLeast(dp(2.5f))
        fillPaint.color = if (pct <= 20 && !charging) ColorOSAssets.COLOR_CALL_RED else ColorOSAssets.COLOR_SUPERVOOC
        fillPaint.alpha = alpha
        tmpRect.set(x + inset, y + inset, x + inset + fillW, y + h - inset)
        canvas.drawRoundRect(tmpRect, (h - inset * 2f) * 0.26f, (h - inset * 2f) * 0.26f, fillPaint)

        if (charging) {
            drawBoltIcon(canvas, x + bodyW * 0.5f, y + h * 0.5f, h * 0.44f, Color.WHITE, alpha)
        }
    }

    private fun drawPhoneHandsetGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, decline: Boolean, alpha: Int) {
        val save = canvas.save()
        // Базовая фигура — горизонтальная трубка дугой вверх (phone.down.fill, 0° = положить трубку).
        // Поворот на -135° даёт классический iOS phone.fill (верхний левый динамик -> нижний правый микрофон).
        if (!decline) {
            canvas.rotate(-135f, cx, cy)
        }
        val arcCy = cy + r * 0.48f
        val arcR = r * 0.96f
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = (r * 0.38f).coerceIn(dp(2.4f), dp(5.0f))
        tmpRect.set(cx - arcR, arcCy - arcR, cx + arcR, arcCy + arcR)
        canvas.drawArc(tmpRect, 208f, 124f, false, strokePaint)

        // Округлые чашечки трубки с обоих концов дуги (как в SF Symbols phone.down.fill / phone.fill)
        fillPaint.color = color
        fillPaint.alpha = alpha
        val capW = r * 0.48f
        val capH = r * 0.42f
        val capRad = capH * 0.42f
        val capY = cy + r * 0.14f
        val capDx = r * 0.72f

        canvas.save()
        canvas.rotate(18f, cx - capDx, capY)
        tmpRect.set(cx - capDx - capW / 2f, capY - capH / 2f, cx - capDx + capW / 2f, capY + capH / 2f)
        canvas.drawRoundRect(tmpRect, capRad, capRad, fillPaint)
        canvas.restore()

        canvas.save()
        canvas.rotate(-18f, cx + capDx, capY)
        tmpRect.set(cx + capDx - capW / 2f, capY - capH / 2f, cx + capDx + capW / 2f, capY + capH / 2f)
        canvas.drawRoundRect(tmpRect, capRad, capRad, fillPaint)
        canvas.restore()

        canvas.restoreToCount(save)
    }

    private fun drawCallUtilityGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, label: String, color: Int, alpha: Int) {
        val low = label.lowercase(Locale.ROOT)
        val isSpeaker = low.contains("динамик") || low.contains("громк") || low.contains("speaker") || low.contains("audio") || low.contains("аудио")
        if (isSpeaker) {
            // SF Symbols speaker.wave.2.fill
            fillPaint.color = color
            fillPaint.alpha = alpha
            artPath.reset()
            artPath.moveTo(cx - r * 0.78f, cy - r * 0.28f)
            artPath.lineTo(cx - r * 0.36f, cy - r * 0.28f)
            artPath.lineTo(cx + r * 0.08f, cy - r * 0.68f)
            artPath.lineTo(cx + r * 0.08f, cy + r * 0.68f)
            artPath.lineTo(cx - r * 0.36f, cy + r * 0.28f)
            artPath.lineTo(cx - r * 0.78f, cy + r * 0.28f)
            artPath.close()
            canvas.drawPath(artPath, fillPaint)

            strokePaint.color = color
            strokePaint.alpha = alpha
            strokePaint.strokeWidth = (r * 0.18f).coerceIn(dp(1.6f), dp(2.8f))
            val w1 = r * 0.42f
            tmpRect.set(cx + r * 0.08f - w1 * 0.55f, cy - w1, cx + r * 0.08f + w1 * 1.15f, cy + w1)
            canvas.drawArc(tmpRect, -45f, 90f, false, strokePaint)
            val w2 = r * 0.74f
            tmpRect.set(cx + r * 0.08f - w2 * 0.45f, cy - w2, cx + r * 0.08f + w2 * 1.05f, cy + w2)
            canvas.drawArc(tmpRect, -48f, 96f, false, strokePaint)
            return
        }

        // SF Symbols mic.fill (или mic.slash.fill если звук уже выключен)
        val isSlashed = low.contains("unmute") || low.contains("вкл")
        fillPaint.color = color
        fillPaint.alpha = alpha
        val capW = r * 0.56f
        val capH = r * 0.96f
        val capTop = cy - r * 0.78f
        tmpRect.set(cx - capW / 2f, capTop, cx + capW / 2f, capTop + capH)
        canvas.drawRoundRect(tmpRect, capW / 2f, capW / 2f, fillPaint)

        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = (r * 0.18f).coerceIn(dp(1.6f), dp(2.6f))
        val cupR = r * 0.54f
        val cupCy = cy - r * 0.08f
        tmpRect.set(cx - cupR, cupCy - cupR, cx + cupR, cupCy + cupR)
        canvas.drawArc(tmpRect, 10f, 160f, false, strokePaint)
        canvas.drawLine(cx, cupCy + cupR, cx, cy + r * 0.76f, strokePaint)
        canvas.drawLine(cx - r * 0.34f, cy + r * 0.76f, cx + r * 0.34f, cy + r * 0.76f, strokePaint)

        if (isSlashed) {
            strokePaint.strokeWidth = (r * 0.20f).coerceIn(dp(1.8f), dp(2.8f))
            canvas.drawLine(cx - r * 0.68f, cy - r * 0.68f, cx + r * 0.68f, cy + r * 0.68f, strokePaint)
        }
    }

    private fun drawMiniPausePlay(canvas: Canvas, cx: Float, cy: Float, r: Float, playing: Boolean, color: Int, alpha: Int) {
        if (playing) {
            fillPaint.color = color
            fillPaint.alpha = alpha
            val bw = r * 0.52f
            val bh = r * 1.75f
            val gap = r * 0.45f
            tmpRect.set(cx - gap / 2f - bw, cy - bh / 2f, cx - gap / 2f, cy + bh / 2f)
            canvas.drawRoundRect(tmpRect, bw * 0.4f, bw * 0.4f, fillPaint)
            tmpRect.set(cx + gap / 2f, cy - bh / 2f, cx + gap / 2f + bw, cy + bh / 2f)
            canvas.drawRoundRect(tmpRect, bw * 0.4f, bw * 0.4f, fillPaint)
        } else {
            sfGlyphPaint.color = color
            sfGlyphPaint.alpha = alpha
            artPath.reset()
            artPath.moveTo(cx - r * 0.55f, cy - r * 0.90f)
            artPath.lineTo(cx + r * 0.95f, cy)
            artPath.lineTo(cx - r * 0.55f, cy + r * 0.90f)
            artPath.close()
            canvas.drawPath(artPath, sfGlyphPaint)
        }
    }

    private fun drawCloseXGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = dp(2.4f)
        canvas.drawLine(cx - r, cy - r, cx + r, cy + r, strokePaint)
        canvas.drawLine(cx + r, cy - r, cx - r, cy + r, strokePaint)
    }

    private fun drawHeadphonesGlyph(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = (r * 0.24f).coerceIn(dp(1.8f), dp(3.0f))
        tmpRect.set(cx - r * 0.78f, cy - r * 0.72f, cx + r * 0.78f, cy + r * 0.84f)
        canvas.drawArc(tmpRect, 180f, 180f, false, strokePaint)
        fillPaint.color = color
        fillPaint.alpha = alpha
        val cupW = r * 0.36f
        val cupH = r * 0.68f
        tmpRect.set(cx - r * 0.92f, cy + r * 0.02f, cx - r * 0.92f + cupW, cy + r * 0.02f + cupH)
        canvas.drawRoundRect(tmpRect, cupW * 0.5f, cupW * 0.5f, fillPaint)
        tmpRect.set(cx + r * 0.92f - cupW, cy + r * 0.02f, cx + r * 0.92f, cy + r * 0.02f + cupH)
        canvas.drawRoundRect(tmpRect, cupW * 0.5f, cupW * 0.5f, fillPaint)
    }

    private fun drawBoltIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, alpha: Int) {
        fillPaint.color = color
        fillPaint.alpha = alpha
        artPath.reset()
        artPath.moveTo(cx + r * 0.15f, cy - r)
        artPath.lineTo(cx - r * 0.65f, cy + r * 0.12f)
        artPath.lineTo(cx - r * 0.05f, cy + r * 0.12f)
        artPath.lineTo(cx - r * 0.25f, cy + r)
        artPath.lineTo(cx + r * 0.65f, cy - r * 0.12f)
        artPath.lineTo(cx + r * 0.05f, cy - r * 0.12f)
        artPath.close()
        canvas.drawPath(artPath, fillPaint)
    }

    private fun drawRingerIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, ringerMode: Int, color: Int, alpha: Int) {
        // SF Symbol bell.fill / bell.slash.fill (сплошной iOS-колокольчик)
        fillPaint.color = color
        fillPaint.alpha = alpha
        artPath.reset()
        artPath.moveTo(cx, cy - r * 1.05f)
        artPath.cubicTo(cx - r * 0.72f, cy - r * 1.02f, cx - r * 0.76f, cy - r * 0.15f, cx - r * 0.98f, cy + r * 0.52f)
        artPath.lineTo(cx + r * 0.98f, cy + r * 0.52f)
        artPath.cubicTo(cx + r * 0.76f, cy - r * 0.15f, cx + r * 0.72f, cy - r * 1.02f, cx, cy - r * 1.05f)
        artPath.close()
        canvas.drawPath(artPath, fillPaint)
        canvas.drawCircle(cx, cy + r * 0.74f, r * 0.28f, fillPaint)

        if (ringerMode == 0) {
            strokePaint.color = color
            strokePaint.alpha = alpha
            strokePaint.strokeWidth = dp(1.7f)
            canvas.drawLine(cx - r * 1.05f, cy - r * 0.92f, cx + r * 1.05f, cy + r * 0.92f, strokePaint)
        }
    }

    private fun formatClock(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        if (totalSec == lastClockFmtSec) return lastClockFmtStr
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        val s = if (hours > 0L) "%d:%02d:%02d".format(hours, mins, secs) else "%02d:%02d".format(mins, secs)
        lastClockFmtSec = totalSec
        lastClockFmtStr = s
        return s
    }

    /** Формат времени как в плеере iOS (0:30, 1:45 — без лишнего ведущего нуля у минут). */
    private fun formatMediaTime(ms: Long, isRemaining: Boolean = false): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        if (!isRemaining && totalSec == lastElapsedFmtSec) return lastElapsedFmtStr
        if (isRemaining && totalSec == lastRemainFmtSec) return lastRemainFmtStr
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        val s = if (hours > 0L) "%d:%02d:%02d".format(hours, mins, secs) else "%d:%02d".format(mins, secs)
        if (isRemaining) {
            lastRemainFmtSec = totalSec
            lastRemainFmtStr = s
        } else {
            lastElapsedFmtSec = totalSec
            lastElapsedFmtStr = s
        }
        return s
    }

    private fun blendColor(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val r = (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt()
        val g = (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt()
        val bl = (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt()
        return Color.rgb(r, g, bl)
    }

    private fun findHitActionIndex(x: Float, y: Float): Int {
        val count = activeActionsCount.coerceAtMost(actionRects.size)
        for (i in 0 until count) {
            if (!actionRects[i].isEmpty && actionRects[i].contains(x, y)) return i
        }
        return -1
    }

    private fun findHitChipIndex(x: Float, y: Float): Int {
        val count = chipEvents.size.coerceAtMost(chipRects.size)
        for (i in 0 until count) {
            if (!chipRects[i].isEmpty && chipRects[i].contains(x, y)) return i
        }
        return -1
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        return try {
            onTouchEventInternal(event)
        } catch (err: Throwable) {
            Log.e(TAG, "onTouchEvent safely caught", err)
            false
        }
    }

    private fun onTouchEventInternal(event: MotionEvent): Boolean {
        if (shadeHidden) return false
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            if (mode == FluidMode.EXPANDED) setExpanded(false)
            return true
        }
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 1:1 iPhone: упругий «Jindo»-отскок при нажатии на пустую капсулу в покое
                if (mode == FluidMode.HIDDEN) {
                    if (showIdlePillNow && !compactHitRect.isEmpty && compactHitRect.contains(x, y)) {
                        spW.velocity += dp(220f)
                        spH.velocity += dp(58f)
                        spPressScale.value = 0.962f
                        spPressScale.target = 1f
                        taptic.tap()
                        driver.minFrameIntervalNs = 0L
                        wakeDriverIfInteractive()
                        return true
                    }
                    return false
                }
                if (active == null) return false
                touchOnDroplet = false
                longPressTriggered = false
                removeCallbacks(longPressExpandTask)
                if (mode == FluidMode.COMPACT) {
                    val inDropVisual = secondary != null && !dropletRect.isEmpty && dropletRect.contains(x, y)
                    val inDrop = secondary != null && !dropletHitRect.isEmpty && dropletHitRect.contains(x, y)
                    val inMain = !compactHitRect.isEmpty && compactHitRect.contains(x, y)
                    if (!inDrop && !inMain) return false
                    touchOnDroplet = inDropVisual || (inDrop && !inMain)
                }
                if (mode == FluidMode.EXPANDED && !bodyRect.isEmpty && !bodyRect.contains(x, y)) {
                    setExpanded(false)
                    dragging = false
                    return true
                }
                downX = x; downY = y
                dragging = true; moved = false
                downOnSlider = (mode == FluidMode.EXPANDED && active?.type == FluidType.MEDIA && !sliderHit.isEmpty && sliderHit.contains(x, y))
                if (downOnSlider && sliderBarR > sliderBarL) {
                    scrubPreviewFrac = ((x - sliderBarL) / (sliderBarR - sliderBarL)).coerceIn(0f, 1f)
                } else {
                    scrubPreviewFrac = -1f
                }
                if (!touchOnDroplet && !downOnSlider) {
                    // 1:1 iPhone Dynamic Island: упругий преднатяг при удержании в компактном режиме + запуск long-press
                    val useIosLongPress = cfg.iosLongPressExpand && mode == FluidMode.COMPACT &&
                        active?.type != FluidType.RINGER && active?.type != FluidType.UNLOCK
                    spPressScale.target = when {
                        useIosLongPress -> 1.032f
                        mode == FluidMode.COMPACT -> 0.968f
                        else -> 0.986f
                    }
                    if (useIosLongPress) {
                        postDelayed(longPressExpandTask, 220L)
                    }
                    driver.minFrameIntervalNs = 0L
                    wakeDriverIfInteractive()
                }
                pressedCtrl = when {
                    mode != FluidMode.EXPANDED -> 0
                    btnPrev.contains(x, y) -> 1
                    btnPlay.contains(x, y) -> 2
                    btnNext.contains(x, y) -> 3
                    else -> 0
                }
                pressedActionIdx = if (mode == FluidMode.EXPANDED) findHitActionIndex(x, y) else -1
                if (pressedCtrl != 0 || pressedActionIdx >= 0 || downOnSlider) invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val dx = x - downX
                val dy = y - downY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    moved = true
                    removeCallbacks(longPressExpandTask)
                    if (pressedCtrl != 0 || pressedActionIdx >= 0) {
                        pressedCtrl = 0
                        pressedActionIdx = -1
                        invalidate()
                    }
                }
                if (downOnSlider) {
                    if (sliderBarR > sliderBarL) {
                        scrubPreviewFrac = ((x - sliderBarL) / (sliderBarR - sliderBarL)).coerceIn(0f, 1f)
                        invalidate()
                    }
                } else {
                    spDragX.target = (dx * 0.22f).coerceIn(-dp(25f), dp(25f))
                    spDragY.target = if (mode == FluidMode.COMPACT) (dy * 0.30f).coerceIn(-dp(5f), dp(29f)) else (dy * 0.22f).coerceIn(-dp(29f), dp(11f))
                }
                driver.minFrameIntervalNs = 0L
                wakeDriverIfInteractive()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                resetTouchState()
                invalidate()
                wakeDriverIfInteractive()
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressExpandTask)
                val upPressedCtrl = pressedCtrl
                val upPressedAction = pressedActionIdx
                val wasMoved = moved
                if (pressedCtrl != 0 || pressedActionIdx >= 0) {
                    pressedCtrl = 0
                    pressedActionIdx = -1
                    invalidate()
                }
                touchDownActive = false
                spPressScale.target = 1f
                if (longPressTriggered) {
                    longPressTriggered = false
                    dragging = false
                    moved = false
                    return true
                }
                if (!dragging) return false
                val wasDropTouch = touchOnDroplet
                val wasOnSlider = downOnSlider
                touchOnDroplet = false
                downOnSlider = false
                scrubPreviewFrac = -1f
                dragging = false
                moved = false
                val dx = x - downX
                val dy = y - downY
                spDragX.target = 0f
                spDragY.target = 0f
                wakeDriverIfInteractive()

                val ev = active ?: return true
                val swipeH = dp(18f)
                val swipeV = dp(16f)

                // Жесты по отдельной капле: свайп влево/вправо = переключение, тап = поменять местами, свайп вверх = закрыть
                if (mode == FluidMode.COMPACT && wasDropTouch) {
                    when {
                        abs(dx) > swipeH && abs(dx) > abs(dy) * 1.1f -> {
                            taptic.switchActivity()
                            onCycleLiveActivity?.invoke(if (dx < 0f) 1 else -1)
                        }
                        dy < -swipeV -> {
                            taptic.collapse()
                            secondary?.let { onDismissEvent?.invoke(it) }
                        }
                        !wasMoved -> {
                            taptic.switchActivity()
                            onSwapSecondary?.invoke()
                        }
                    }
                    return true
                }

                // Горизонтальный свайп переключает одновременные активности и в компактном, и в раскрытом режиме!
                val isHorizontalCycle = !wasOnSlider && liveCount > 1 && abs(dx) > swipeH && abs(dx) > abs(dy) * 1.1f
                val isDismissSwipe = mode == FluidMode.COMPACT && (dy < -swipeV || (liveCount <= 1 && abs(dx) > dp(34f)))
                val isCollapseSwipe = mode == FluidMode.EXPANDED && dy < -dp(20f)
                val isExpandSwipe = mode == FluidMode.COMPACT && dy > swipeV

                when {
                    wasOnSlider && mode == FluidMode.EXPANDED && ev.type == FluidType.MEDIA && ev.durationMs > 0L && sliderBarR > sliderBarL -> {
                        val frac = ((x - sliderBarL) / (sliderBarR - sliderBarL)).coerceIn(0f, 1f)
                        taptic.tap()
                        onMediaSeek?.invoke((ev.durationMs * frac).toLong())
                    }
                    isHorizontalCycle -> {
                        taptic.switchActivity()
                        onCycleLiveActivity?.invoke(if (dx < 0f) 1 else -1)
                    }
                    isDismissSwipe -> {
                        taptic.collapse()
                        onDismissEvent?.invoke(ev)
                    }
                    isCollapseSwipe -> setExpanded(false)
                    isExpandSwipe -> {
                        if (ev.type == FluidType.RINGER) {
                            taptic.collapse()
                            onDismissEvent?.invoke(ev)
                        } else setExpanded(true)
                    }
                    !wasMoved -> {
                        if (mode == FluidMode.EXPANDED) {
                            val hitChip = findHitChipIndex(x, y)
                            val hitAct = findHitActionIndex(x, y)
                            when {
                                hitChip in chipEvents.indices -> {
                                    taptic.switchActivity()
                                    onSelectStacked?.invoke(chipEvents[hitChip].key)
                                }
                                hitAct in 0 until activeActionsCount && (upPressedAction < 0 || hitAct == upPressedAction) -> {
                                    val act = activeActionsBuf[hitAct]
                                    if (act != null) {
                                        taptic.impact()
                                        onTriggerAction?.invoke(ev, act)
                                    }
                                }
                                btnPlay.contains(x, y) && (upPressedCtrl == 0 || upPressedCtrl == 2) -> {
                                    taptic.impact()
                                    val nextPlaying = !ev.isPlaying
                                    lastMediaPlayingForLottie = nextPlaying
                                    if (ev.isPlaying) {
                                        cosPauseTrans?.stopAt(1f)
                                        obtainColorOsLottie(cosPlayTrans, ColorOSAssets.COS16_LOTTIE_PLAY_TRANS, loop = false) { cosPlayTrans = it }
                                            ?.playFromStart(looping = false, playbackSpeed = 1.25f)
                                    } else {
                                        cosPlayTrans?.stopAt(1f)
                                        obtainColorOsLottie(cosPauseTrans, ColorOSAssets.COS16_LOTTIE_PAUSE_TRANS, loop = false) { cosPauseTrans = it }
                                            ?.playFromStart(looping = false, playbackSpeed = 1.25f)
                                    }
                                    wakeDriverIfInteractive()
                                    onMediaPlayPause?.invoke()
                                }
                                btnPrev.contains(x, y) && (upPressedCtrl == 0 || upPressedCtrl == 1) -> {
                                    taptic.impact()
                                    obtainColorOsLottie(cosPrevAnim, ColorOSAssets.COS16_LOTTIE_PREV, loop = false) { cosPrevAnim = it }
                                        ?.playFromStart(looping = false, playbackSpeed = 1.25f)
                                    wakeDriverIfInteractive()
                                    onMediaPrev?.invoke()
                                }
                                btnNext.contains(x, y) && (upPressedCtrl == 0 || upPressedCtrl == 3) -> {
                                    taptic.impact()
                                    obtainColorOsLottie(cosNextAnim, ColorOSAssets.COS16_LOTTIE_NEXT, loop = false) { cosNextAnim = it }
                                        ?.playFromStart(looping = false, playbackSpeed = 1.25f)
                                    wakeDriverIfInteractive()
                                    onMediaNext?.invoke()
                                }
                                ev.type == FluidType.MEDIA && ev.durationMs > 0L && sliderHit.contains(x, y) && sliderBarR > sliderBarL -> {
                                    val frac = ((x - sliderBarL) / (sliderBarR - sliderBarL)).coerceIn(0f, 1f)
                                    taptic.tap()
                                    onMediaSeek?.invoke((ev.durationMs * frac).toLong())
                                }
                                !btnOpen.isEmpty && btnOpen.contains(x, y) -> {
                                    taptic.impact()
                                    onOpenEvent?.invoke(ev)
                                }
                                !cardHeaderHit.isEmpty && cardHeaderHit.contains(x, y) -> {
                                    taptic.impact()
                                    onOpenEvent?.invoke(ev)
                                }
                                ev.type == FluidType.NOTIFICATION -> {
                                    taptic.impact()
                                    onOpenEvent?.invoke(ev)
                                }
                                else -> setExpanded(false)
                            }
                        } else if (mode == FluidMode.COMPACT) {
                            if (ev.type == FluidType.RINGER) {
                                taptic.collapse()
                                onDismissEvent?.invoke(ev)
                            } else if (cfg.iosLongPressExpand && (ev.openIntent != null || !ev.packageName.isNullOrBlank())) {
                                // 1:1 iPhone: короткий тап открывает приложение, удержание раскрывает остров
                                taptic.tap()
                                onOpenEvent?.invoke(ev)
                            } else {
                                setExpanded(true)
                            }
                        }
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
