package com.kostya.coloros16island

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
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

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        .toFloat().coerceAtLeast(24f)

    private val cameraDia = 48f
    private val cameraHalfClear = 34f // Гарантированный зазор от центра камеры до любого текста
    private val dropletGap = 16f      // Чистый промежуток между пилюлей и отделённой каплей

    private val taptic = TapticEngine(context)
    private var privacyCameraActive = false
    private var privacyMicActive = false

    private var cfg = FluidConfig.current
    private var mode = FluidMode.HIDDEN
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
    // ColorOS 17: упругое «желейное» сжатие и отскок при касании
    private val spPressScale = SpringFloat(1f, 520f, 0.58f, epsilon = 0.002f)

    // ColorOS 17: Touch-Contour Glow (световое пятно под пальцем) и Wave Ripple (волна при смене трека / нажатии)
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
    private var shrinkOnSettle = false
    private var pressedCtrl = 0 // 1=prev, 2=play, 3=next
    private var pressedActionIdx = -1

    private val bodyRect = RectF()
    private val compactHitRect = RectF()
    private val dropletRect = RectF()
    private val dropletHitRect = RectF()
    private val tmpRect = RectF()
    private val clipPath = Path()
    private val artPath = Path()
    private val liquidPath = Path()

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
            if (mode == FluidMode.HIDDEN || ev == null || !ev.chronometerEnabled) {
                clockTicking = false
                return
            }
            invalidate()
            val delay = if (ev.isStopwatch && mode == FluidMode.EXPANDED) 150L else 1000L
            postDelayed(this, delay)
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

    // Кисти (чистый плоский AMOLED без 3D-теней и цветных рамок)
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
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
                stopClockTicker()
                if (visibility != View.INVISIBLE) {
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
        val liveAnim = mode != FluidMode.HIDDEN && (
            (ev != null && (
                (ev.type == FluidType.MEDIA && ev.isPlaying) ||
                    ev.type == FluidType.CALL ||
                    ev.type == FluidType.PRIVACY ||
                    (ev.type == FluidType.RECORDING && !ev.isPaused)
                )) ||
                (mode == FluidMode.COMPACT && sec != null && (
                    (sec.type == FluidType.MEDIA && sec.isPlaying) ||
                        sec.type == FluidType.CALL ||
                        sec.type == FluidType.PRIVACY ||
                        (sec.type == FluidType.RECORDING && !sec.isPaused)
                    ))
            )

        // Адаптивный FPS: 120 Гц для пружин/жестов/волн, 60 Гц для комет, 30 Гц для фонового эквалайзера
        driver.minFrameIntervalNs = when {
            busy || dragging || touchGlowAlpha > 0.01f || waveRippleActive -> 0L
            hasActiveFibers -> 16_000_000L
            liveAnim -> 32_000_000L
            else -> 0L
        }
        return busy || liveAnim || fxBusy
    }

    fun isTouchableRegionSupported(): Boolean = touchableRegionSupported

    fun setPrivacyIndicators(cameraActive: Boolean, micActive: Boolean) {
        if (privacyCameraActive == cameraActive && privacyMicActive == micActive) return
        privacyCameraActive = cameraActive
        privacyMicActive = micActive
        if (mode != FluidMode.HIDDEN) {
            driver.wake()
            invalidate()
        }
    }

    fun recommendedWindowHeight(): Int {
        val topBase = (cfg.centerYPx - cfg.pillHeightPx / 2).coerceAtLeast(8)
        return topBase + 880
    }

    private fun triggerWaveRipple(x: Float, y: Float, color: Int) {
        if (!cfg.liquidGlass || mode == FluidMode.HIDDEN) return
        waveRippleActive = true
        waveRippleX = x
        waveRippleY = y
        waveRippleProg = 0f
        waveRippleColor = color
        driver.minFrameIntervalNs = 0L
        driver.wake()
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
            driver.wake()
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

        // Плавная интерполяция окраски острова под обложку трека (или лёгкий стеклянный акцент ColorOS 17)
        val tintEv = active ?: renderEvent
        val wantMediaTint = (tintEv != null && tintEv.type == FluidType.MEDIA)
        val wantGlassAccent = cfg.liquidGlass && tintEv != null && (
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
        if ((wantMediaTint || wantGlassAccent) && tintEv != null) {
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
        if (sec != null) renderSecondary = sec
        stackedOthers = others
        liveCount = count
        liveIndex = index

        val wantDrop = (mode == FluidMode.COMPACT && sec != null)
        spDrop.target = if (wantDrop) 1f else 0f
        spShiftX.target = if (wantDrop) -18f else 0f

        if ((prevSec == null) != (sec == null) && mode == FluidMode.COMPACT) {
            spW.target = compactWidthFor(active)
            updateTouchableRegion()
            syncWindowBounds()
        }
        if (mode != FluidMode.HIDDEN) {
            driver.wake()
            invalidate()
        }
    }

    private fun syncClockTicker() {
        val ev = active
        val needTick = mode != FluidMode.HIDDEN && ev != null && ev.chronometerEnabled
        if (needTick && !clockTicking) {
            clockTicking = true
            removeCallbacks(clockTicker)
            val delay = if (ev != null && ev.isStopwatch && mode == FluidMode.EXPANDED) 150L else 1000L
            postDelayed(clockTicker, delay)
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
        updateTouchableRegion(forceLayout = true)
        syncWindowBounds()
        syncClockTicker()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        driver.stop()
        stopClockTicker()
        removeTouchableInsetsListener()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) {
            cachedGrad = null
            cachedTouchGrad = null
            updateTouchableRegion(forceLayout = false)
            if (mode != FluidMode.HIDDEN || renderEvent != null) {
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
        if (mode != FluidMode.HIDDEN) {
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
            ) { _, method, args ->
                if (method.name == "onComputeInternalInsets" && args != null && args.isNotEmpty()) {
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
        val centerX = (if (width > 0) width else screenW) / 2f
        val compactH = cfg.pillHeightPx.toFloat()
        val topBase = (cfg.centerYPx - compactH / 2f).coerceAtLeast(8f)

        when (mode) {
            FluidMode.HIDDEN -> nextTouchRect.setEmpty()
            FluidMode.COMPACT -> {
                val w = compactWidthFor(active)
                val hasDrop = (secondary != null)
                val shift = if (hasDrop) -18f else 0f
                val extraRight = if (hasDrop) (dropletGap + compactH + 28f) else 24f
                nextTouchRect.set(
                    (centerX + shift - w / 2f - 24f).toInt().coerceAtLeast(0),
                    (topBase - 14f).toInt().coerceAtLeast(0),
                    (centerX + shift + w / 2f + extraRight).toInt().coerceAtMost(screenW),
                    (topBase + compactH + 30f).toInt()
                )
            }
            FluidMode.EXPANDED -> {
                val w = min(screenW - 56f, 1024f)
                val h = expandedHeightFor(active)
                nextTouchRect.set(
                    (centerX - w / 2f - 12f).toInt().coerceAtLeast(0),
                    (topBase - 12f).toInt().coerceAtLeast(0),
                    (centerX + w / 2f + 12f).toInt().coerceAtMost(screenW),
                    (topBase + h + 24f).toInt()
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
        updateTouchableRegion(forceLayout = true)
        syncWindowBounds()
        if (mode != FluidMode.HIDDEN) {
            applyTargets(previousMode = mode)
        } else {
            spTop.snapTo(cfg.centerYPx - cameraDia / 2f)
        }
    }

    fun refreshFonts() {
        titlePaint.typeface = ColorOSAssets.sansBold
        subPaint.typeface = ColorOSAssets.sansMedium
        chargePaint.typeface = ColorOSAssets.chargeFont
    }

    fun bind(event: FluidEvent?, expand: Boolean = false) {
        refreshFonts()
        val prevMode = mode
        val nextMode = when {
            event == null -> FluidMode.HIDDEN
            expand -> FluidMode.EXPANDED
            else -> FluidMode.COMPACT
        }

        if (nextMode == FluidMode.HIDDEN) {
            stopClockTicker()
            notifyVisibility(false)
            if (prevMode == FluidMode.HIDDEN && renderEvent == null && spAlpha.value <= 0.01f) {
                active = null
                if (visibility != View.INVISIBLE) visibility = View.INVISIBLE
                return
            }
            hidingFromExpanded = (prevMode == FluidMode.EXPANDED || spExp.value > 0.35f)
            active = null
            mode = FluidMode.HIDDEN
            dragging = false
            moved = false
            touchOnDroplet = false
            touchDownActive = false
            pressedCtrl = 0
            pressedActionIdx = -1
            spPressScale.target = 1f
            bodyRect.setEmpty()
            compactHitRect.setEmpty()
            dropletRect.setEmpty()
            dropletHitRect.setEmpty()
            shrinkOnSettle = !touchableRegionSupported
            updateTouchableRegion()
            if (touchableRegionSupported) {
                onRequestWindowBounds?.invoke(screenW, recommendedWindowHeight(), false, false)
            } else {
                onRequestWindowBounds?.invoke(width.coerceAtLeast(2), height.coerceAtLeast(2), false, false)
            }
            applyTargets(previousMode = prevMode)
            return
        }

        val prevEv = active
        val wasFullyHidden = (prevMode == FluidMode.HIDDEN && (renderEvent == null || spAlpha.value <= 0.02f))
        if (wasFullyHidden) {
            spW.snapTo(cameraDia)
            spH.snapTo(cameraDia)
            spTop.snapTo(cfg.centerYPx - cameraDia / 2f)
            spRad.snapTo(cameraDia / 2f)
            spAlpha.snapTo(0f)
            spExp.snapTo(0f)
            spDragX.snapTo(0f)
            spDragY.snapTo(0f)
            spDrop.snapTo(0f)
            spShiftX.snapTo(0f)
            spPressScale.snapTo(1f)
            if (event != null && event.type == FluidType.MEDIA) {
                curTintR = Color.red(event.accentColor).toFloat()
                curTintG = Color.green(event.accentColor).toFloat()
                curTintB = Color.blue(event.accentColor).toFloat()
                curTintMix = 1f
                tintInitialized = true
            }
        }

        active = event
        renderEvent = event
        hidingFromExpanded = false
        mode = nextMode
        shrinkOnSettle = false
        pressedActionIdx = -1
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
            if (abs(spH.target - nextH) > 1f) {
                spH.target = nextH
                updateTouchableRegion()
                syncWindowBounds()
            }
        }
        syncClockTicker()
        if (prevAccent != null && prevAccent != event.accentColor) {
            driver.minFrameIntervalNs = 0L
        }
        driver.wake()
        invalidate()
    }

    fun setExpanded(expand: Boolean) {
        val ev = active ?: return
        if (ev.type == FluidType.RINGER) return
        val next = if (expand) FluidMode.EXPANDED else FluidMode.COMPACT
        if (mode == next) return
        val prevMode = mode
        mode = next
        hidingFromExpanded = false
        pressedActionIdx = -1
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
        if (expand) taptic.expand() else taptic.collapse()
        applyTargets(previousMode = prevMode)
    }

    fun currentMode(): FluidMode = mode
    fun currentEvent(): FluidEvent? = active

    private fun compactWidthFor(ev: FluidEvent?): Float {
        val hideSb = cfg.hideStatusBarIcons
        val hasDrop = (secondary != null)
        val raw = if (hideSb) {
            when (ev?.type) {
                FluidType.PRIVACY -> 196f
                FluidType.MEDIA -> 324f
                FluidType.TORCH -> 320f
                FluidType.RECORDING -> 336f
                FluidType.HOTSPOT -> 346f
                FluidType.PROGRESS -> 348f
                FluidType.TIMER -> 352f
                FluidType.RINGER -> 356f
                FluidType.CALL -> 384f
                FluidType.CHARGING -> 388f
                FluidType.BLUETOOTH -> 400f
                FluidType.LIVE_UPDATE -> 408f
                FluidType.NAVIGATION -> 410f
                FluidType.NOTIFICATION -> if (hasDrop) 420f else 490f
                null -> cameraDia
            }
        } else {
            when (ev?.type) {
                FluidType.PRIVACY -> 178f
                FluidType.MEDIA -> 296f
                FluidType.TORCH -> 296f
                FluidType.RECORDING -> 304f
                FluidType.HOTSPOT -> 312f
                FluidType.PROGRESS -> 316f
                FluidType.TIMER -> 318f
                FluidType.RINGER -> 324f
                FluidType.CALL -> 328f
                FluidType.CHARGING -> 340f
                FluidType.LIVE_UPDATE -> 344f
                FluidType.NAVIGATION -> 344f
                FluidType.BLUETOOTH -> 344f
                FluidType.NOTIFICATION -> 428f
                null -> cameraDia
            }
        }
        val cap = when {
            hideSb && hasDrop -> (screenW - 220f).coerceAtMost(430f)
            hideSb -> (screenW - 120f).coerceAtMost(540f)
            ev?.type == FluidType.NOTIFICATION -> (screenW - 180f).coerceIn(320f, 900f)
            else -> (screenW * 0.33f).coerceAtMost(352f)
        }
        return raw.coerceAtMost(cap)
    }

    private fun expandedHeightFor(ev: FluidEvent?): Float = when (ev?.type) {
        FluidType.MEDIA -> 478f
        FluidType.CALL -> 368f
        FluidType.LIVE_UPDATE -> 354f
        FluidType.NAVIGATION -> 352f
        FluidType.TIMER -> 344f
        FluidType.RECORDING -> 336f
        FluidType.PROGRESS -> 318f
        FluidType.NOTIFICATION -> 364f
        FluidType.CHARGING -> 288f
        FluidType.TORCH -> 292f
        FluidType.HOTSPOT -> 286f
        FluidType.BLUETOOTH -> 280f
        FluidType.PRIVACY -> 236f
        else -> 260f
    }

    private fun syncWindowBounds() {
        val maxH = recommendedWindowHeight()
        if (touchableRegionSupported) {
            when (mode) {
                FluidMode.HIDDEN -> onRequestWindowBounds?.invoke(screenW, maxH, false, false)
                FluidMode.COMPACT -> onRequestWindowBounds?.invoke(screenW, maxH, false, true)
                FluidMode.EXPANDED -> onRequestWindowBounds?.invoke(screenW, maxH, true, true)
            }
            return
        }

        val topBase = (cfg.centerYPx - cfg.pillHeightPx / 2).coerceAtLeast(8)
        when (mode) {
            FluidMode.HIDDEN -> onRequestWindowBounds?.invoke(2, 2, false, false)
            FluidMode.COMPACT -> {
                val dropExtra = if (secondary != null) (dropletGap + cfg.pillHeightPx + 40f) else 0f
                val w = (compactWidthFor(active) + 64f + dropExtra).toInt().coerceAtMost(screenW)
                val h = topBase + cfg.pillHeightPx + 44
                onRequestWindowBounds?.invoke(w, h, false, true)
            }
            FluidMode.EXPANDED -> {
                val h = topBase + expandedHeightFor(active).toInt() + 72
                onRequestWindowBounds?.invoke(screenW, h, true, true)
            }
        }
    }

    private fun applyTargets(previousMode: FluidMode = mode) {
        val compactH = cfg.pillHeightPx.toFloat()
        val compactTop = (cfg.centerYPx - compactH / 2f).coerceAtLeast(8f)

        when (mode) {
            FluidMode.HIDDEN -> {
                spW.configure(460f, 0.98f)
                spH.configure(460f, 0.98f)
                spTop.configure(460f, 0.98f)
                spRad.configure(460f, 0.98f)
                spExp.configure(500f, 0.98f)
                spAlpha.configure(340f, 1.0f)
                spDragX.configure(520f, 0.95f)
                spDragY.configure(520f, 0.95f)
                spDrop.configure(460f, 0.96f)
                spShiftX.configure(460f, 0.96f)

                spW.target = cameraDia
                spH.target = cameraDia
                spTop.target = cfg.centerYPx - cameraDia / 2f
                spRad.target = cameraDia / 2f
                spAlpha.target = 0f
                spExp.target = 0f
                spDragX.target = 0f
                spDragY.target = 0f
                spDrop.target = 0f
                spShiftX.target = 0f
            }
            FluidMode.COMPACT -> {
                if (previousMode == FluidMode.EXPANDED) {
                    spW.configure(390f, 0.87f)
                    spH.configure(390f, 0.87f)
                    spTop.configure(400f, 0.90f)
                    spRad.configure(390f, 0.88f)
                    spExp.configure(430f, 0.92f)
                } else {
                    spW.configure(340f, 0.80f)
                    spH.configure(340f, 0.80f)
                    spTop.configure(380f, 0.86f)
                    spRad.configure(340f, 0.82f)
                    spExp.configure(360f, 0.86f)
                }
                spAlpha.configure(480f, 0.95f)
                spDragX.configure(460f, 0.80f)
                spDragY.configure(460f, 0.78f)
                spDrop.configure(300f, 0.78f)
                spShiftX.configure(320f, 0.84f)

                val wantDrop = (secondary != null)
                spW.target = compactWidthFor(active)
                spH.target = compactH
                spTop.target = compactTop
                spRad.target = compactH / 2f
                spAlpha.target = 1f
                spExp.target = 0f
                spDrop.target = if (wantDrop) 1f else 0f
                spShiftX.target = if (wantDrop) -18f else 0f
            }
            FluidMode.EXPANDED -> {
                spW.configure(330f, 0.82f)
                spH.configure(330f, 0.82f)
                spTop.configure(380f, 0.88f)
                spRad.configure(330f, 0.84f)
                spExp.configure(320f, 0.84f)
                spAlpha.configure(480f, 0.95f)
                spDragX.configure(460f, 0.80f)
                spDragY.configure(460f, 0.78f)
                spDrop.configure(420f, 0.92f)
                spShiftX.configure(380f, 0.88f)

                spW.target = min(screenW - 56f, 1024f)
                spH.target = expandedHeightFor(active)
                spTop.target = compactTop
                spRad.target = 78f
                spAlpha.target = 1f
                spExp.target = 1f
                spDrop.target = 0f
                spShiftX.target = 0f
            }
        }
        driver.minFrameIntervalNs = 0L
        driver.wake()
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
        if (width <= 0) return
        val ev = active ?: renderEvent ?: return
        val a = spAlpha.value.coerceIn(0f, 1f)

        val curW = spW.value.coerceAtLeast(cameraDia)
        val curH = (spH.value + spDragY.value).coerceAtLeast(cameraDia)
        val sizeDelta = max(curW - cameraDia, curH - cameraDia)

        if (mode == FluidMode.HIDDEN && sizeDelta <= 0.4f && a <= 0.01f) return
        if (mode != FluidMode.HIDDEN && a <= 0.01f) return

        val bodyA = if (mode == FluidMode.HIDDEN) {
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
        if (mode != FluidMode.HIDDEN) {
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

        // 0. Длинные чёрно-белые X-кометы (batch GPU drawLines позади корпуса, без лагов)
        drawXComets(canvas, chromeA)

        // ColorOS 17: упругое «желейное» сжатие и отскок при касании
        val pressS = if (cfg.liquidGlass) spPressScale.value.coerceIn(0.92f, 1.05f) else 1f
        val needJellyScale = abs(pressS - 1f) > 0.0015f
        val jellySave = if (needJellyScale) {
            canvas.save().also {
                canvas.scale(pressS, pressS, bodyRect.centerX(), bodyRect.centerY())
            }
        } else -1

        // 1. Жидкая отделяемая капля + ColorOS 17 Liquid Acrylic корпус
        val dropP = spDrop.value.coerceIn(0f, 1.18f)
        val secEv = secondary ?: renderSecondary
        val dropVis = (1f - exp * 2.2f).coerceIn(0f, 1f)
        val drawDroplet = (secEv != null && dropP > 0.01f && dropVis > 0.01f)

        val glassOn = cfg.liquidGlass
        if (tintMix > 0.02f || (glassOn && exp > 0.05f)) {
            val expStep = (exp * 12f).toInt()
            val quantAccent = (Color.red(trackAccent) / 10 shl 16) or
                (Color.green(trackAccent) / 10 shl 8) or
                (Color.blue(trackAccent) / 10) or
                ((tintMix * 12f).toInt() shl 24) or
                (if (glassOn) 1 else 0)
            if (cachedGrad == null || cachedGradAccent != quantAccent || cachedGradExpStep != expStep) {
                val baseDark = if (glassOn && exp > 0.1f) 0xFF10131A.toInt() else 0xFF0A0B0F.toInt()
                // Насыщенная, чётко заметная окраска корпуса под обложку трека в компактном и раскрытом режимах
                val cStart = blendColor(baseDark, trackAccent, (0.56f + 0.14f * exp) * tintMix)
                val cMid = blendColor(baseDark, trackAccent, (0.38f + 0.10f * exp) * tintMix)
                val cEnd = blendColor(ColorOSAssets.COLOR_BG_AMOLED, trackAccent, (0.22f + 0.08f * exp) * tintMix)
                // Единичный градиент — никогда не пересоздаётся при изменении размеров/позиции во время пружин!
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
            bodyPaint.shader = null
            bodyPaint.color = ColorOSAssets.COLOR_BG_AMOLED
        }
        // ColorOS 17 Liquid Acrylic: в раскрытой карточке лёгкая полупрозрачность акрила (~93%)
        val acrylicAlpha = if (glassOn) (255f - 17f * exp) else 255f
        bodyPaint.alpha = (acrylicAlpha * bodyA).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(bodyRect, rad, rad, bodyPaint)
        bodyPaint.shader = null

        if (drawDroplet && secEv != null) {
            drawLiquidDroplet(canvas, bodyRect, curH, dropP, bodyA * dropVis, a * dropVis, secEv)
        } else {
            dropletRect.setEmpty()
            dropletHitRect.setEmpty()
        }

        val widthFade = ((curW - (cameraDia + 44f)) / 92f).coerceIn(0f, 1f)
        val wantSheen = glassOn && (exp > 0.05f || tintMix > 0.12f)
        val wantTouchGlow = glassOn && touchGlowAlpha > 0.01f
        val wantWave = glassOn && waveRippleActive
        // В спокойном компактном режиме без бликов/волн пропускаем тяжёлый clipPath на Adreno GPU!
        val needOuterClip = (exp > 0.02f || widthFade < 0.99f || wantSheen || wantTouchGlow || wantWave)

        val clipSave = if (needOuterClip) {
            canvas.save().also {
                clipPath.reset()
                clipPath.addRoundRect(bodyRect, rad, rad, Path.Direction.CW)
                canvas.clipPath(clipPath)
            }
        } else -1

        // 2а. Верхний блик Liquid Acrylic (единичный шейдер + Matrix, 0 аллокаций)
        if (wantSheen) {
            val sheenH = max(32f, bodyRect.height() * 0.38f)
            sheenMatrix.setScale(1f, sheenH)
            sheenMatrix.postTranslate(0f, bodyRect.top)
            unitSheenGrad.setLocalMatrix(sheenMatrix)
            bodyPaint.shader = unitSheenGrad
            bodyPaint.color = Color.WHITE
            bodyPaint.alpha = (chromeA * (135f + 120f * exp)).toInt().coerceIn(0, 255)
            tmpRect.set(bodyRect.left, bodyRect.top, bodyRect.right, bodyRect.top + sheenH)
            canvas.drawRect(tmpRect, bodyPaint)
            bodyPaint.shader = null
        }

        // 2б. ColorOS 17 Touch-Contour Glow (единичный RadialGradient + Matrix, 0 аллокаций при движении пальца!)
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

        // 2в. ColorOS 17 Wave Ripple (расходящаяся световая волна при смене трека / тапе по плееру)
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

        val compactA = if (hidingFromExpanded) {
            0
        } else {
            ((1f - exp * 2.3f).coerceIn(0f, 1f) * widthFade * a * 255f).toInt().coerceIn(0, 255)
        }
        val expandA = (((exp - 0.30f) / 0.70f).coerceIn(0f, 1f) * a * 255f).toInt().coerceIn(0, 255)

        if (compactA > 4) {
            val scale = 0.88f + 0.12f * widthFade
            if (scale < 0.998f) {
                canvas.save()
                canvas.scale(scale, scale, bodyRect.centerX(), bodyRect.centerY())
                drawCompact(canvas, bodyRect, cameraCx, ev, compactA)
                canvas.restore()
            } else {
                drawCompact(canvas, bodyRect, cameraCx, ev, compactA)
            }
        }
        if (expandA > 4) drawExpanded(canvas, bodyRect, ev, expandA)
        if (clipSave != -1) {
            canvas.restoreToCount(clipSave)
        }

        // 3. Светящаяся стеклянная кайма Liquid Acrylic (1.5px) поверх клипа — подчёркивает окраску под трек
        val rimVis = max(exp, max(tintMix * 0.95f, if (glassOn) 0.48f else 0f))
        if (rimVis > 0.05f) {
            val rimBaseA = when {
                glassOn && tintMix > 0.15f -> 112f
                glassOn -> 48f
                tintMix > 0.1f -> 86f
                else -> 28f
            }
            val rimA = (rimBaseA * rimVis * chromeA).toInt().coerceIn(0, 255)
            if (rimA > 0) {
                val rimBase = if (tintMix > 0.1f) blendColor(trackAccent, Color.WHITE, 0.35f) else Color.WHITE
                rimPaint.strokeWidth = if (glassOn || tintMix > 0.15f) 1.5f else 1f
                rimPaint.color = Color.argb(rimA, Color.red(rimBase), Color.green(rimBase), Color.blue(rimBase))
                tmpRect.set(bodyRect.left + 0.8f, bodyRect.top + 0.8f, bodyRect.right - 0.8f, bodyRect.bottom - 0.8f)
                canvas.drawRoundRect(tmpRect, rad, rad, rimPaint)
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
                dropletRect.left - 12f,
                (dropletRect.top - 12f).coerceAtLeast(0f),
                dropletRect.right + 18f,
                dropletRect.bottom + 28f
            )
        }

        bodyPaint.shader = null
        bodyPaint.color = if (sec.type == FluidType.MEDIA) {
            blendColor(ColorOSAssets.COLOR_BG_AMOLED, sec.accentColor, 0.30f)
        } else {
            ColorOSAssets.COLOR_BG_AMOLED
        }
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
                val badgeR = 11.5f
                val bx = dropCx + dropR * 0.72f
                val by = dropCy + dropR * 0.66f
                fillPaint.color = Color.argb(iconA, 28, 30, 36)
                canvas.drawCircle(bx, by, badgeR + 1.5f, fillPaint)
                fillPaint.color = Color.argb(iconA, 255, 255, 255)
                canvas.drawCircle(bx, by, badgeR, fillPaint)
                chargePaint.color = Color.BLACK
                chargePaint.alpha = iconA
                chargePaint.textSize = 15f
                chargePaint.textAlign = Paint.Align.CENTER
                canvas.drawText("+${liveCount - 2}", bx, by + 5.2f, chargePaint)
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
                val pulse = 0.5f + 0.5f * sin((animTime * 6.0f).toDouble()).toFloat()
                drawPhoneBadge(canvas, cx, cy, r, ev.isIncomingCall, pulse, alpha)
            }
            FluidType.RECORDING -> {
                val pulse = if (ev.isPaused) 0.35f else (0.5f + 0.5f * sin((animTime * 5.2f).toDouble()).toFloat())
                drawRecordDotIcon(canvas, cx, cy, r, pulse, alpha)
            }
            FluidType.TIMER -> {
                drawTimerIcon(canvas, cx, cy, r, ev.isStopwatch, ev.accentColor, alpha)
            }
            FluidType.NAVIGATION -> {
                drawNavigationIcon(canvas, cx, cy, r, ev.accentColor, alpha)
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
                drawHotspotIcon(canvas, cx, cy, r, ev.accentColor, alpha)
            }
            FluidType.TORCH -> {
                drawTorchIcon(canvas, cx, cy, r, alpha)
            }
            FluidType.BLUETOOTH -> {
                drawBluetoothIcon(canvas, cx, cy, r, alpha)
            }
            FluidType.CHARGING -> {
                drawBoltIcon(canvas, cx, cy, r * 0.85f, ColorOSAssets.COLOR_SUPERVOOC, alpha)
            }
            FluidType.RINGER -> {
                drawRingerIcon(canvas, cx, cy, r * 0.72f, ev.ringerMode, ev.accentColor, alpha)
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
        val pad = 16f
        val iconSz = (r.height() - 24f).coerceIn(36f, 48f)
        val leftX = r.left + pad
        val iconTop = cy - iconSz / 2f
        val leftZoneEnd = cameraCx - cameraHalfClear
        val rightZoneStart = cameraCx + cameraHalfClear
        val rightZoneEnd = r.right - pad - 4f

        when (ev.type) {
            FluidType.MEDIA -> {
                drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, iconSz * 0.28f, alpha)
                drawVoiceprint(canvas, r.right - pad - 44f, cy, 40f, iconSz * 0.62f, ev.accentColor, alpha, ev.isPlaying)
            }

            FluidType.CALL -> {
                val pulse = 0.5f + 0.5f * sin((animTime * 6.0f).toDouble()).toFloat()
                drawPhoneBadge(canvas, leftX + iconSz / 2f, cy, iconSz * 0.46f, ev.isIncomingCall, pulse, alpha)

                val leftTextX = leftX + iconSz + 10f
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > 48f) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 23f
                    val shown = TextUtils.ellipsize(ev.title, titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, leftTextX, cy + 8f, titlePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    val rightTxt = if (ev.isIncomingCall) "Вызов" else liveClockText(ev)
                    chargePaint.color = ColorOSAssets.COLOR_CALL_GREEN
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 26f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(rightTxt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.TIMER -> {
                drawTimerIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.42f, ev.isStopwatch, ev.accentColor, alpha)

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 26f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val txt = if (ev.isPaused) "Пауза" else liveClockText(ev)
                    val shown = TextUtils.ellipsize(txt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.RECORDING -> {
                val pulse = if (ev.isPaused) 0.35f else (0.5f + 0.5f * sin((animTime * 5.2f).toDouble()).toFloat())
                drawRecordDotIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.42f, pulse, alpha)

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = if (ev.isPaused) ColorOSAssets.COLOR_TIMER_ORANGE else ColorOSAssets.COLOR_RECORD_RED
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 26f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val txt = if (ev.isPaused) "Пауза" else liveClockText(ev)
                    val shown = TextUtils.ellipsize(txt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.NAVIGATION -> {
                drawNavigationIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, ev.accentColor, alpha)

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    subPaint.color = ColorOSAssets.COLOR_RING_ACCENT
                    subPaint.alpha = alpha
                    subPaint.textSize = 24f
                    subPaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(ev.badge.ifBlank { ev.subtitle.ifBlank { ev.title } }, subPaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 8.5f, subPaint)
                    subPaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.PROGRESS -> {
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0f
                drawProgressRing(canvas, leftX + iconSz / 2f, cy, iconSz * 0.42f, frac, ev.accentColor, alpha)

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 26f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val txt = ev.badge.ifBlank { "${(frac * 100f).toInt()}%" }
                    val shown = TextUtils.ellipsize(txt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.TORCH -> {
                drawTorchIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, alpha)
                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    titlePaint.color = ColorOSAssets.COLOR_TORCH_AMBER
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 24f
                    titlePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize("Вкл", titlePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 8.5f, titlePaint)
                    titlePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.BLUETOOTH -> {
                drawBluetoothIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, alpha)
                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = if (ev.batteryPct > 0) ColorOSAssets.COLOR_SUPERVOOC else ColorOSAssets.COLOR_BT_BLUE
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 25f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val label = if (ev.batteryPct > 0) "${ev.batteryPct}%" else ev.title.ifBlank { "BT" }
                    val shown = TextUtils.ellipsize(label, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.CHARGING -> {
                drawBoltIcon(canvas, leftX + 14f, cy, iconSz * 0.36f, ColorOSAssets.COLOR_SUPERVOOC, alpha)
                chargePaint.color = ColorOSAssets.COLOR_SUPERVOOC
                chargePaint.alpha = alpha
                chargePaint.textSize = 26f
                chargePaint.textAlign = Paint.Align.LEFT
                val pctAvail = (leftZoneEnd - (leftX + 32f)).coerceAtLeast(0f)
                if (pctAvail > 16f) {
                    val pctTxt = TextUtils.ellipsize("${ev.batteryPct}%", chargePaint, pctAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(pctTxt, 0, pctTxt.length, leftX + 32f, cy + 9f, chargePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = Color.WHITE
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 25f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val wTxt = TextUtils.ellipsize(ev.wattsLabel.ifEmpty { "VOOC" }, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(wTxt, 0, wTxt.length, rightZoneEnd, cy + 9f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.RINGER -> {
                drawRingerIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.35f, ev.ringerMode, ev.accentColor, alpha)
                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 23f
                    titlePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(ev.title, titlePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 8f, titlePaint)
                    titlePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.NOTIFICATION -> {
                drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, iconSz / 2f, alpha)
                val leftTextX = leftX + iconSz + 12f
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > 24f) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 26f
                    val tShown = TextUtils.ellipsize(ev.title, titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(tShown, 0, tShown.length, leftTextX, cy + 9f, titlePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                val rightText = ev.subtitle.ifBlank { ev.title }
                if (rightAvail > 24f) {
                    subPaint.color = Color.argb((alpha * 0.82f).toInt(), 255, 255, 255)
                    subPaint.textSize = 25f
                    val sShown = TextUtils.ellipsize(rightText, subPaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(sShown, 0, sShown.length, rightZoneStart, cy + 8.5f, subPaint)
                }
            }

            FluidType.LIVE_UPDATE -> {
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0.4f
                if (ev.icon != null || (ev.artwork != null && !ev.artwork.isRecycled)) {
                    drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, iconSz / 2f, alpha)
                } else {
                    drawProgressRing(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, frac, ev.accentColor, alpha)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    val label = ev.shortCriticalText.ifBlank {
                        ev.badge.ifBlank { if (ev.progressMax > 0) "${(frac * 100f).toInt()}%" else "Live" }
                    }
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 25f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(label, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.HOTSPOT -> {
                drawHotspotIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, ev.accentColor, alpha)
                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 24f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val label = ev.badge.ifBlank { "Wi-Fi" }
                    val shown = TextUtils.ellipsize(label, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 8.5f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.PRIVACY -> {
                val pulse = 0.5f + 0.5f * sin((animTime * 4.0f).toDouble()).toFloat()
                val showCam = privacyCameraActive || ev.accentColor == ColorOSAssets.COLOR_PRIVACY_CAMERA
                val showMic = privacyMicActive || ev.accentColor == ColorOSAssets.COLOR_PRIVACY_MIC
                val primaryCol = if (showCam) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
                val dotCx = ((rightZoneStart + rightZoneEnd) * 0.5f).coerceIn(cameraCx + cameraHalfClear + 6f, r.right - pad - 8f)

                if (showCam && showMic && (rightZoneEnd - rightZoneStart) >= 28f) {
                    val camX = dotCx - 8f
                    val micX = dotCx + 10f
                    fillPaint.color = ColorOSAssets.COLOR_PRIVACY_CAMERA
                    fillPaint.alpha = ((52f + 40f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(camX, cy, 11.5f + 2f * pulse, fillPaint)
                    fillPaint.alpha = alpha
                    canvas.drawCircle(camX, cy, 6.2f, fillPaint)

                    fillPaint.color = ColorOSAssets.COLOR_PRIVACY_MIC
                    fillPaint.alpha = ((52f + 40f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(micX, cy, 11.5f + 2f * pulse, fillPaint)
                    fillPaint.alpha = alpha
                    canvas.drawCircle(micX, cy, 6.2f, fillPaint)
                } else {
                    fillPaint.color = primaryCol
                    fillPaint.alpha = ((55f + 45f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(dotCx, cy, 13f + 2.5f * pulse, fillPaint)
                    fillPaint.alpha = alpha
                    canvas.drawCircle(dotCx, cy, 7.2f, fillPaint)
                }
            }
        }

        // Встроенный iOS-индикатор приватности (зелёная точка камеры / оранжевая микрофона) поверх любой активной пилюли
        if (ev.type != FluidType.PRIVACY && cfg.showPrivacyDots && (privacyCameraActive || privacyMicActive)) {
            val dotCol = if (privacyCameraActive) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
            val dotCx = (cameraCx + cameraHalfClear - 5f).coerceAtMost(r.right - 14f)
            val pulse = 0.5f + 0.5f * sin((animTime * 4.2f).toDouble()).toFloat()
            fillPaint.color = dotCol
            fillPaint.alpha = ((52f + 38f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(dotCx, cy, 9.5f + 1.5f * pulse, fillPaint)
            fillPaint.alpha = alpha
            canvas.drawCircle(dotCx, cy, 5.2f, fillPaint)
        }
    }

    private fun drawExpandedStackChips(canvas: Canvas, r: RectF, alpha: Int) {
        for (cr in chipRects) cr.setEmpty()
        chipEvents = emptyList()
        if (stackedOthers.isEmpty()) return

        val count = stackedOthers.size.coerceAtMost(chipRects.size)
        chipEvents = stackedOthers.take(count)

        val chipDia = 48f
        val chipR = chipDia / 2f
        val gap = 12f
        val cy = r.top + 42f
        var rightEdge = r.right - 36f

        for (i in 0 until count) {
            val ev = chipEvents[i]
            val cx = rightEdge - chipR
            chipRects[i].set(cx - chipR - 6f, cy - chipR - 6f, cx + chipR + 6f, cy + chipR + 6f)

            fillPaint.color = Color.argb((34 * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            canvas.drawCircle(cx, cy, chipR, fillPaint)
            drawMiniActivityGlyph(canvas, cx, cy, chipR * 0.64f, ev, alpha)
            rightEdge -= (chipDia + gap)
        }
    }

    private fun drawExpanded(canvas: Canvas, r: RectF, ev: FluidEvent, alpha: Int) {
        val pad = 42f
        val topY = r.top + 86f

        btnPrev.setEmpty()
        btnPlay.setEmpty()
        btnNext.setEmpty()
        btnOpen.setEmpty()
        sliderHit.setEmpty()
        cardHeaderHit.setEmpty()
        for (ar in actionRects) ar.setEmpty()
        activeActionsCount = 0
        for (i in activeActionsBuf.indices) activeActionsBuf[i] = null

        // Кнопки быстрого переключения между стакнутыми приложениями в правом верхнем углу карточки
        drawExpandedStackChips(canvas, r, alpha)

        when (ev.type) {
            FluidType.MEDIA -> {
                val artSz = 148f
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, artSz, 36f, alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + artSz)

                val tx = r.left + pad + artSz + 30f
                val eqW = 54f
                val textMaxW = (r.right - pad - eqW - 24f - tx).coerceAtLeast(60f)

                titlePaint.color = ColorOSAssets.COLOR_TEXT_PRIMARY
                titlePaint.alpha = alpha
                titlePaint.textSize = 42f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, textMaxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 56f, titlePaint)

                subPaint.color = ColorOSAssets.COLOR_TEXT_SECONDARY
                subPaint.alpha = ((0x8A / 255f) * alpha).toInt()
                subPaint.textSize = 33f
                val sShown = TextUtils.ellipsize(ev.subtitle, subPaint, textMaxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 106f, subPaint)

                drawVoiceprint(canvas, r.right - pad - eqW, topY + 74f, eqW, 42f, ev.accentColor, alpha, ev.isPlaying)

                val sliderY = topY + artSz + 46f
                val sliderL = r.left + pad
                val sliderR = r.right - pad
                sliderHit.set(sliderL, sliderY - 30f, sliderR, sliderY + 34f)
                val progress = if (ev.durationMs > 0L) (ev.positionMs.toFloat() / ev.durationMs.toFloat()).coerceIn(0f, 1f) else 0f

                fillPaint.color = Color.argb(((0x2E / 255f) * alpha).toInt(), 255, 255, 255)
                tmpRect.set(sliderL, sliderY, sliderR, sliderY + 10f)
                canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)

                val sliderTint = blendColor(ev.accentColor, Color.WHITE, 0.38f)
                fillPaint.color = Color.argb(alpha, Color.red(sliderTint), Color.green(sliderTint), Color.blue(sliderTint))
                val progW = (sliderR - sliderL) * progress
                if (progW > 1f) {
                    val progRight = sliderL + max(10f, progW)
                    tmpRect.set(sliderL, sliderY, progRight, sliderY + 10f)
                    canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)
                    if (cfg.liquidGlass) {
                        val thumbX = progRight.coerceIn(sliderL + 6f, sliderR - 6f)
                        val thumbY = sliderY + 5f
                        fillPaint.color = Color.argb((72 * alpha / 255f).toInt(), Color.red(sliderTint), Color.green(sliderTint), Color.blue(sliderTint))
                        canvas.drawCircle(thumbX, thumbY, 14f, fillPaint)
                        fillPaint.color = Color.argb(alpha, 255, 255, 255)
                        canvas.drawCircle(thumbX, thumbY, 8f, fillPaint)
                    }
                }

                if (ev.durationMs > 0L) {
                    subPaint.textSize = 24f
                    subPaint.alpha = ((0x8A / 255f) * alpha).toInt()
                    canvas.drawText(formatClock(ev.positionMs), sliderL, sliderY + 40f, subPaint)
                    subPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText(formatClock(ev.durationMs), sliderR, sliderY + 40f, subPaint)
                    subPaint.textAlign = Paint.Align.LEFT
                }

                // ColorOS 17 Media Center 2.0: стеклянные круглые кнопки управления
                val ctrlY = sliderY + 94f
                val cx = r.centerX()
                val hitR = 56f
                btnPrev.set(cx - 178f - hitR, ctrlY - hitR, cx - 178f + hitR, ctrlY + hitR)
                btnPlay.set(cx - hitR, ctrlY - hitR, cx + hitR, ctrlY + hitR)
                btnNext.set(cx + 178f - hitR, ctrlY - hitR, cx + 178f + hitR, ctrlY + hitR)

                if (cfg.liquidGlass) {
                    // Мягкие акриловые подложки для Prev / Next и акцентная капсула для Play/Pause
                    fillPaint.color = Color.argb(((if (pressedCtrl == 1) 66 else 28) * alpha / 255f).toInt(), 255, 255, 255)
                    canvas.drawCircle(btnPrev.centerX(), ctrlY, 44f, fillPaint)
                    fillPaint.color = Color.argb(((if (pressedCtrl == 3) 66 else 28) * alpha / 255f).toInt(), 255, 255, 255)
                    canvas.drawCircle(btnNext.centerX(), ctrlY, 44f, fillPaint)

                    val playTint = blendColor(ev.accentColor, Color.WHITE, 0.20f)
                    fillPaint.color = Color.argb(((if (pressedCtrl == 2) 135 else 82) * alpha / 255f).toInt(), Color.red(playTint), Color.green(playTint), Color.blue(playTint))
                    canvas.drawCircle(btnPlay.centerX(), ctrlY, 50f, fillPaint)
                    strokePaint.color = Color.argb((80 * alpha / 255f).toInt(), 255, 255, 255)
                    strokePaint.strokeWidth = 1.4f
                    canvas.drawCircle(btnPlay.centerX(), ctrlY, 50f, strokePaint)
                } else if (pressedCtrl in 1..3) {
                    val pr = when (pressedCtrl) { 1 -> btnPrev; 2 -> btnPlay; else -> btnNext }
                    fillPaint.color = Color.argb((44 * alpha / 255f).toInt(), 255, 255, 255)
                    canvas.drawCircle(pr.centerX(), pr.centerY(), 46f, fillPaint)
                }

                drawSkipGlyph(canvas, btnPrev.centerX(), ctrlY, next = false, alpha = alpha)
                drawPlayPauseGlyph(canvas, btnPlay.centerX(), ctrlY, playing = ev.isPlaying, alpha = alpha)
                drawSkipGlyph(canvas, btnNext.centerX(), ctrlY, next = true, alpha = alpha)
            }

            FluidType.CALL -> {
                val avSz = 108f
                val pulse = 0.5f + 0.5f * sin((animTime * 6.0f).toDouble()).toFloat()
                if (ev.icon != null || (ev.artwork != null && !ev.artwork.isRecycled)) {
                    drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, avSz / 2f, alpha)
                } else {
                    drawPhoneBadge(canvas, r.left + pad + avSz / 2f, topY + avSz / 2f, avSz * 0.48f, ev.isIncomingCall, pulse, alpha)
                }
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz)

                val tx = r.left + pad + avSz + 26f
                val rightInfoW = 148f
                val textMaxW = (r.right - pad - rightInfoW - tx).coerceAtLeast(80f)

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 40f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, textMaxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 46f, titlePaint)

                subPaint.color = ColorOSAssets.COLOR_CALL_GREEN
                subPaint.alpha = alpha
                subPaint.textSize = 29f
                val subTxt = if (ev.isIncomingCall) "Входящий вызов" else ev.subtitle.ifBlank { "Активный вызов" }
                val sShown = TextUtils.ellipsize(subTxt, subPaint, textMaxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 90f, subPaint)

                if (!ev.isIncomingCall) {
                    chargePaint.color = ColorOSAssets.COLOR_CALL_GREEN
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 38f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText(liveClockText(ev), r.right - pad, topY + 66f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                } else {
                    drawVoiceprint(canvas, r.right - pad - 56f, topY + 54f, 52f, 44f, ColorOSAssets.COLOR_CALL_GREEN, alpha, true, useAudioSpectrum = false)
                }

                val btnTop = topY + avSz + 36f
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть вызов", alpha)
                }
            }

            FluidType.TIMER -> {
                val iconR = 44f
                val iconCx = r.left + pad + iconR
                val iconCy = topY + 52f
                drawTimerIcon(canvas, iconCx, iconCy, iconR, ev.isStopwatch, ev.accentColor, alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + 106f)

                val tx = r.left + pad + iconR * 2f + 24f
                val clockStr = liveClockText(ev)
                chargePaint.color = ev.accentColor
                chargePaint.alpha = alpha
                chargePaint.textSize = 58f
                chargePaint.textAlign = Paint.Align.RIGHT
                val clockW = chargePaint.measureText(clockStr)
                canvas.drawText(clockStr, r.right - pad, topY + 68f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val labelMaxW = (r.right - pad - clockW - 22f - tx).coerceAtLeast(60f)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 34f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, labelMaxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 46f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.72f).toInt(), 255, 255, 255)
                subPaint.textSize = 27f
                val sShown = TextUtils.ellipsize(ev.subtitle, subPaint, labelMaxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 86f, subPaint)

                val btnTop = topY + 124f
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть часы", alpha)
                }
            }

            FluidType.RECORDING -> {
                val pulse = if (ev.isPaused) 0.35f else (0.5f + 0.5f * sin((animTime * 5.2f).toDouble()).toFloat())
                val iconR = 42f
                drawRecordDotIcon(canvas, r.left + pad + iconR, topY + 50f, iconR, pulse, alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + 104f)

                val clockStr = if (ev.isPaused) "Пауза" else liveClockText(ev)
                chargePaint.color = if (ev.isPaused) ColorOSAssets.COLOR_TIMER_ORANGE else ColorOSAssets.COLOR_RECORD_RED
                chargePaint.alpha = alpha
                chargePaint.textSize = 52f
                chargePaint.textAlign = Paint.Align.RIGHT
                val clockW = chargePaint.measureText(clockStr)
                canvas.drawText(clockStr, r.right - pad, topY + 64f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val tx = r.left + pad + iconR * 2f + 24f
                val labelMaxW = (r.right - pad - clockW - 22f - tx).coerceAtLeast(60f)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 35f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, labelMaxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 44f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.72f).toInt(), 255, 255, 255)
                subPaint.textSize = 27f
                val sShown = TextUtils.ellipsize(ev.subtitle, subPaint, labelMaxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 84f, subPaint)

                val btnTop = topY + 118f
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть", alpha)
                }
            }

            FluidType.NAVIGATION -> {
                val avSz = 96f
                drawNavigationIcon(canvas, r.left + pad + avSz / 2f, topY + avSz / 2f, avSz * 0.48f, ev.accentColor, alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz + 10f)

                val tx = r.left + pad + avSz + 26f
                val maxW = (r.right - pad - tx).toInt().coerceAtLeast(80)

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 37f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW.toFloat(), TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 38f, titlePaint)

                drawMultilineSubtitle(canvas, ev.subtitle, tx, topY + 48f, maxW, alpha)

                val btnTop = topY + avSz + 36f
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть карту", alpha)
                }
            }

            FluidType.PROGRESS -> {
                val avSz = 84f
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, 24f, alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz)

                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0f
                val pctStr = ev.badge.ifBlank { "${(frac * 100f).toInt()}%" }
                chargePaint.color = ev.accentColor
                chargePaint.alpha = alpha
                chargePaint.textSize = 42f
                chargePaint.textAlign = Paint.Align.RIGHT
                val pctW = chargePaint.measureText(pctStr)
                canvas.drawText(pctStr, r.right - pad, topY + 52f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val tx = r.left + pad + avSz + 24f
                val maxW = (r.right - pad - pctW - 20f - tx).coerceAtLeast(80f)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 34f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 36f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.78f).toInt(), 255, 255, 255)
                subPaint.textSize = 26f
                val sShown = TextUtils.ellipsize(ev.subtitle, subPaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 74f, subPaint)

                val barY = topY + avSz + 28f
                val barW = r.width() - pad * 2f
                fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), 255, 255, 255)
                tmpRect.set(r.left + pad, barY, r.left + pad + barW, barY + 18f)
                canvas.drawRoundRect(tmpRect, 9f, 9f, fillPaint)

                fillPaint.color = ev.accentColor
                fillPaint.alpha = alpha
                tmpRect.set(r.left + pad, barY, r.left + pad + max(18f, barW * frac), barY + 18f)
                canvas.drawRoundRect(tmpRect, 9f, 9f, fillPaint)

                val btnTop = barY + 36f
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть", alpha)
                }
            }

            FluidType.TORCH -> {
                val iconR = 38f
                drawTorchIcon(canvas, r.left + pad + iconR, topY + 42f, iconR, alpha)
                val tx = r.left + pad + iconR * 2f + 24f
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 36f
                canvas.drawText(ev.title, tx, topY + 38f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.78f).toInt(), 255, 255, 255)
                subPaint.textSize = 26f
                canvas.drawText(ev.subtitle, tx, topY + 74f, subPaint)

                drawActionRow(canvas, r, topY + 98f, ev.actions, alpha)
            }

            FluidType.BLUETOOTH -> {
                val iconR = 38f
                drawBluetoothIcon(canvas, r.left + pad + iconR, topY + 42f, iconR, alpha)
                val tx = r.left + pad + iconR * 2f + 24f
                val maxW = (r.right - pad - tx - 90f).coerceAtLeast(80f)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 36f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 38f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.78f).toInt(), 255, 255, 255)
                subPaint.textSize = 26f
                canvas.drawText(ev.subtitle, tx, topY + 74f, subPaint)

                if (ev.batteryPct > 0) {
                    chargePaint.color = ColorOSAssets.COLOR_SUPERVOOC
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 42f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText("${ev.batteryPct}%", r.right - pad, topY + 56f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT

                    val barY = topY + 106f
                    val barW = r.width() - pad * 2f
                    fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), 255, 255, 255)
                    tmpRect.set(r.left + pad, barY, r.left + pad + barW, barY + 18f)
                    canvas.drawRoundRect(tmpRect, 9f, 9f, fillPaint)

                    fillPaint.color = ColorOSAssets.COLOR_SUPERVOOC
                    fillPaint.alpha = alpha
                    tmpRect.set(r.left + pad, barY, r.left + pad + max(18f, barW * (ev.batteryPct / 100f)), barY + 18f)
                    canvas.drawRoundRect(tmpRect, 9f, 9f, fillPaint)
                }
            }

            FluidType.NOTIFICATION -> {
                val avSz = 104f
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, avSz / 2f, alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz)

                val tx = r.left + pad + avSz + 28f
                val maxW = (r.right - pad - tx).toInt().coerceAtLeast(80)

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 37f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW.toFloat(), TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 38f, titlePaint)

                drawMultilineSubtitle(canvas, ev.subtitle, tx, topY + 50f, maxW, alpha)

                val btnTop = topY + avSz + 38f
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть", alpha)
                }
            }

            FluidType.CHARGING -> {
                chargePaint.color = ColorOSAssets.COLOR_SUPERVOOC
                chargePaint.alpha = alpha
                chargePaint.textSize = 68f
                canvas.drawText("${ev.batteryPct}%", r.left + pad, topY + 64f, chargePaint)

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 36f
                titlePaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(ev.wattsLabel.ifEmpty { "Charging" }, r.right - pad, topY + 58f, titlePaint)
                titlePaint.textAlign = Paint.Align.LEFT

                val barY = topY + 108f
                val barW = r.width() - pad * 2f
                fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), 255, 255, 255)
                tmpRect.set(r.left + pad, barY, r.left + pad + barW, barY + 22f)
                canvas.drawRoundRect(tmpRect, 11f, 11f, fillPaint)

                fillPaint.color = ColorOSAssets.COLOR_SUPERVOOC
                fillPaint.alpha = alpha
                tmpRect.set(r.left + pad, barY, r.left + pad + max(22f, barW * (ev.batteryPct / 100f)), barY + 22f)
                canvas.drawRoundRect(tmpRect, 11f, 11f, fillPaint)
            }

            FluidType.LIVE_UPDATE -> {
                val avSz = 86f
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0.5f
                if (ev.icon != null || (ev.artwork != null && !ev.artwork.isRecycled)) {
                    drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, 26f, alpha)
                } else {
                    drawProgressRing(canvas, r.left + pad + avSz / 2f, topY + avSz / 2f, avSz * 0.46f, frac, ev.accentColor, alpha)
                }
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + avSz)

                // Стеклянный бейдж shortCriticalText (Android 17 Live Updates)
                val chipTxt = ev.shortCriticalText.ifBlank {
                    ev.badge.ifBlank { "${(frac * 100f).toInt()}%" }
                }
                chargePaint.textSize = 29f
                val chipTextW = chargePaint.measureText(chipTxt)
                val chipW = (chipTextW + 34f).coerceIn(82f, 200f)
                val chipH = 48f
                val chipR = r.right - pad
                val chipL = chipR - chipW
                val chipT = topY + 14f
                fillPaint.color = Color.argb((54 * alpha / 255f).toInt(), Color.red(ev.accentColor), Color.green(ev.accentColor), Color.blue(ev.accentColor))
                tmpRect.set(chipL, chipT, chipR, chipT + chipH)
                canvas.drawRoundRect(tmpRect, chipH / 2f, chipH / 2f, fillPaint)
                chargePaint.color = blendColor(ev.accentColor, Color.WHITE, 0.25f)
                chargePaint.alpha = alpha
                chargePaint.textAlign = Paint.Align.CENTER
                val shownChip = TextUtils.ellipsize(chipTxt, chargePaint, chipW - 18f, TextUtils.TruncateAt.END)
                canvas.drawText(shownChip, 0, shownChip.length, tmpRect.centerX(), tmpRect.centerY() + 10f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val tx = r.left + pad + avSz + 24f
                val maxW = (chipL - 18f - tx).coerceAtLeast(80f)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 35f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 36f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.80f).toInt(), 255, 255, 255)
                subPaint.textSize = 27f
                val sShown = TextUtils.ellipsize(ev.subtitle, subPaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 76f, subPaint)

                // Сегментированная шкала маршрута Android 17 ProgressStyle (с точками этапов и светящимся трекером)
                val barY = topY + avSz + 36f
                drawSegmentedJourneyBar(canvas, r.left + pad, barY, r.width() - pad * 2f, ev, alpha)

                val btnTop = barY + 42f
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Открыть", alpha)
                }
            }

            FluidType.HOTSPOT -> {
                val iconR = 40f
                drawHotspotIcon(canvas, r.left + pad + iconR, topY + 44f, iconR, ev.accentColor, alpha)
                cardHeaderHit.set(r.left + pad, topY, r.right - pad, topY + 90f)

                val tx = r.left + pad + iconR * 2f + 24f
                val statusStr = "Активна"
                chargePaint.color = ev.accentColor
                chargePaint.alpha = alpha
                chargePaint.textSize = 28f
                chargePaint.textAlign = Paint.Align.RIGHT
                val statusW = chargePaint.measureText(statusStr)
                canvas.drawText(statusStr, r.right - pad, topY + 54f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val maxW = (r.right - pad - statusW - 20f - tx).coerceAtLeast(80f)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 36f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 38f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.78f).toInt(), 255, 255, 255)
                subPaint.textSize = 26f
                val sShown = TextUtils.ellipsize(ev.subtitle, subPaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 76f, subPaint)

                val btnTop = topY + 104f
                if (ev.actions.isNotEmpty()) {
                    drawActionRow(canvas, r, btnTop, ev.actions, alpha)
                } else {
                    drawSingleOpenButton(canvas, r, btnTop, "Настройки точки доступа", alpha)
                }
            }

            FluidType.PRIVACY -> {
                val pulse = 0.5f + 0.5f * sin((animTime * 4.0f).toDouble()).toFloat()
                val col = ev.accentColor
                val badgeR = 36f
                val badgeCx = r.left + pad + badgeR
                val badgeCy = topY + 46f

                fillPaint.color = col
                fillPaint.alpha = ((38f + 32f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(badgeCx, badgeCy, badgeR + 6f * pulse, fillPaint)
                fillPaint.alpha = ((95f * alpha) / 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(badgeCx, badgeCy, badgeR * 0.72f, fillPaint)
                fillPaint.alpha = alpha
                canvas.drawCircle(badgeCx, badgeCy, badgeR * 0.36f, fillPaint)

                val tx = r.left + pad + badgeR * 2f + 26f
                val statusStr = ev.badge.ifBlank { "LIVE" }
                chargePaint.color = col
                chargePaint.alpha = alpha
                chargePaint.textSize = 26f
                chargePaint.textAlign = Paint.Align.RIGHT
                val statusW = chargePaint.measureText(statusStr)
                canvas.drawText(statusStr, r.right - pad, topY + 54f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT

                val maxW = (r.right - pad - statusW - 22f - tx).coerceAtLeast(80f)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 36f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 40f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.78f).toInt(), 255, 255, 255)
                subPaint.textSize = 26f
                val sShown = TextUtils.ellipsize(ev.subtitle, subPaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 78f, subPaint)
            }

            FluidType.RINGER -> {}
        }

        // Индикатор приватности в верхнем левом углу раскрытой карточки, если камера/микрофон активны фоном
        if (ev.type != FluidType.PRIVACY && cfg.showPrivacyDots && (privacyCameraActive || privacyMicActive)) {
            val dotCol = if (privacyCameraActive) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
            val dx = r.left + pad + 8f
            val dy = r.top + 42f
            val pulse = 0.5f + 0.5f * sin((animTime * 4.2f).toDouble()).toFloat()
            fillPaint.color = dotCol
            fillPaint.alpha = ((50f + 35f * pulse) * alpha / 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(dx, dy, 12f + 2f * pulse, fillPaint)
            fillPaint.alpha = alpha
            canvas.drawCircle(dx, dy, 6.2f, fillPaint)
        }

        // Нижний индикатор свайпа вверх (ColorOS 17 grabber)
        fillPaint.color = Color.argb((74 * alpha / 255f).toInt(), 255, 255, 255)
        tmpRect.set(r.centerX() - 34f, r.bottom - 20f, r.centerX() + 34f, r.bottom - 13f)
        canvas.drawRoundRect(tmpRect, 3.5f, 3.5f, fillPaint)
    }

    private fun drawMultilineSubtitle(canvas: Canvas, text: String, x: Float, y: Float, maxW: Int, alpha: Int) {
        subPaint.color = Color.argb((alpha * 0.85f).toInt(), 255, 255, 255)
        subPaint.textSize = 30f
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
        val pad = 42f
        btnOpen.set(r.left + pad, btnTop, r.right - pad, btnTop + 82f)
        fillPaint.color = Color.argb((38 * alpha / 255f).toInt(), 255, 255, 255)
        canvas.drawRoundRect(btnOpen, 41f, 41f, fillPaint)

        titlePaint.color = Color.WHITE
        titlePaint.alpha = alpha
        titlePaint.textSize = 30f
        titlePaint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, btnOpen.centerX(), btnOpen.centerY() + 10f, titlePaint)
        titlePaint.textAlign = Paint.Align.LEFT
    }

    private fun drawActionRow(canvas: Canvas, r: RectF, btnTop: Float, actions: List<FluidAction>, alpha: Int) {
        val count = actions.size.coerceAtMost(3)
        activeActionsCount = count
        if (count == 0) return

        val pad = 42f
        val gap = 18f
        val totalW = r.width() - pad * 2f
        val btnW = (totalW - gap * (count - 1)) / count
        val btnH = 82f

        for (i in 0 until count) {
            val act = actions[i]
            activeActionsBuf[i] = act
            val bx = r.left + pad + i * (btnW + gap)
            val rect = actionRects[i]
            rect.set(bx, btnTop, bx + btnW, btnTop + btnH)

            val pressedBoost = if (pressedActionIdx == i) 0.78f else 1f
            val bgColor = when (act.style) {
                1 -> Color.argb((235 * alpha / 255f * pressedBoost).toInt().coerceIn(0, 255), 48, 209, 88)
                2 -> Color.argb((235 * alpha / 255f * pressedBoost).toInt().coerceIn(0, 255), 255, 69, 58)
                3 -> Color.argb((58 * alpha / 255f * pressedBoost).toInt().coerceIn(0, 255), 255, 159, 10)
                else -> Color.argb(((if (pressedActionIdx == i) 68 else 38) * alpha / 255f).toInt().coerceIn(0, 255), 255, 255, 255)
            }
            fillPaint.color = bgColor
            canvas.drawRoundRect(rect, btnH / 2f, btnH / 2f, fillPaint)

            titlePaint.color = if (act.style == 3) ColorOSAssets.COLOR_TIMER_ORANGE else Color.WHITE
            titlePaint.alpha = alpha
            titlePaint.textSize = if (count >= 3) 26f else 29f
            titlePaint.textAlign = Paint.Align.CENTER
            val shown = TextUtils.ellipsize(act.label, titlePaint, (btnW - 24f).coerceAtLeast(32f), TextUtils.TruncateAt.END)
            canvas.drawText(shown, 0, shown.length, rect.centerX(), rect.centerY() + 9.5f, titlePaint)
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
            artPath.reset()
            artPath.addRoundRect(tmpRect, rad, rad, Path.Direction.CW)
            canvas.clipPath(artPath)
            ic.setBounds(x.toInt(), y.toInt(), (x + size).toInt(), (y + size).toInt())
            ic.alpha = alpha
            ic.draw(canvas)
            canvas.restoreToCount(save)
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

        // Стильный минималистичный силуэт трубки
        strokePaint.color = Color.WHITE
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = (r * 0.22f).coerceIn(3.5f, 7f)
        tmpRect.set(cx - r * 0.44f, cy - r * 0.44f, cx + r * 0.44f, cy + r * 0.44f)
        canvas.drawArc(tmpRect, 205f, 130f, false, strokePaint)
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
        val barH = 14f
        val barR = barH / 2f
        val maxVal = ev.progressMax.coerceAtLeast(1)
        val curVal = ev.progress.coerceIn(0, maxVal)
        val frac = (curVal.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)

        val segs = ev.progressSegments
        if (segs.isEmpty()) {
            fillPaint.color = Color.argb((42 * alpha / 255f).toInt(), 255, 255, 255)
            tmpRect.set(left, barY, left + totalW, barY + barH)
            canvas.drawRoundRect(tmpRect, barR, barR, fillPaint)

            fillPaint.color = ev.accentColor
            fillPaint.alpha = alpha
            tmpRect.set(left, barY, left + max(barH, totalW * frac), barY + barH)
            canvas.drawRoundRect(tmpRect, barR, barR, fillPaint)
        } else {
            val sumLen = segs.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
            val gap = 7f
            val usableW = (totalW - gap * (segs.size - 1)).coerceAtLeast(24f)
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
            canvas.drawCircle(px, cy, 5.5f, fillPaint)
        }

        // Светящийся бегунок текущего прогресса (ColorOS 17 Live Tracker)
        val trackerX = (left + totalW * frac).coerceIn(left + 9f, left + totalW - 9f)
        fillPaint.color = Color.argb((78 * alpha / 255f).toInt(), Color.red(ev.accentColor), Color.green(ev.accentColor), Color.blue(ev.accentColor))
        canvas.drawCircle(trackerX, cy, 15.5f, fillPaint)
        fillPaint.color = Color.argb(alpha, 255, 255, 255)
        canvas.drawCircle(trackerX, cy, 9.5f, fillPaint)
        fillPaint.color = ev.accentColor
        fillPaint.alpha = alpha
        canvas.drawCircle(trackerX, cy, 5.2f, fillPaint)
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
        // 5 полосок: для музыки — синхронизированы с реальными полосами FFT-спектра, для звонка — плавный пульс
        val bars = 5
        val bandOrder = intArrayOf(1, 0, 2, 3, 4)
        val barW = w / (bars * 1.9f - 0.9f)
        val step = barW * 1.9f
        for (i in 0 until bars) {
            val level = when {
                !playing -> 0f
                useAudioSpectrum -> smoothBands[bandOrder[i]].coerceIn(0f, 1f)
                else -> (0.5f + 0.5f * sin((animTime * 4.5f * (1.15f + i * 0.25f) + i * 1.35f).toDouble()).toFloat()).coerceIn(0f, 1f)
            }
            val f = if (playing) (0.20f + 0.80f * level) else 0.22f
            val h = max(barW, maxH * f)
            val bx = x + i * step
            val hotTint = if (playing && useAudioSpectrum) ((level - 0.62f).coerceAtLeast(0f) * 1.3f).coerceIn(0f, 0.55f) else 0f
            fillPaint.color = if (hotTint > 0.02f) blendColor(color, Color.WHITE, hotTint) else color
            fillPaint.alpha = alpha
            tmpRect.set(bx, cy - h / 2f, bx + barW, cy + h / 2f)
            canvas.drawRoundRect(tmpRect, barW / 2f, barW / 2f, fillPaint)
        }
    }

    private fun drawPlayPauseGlyph(canvas: Canvas, cx: Float, cy: Float, playing: Boolean, alpha: Int) {
        fillPaint.color = Color.WHITE
        fillPaint.alpha = alpha
        if (playing) {
            val bw = 11f
            val bh = 38f
            tmpRect.set(cx - 15f, cy - bh / 2f, cx - 15f + bw, cy + bh / 2f)
            canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)
            tmpRect.set(cx + 4f, cy - bh / 2f, cx + 4f + bw, cy + bh / 2f)
            canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)
        } else {
            artPath.reset()
            artPath.moveTo(cx - 12f, cy - 20f)
            artPath.lineTo(cx + 20f, cy)
            artPath.lineTo(cx - 12f, cy + 20f)
            artPath.close()
            canvas.drawPath(artPath, fillPaint)
        }
    }

    private fun drawSkipGlyph(canvas: Canvas, cx: Float, cy: Float, next: Boolean, alpha: Int) {
        fillPaint.color = Color.WHITE
        fillPaint.alpha = alpha
        val dir = if (next) 1f else -1f
        artPath.reset()
        artPath.moveTo(cx - 14f * dir, cy - 14f)
        artPath.lineTo(cx + 8f * dir, cy)
        artPath.lineTo(cx - 14f * dir, cy + 14f)
        artPath.close()
        canvas.drawPath(artPath, fillPaint)
        val barX = cx + 10f * dir
        tmpRect.set(min(barX, barX + 6f * dir), cy - 14f, max(barX, barX + 6f * dir), cy + 14f)
        canvas.drawRoundRect(tmpRect, 3f, 3f, fillPaint)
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
        strokePaint.color = color
        strokePaint.alpha = alpha
        strokePaint.strokeWidth = 4.5f
        tmpRect.set(cx - r, cy - r, cx + r, cy + r)
        canvas.drawArc(tmpRect, 180f, 180f, false, strokePaint)
        canvas.drawLine(cx - r, cy, cx - r, cy + r * 0.55f, strokePaint)
        canvas.drawLine(cx + r, cy, cx + r, cy + r * 0.55f, strokePaint)
        canvas.drawLine(cx - r * 1.2f, cy + r * 0.55f, cx + r * 1.2f, cy + r * 0.55f, strokePaint)
        if (ringerMode == 0) {
            canvas.drawLine(cx - r * 1.1f, cy - r * 0.9f, cx + r * 1.1f, cy + r * 0.9f, strokePaint)
        }
    }

    private fun formatClock(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) "%d:%02d:%02d".format(hours, mins, secs) else "%02d:%02d".format(mins, secs)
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
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            if (mode == FluidMode.EXPANDED) setExpanded(false)
            return true
        }
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (mode == FluidMode.HIDDEN || active == null) return false
                touchOnDroplet = false
                if (mode == FluidMode.COMPACT) {
                    val inDrop = secondary != null && !dropletHitRect.isEmpty && dropletHitRect.contains(x, y)
                    val inMain = !compactHitRect.isEmpty && compactHitRect.contains(x, y)
                    if (!inDrop && !inMain) return false
                    touchOnDroplet = inDrop && !inMain
                }
                if (mode == FluidMode.EXPANDED && !bodyRect.isEmpty && !bodyRect.contains(x, y)) {
                    setExpanded(false)
                    dragging = false
                    return true
                }
                downX = x; downY = y
                dragging = true; moved = false
                downOnSlider = (mode == FluidMode.EXPANDED && active?.type == FluidType.MEDIA && !sliderHit.isEmpty && sliderHit.contains(x, y))
                if (cfg.liquidGlass && !touchOnDroplet) {
                    spPressScale.target = 0.964f
                    touchDownActive = true
                    touchGlowX = x
                    touchGlowY = y
                    driver.minFrameIntervalNs = 0L
                    driver.wake()
                }
                pressedCtrl = when {
                    mode != FluidMode.EXPANDED -> 0
                    btnPrev.contains(x, y) -> 1
                    btnPlay.contains(x, y) -> 2
                    btnNext.contains(x, y) -> 3
                    else -> 0
                }
                pressedActionIdx = if (mode == FluidMode.EXPANDED) findHitActionIndex(x, y) else -1
                if (pressedCtrl != 0 || pressedActionIdx >= 0) invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val dx = x - downX
                val dy = y - downY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    moved = true
                    if (pressedCtrl != 0 || pressedActionIdx >= 0) {
                        pressedCtrl = 0
                        pressedActionIdx = -1
                        invalidate()
                    }
                }
                if (cfg.liquidGlass && touchDownActive) {
                    touchGlowX = x
                    touchGlowY = y
                }
                if (!downOnSlider) {
                    spDragX.target = (dx * 0.22f).coerceIn(-68f, 68f)
                    spDragY.target = if (mode == FluidMode.COMPACT) (dy * 0.30f).coerceIn(-14f, 80f) else (dy * 0.22f).coerceIn(-80f, 30f)
                }
                driver.minFrameIntervalNs = 0L
                driver.wake()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (pressedCtrl != 0 || pressedActionIdx >= 0) {
                    pressedCtrl = 0
                    pressedActionIdx = -1
                    invalidate()
                }
                dragging = false
                moved = false
                touchOnDroplet = false
                downOnSlider = false
                touchDownActive = false
                spPressScale.target = 1f
                spDragX.target = 0f
                spDragY.target = 0f
                driver.wake()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (pressedCtrl != 0 || pressedActionIdx >= 0) {
                    pressedCtrl = 0
                    pressedActionIdx = -1
                    invalidate()
                }
                touchDownActive = false
                spPressScale.target = 1f
                if (!dragging) return false
                val wasDropTouch = touchOnDroplet
                val wasOnSlider = downOnSlider
                touchOnDroplet = false
                downOnSlider = false
                dragging = false
                val dx = x - downX
                val dy = y - downY
                spDragX.target = 0f
                spDragY.target = 0f
                driver.wake()

                val ev = active ?: return true

                // Жесты по отдельной капле: свайп влево/вправо = переключение, тап = поменять местами, свайп вверх = закрыть
                if (mode == FluidMode.COMPACT && wasDropTouch) {
                    when {
                        abs(dx) > 46f && abs(dx) > abs(dy) * 1.1f -> {
                            taptic.switchActivity()
                            onCycleLiveActivity?.invoke(if (dx < 0f) 1 else -1)
                        }
                        dy < -42f -> {
                            taptic.collapse()
                            secondary?.let { onDismissEvent?.invoke(it) }
                        }
                        abs(dx) <= 56f && abs(dy) <= 48f -> {
                            taptic.switchActivity()
                            onSwapSecondary?.invoke()
                        }
                    }
                    return true
                }

                // Горизонтальный свайп переключает одновременные активности и в компактном, и в раскрытом режиме!
                val isHorizontalCycle = !wasOnSlider && liveCount > 1 && abs(dx) > 46f && abs(dx) > abs(dy) * 1.1f
                val isDismissSwipe = mode == FluidMode.COMPACT && (dy < -44f || (liveCount <= 1 && abs(dx) > 100f))
                val isCollapseSwipe = mode == FluidMode.EXPANDED && dy < -56f
                val isExpandSwipe = mode == FluidMode.COMPACT && dy > 44f

                when {
                    wasOnSlider && mode == FluidMode.EXPANDED && ev.type == FluidType.MEDIA && ev.durationMs > 0L && !sliderHit.isEmpty -> {
                        val frac = ((x - sliderHit.left) / sliderHit.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
                        taptic.tap()
                        triggerWaveRipple(x.coerceIn(sliderHit.left, sliderHit.right), sliderHit.centerY(), ev.accentColor)
                        onMediaSeek?.invoke((ev.durationMs * frac).toLong())
                    }
                    isHorizontalCycle -> {
                        taptic.switchActivity()
                        triggerWaveRipple(bodyRect.centerX(), bodyRect.centerY(), ev.accentColor)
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
                    abs(dx) <= 48f && abs(dy) <= 44f -> {
                        if (mode == FluidMode.EXPANDED) {
                            val hitChip = findHitChipIndex(x, y)
                            val hitAct = findHitActionIndex(x, y)
                            when {
                                hitChip in chipEvents.indices -> {
                                    taptic.switchActivity()
                                    onSelectStacked?.invoke(chipEvents[hitChip].key)
                                }
                                hitAct in 0 until activeActionsCount -> {
                                    val act = activeActionsBuf[hitAct]
                                    if (act != null) {
                                        taptic.impact()
                                        triggerWaveRipple(x, y, ev.accentColor)
                                        onTriggerAction?.invoke(ev, act)
                                    }
                                }
                                btnPlay.contains(x, y) -> {
                                    taptic.impact()
                                    triggerWaveRipple(btnPlay.centerX(), btnPlay.centerY(), ev.accentColor)
                                    onMediaPlayPause?.invoke()
                                }
                                btnPrev.contains(x, y) -> {
                                    taptic.impact()
                                    triggerWaveRipple(btnPrev.centerX(), btnPrev.centerY(), ev.accentColor)
                                    onMediaPrev?.invoke()
                                }
                                btnNext.contains(x, y) -> {
                                    taptic.impact()
                                    triggerWaveRipple(btnNext.centerX(), btnNext.centerY(), ev.accentColor)
                                    onMediaNext?.invoke()
                                }
                                ev.type == FluidType.MEDIA && ev.durationMs > 0L && sliderHit.contains(x, y) -> {
                                    val frac = ((x - sliderHit.left) / sliderHit.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                    taptic.tap()
                                    triggerWaveRipple(x, sliderHit.centerY(), ev.accentColor)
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
                            } else setExpanded(true)
                        }
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
