package com.kostya.coloros16island

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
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
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import java.lang.reflect.Proxy
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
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
    private var cachedTouchGx = -1f
    private var cachedTouchGy = -1f
    private var cachedTouchGr = -1f
    private var cachedTouchCol = 0
    private var cachedTouchGrad: RadialGradient? = null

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
    private var activeActions: List<FluidAction> = emptyList()
    private val chipRects = Array(3) { RectF() }
    private var chipEvents: List<FluidEvent> = emptyList()

    // Кэши отрисовки (без аллокаций на каждый кадр 120 Гц)
    private var cachedGradAccent = 0
    private var cachedGradExpStep = -1
    private var cachedGradLeft = 0f
    private var cachedGradTop = 0f
    private var cachedGradW = 0f
    private var cachedGradH = 0f
    private var cachedGrad: LinearGradient? = null

    private var cachedSheenTop = -1f
    private var cachedSheenBottom = -1f
    private var cachedSheenGrad: LinearGradient? = null

    private var cachedSubText: String? = null
    private var cachedSubMaxW = -1
    private var cachedSubLayout: StaticLayout? = null

    // Лёгкий 250мс тикер для таймеров/секундомеров (экономит GPU, пока нет пружинных анимаций)
    private var clockTicking = false
    private val clockTicker = object : Runnable {
        override fun run() {
            val ev = active
            if (mode == FluidMode.HIDDEN || ev == null || !ev.chronometerEnabled) {
                clockTicking = false
                return
            }
            invalidate()
            postDelayed(this, 250L)
        }
    }

    // Аудиоспектр (5 полос) + ультрабыстрый батч-фейерверк (Canvas.drawLines/drawPoints: ~10 вызовов GPU вместо 780!)
    private class FiberRay {
        var active = false
        var age = 0f
        var life = 0.56f
        var ox = 0f
        var oy = 0f
        var dirX = 0f
        var dirY = 1f
        var perpX = 1f
        var perpY = 0f
        var reach = 120f
        var curl = 0f
        var droop = 22f
        var tailSpan = 0.42f
        var bucket = 0
        var strength = 0.7f
        var willBurst = true
        var burstDone = false
    }

    private class TipSpark {
        var active = false
        var age = 0f
        var life = 0.42f
        var x = 0f
        var y = 0f
        var vx = 0f
        var vy = 0f
        var bucket = 0
        var twinklePhase = 0f
    }

    private class TipFlash {
        var active = false
        var age = 0f
        var life = 0.22f
        var x = 0f
        var y = 0f
        var maxRadius = 22f
        var bucket = 0
        var angleOffset = 0f
    }

    private val targetBands = FloatArray(5)
    private val smoothBands = FloatArray(5)
    private var targetAudioEnergy = 0f
    private var smoothAudioEnergy = 0f
    private var ambientFiberAccum = 0f
    private var hasActiveFibers = false
    private val fibers = Array(26) { FiberRay() }
    private val tipSparks = Array(72) { TipSpark() }
    private val tipFlashes = Array(14) { TipFlash() }

    // Предвыделенные вершинные буферы для GPU-батчинга (0 аллокаций, 0 Path tessellation на 120 Гц)
    private val bucketRayLines = Array(3) { FloatArray(26 * 3 * 4) }
    private val bucketRayCount = IntArray(3)
    private val bucketTipPts = Array(3) { FloatArray(26 * 2) }
    private val bucketTipCount = IntArray(3)
    private val sparkLineBuf = Array(3) { FloatArray(72 * 4) }
    private val sparkLineCount = IntArray(3)
    private val sparkPtBuf = Array(3) { FloatArray(72 * 2) }
    private val sparkPtCount = IntArray(3)
    private val sparkCoreBuf = FloatArray(72 * 2)
    private val flashLineBuf = FloatArray(14 * 8)
    private val flashPtBuf = FloatArray(14 * 2)
    private val bucketColors = IntArray(3)
    private val bucketHotColors = IntArray(3)

    private val fiberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val hsvTmp = FloatArray(3)
    private val rng = Random()

    // Плавная окраска корпуса острова под цвет обложки играющего трека / активной карточки
    private var curTintR = 56f
    private var curTintG = 189f
    private var curTintB = 248f
    private var curTintMix = 0f
    private var tintInitialized = false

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

    private val driver = SpringDriver { dt, t ->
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

        val fxBusy = hasActiveFibers || touchGlowAlpha > 0.01f || waveRippleActive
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
                    (ev.type == FluidType.RECORDING && !ev.isPaused)
                )) ||
                (mode == FluidMode.COMPACT && sec != null && (
                    (sec.type == FluidType.MEDIA && sec.isPlaying) ||
                        sec.type == FluidType.CALL ||
                        (sec.type == FluidType.RECORDING && !sec.isPaused)
                    ))
            )
        busy || liveAnim || fxBusy
    }

    fun isTouchableRegionSupported(): Boolean = touchableRegionSupported

    fun recommendedWindowHeight(): Int {
        val topBase = (cfg.centerYPx - cfg.pillHeightPx / 2).coerceAtLeast(8)
        return topBase + 740
    }

    private fun triggerWaveRipple(x: Float, y: Float, color: Int) {
        if (!cfg.liquidGlass || mode == FluidMode.HIDDEN) return
        waveRippleActive = true
        waveRippleX = x
        waveRippleY = y
        waveRippleProg = 0f
        waveRippleColor = color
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

            if (hostRect != null && sourceEv != null) {
                if (beatImpulse > 0.16f) {
                    val count = if (fromDroplet) {
                        (2 + (beatImpulse * 2f).toInt()).coerceIn(2, 4)
                    } else {
                        (4 + (beatImpulse * 3.5f).toInt()).coerceIn(4, 7)
                    }
                    spawnFiberBurst(hostRect, count, beatImpulse, isSpark = false, fromDroplet = fromDroplet)
                }
                if (trebleSpark > 0.18f) {
                    val count = if (fromDroplet) 1 else (1 + (trebleSpark * 1.6f).toInt()).coerceIn(1, 2)
                    spawnFiberBurst(hostRect, count, trebleSpark, isSpark = true, fromDroplet = fromDroplet)
                }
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

        // Быстрая атака под удар + плавный музыкальный спад на 120 Гц
        val attackK = 1f - exp(-dt * 28f)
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

        // Плавный экономичный поток оптоволоконных лучей между битами
        if (musicPlaying && cfg.showMusicFireworks && smoothAudioEnergy > 0.12f && spAlpha.value > 0.35f) {
            val interval = (0.145f - smoothAudioEnergy * 0.070f).coerceIn(0.072f, 0.145f)
            ambientFiberAccum += dt
            if (ambientFiberAccum >= interval) {
                ambientFiberAccum = 0f
                val primaryMusic = ev?.takeIf { it.type == FluidType.MEDIA && it.isPlaying }
                val dropMusic = if (primaryMusic == null && mode == FluidMode.COMPACT) {
                    sec?.takeIf { it.type == FluidType.MEDIA && it.isPlaying }
                } else null
                val rect = if (primaryMusic != null) bodyRect else dropletRect
                val src = primaryMusic ?: dropMusic
                if (src != null && !rect.isEmpty) {
                    spawnSingleFiber(
                        rect = rect,
                        strength = (0.35f + smoothAudioEnergy * 0.55f).coerceIn(0.3f, 0.85f),
                        isSpark = rng.nextFloat() < 0.45f,
                        fromDroplet = (primaryMusic == null),
                        forcedAngleDeg = null
                    )
                }
            }
        } else {
            ambientFiberAccum = 0f
        }

        // Плавная интерполяция окраски острова под обложку трека (или лёгкий стеклянный акцент ColorOS 17)
        val tintEv = active ?: renderEvent
        val wantMediaTint = (tintEv != null && tintEv.type == FluidType.MEDIA)
        val wantGlassAccent = cfg.liquidGlass && tintEv != null && (
            tintEv.type == FluidType.LIVE_UPDATE ||
                tintEv.type == FluidType.HOTSPOT ||
                tintEv.type == FluidType.CALL ||
                tintEv.type == FluidType.CHARGING ||
                tintEv.type == FluidType.NAVIGATION
            )
        val tintK = 1f - exp(-dt * 9.5f)
        val tgtMix = when {
            wantMediaTint -> 1f
            wantGlassAccent -> 0.42f * spExp.value.coerceIn(0f, 1f) + 0.18f
            else -> 0f
        }
        curTintMix += (tgtMix - curTintMix) * tintK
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
            }
        }

        // Обновление активных лучей + взрыв огоньков на кончике
        var anyAlive = false
        for (ray in fibers) {
            if (!ray.active) continue
            ray.age += dt
            val u = (ray.age / ray.life).coerceIn(0f, 1f)
            if (ray.willBurst && !ray.burstDone && u >= 0.68f) {
                ray.burstDone = true
                val invH = 1f - u
                val sHead = 1f - invH * invH * invH
                val hx = ray.ox + ray.dirX * ray.reach * sHead + ray.perpX * ray.curl * sHead * sHead
                val hy = ray.oy + ray.dirY * ray.reach * sHead + (ray.perpY * ray.curl + ray.droop) * sHead * sHead
                spawnTipExplosion(hx, hy, ray.dirX, ray.dirY, ray.bucket, ray.strength)
            }
            if (ray.age >= ray.life) {
                ray.active = false
            } else {
                anyAlive = true
            }
        }

        // Обновление взорвавшихся искр-огоньков
        val drag = exp(-dt * 4.4f)
        for (sp in tipSparks) {
            if (!sp.active) continue
            sp.age += dt
            if (sp.age >= sp.life) {
                sp.active = false
                continue
            }
            sp.vx *= drag
            sp.vy = sp.vy * drag + 145f * dt
            sp.x += sp.vx * dt
            sp.y += sp.vy * dt
            anyAlive = true
        }

        // Обновление вспышек-звёздочек
        for (fl in tipFlashes) {
            if (!fl.active) continue
            fl.age += dt
            if (fl.age >= fl.life) {
                fl.active = false
            } else {
                anyAlive = true
            }
        }

        hasActiveFibers = anyAlive
    }

    private fun spawnTipExplosion(
        x: Float,
        y: Float,
        dirX: Float,
        dirY: Float,
        bucket: Int,
        strength: Float
    ) {
        // 1. Вспышка-звёздочка в точке взрыва кончика
        var flashSlot: TipFlash? = null
        var oldestFlash = tipFlashes[0]
        for (f in tipFlashes) {
            if (!f.active) {
                flashSlot = f
                break
            }
            if (f.age / f.life > oldestFlash.age / oldestFlash.life) oldestFlash = f
        }
        val fl = flashSlot ?: oldestFlash
        fl.active = true
        fl.age = 0f
        fl.life = 0.19f + rng.nextFloat() * 0.09f
        fl.x = x
        fl.y = y
        fl.maxRadius = (16f + rng.nextFloat() * 12f) * (0.75f + 0.40f * strength)
        fl.bucket = bucket
        fl.angleOffset = rng.nextFloat() * (PI.toFloat() * 0.5f)

        // 2. Радиальный салют из 5–7 ярких искрящихся огоньков (оптимизировано для 120 Гц без лагов!)
        val sparkCount = (5 + (strength * 2.5f).toInt()).coerceIn(5, 7)
        val angleStep = (PI * 2.0) / sparkCount
        val baseOffset = rng.nextDouble() * PI * 2.0
        for (i in 0 until sparkCount) {
            var spSlot: TipSpark? = null
            var oldestSp = tipSparks[0]
            for (s in tipSparks) {
                if (!s.active) {
                    spSlot = s
                    break
                }
                if (s.age / s.life > oldestSp.age / oldestSp.life) oldestSp = s
            }
            val sp = spSlot ?: oldestSp
            val ang = baseOffset + i * angleStep + (rng.nextDouble() - 0.5) * angleStep * 0.52
            val speed = (95f + rng.nextFloat() * 145f) * (0.72f + 0.45f * strength)
            sp.active = true
            sp.age = 0f
            sp.life = 0.28f + rng.nextFloat() * 0.22f
            sp.x = x
            sp.y = y
            sp.vx = cos(ang).toFloat() * speed + dirX * 22f
            sp.vy = sin(ang).toFloat() * speed + dirY * 22f
            sp.bucket = if (rng.nextFloat() < 0.35f) rng.nextInt(3) else bucket
            sp.twinklePhase = rng.nextFloat() * 6.28f
        }
    }

    private fun refreshFireworkPalette(baseAccent: Int) {
        Color.colorToHSV(baseAccent, hsvTmp)
        val baseH = hsvTmp[0]
        val baseS = hsvTmp[1].coerceIn(0.65f, 0.96f)
        val shifts = floatArrayOf(0f, 30f, -26f)
        for (b in 0 until 3) {
            hsvTmp[0] = (baseH + shifts[b] + 360f) % 360f
            hsvTmp[1] = if (b == 2) (baseS * 0.78f).coerceIn(0.45f, 0.90f) else baseS
            hsvTmp[2] = 1f
            val c = Color.HSVToColor(hsvTmp)
            bucketColors[b] = c
            bucketHotColors[b] = blendColor(c, Color.WHITE, 0.56f)
        }
    }

    private fun spawnFiberBurst(
        rect: RectF,
        count: Int,
        strength: Float,
        isSpark: Boolean,
        fromDroplet: Boolean
    ) {
        val startDeg = -12f
        val endDeg = 192f
        val step = (endDeg - startDeg) / max(1, count)
        for (i in 0 until count) {
            val baseAngle = startDeg + step * (i + 0.5f)
            val jitter = (rng.nextFloat() - 0.5f) * step * 0.70f
            spawnSingleFiber(rect, strength, isSpark, fromDroplet, baseAngle + jitter)
        }
    }

    private fun spawnSingleFiber(
        rect: RectF,
        strength: Float,
        isSpark: Boolean,
        fromDroplet: Boolean,
        forcedAngleDeg: Float?
    ) {
        var slot: FiberRay? = null
        var oldest: FiberRay = fibers[0]
        for (r in fibers) {
            if (!r.active) {
                slot = r
                break
            }
            if (r.age / r.life > oldest.age / oldest.life) {
                oldest = r
            }
        }
        val ray = slot ?: oldest

        val angleDeg = forcedAngleDeg ?: (-10f + rng.nextFloat() * 200f)
        val rad = (angleDeg * PI / 180.0)
        val dx = cos(rad).toFloat()
        val dy = sin(rad).toFloat()

        val cornerR = min(rect.width(), rect.height()) / 2f
        val ox: Float
        val oy: Float
        if (fromDroplet || rect.width() <= rect.height() * 1.15f) {
            val rIn = (cornerR - 3f).coerceAtLeast(8f)
            ox = rect.centerX() + dx * rIn
            oy = rect.centerY() + dy * rIn
        } else {
            val flatHalf = (rect.width() / 2f - cornerR).coerceAtLeast(0f)
            when {
                angleDeg < 42f -> {
                    val rIn = (cornerR - 3f).coerceAtLeast(8f)
                    ox = (rect.right - cornerR) + dx * rIn
                    oy = rect.centerY() + dy * rIn
                }
                angleDeg > 138f -> {
                    val rIn = (cornerR - 3f).coerceAtLeast(8f)
                    ox = (rect.left + cornerR) + dx * rIn
                    oy = rect.centerY() + dy * rIn
                }
                else -> {
                    val u = ((138f - angleDeg) / 96f).coerceIn(0f, 1f)
                    ox = (rect.centerX() - flatHalf) + u * (flatHalf * 2f)
                    oy = rect.bottom - 3f
                }
            }
        }

        val scale = when {
            fromDroplet -> 0.52f
            mode == FluidMode.EXPANDED -> 1.10f
            else -> 0.94f
        }
        val baseReach = if (isSpark) {
            (48f + rng.nextFloat() * 54f) * (0.72f + 0.52f * strength)
        } else {
            (84f + rng.nextFloat() * 94f) * (0.74f + 0.54f * strength)
        }

        ray.active = true
        ray.age = 0f
        ray.life = if (isSpark) (0.30f + rng.nextFloat() * 0.18f) else (0.44f + rng.nextFloat() * 0.26f)
        ray.ox = ox
        ray.oy = oy
        ray.dirX = dx
        ray.dirY = dy
        ray.perpX = -dy
        ray.perpY = dx
        ray.reach = baseReach * scale
        ray.curl = (rng.nextFloat() - 0.5f) * (if (isSpark) 22f else 46f) * scale
        ray.droop = (14f + rng.nextFloat() * 26f) * scale
        ray.tailSpan = if (isSpark) (0.34f + rng.nextFloat() * 0.14f) else (0.40f + rng.nextFloat() * 0.18f)
        ray.bucket = rng.nextInt(3)
        ray.strength = strength.coerceIn(0.3f, 1f)
        ray.willBurst = !isSpark || rng.nextFloat() < 0.52f
        ray.burstDone = false
        hasActiveFibers = true
    }

    /**
     * Ультра-оптимизированная отрисовка оптоволоконного фейерверка (ColorOS 17 Engine):
     * Вместо 780 отдельных вызовов drawPath/drawCircle на кадр вся геометрия пакуется в предвыделенные
     * FloatArray-буферы и рисуется за ~10-14 нативных батч-вызовов GPU (drawLines + drawPoints).
     */
    private fun drawFiberFireworks(canvas: Canvas, masterAlpha: Float, accentColor: Int) {
        if (!hasActiveFibers || masterAlpha <= 0.01f) return
        refreshFireworkPalette(accentColor)

        for (b in 0 until 3) {
            bucketRayCount[b] = 0
            bucketTipCount[b] = 0
            sparkLineCount[b] = 0
            sparkPtCount[b] = 0
        }
        var sparkCoreCount = 0
        var flashLineCount = 0
        var flashPtCount = 0

        // 1. Упаковываем изогнутые оптоволоконные нити (по 3 состыкованных отрезка на кривую) в 3 цветовых батча
        for (ray in fibers) {
            if (!ray.active) continue
            val u = (ray.age / ray.life).coerceIn(0f, 1f)
            if (u > 0.94f) continue

            val uTail = (u - ray.tailSpan).coerceAtLeast(0f)
            val invH = 1f - u
            val s3 = 1f - invH * invH * invH
            val invT = 1f - uTail
            val s0 = 1f - invT * invT * invT
            val s1 = s0 + (s3 - s0) * 0.333f
            val s2 = s0 + (s3 - s0) * 0.667f

            val x0 = ray.ox + ray.dirX * ray.reach * s0 + ray.perpX * ray.curl * s0 * s0
            val y0 = ray.oy + ray.dirY * ray.reach * s0 + (ray.perpY * ray.curl + ray.droop) * s0 * s0
            val x1 = ray.ox + ray.dirX * ray.reach * s1 + ray.perpX * ray.curl * s1 * s1
            val y1 = ray.oy + ray.dirY * ray.reach * s1 + (ray.perpY * ray.curl + ray.droop) * s1 * s1
            val x2 = ray.ox + ray.dirX * ray.reach * s2 + ray.perpX * ray.curl * s2 * s2
            val y2 = ray.oy + ray.dirY * ray.reach * s2 + (ray.perpY * ray.curl + ray.droop) * s2 * s2
            val x3 = ray.ox + ray.dirX * ray.reach * s3 + ray.perpX * ray.curl * s3 * s3
            val y3 = ray.oy + ray.dirY * ray.reach * s3 + (ray.perpY * ray.curl + ray.droop) * s3 * s3

            val b = ray.bucket
            val buf = bucketRayLines[b]
            var idx = bucketRayCount[b]
            if (idx + 12 <= buf.size) {
                buf[idx++] = x0; buf[idx++] = y0; buf[idx++] = x1; buf[idx++] = y1
                buf[idx++] = x1; buf[idx++] = y1; buf[idx++] = x2; buf[idx++] = y2
                buf[idx++] = x2; buf[idx++] = y2; buf[idx++] = x3; buf[idx++] = y3
                bucketRayCount[b] = idx
            }

            if (!ray.burstDone) {
                val pBuf = bucketTipPts[b]
                var pIdx = bucketTipCount[b]
                if (pIdx + 2 <= pBuf.size) {
                    pBuf[pIdx++] = x3
                    pBuf[pIdx++] = y3
                    bucketTipCount[b] = pIdx
                }
            }
        }

        // Отрисовка всех оптоволоконных нитей: 2 вызова drawLines + 2 вызова drawPoints на цвет!
        for (b in 0 until 3) {
            val cnt = bucketRayCount[b]
            if (cnt > 0) {
                val col = bucketColors[b]
                fiberPaint.color = col
                fiberPaint.alpha = (masterAlpha * 54f).toInt().coerceIn(0, 255)
                fiberPaint.strokeWidth = 4.2f
                canvas.drawLines(bucketRayLines[b], 0, cnt, fiberPaint)

                fiberPaint.color = bucketHotColors[b]
                fiberPaint.alpha = (masterAlpha * 215f).toInt().coerceIn(0, 255)
                fiberPaint.strokeWidth = 1.45f
                canvas.drawLines(bucketRayLines[b], 0, cnt, fiberPaint)
            }
            val tCnt = bucketTipCount[b]
            if (tCnt > 0) {
                pointPaint.color = bucketColors[b]
                pointPaint.alpha = (masterAlpha * 115f).toInt().coerceIn(0, 255)
                pointPaint.strokeWidth = 6.2f
                canvas.drawPoints(bucketTipPts[b], 0, tCnt, pointPaint)

                pointPaint.color = Color.WHITE
                pointPaint.alpha = (masterAlpha * 245f).toInt().coerceIn(0, 255)
                pointPaint.strokeWidth = 2.6f
                canvas.drawPoints(bucketTipPts[b], 0, tCnt, pointPaint)
            }
        }

        // 2. Упаковываем вспышки-звёздочки в 1 батч линий (4-лучевые звёзды) + 1 батч центров
        for (fl in tipFlashes) {
            if (!fl.active) continue
            val u = (fl.age / fl.life).coerceIn(0f, 1f)
            val inv = 1f - u
            if (inv <= 0.05f) continue
            val rad = fl.maxRadius * (0.28f + 0.72f * (1f - inv * inv))
            val arm = rad * (0.50f + 0.50f * inv)

            val a0 = fl.angleOffset.toDouble()
            val c0 = cos(a0).toFloat() * arm
            val s0 = sin(a0).toFloat() * arm
            val c1 = -s0
            val s1 = c0

            if (flashLineCount + 8 <= flashLineBuf.size) {
                flashLineBuf[flashLineCount++] = fl.x - c0
                flashLineBuf[flashLineCount++] = fl.y - s0
                flashLineBuf[flashLineCount++] = fl.x + c0
                flashLineBuf[flashLineCount++] = fl.y + s0
                flashLineBuf[flashLineCount++] = fl.x - c1
                flashLineBuf[flashLineCount++] = fl.y - s1
                flashLineBuf[flashLineCount++] = fl.x + c1
                flashLineBuf[flashLineCount++] = fl.y + s1
            }
            if (flashPtCount + 2 <= flashPtBuf.size) {
                flashPtBuf[flashPtCount++] = fl.x
                flashPtBuf[flashPtCount++] = fl.y
            }
        }

        if (flashLineCount > 0) {
            fiberPaint.color = bucketHotColors[0]
            fiberPaint.alpha = (masterAlpha * 225f).toInt().coerceIn(0, 255)
            fiberPaint.strokeWidth = 1.65f
            canvas.drawLines(flashLineBuf, 0, flashLineCount, fiberPaint)
        }
        if (flashPtCount > 0) {
            pointPaint.color = bucketColors[0]
            pointPaint.alpha = (masterAlpha * 110f).toInt().coerceIn(0, 255)
            pointPaint.strokeWidth = 15f
            canvas.drawPoints(flashPtBuf, 0, flashPtCount, pointPaint)

            pointPaint.color = Color.WHITE
            pointPaint.alpha = (masterAlpha * 245f).toInt().coerceIn(0, 255)
            pointPaint.strokeWidth = 5.4f
            canvas.drawPoints(flashPtBuf, 0, flashPtCount, pointPaint)
        }

        // 3. Упаковываем разлетающиеся огоньки-искорки от взрывов в батчи линий и точек
        for (sp in tipSparks) {
            if (!sp.active) continue
            val u = (sp.age / sp.life).coerceIn(0f, 1f)
            val inv = 1f - u
            if (inv <= 0.08f) continue
            val twinkle = sin((sp.age * 40f + sp.twinklePhase).toDouble()).toFloat()
            val b = sp.bucket

            val lBuf = sparkLineBuf[b]
            var lIdx = sparkLineCount[b]
            if (lIdx + 4 <= lBuf.size) {
                lBuf[lIdx++] = sp.x - sp.vx * 0.026f
                lBuf[lIdx++] = sp.y - sp.vy * 0.026f
                lBuf[lIdx++] = sp.x
                lBuf[lIdx++] = sp.y
                sparkLineCount[b] = lIdx
            }

            val pBuf = sparkPtBuf[b]
            var pIdx = sparkPtCount[b]
            if (pIdx + 2 <= pBuf.size) {
                pBuf[pIdx++] = sp.x
                pBuf[pIdx++] = sp.y
                sparkPtCount[b] = pIdx
            }

            // Яркое мерцающее ядро искорки
            if (twinkle > -0.25f && sparkCoreCount + 2 <= sparkCoreBuf.size) {
                sparkCoreBuf[sparkCoreCount++] = sp.x
                sparkCoreBuf[sparkCoreCount++] = sp.y
            }
        }

        for (b in 0 until 3) {
            val lCnt = sparkLineCount[b]
            if (lCnt > 0) {
                fiberPaint.color = bucketColors[b]
                fiberPaint.alpha = (masterAlpha * 165f).toInt().coerceIn(0, 255)
                fiberPaint.strokeWidth = 1.65f
                canvas.drawLines(sparkLineBuf[b], 0, lCnt, fiberPaint)
            }
            val pCnt = sparkPtCount[b]
            if (pCnt > 0) {
                pointPaint.color = bucketColors[b]
                pointPaint.alpha = (masterAlpha * 125f).toInt().coerceIn(0, 255)
                pointPaint.strokeWidth = 7.2f
                canvas.drawPoints(sparkPtBuf[b], 0, pCnt, pointPaint)
            }
        }
        if (sparkCoreCount > 0) {
            pointPaint.color = Color.WHITE
            pointPaint.alpha = (masterAlpha * 245f).toInt().coerceIn(0, 255)
            pointPaint.strokeWidth = 3.0f
            canvas.drawPoints(sparkCoreBuf, 0, sparkCoreCount, pointPaint)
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
            postDelayed(clockTicker, 250L)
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
            cachedSheenGrad = null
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
        cachedSheenGrad = null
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
            for (r in fibers) r.active = false
            for (s in tipSparks) s.active = false
            for (f in tipFlashes) f.active = false
            hasActiveFibers = false
        }
        refreshFonts()
        cachedGrad = null
        cachedSheenGrad = null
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
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        applyTargets(previousMode = prevMode)
    }

    fun currentMode(): FluidMode = mode
    fun currentEvent(): FluidEvent? = active

    private fun compactWidthFor(ev: FluidEvent?): Float {
        val hideSb = cfg.hideStatusBarIcons
        val hasDrop = (secondary != null)
        val raw = if (hideSb) {
            when (ev?.type) {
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
        FluidType.MEDIA -> 468f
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

        // 0. Оптоволоконный батч-фейерверк (рисуется позади корпуса без лагов на 120 Гц)
        val fwAccent = active?.takeIf { it.type == FluidType.MEDIA }?.accentColor
            ?: secondary?.takeIf { it.type == FluidType.MEDIA }?.accentColor
            ?: trackAccent
        drawFiberFireworks(canvas, chromeA, fwAccent)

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
            val expStep = (exp * 24f).toInt()
            val quantAccent = (Color.red(trackAccent) / 6 shl 16) or
                (Color.green(trackAccent) / 6 shl 8) or
                (Color.blue(trackAccent) / 6) or
                ((tintMix * 20f).toInt() shl 24) or
                (if (glassOn) 1 else 0)
            val needGrad = cachedGrad == null ||
                cachedGradAccent != quantAccent ||
                cachedGradExpStep != expStep ||
                abs(cachedGradLeft - bodyRect.left) > 1.5f ||
                abs(cachedGradTop - bodyRect.top) > 1.5f ||
                abs(cachedGradW - bodyRect.width()) > 2f ||
                abs(cachedGradH - bodyRect.height()) > 2f
            if (needGrad) {
                val baseDark = if (glassOn && exp > 0.1f) 0xFF0B0E14.toInt() else ColorOSAssets.COLOR_BG_AMOLED
                val cStart = blendColor(baseDark, trackAccent, (0.36f + 0.15f * exp) * tintMix)
                val cMid = blendColor(baseDark, trackAccent, (0.21f + 0.07f * exp) * tintMix)
                val cEnd = blendColor(ColorOSAssets.COLOR_BG_AMOLED, trackAccent, (0.11f + 0.04f * exp) * tintMix)
                cachedGrad = LinearGradient(
                    bodyRect.left,
                    bodyRect.top,
                    bodyRect.right,
                    bodyRect.bottom,
                    intArrayOf(cStart, cMid, cEnd),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP
                )
                cachedGradAccent = quantAccent
                cachedGradExpStep = expStep
                cachedGradLeft = bodyRect.left
                cachedGradTop = bodyRect.top
                cachedGradW = bodyRect.width()
                cachedGradH = bodyRect.height()
            }
            bodyPaint.shader = cachedGrad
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

        // 2. Содержимое + световые эффекты Liquid Acrylic внутри клипа капсулы
        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(bodyRect, rad, rad, Path.Direction.CW)
        canvas.clipPath(clipPath)

        // 2а. Верхний блик Liquid Acrylic (мягкий стеклянный рефлекс вдоль верхнего края)
        if (glassOn && (exp > 0.05f || tintMix > 0.12f)) {
            val sheenBottom = bodyRect.top + max(32f, bodyRect.height() * 0.38f)
            if (cachedSheenGrad == null ||
                abs(cachedSheenTop - bodyRect.top) > 2f ||
                abs(cachedSheenBottom - sheenBottom) > 3f
            ) {
                cachedSheenGrad = LinearGradient(
                    0f, bodyRect.top,
                    0f, sheenBottom,
                    intArrayOf(
                        Color.argb(30, 255, 255, 255),
                        Color.argb(9, 255, 255, 255),
                        Color.argb(0, 255, 255, 255)
                    ),
                    floatArrayOf(0f, 0.42f, 1f),
                    Shader.TileMode.CLAMP
                )
                cachedSheenTop = bodyRect.top
                cachedSheenBottom = sheenBottom
            }
            bodyPaint.shader = cachedSheenGrad
            bodyPaint.color = Color.WHITE
            bodyPaint.alpha = (chromeA * (135f + 120f * exp)).toInt().coerceIn(0, 255)
            tmpRect.set(bodyRect.left, bodyRect.top, bodyRect.right, sheenBottom)
            canvas.drawRect(tmpRect, bodyPaint)
            bodyPaint.shader = null
        }

        // 2б. ColorOS 17 Touch-Contour Glow (живой световой ореол под пальцем внутри стекла)
        if (glassOn && touchGlowAlpha > 0.01f) {
            val glowR = max(bodyRect.width() * 0.42f, 130f)
            val glowCol = if (tintMix > 0.15f) blendColor(trackAccent, Color.WHITE, 0.55f) else Color.WHITE
            if (cachedTouchGrad == null ||
                abs(cachedTouchGx - touchGlowX) > 5f ||
                abs(cachedTouchGy - touchGlowY) > 5f ||
                abs(cachedTouchGr - glowR) > 12f ||
                cachedTouchCol != glowCol
            ) {
                cachedTouchGrad = RadialGradient(
                    touchGlowX,
                    touchGlowY,
                    glowR,
                    intArrayOf(
                        Color.argb(54, Color.red(glowCol), Color.green(glowCol), Color.blue(glowCol)),
                        Color.argb(18, Color.red(glowCol), Color.green(glowCol), Color.blue(glowCol)),
                        Color.argb(0, Color.red(glowCol), Color.green(glowCol), Color.blue(glowCol))
                    ),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP
                )
                cachedTouchGx = touchGlowX
                cachedTouchGy = touchGlowY
                cachedTouchGr = glowR
                cachedTouchCol = glowCol
            }
            bodyPaint.shader = cachedTouchGrad
            bodyPaint.color = Color.WHITE
            bodyPaint.alpha = (255f * touchGlowAlpha * chromeA).toInt().coerceIn(0, 255)
            canvas.drawRect(bodyRect, bodyPaint)
            bodyPaint.shader = null
        }

        // 2в. ColorOS 17 Wave Ripple (расходящаяся световая волна при смене трека / тапе по плееру)
        if (glassOn && waveRippleActive) {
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

        val widthFade = ((curW - (cameraDia + 44f)) / 92f).coerceIn(0f, 1f)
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
        canvas.restore()

        // 3. Светящаяся стеклянная кайма Liquid Acrylic (1.25px) поверх клипа
        val rimVis = max(exp, max(tintMix * 0.85f, if (glassOn) 0.45f else 0f))
        if (rimVis > 0.05f) {
            val rimBaseA = when {
                glassOn && tintMix > 0.15f -> 64f
                glassOn -> 40f
                tintMix > 0.1f -> 46f
                else -> 24f
            }
            val rimA = (rimBaseA * rimVis * chromeA).toInt().coerceIn(0, 255)
            if (rimA > 0) {
                val rimBase = if (tintMix > 0.1f) blendColor(trackAccent, Color.WHITE, 0.48f) else Color.WHITE
                rimPaint.strokeWidth = if (glassOn) 1.35f else 1f
                rimPaint.color = Color.argb(rimA, Color.red(rimBase), Color.green(rimBase), Color.blue(rimBase))
                tmpRect.set(bodyRect.left + 0.7f, bodyRect.top + 0.7f, bodyRect.right - 0.7f, bodyRect.bottom - 0.7f)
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
        activeActions = emptyList()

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

            FluidType.RINGER -> {}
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
        if (count == 0) return
        activeActions = actions.take(count)

        val pad = 42f
        val gap = 18f
        val totalW = r.width() - pad * 2f
        val btnW = (totalW - gap * (count - 1)) / count
        val btnH = 82f

        for (i in 0 until count) {
            val act = activeActions[i]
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

    private fun drawRoundedArtwork(canvas: Canvas, ev: FluidEvent, x: Float, y: Float, size: Float, rad: Float, alpha: Int) {
        tmpRect.set(x, y, x + size, y + size)
        val bmp = ev.artwork
        val ic = ev.icon
        if (bmp != null && !bmp.isRecycled) {
            val save = canvas.save()
            artPath.reset()
            artPath.addRoundRect(tmpRect, rad, rad, Path.Direction.CW)
            canvas.clipPath(artPath)
            fillPaint.alpha = alpha
            canvas.drawBitmap(bmp, null, tmpRect, fillPaint)
            canvas.restoreToCount(save)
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
        val count = activeActions.size.coerceAtMost(actionRects.size)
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
                if (cfg.liquidGlass && !touchOnDroplet) {
                    spPressScale.target = 0.964f
                    touchDownActive = true
                    touchGlowX = x
                    touchGlowY = y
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
                spDragX.target = (dx * 0.16f).coerceIn(-48f, 48f)
                spDragY.target = if (mode == FluidMode.COMPACT) (dy * 0.30f).coerceIn(-14f, 80f) else (dy * 0.22f).coerceIn(-80f, 30f)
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
                touchOnDroplet = false
                dragging = false
                val dx = x - downX
                val dy = y - downY
                spDragX.target = 0f
                spDragY.target = 0f
                driver.wake()

                val ev = active ?: return true

                // Жесты по отдельной капле: тап = поменять местами с главным островом, свайп вверх = закрыть каплю
                if (mode == FluidMode.COMPACT && wasDropTouch) {
                    when {
                        dy < -42f -> {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            secondary?.let { onDismissEvent?.invoke(it) }
                        }
                        abs(dx) <= 56f && abs(dy) <= 48f -> {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onSwapSecondary?.invoke()
                        }
                        abs(dx) > 80f -> {
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onCycleLiveActivity?.invoke(if (dx < 0f) 1 else -1)
                        }
                    }
                    return true
                }

                val isHorizontalCycle = mode == FluidMode.COMPACT && liveCount > 1 && abs(dx) > 90f && abs(dx) > abs(dy)
                val isDismissSwipe = mode == FluidMode.COMPACT && (dy < -44f || (liveCount <= 1 && abs(dx) > 110f))
                val isCollapseSwipe = mode == FluidMode.EXPANDED && dy < -56f
                val isExpandSwipe = mode == FluidMode.COMPACT && dy > 44f

                when {
                    isHorizontalCycle -> {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onCycleLiveActivity?.invoke(if (dx < 0f) 1 else -1)
                    }
                    isDismissSwipe -> onDismissEvent?.invoke(ev)
                    isCollapseSwipe -> setExpanded(false)
                    isExpandSwipe -> {
                        if (ev.type == FluidType.RINGER) onDismissEvent?.invoke(ev)
                        else setExpanded(true)
                    }
                    abs(dx) <= 48f && abs(dy) <= 44f -> {
                        if (mode == FluidMode.EXPANDED) {
                            val hitChip = findHitChipIndex(x, y)
                            val hitAct = findHitActionIndex(x, y)
                            when {
                                hitChip in chipEvents.indices -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onSelectStacked?.invoke(chipEvents[hitChip].key)
                                }
                                hitAct in activeActions.indices -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    triggerWaveRipple(x, y, ev.accentColor)
                                    onTriggerAction?.invoke(ev, activeActions[hitAct])
                                }
                                btnPlay.contains(x, y) -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    triggerWaveRipple(btnPlay.centerX(), btnPlay.centerY(), ev.accentColor)
                                    onMediaPlayPause?.invoke()
                                }
                                btnPrev.contains(x, y) -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    triggerWaveRipple(btnPrev.centerX(), btnPrev.centerY(), ev.accentColor)
                                    onMediaPrev?.invoke()
                                }
                                btnNext.contains(x, y) -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    triggerWaveRipple(btnNext.centerX(), btnNext.centerY(), ev.accentColor)
                                    onMediaNext?.invoke()
                                }
                                ev.type == FluidType.MEDIA && ev.durationMs > 0L && sliderHit.contains(x, y) -> {
                                    val frac = ((x - sliderHit.left) / sliderHit.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    triggerWaveRipple(x, sliderHit.centerY(), ev.accentColor)
                                    onMediaSeek?.invoke((ev.durationMs * frac).toLong())
                                }
                                !btnOpen.isEmpty && btnOpen.contains(x, y) -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onOpenEvent?.invoke(ev)
                                }
                                !cardHeaderHit.isEmpty && cardHeaderHit.contains(x, y) -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onOpenEvent?.invoke(ev)
                                }
                                ev.type == FluidType.NOTIFICATION -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onOpenEvent?.invoke(ev)
                                }
                                else -> setExpanded(false)
                            }
                        } else if (mode == FluidMode.COMPACT) {
                            if (ev.type == FluidType.RINGER) onDismissEvent?.invoke(ev)
                            else setExpanded(true)
                        }
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
