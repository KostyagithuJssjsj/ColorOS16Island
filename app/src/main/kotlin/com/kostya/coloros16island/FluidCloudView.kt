package com.kostya.coloros16island

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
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

    // Аудиоспектр в реальном времени (5 полос) + оптоволоконный фейерверк со взрывами на кончиках (без аллокаций на 120 Гц)
    private class FiberRay {
        var active = false
        var age = 0f
        var life = 0.6f
        var ox = 0f
        var oy = 0f
        var dirX = 0f
        var dirY = 1f
        var perpX = 1f
        var perpY = 0f
        var reach = 120f
        var curl = 0f
        var droop = 24f
        var width = 1.4f
        var tailSpan = 0.44f
        var color = Color.WHITE
        var tipColor = Color.WHITE
        var strength = 0.7f
        var willBurst = true
        var burstDone = false
    }

    private class TipSpark {
        var active = false
        var age = 0f
        var life = 0.45f
        var x = 0f
        var y = 0f
        var prevX = 0f
        var prevY = 0f
        var vx = 0f
        var vy = 0f
        var size = 2.2f
        var color = Color.WHITE
        var coreColor = Color.WHITE
        var twinklePhase = 0f
    }

    private class TipFlash {
        var active = false
        var age = 0f
        var life = 0.24f
        var x = 0f
        var y = 0f
        var maxRadius = 24f
        var color = Color.WHITE
        var angleOffset = 0f
    }

    private val targetBands = FloatArray(5)
    private val smoothBands = FloatArray(5)
    private var targetAudioEnergy = 0f
    private var smoothAudioEnergy = 0f
    private var ambientFiberAccum = 0f
    private var hasActiveFibers = false
    private val fibers = Array(64) { FiberRay() }
    private val tipSparks = Array(180) { TipSpark() }
    private val tipFlashes = Array(28) { TipFlash() }
    private val fiberPath = Path()
    private val fiberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val hsvTmp = FloatArray(3)
    private val rng = Random()

    // Плавная окраска корпуса острова под цвет обложки играющего трека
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
        stepAudioAndFibers(dt)
        invalidate()

        if (secondary == null && spDrop.value <= 0.01f) {
            renderSecondary = null
            dropletRect.setEmpty()
            dropletHitRect.setEmpty()
        }

        if (!busy && !hasActiveFibers) {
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
        busy || liveAnim || hasActiveFibers
    }

    fun isTouchableRegionSupported(): Boolean = touchableRegionSupported

    fun recommendedWindowHeight(): Int {
        val topBase = (cfg.centerYPx - cfg.pillHeightPx / 2).coerceAtLeast(8)
        return topBase + 740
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
                if (beatImpulse > 0.14f) {
                    val count = if (fromDroplet) {
                        (3 + (beatImpulse * 3f).toInt()).coerceIn(3, 6)
                    } else {
                        (5 + (beatImpulse * 6f).toInt()).coerceIn(5, 11)
                    }
                    spawnFiberBurst(hostRect, sourceEv.accentColor, count, beatImpulse, isSpark = false, fromDroplet = fromDroplet)
                }
                if (trebleSpark > 0.14f) {
                    val count = if (fromDroplet) 2 else (2 + (trebleSpark * 2.5f).toInt()).coerceIn(2, 4)
                    spawnFiberBurst(hostRect, sourceEv.accentColor, count, trebleSpark, isSpark = true, fromDroplet = fromDroplet)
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

        // Плавный фоновый поток тончайших оптоволоконных искр между битами
        if (musicPlaying && cfg.showMusicFireworks && smoothAudioEnergy > 0.10f && spAlpha.value > 0.35f) {
            val interval = (0.095f - smoothAudioEnergy * 0.052f).coerceIn(0.036f, 0.095f)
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
                        accent = src.accentColor,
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

        // Плавная интерполяция окраски острова под обложку трека (без резких скачков при смене песни)
        val tintEv = active ?: renderEvent
        val wantTint = (tintEv != null && tintEv.type == FluidType.MEDIA)
        val tintK = 1f - exp(-dt * 9.5f)
        val tgtMix = if (wantTint) 1f else 0f
        curTintMix += (tgtMix - curTintMix) * tintK
        if (wantTint && tintEv != null) {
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

        // Обновление всех активных лучей + взрыв огоньков на кончике при достижении пика полёта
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
                spawnTipExplosion(hx, hy, ray.dirX, ray.dirY, ray.color, ray.strength)
            }
            if (ray.age >= ray.life) {
                ray.active = false
            } else {
                anyAlive = true
            }
        }

        // Обновление взорвавшихся искр-огоньков (реалистичное торможение в воздухе + лёгкая гравитация)
        val drag = exp(-dt * 4.3f)
        for (sp in tipSparks) {
            if (!sp.active) continue
            sp.age += dt
            if (sp.age >= sp.life) {
                sp.active = false
                continue
            }
            sp.prevX = sp.x
            sp.prevY = sp.y
            sp.vx *= drag
            sp.vy = sp.vy * drag + 145f * dt
            sp.x += sp.vx * dt
            sp.y += sp.vy * dt
            anyAlive = true
        }

        // Обновление вспышек-звёздочек в точке разрыва кончика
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
        baseColor: Int,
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
        fl.life = 0.20f + rng.nextFloat() * 0.10f
        fl.x = x
        fl.y = y
        fl.maxRadius = (18f + rng.nextFloat() * 14f) * (0.75f + 0.45f * strength)
        fl.color = baseColor
        fl.angleOffset = rng.nextFloat() * (PI.toFloat() * 0.5f)

        // 2. Радиальный салют из 7–12 мелких искрящихся огоньков вокруг кончика
        val sparkCount = (7 + (strength * 5f).toInt()).coerceIn(7, 12)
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
            val ang = baseOffset + i * angleStep + (rng.nextDouble() - 0.5) * angleStep * 0.55
            val speed = (95f + rng.nextFloat() * 155f) * (0.72f + 0.48f * strength)
            val c = if (rng.nextFloat() < 0.35f) pickOpticalColor(baseColor, isSpark = true) else baseColor
            sp.active = true
            sp.age = 0f
            sp.life = 0.30f + rng.nextFloat() * 0.26f
            sp.x = x
            sp.y = y
            sp.prevX = x
            sp.prevY = y
            sp.vx = cos(ang).toFloat() * speed + dirX * 26f
            sp.vy = sin(ang).toFloat() * speed + dirY * 26f
            sp.size = 1.6f + rng.nextFloat() * 1.6f
            sp.color = c
            sp.coreColor = blendColor(c, Color.WHITE, 0.78f)
            sp.twinklePhase = rng.nextFloat() * 6.28f
        }
    }

    private fun pickOpticalColor(accent: Int, isSpark: Boolean): Int {
        Color.colorToHSV(accent, hsvTmp)
        val hueShift = when (rng.nextInt(4)) {
            0 -> 0f
            1 -> 28f + rng.nextFloat() * 14f
            2 -> -(24f + rng.nextFloat() * 14f)
            else -> if (isSpark) 48f else 12f
        }
        hsvTmp[0] = (hsvTmp[0] + hueShift + 360f) % 360f
        hsvTmp[1] = if (isSpark) (hsvTmp[1] * 0.55f).coerceIn(0.25f, 0.72f) else hsvTmp[1].coerceIn(0.62f, 0.96f)
        hsvTmp[2] = 1f
        return Color.HSVToColor(hsvTmp)
    }

    private fun spawnFiberBurst(
        rect: RectF,
        accent: Int,
        count: Int,
        strength: Float,
        isSpark: Boolean,
        fromDroplet: Boolean
    ) {
        // Равномерный веер вокруг левого края, низа и правого края острова (от -12° до 192°)
        val startDeg = -12f
        val endDeg = 192f
        val step = (endDeg - startDeg) / max(1, count)
        for (i in 0 until count) {
            val baseAngle = startDeg + step * (i + 0.5f)
            val jitter = (rng.nextFloat() - 0.5f) * step * 0.72f
            spawnSingleFiber(rect, accent, strength, isSpark, fromDroplet, baseAngle + jitter)
        }
    }

    private fun spawnSingleFiber(
        rect: RectF,
        accent: Int,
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

        // Точка вылета строго на границе острова/капли (внутри на 3px, чтобы вылетать из-под AMOLED-тела)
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
                    // Распределяем по всему нижнему контуру капсулы в соответствии с углом
                    val u = ((138f - angleDeg) / 96f).coerceIn(0f, 1f)
                    ox = (rect.centerX() - flatHalf) + u * (flatHalf * 2f)
                    oy = rect.bottom - 3f
                }
            }
        }

        val scale = when {
            fromDroplet -> 0.52f
            mode == FluidMode.EXPANDED -> 1.12f
            else -> 0.95f
        }
        val baseReach = if (isSpark) {
            (46f + rng.nextFloat() * 56f) * (0.7f + 0.55f * strength)
        } else {
            (86f + rng.nextFloat() * 98f) * (0.72f + 0.58f * strength)
        }

        val col = pickOpticalColor(accent, isSpark)
        ray.active = true
        ray.age = 0f
        ray.life = if (isSpark) (0.30f + rng.nextFloat() * 0.20f) else (0.46f + rng.nextFloat() * 0.30f)
        ray.ox = ox
        ray.oy = oy
        ray.dirX = dx
        ray.dirY = dy
        ray.perpX = -dy
        ray.perpY = dx
        ray.reach = baseReach * scale
        ray.curl = (rng.nextFloat() - 0.5f) * (if (isSpark) 24f else 50f) * scale
        ray.droop = (14f + rng.nextFloat() * 28f) * scale
        ray.width = if (isSpark) (0.95f + rng.nextFloat() * 0.42f) else (1.10f + rng.nextFloat() * 0.68f)
        ray.tailSpan = if (isSpark) (0.34f + rng.nextFloat() * 0.16f) else (0.40f + rng.nextFloat() * 0.20f)
        ray.color = col
        ray.tipColor = blendColor(col, Color.WHITE, 0.78f)
        ray.strength = strength.coerceIn(0.3f, 1f)
        ray.willBurst = !isSpark || rng.nextFloat() < 0.55f
        ray.burstDone = false
        hasActiveFibers = true
    }

    private fun drawFiberFireworks(canvas: Canvas, masterAlpha: Float) {
        if (!hasActiveFibers || masterAlpha <= 0.01f) return

        // 1. Тонкие оптоволоконные нити
        for (ray in fibers) {
            if (!ray.active) continue
            val u = (ray.age / ray.life).coerceIn(0f, 1f)

            val fadeIn = (u / 0.10f).coerceIn(0f, 1f)
            val fadeOut = if (u > 0.56f) {
                val f = (1f - (u - 0.56f) / 0.44f).coerceIn(0f, 1f)
                f * f
            } else 1f
            val env = fadeIn * fadeOut * masterAlpha
            if (env <= 0.01f) continue

            val uTail = (u - ray.tailSpan).coerceAtLeast(0f)
            val invH = 1f - u
            val sHead = 1f - invH * invH * invH
            val invT = 1f - uTail
            val sTail = 1f - invT * invT * invT
            val sMid = (sTail + sHead) * 0.5f

            val tailX = ray.ox + ray.dirX * ray.reach * sTail + ray.perpX * ray.curl * sTail * sTail
            val tailY = ray.oy + ray.dirY * ray.reach * sTail + (ray.perpY * ray.curl + ray.droop) * sTail * sTail

            val midX = ray.ox + ray.dirX * ray.reach * sMid + ray.perpX * ray.curl * sMid * sMid
            val midY = ray.oy + ray.dirY * ray.reach * sMid + (ray.perpY * ray.curl + ray.droop) * sMid * sMid

            val headX = ray.ox + ray.dirX * ray.reach * sHead + ray.perpX * ray.curl * sHead * sHead
            val headY = ray.oy + ray.dirY * ray.reach * sHead + (ray.perpY * ray.curl + ray.droop) * sHead * sHead

            val ctrlX = 2f * midX - 0.5f * (tailX + headX)
            val ctrlY = 2f * midY - 0.5f * (tailY + headY)

            fiberPath.reset()
            fiberPath.moveTo(tailX, tailY)
            fiberPath.quadTo(ctrlX, ctrlY, headX, headY)

            // Мягкий оптический ореол вокруг тонкой нити
            fiberPaint.color = ray.color
            fiberPaint.alpha = (env * 56f).toInt().coerceIn(0, 255)
            fiberPaint.strokeWidth = ray.width * 3.0f
            canvas.drawPath(fiberPath, fiberPaint)

            // Тончайшее светящееся ядро оптоволокна
            fiberPaint.color = blendColor(ray.color, Color.WHITE, 0.50f)
            fiberPaint.alpha = (env * 235f).toInt().coerceIn(0, 255)
            fiberPaint.strokeWidth = ray.width
            canvas.drawPath(fiberPath, fiberPaint)

            // Светящаяся точка на кончике до разрыва
            if (!ray.burstDone) {
                fillPaint.color = ray.color
                fillPaint.alpha = (env * 105f).toInt().coerceIn(0, 255)
                canvas.drawCircle(headX, headY, ray.width * 2.5f, fillPaint)

                fillPaint.color = ray.tipColor
                fillPaint.alpha = (env * 255f).toInt().coerceIn(0, 255)
                canvas.drawCircle(headX, headY, ray.width * 1.05f, fillPaint)
            }
        }

        // 2. Вспышки-звёздочки в момент взрыва кончика
        for (fl in tipFlashes) {
            if (!fl.active) continue
            val u = (fl.age / fl.life).coerceIn(0f, 1f)
            val inv = 1f - u
            val env = inv * inv * masterAlpha
            if (env <= 0.01f) continue

            val rad = fl.maxRadius * (0.25f + 0.75f * (1f - inv * inv))
            // Мягкий световой ореол вспышки
            fillPaint.color = fl.color
            fillPaint.alpha = (env * 95f).toInt().coerceIn(0, 255)
            canvas.drawCircle(fl.x, fl.y, rad * 0.65f, fillPaint)

            // 4-лучевая искра-звёздочка
            val arm = rad * (0.55f + 0.45f * inv)
            fiberPaint.color = blendColor(fl.color, Color.WHITE, 0.75f)
            fiberPaint.alpha = (env * 235f).toInt().coerceIn(0, 255)
            fiberPaint.strokeWidth = 1.5f
            for (k in 0 until 2) {
                val a = fl.angleOffset + k * (PI.toFloat() * 0.5f)
                val cx = cos(a.toDouble()).toFloat() * arm
                val cy = sin(a.toDouble()).toFloat() * arm
                canvas.drawLine(fl.x - cx, fl.y - cy, fl.x + cx, fl.y + cy, fiberPaint)
            }

            // Яркое белое ядро вспышки
            fillPaint.color = Color.WHITE
            fillPaint.alpha = (env * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(fl.x, fl.y, 2.4f + 2.2f * inv, fillPaint)
        }

        // 3. Разлетающиеся мерцающие огоньки-искорки от каждого взрыва
        for (sp in tipSparks) {
            if (!sp.active) continue
            val u = (sp.age / sp.life).coerceIn(0f, 1f)
            val inv = 1f - u
            val twinkle = 0.62f + 0.38f * sin((sp.age * 42f + sp.twinklePhase).toDouble()).toFloat()
            val env = inv * inv * twinkle * masterAlpha
            if (env <= 0.01f) continue

            // Короткий светящийся шлейф огонька по вектору полёта
            val tailX = sp.x - sp.vx * 0.028f
            val tailY = sp.y - sp.vy * 0.028f
            fiberPaint.color = sp.color
            fiberPaint.alpha = (env * 165f).toInt().coerceIn(0, 255)
            fiberPaint.strokeWidth = sp.size * 0.72f
            canvas.drawLine(tailX, tailY, sp.x, sp.y, fiberPaint)

            // Ореол огонька
            fillPaint.color = sp.color
            fillPaint.alpha = (env * 115f).toInt().coerceIn(0, 255)
            canvas.drawCircle(sp.x, sp.y, sp.size * 1.85f, fillPaint)

            // Яркая раскалённая точка-огонёк
            fillPaint.color = sp.coreColor
            fillPaint.alpha = (env * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(sp.x, sp.y, sp.size * 0.78f, fillPaint)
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
            updateTouchableRegion(forceLayout = false)
            if (mode != FluidMode.HIDDEN || renderEvent != null) {
                invalidate()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        cachedGrad = null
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
            pressedCtrl = 0
            pressedActionIdx = -1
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
    }

    fun updateInPlace(event: FluidEvent) {
        active = event
        renderEvent = event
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
                FluidType.PROGRESS -> 348f
                FluidType.TIMER -> 352f
                FluidType.RINGER -> 356f
                FluidType.CALL -> 384f
                FluidType.CHARGING -> 388f
                FluidType.NAVIGATION -> 410f
                FluidType.BLUETOOTH -> 400f
                FluidType.NOTIFICATION -> if (hasDrop) 420f else 490f
                null -> cameraDia
            }
        } else {
            when (ev?.type) {
                FluidType.MEDIA -> 296f
                FluidType.TORCH -> 296f
                FluidType.RECORDING -> 304f
                FluidType.PROGRESS -> 316f
                FluidType.TIMER -> 318f
                FluidType.RINGER -> 324f
                FluidType.CALL -> 328f
                FluidType.CHARGING -> 340f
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
        FluidType.MEDIA -> 460f
        FluidType.CALL -> 368f
        FluidType.TIMER -> 344f
        FluidType.RECORDING -> 336f
        FluidType.NAVIGATION -> 352f
        FluidType.PROGRESS -> 318f
        FluidType.NOTIFICATION -> 364f
        FluidType.CHARGING -> 288f
        FluidType.TORCH -> 292f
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

        // 0. Оптоволоконный фейерверк (рисуется позади AMOLED-корпуса, чтобы тонкие лучи вылетали прямо из края)
        drawFiberFireworks(canvas, chromeA)

        // 1. Жидкая отделяемая капля + плоский корпус (для музыки плавно красится под цвет обложки трека!)
        val dropP = spDrop.value.coerceIn(0f, 1.18f)
        val secEv = secondary ?: renderSecondary
        val dropVis = (1f - exp * 2.2f).coerceIn(0f, 1f)
        val drawDroplet = (secEv != null && dropP > 0.01f && dropVis > 0.01f)

        val tintMix = curTintMix.coerceIn(0f, 1f)
        val trackAccent = Color.rgb(
            curTintR.toInt().coerceIn(0, 255),
            curTintG.toInt().coerceIn(0, 255),
            curTintB.toInt().coerceIn(0, 255)
        )
        if (tintMix > 0.02f) {
            val expStep = (exp * 24f).toInt()
            val quantAccent = (Color.red(trackAccent) / 6 shl 16) or
                (Color.green(trackAccent) / 6 shl 8) or
                (Color.blue(trackAccent) / 6) or
                ((tintMix * 20f).toInt() shl 24)
            val needGrad = cachedGrad == null ||
                cachedGradAccent != quantAccent ||
                cachedGradExpStep != expStep ||
                abs(cachedGradLeft - bodyRect.left) > 1.5f ||
                abs(cachedGradTop - bodyRect.top) > 1.5f ||
                abs(cachedGradW - bodyRect.width()) > 2f ||
                abs(cachedGradH - bodyRect.height()) > 2f
            if (needGrad) {
                val cStart = blendColor(ColorOSAssets.COLOR_BG_AMOLED, trackAccent, (0.34f + 0.14f * exp) * tintMix)
                val cMid = blendColor(ColorOSAssets.COLOR_BG_AMOLED, trackAccent, (0.20f + 0.06f * exp) * tintMix)
                val cEnd = blendColor(ColorOSAssets.COLOR_BG_AMOLED, trackAccent, (0.11f + 0.03f * exp) * tintMix)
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
        bodyPaint.alpha = (255f * bodyA).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(bodyRect, rad, rad, bodyPaint)
        bodyPaint.shader = null

        if (drawDroplet && secEv != null) {
            drawLiquidDroplet(canvas, bodyRect, curH, dropP, bodyA * dropVis, a * dropVis, secEv)
        } else {
            dropletRect.setEmpty()
            dropletHitRect.setEmpty()
        }

        // 2. Тонкий плоский 1px контур (на музыкальном острове — мягкий цвет трека, на остальных карточках — едва заметный белый)
        val rimVis = max(exp, tintMix * 0.85f)
        if (rimVis > 0.05f) {
            val rimA = ((if (tintMix > 0.1f) 46f else 24f) * rimVis * chromeA).toInt().coerceIn(0, 255)
            if (rimA > 0) {
                val rimBase = if (tintMix > 0.1f) blendColor(trackAccent, Color.WHITE, 0.35f) else Color.WHITE
                rimPaint.color = Color.argb(rimA, Color.red(rimBase), Color.green(rimBase), Color.blue(rimBase))
                tmpRect.set(bodyRect.left + 0.5f, bodyRect.top + 0.5f, bodyRect.right - 0.5f, bodyRect.bottom - 0.5f)
                canvas.drawRoundRect(tmpRect, rad, rad, rimPaint)
            }
        }

        // 3. Содержимое основной капсулы / раскрытой карточки
        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(bodyRect, rad, rad, Path.Direction.CW)
        canvas.clipPath(clipPath)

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

                fillPaint.color = Color.argb(((0x26 / 255f) * alpha).toInt(), 255, 255, 255)
                tmpRect.set(sliderL, sliderY, sliderR, sliderY + 10f)
                canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)

                val sliderTint = blendColor(ev.accentColor, Color.WHITE, 0.38f)
                fillPaint.color = Color.argb(alpha, Color.red(sliderTint), Color.green(sliderTint), Color.blue(sliderTint))
                val progW = (sliderR - sliderL) * progress
                if (progW > 1f) {
                    tmpRect.set(sliderL, sliderY, sliderL + max(10f, progW), sliderY + 10f)
                    canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)
                }

                if (ev.durationMs > 0L) {
                    subPaint.textSize = 24f
                    subPaint.alpha = ((0x8A / 255f) * alpha).toInt()
                    canvas.drawText(formatClock(ev.positionMs), sliderL, sliderY + 38f, subPaint)
                    subPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText(formatClock(ev.durationMs), sliderR, sliderY + 38f, subPaint)
                    subPaint.textAlign = Paint.Align.LEFT
                }

                val ctrlY = sliderY + 90f
                val cx = r.centerX()
                val hitR = 54f
                btnPrev.set(cx - 178f - hitR, ctrlY - hitR, cx - 178f + hitR, ctrlY + hitR)
                btnPlay.set(cx - hitR, ctrlY - hitR, cx + hitR, ctrlY + hitR)
                btnNext.set(cx + 178f - hitR, ctrlY - hitR, cx + 178f + hitR, ctrlY + hitR)

                if (pressedCtrl in 1..3) {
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

            FluidType.RINGER -> {}
        }

        // Нижний индикатор свайпа вверх (ColorOS 16 grabber)
        fillPaint.color = Color.argb((64 * alpha / 255f).toInt(), 255, 255, 255)
        tmpRect.set(r.centerX() - 32f, r.bottom - 20f, r.centerX() + 32f, r.bottom - 13f)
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
                                    onTriggerAction?.invoke(ev, activeActions[hitAct])
                                }
                                btnPlay.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaPlayPause?.invoke() }
                                btnPrev.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaPrev?.invoke() }
                                btnNext.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaNext?.invoke() }
                                ev.type == FluidType.MEDIA && ev.durationMs > 0L && sliderHit.contains(x, y) -> {
                                    val frac = ((x - sliderHit.left) / sliderHit.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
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
