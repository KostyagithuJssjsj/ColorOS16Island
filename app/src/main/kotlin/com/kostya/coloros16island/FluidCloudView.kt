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
import kotlin.math.abs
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
    var onMediaPlayPause: (() -> Unit)? = null
    var onMediaPrev: (() -> Unit)? = null
    var onMediaNext: (() -> Unit)? = null
    var onMediaSeek: ((Long) -> Unit)? = null
    var onOpenEvent: ((FluidEvent) -> Unit)? = null
    var onDismissEvent: ((FluidEvent) -> Unit)? = null

    private val screenW: Int
        get() = resources.displayMetrics.widthPixels

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        .toFloat().coerceAtLeast(24f)

    private val cameraDia = 48f
    private val cameraHalfClear = 34f // Гарантированный зазор от центра камеры до любого текста

    private var cfg = FluidConfig.current
    private var mode = FluidMode.HIDDEN
    private var active: FluidEvent? = null
    // Храним последнее событие на время анимации скрытия, чтобы остров плавно втягивался в камеру
    private var renderEvent: FluidEvent? = null
    private var hidingFromExpanded = false

    // Динамический регион касаний (без ресайза окна и без рывков влево)
    private var touchableRegionSupported = canUseInternalInsets
    private var insetsListenerProxy: Any? = null
    private var insetsListenerClass: Class<*>? = null
    private val touchableRect = Rect()
    private val nextTouchRect = Rect()
    private val winLoc = IntArray(2)

    // Пружины 120 Гц
    private val spW = SpringFloat(cameraDia, 340f, 0.80f)
    private val spH = SpringFloat(cameraDia, 340f, 0.80f)
    private val spTop = SpringFloat(cfg.centerYPx - cameraDia / 2f, 380f, 0.86f)
    private val spRad = SpringFloat(cameraDia / 2f, 340f, 0.82f)
    private val spAlpha = SpringFloat(0f, 440f, 0.94f, epsilon = 0.005f)
    private val spExp = SpringFloat(0f, 320f, 0.84f, epsilon = 0.004f)
    private val spDragX = SpringFloat(0f, 460f, 0.82f)
    private val spDragY = SpringFloat(0f, 460f, 0.80f)

    private var animTime = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var moved = false
    private var shrinkOnSettle = false
    private var pressedCtrl = 0 // 1=prev, 2=play, 3=next

    private val bodyRect = RectF()
    private val compactHitRect = RectF()
    private val tmpRect = RectF()
    private val clipPath = Path()
    private val artPath = Path()

    // Hit-зоны в раскрытой карточке
    private val btnPrev = RectF()
    private val btnPlay = RectF()
    private val btnNext = RectF()
    private val btnOpen = RectF()
    private val sliderHit = RectF()
    private val mediaHeaderHit = RectF()

    // Кэши отрисовки (без аллокаций на каждый кадр 120 Гц)
    private var cachedGradAccent = 0
    private var cachedGradExpStep = -1
    private var cachedGradLeft = 0f
    private var cachedGradTop = 0f
    private var cachedGradW = 0f
    private var cachedGradH = 0f
    private var cachedGrad: LinearGradient? = null

    private var cachedNotifText: String? = null
    private var cachedNotifMaxW = -1
    private var cachedNotifLayout: StaticLayout? = null

    // Кисти
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(115, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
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
        invalidate()

        if (!busy) {
            if (mode == FluidMode.HIDDEN) {
                renderEvent = null
                hidingFromExpanded = false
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
        val liveAnim = mode != FluidMode.HIDDEN && ev != null &&
            (ev.type == FluidType.MEDIA && ev.isPlaying)
        busy || liveAnim
    }

    fun isTouchableRegionSupported(): Boolean = touchableRegionSupported

    fun recommendedWindowHeight(): Int {
        val topBase = (cfg.centerYPx - cfg.pillHeightPx / 2).coerceAtLeast(8)
        return topBase + 540
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        touchableRegionSupported = installTouchableInsetsListener()
        updateTouchableRegion(forceLayout = true)
        syncWindowBounds()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        driver.stop()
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
        cachedNotifLayout = null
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
                nextTouchRect.set(
                    (centerX - w / 2f - 24f).toInt().coerceAtLeast(0),
                    (topBase - 14f).toInt().coerceAtLeast(0),
                    (centerX + w / 2f + 24f).toInt().coerceAtMost(screenW),
                    (topBase + compactH + 30f).toInt()
                )
            }
            FluidMode.EXPANDED -> {
                val w = screenW - 56f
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
        refreshFonts()
        cachedGrad = null
        cachedNotifLayout = null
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
            if (prevMode == FluidMode.HIDDEN && renderEvent == null && spAlpha.value <= 0.01f) {
                active = null
                if (visibility != View.INVISIBLE) visibility = View.INVISIBLE
                return
            }
            hidingFromExpanded = (prevMode == FluidMode.EXPANDED || spExp.value > 0.35f)
            active = null
            // renderEvent НЕ очищаем сразу — держим до завершения плавного схлопывания в камеру
            mode = FluidMode.HIDDEN
            dragging = false
            moved = false
            pressedCtrl = 0
            bodyRect.setEmpty()
            compactHitRect.setEmpty()
            shrinkOnSettle = !touchableRegionSupported
            updateTouchableRegion()
            // Сразу снимаем touchable без ресайза окна, чтобы касания мгновенно проходили вниз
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
            // Стартуем ровно из центра выреза камеры без рывков
            spW.snapTo(cameraDia)
            spH.snapTo(cameraDia)
            spTop.snapTo(cfg.centerYPx - cameraDia / 2f)
            spRad.snapTo(cameraDia / 2f)
            spAlpha.snapTo(0f)
            spExp.snapTo(0f)
            spDragX.snapTo(0f)
            spDragY.snapTo(0f)
        }

        active = event
        renderEvent = event
        hidingFromExpanded = false
        mode = nextMode
        shrinkOnSettle = false
        if (visibility != View.VISIBLE) {
            visibility = View.VISIBLE
        }
        updateTouchableRegion()
        syncWindowBounds()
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

    private fun compactWidthFor(ev: FluidEvent?): Float = when (ev?.type) {
        FluidType.MEDIA -> 360f
        FluidType.CHARGING -> 456f
        FluidType.RINGER -> 426f
        FluidType.NOTIFICATION -> 600f
        null -> cameraDia
    }.coerceAtMost(screenW - 72f)

    private fun expandedHeightFor(ev: FluidEvent?): Float = when (ev?.type) {
        FluidType.MEDIA -> 460f
        FluidType.NOTIFICATION -> 364f
        FluidType.CHARGING -> 288f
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
            FluidMode.HIDDEN -> {
                onRequestWindowBounds?.invoke(2, 2, false, false)
            }
            FluidMode.COMPACT -> {
                val w = (compactWidthFor(active) + 64f).toInt().coerceAtMost(screenW)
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
                // Критически затухающие пружины: остров быстро и бархатно втягивается в камеру без отскока
                spW.configure(460f, 0.98f)
                spH.configure(460f, 0.98f)
                spTop.configure(460f, 0.98f)
                spRad.configure(460f, 0.98f)
                spExp.configure(500f, 0.98f)
                spAlpha.configure(340f, 1.0f)
                spDragX.configure(520f, 0.95f)
                spDragY.configure(520f, 0.95f)

                spW.target = cameraDia
                spH.target = cameraDia
                spTop.target = cfg.centerYPx - cameraDia / 2f
                spRad.target = cameraDia / 2f
                spAlpha.target = 0f
                spExp.target = 0f
                spDragX.target = 0f
                spDragY.target = 0f
            }
            FluidMode.COMPACT -> {
                if (previousMode == FluidMode.EXPANDED) {
                    // Чёткое сворачивание из карточки в капсулу
                    spW.configure(390f, 0.87f)
                    spH.configure(390f, 0.87f)
                    spTop.configure(400f, 0.90f)
                    spRad.configure(390f, 0.88f)
                    spExp.configure(430f, 0.92f)
                } else {
                    // Упругий выезд капсулы из камеры (фирменная физика ColorOS 16)
                    spW.configure(340f, 0.80f)
                    spH.configure(340f, 0.80f)
                    spTop.configure(380f, 0.86f)
                    spRad.configure(340f, 0.82f)
                    spExp.configure(360f, 0.86f)
                }
                spAlpha.configure(480f, 0.95f)
                spDragX.configure(460f, 0.80f)
                spDragY.configure(460f, 0.78f)

                spW.target = compactWidthFor(active)
                spH.target = compactH
                spTop.target = compactTop
                spRad.target = compactH / 2f
                spAlpha.target = 1f
                spExp.target = 0f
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

                spW.target = (screenW - 56f)
                spH.target = expandedHeightFor(active)
                spTop.target = compactTop
                spRad.target = 78f
                spAlpha.target = 1f
                spExp.target = 1f
            }
        }
        driver.wake()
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

        // AMOLED-растворение: при скрытии капсула остаётся глубоко-чёрной до самого выреза камеры,
        // затем мягко (C1 smoothstep) сливается с чёрным глазком камеры без серого «призрака»
        val bodyA = if (mode == FluidMode.HIDDEN) {
            val t = (sizeDelta / 28f).coerceIn(0f, 1f)
            t * t * (3f - 2f * t)
        } else {
            (a * 1.6f).coerceIn(0f, 1f)
        }
        if (bodyA <= 0.005f) return

        val chromeA = min(bodyA, a)

        // Точный центр экрана (и камеры tapas) — даже при fallback-режиме остров не сдвинется влево
        val cx = if (touchableRegionSupported) {
            width / 2f + spDragX.value
        } else {
            getLocationOnScreen(winLoc)
            (screenW / 2f - winLoc[0]) + spDragX.value
        }

        val top = spTop.value
        val rad = spRad.value.coerceAtMost(min(curW, curH) / 2f)
        val exp = spExp.value.coerceIn(0f, 1f)

        bodyRect.set(cx - curW / 2f, top, cx + curW / 2f, top + curH)
        if (mode != FluidMode.HIDDEN) {
            compactHitRect.set(
                bodyRect.left - 18f,
                (bodyRect.top - 12f).coerceAtLeast(0f),
                bodyRect.right + 18f,
                bodyRect.bottom + 28f
            )
        }

        // 1. Мягкая тень
        shadowPaint.alpha = (chromeA * (38f + 92f * exp)).toInt().coerceIn(0, 255)
        tmpRect.set(bodyRect.left + 4f, bodyRect.top + 8f, bodyRect.right - 4f, bodyRect.bottom + 14f)
        canvas.drawRoundRect(tmpRect, rad, rad, shadowPaint)

        // 2. Корпус AMOLED-чёрный + кэшированный градиент в раскрытом плеере
        if (ev.type == FluidType.MEDIA && exp > 0.08f) {
            val expStep = (exp * 20f).toInt()
            val bw = bodyRect.width()
            val bh = bodyRect.height()
            if (cachedGrad == null || cachedGradAccent != ev.accentColor ||
                cachedGradExpStep != expStep ||
                abs(cachedGradLeft - bodyRect.left) > 2f || abs(cachedGradTop - bodyRect.top) > 2f ||
                abs(cachedGradW - bw) > 2f || abs(cachedGradH - bh) > 2f
            ) {
                val tint = ColorOSAssets.darkTintFromAccent(ev.accentColor)
                cachedGrad = LinearGradient(
                    bodyRect.left, bodyRect.top, bodyRect.right, bodyRect.bottom,
                    blendColor(Color.BLACK, tint, exp * 0.92f),
                    blendColor(Color.BLACK, Color.rgb(12, 14, 18), exp),
                    Shader.TileMode.CLAMP
                )
                cachedGradAccent = ev.accentColor
                cachedGradExpStep = expStep
                cachedGradLeft = bodyRect.left
                cachedGradTop = bodyRect.top
                cachedGradW = bw
                cachedGradH = bh
            }
            bodyPaint.shader = cachedGrad
        } else {
            bodyPaint.shader = null
            bodyPaint.color = ColorOSAssets.COLOR_BG_AMOLED
        }
        bodyPaint.alpha = (255f * bodyA).toInt().coerceIn(0, 255)
        canvas.drawRoundRect(bodyRect, rad, rad, bodyPaint)
        bodyPaint.shader = null

        // 3. Тончайшая стеклянная грань ColorOS 16
        rimPaint.color = if (ev.type == FluidType.CHARGING) {
            Color.argb((76f * chromeA).toInt().coerceIn(0, 255), 44, 229, 116)
        } else {
            Color.argb(((34f + 22f * exp) * chromeA).toInt().coerceIn(0, 255), 255, 255, 255)
        }
        tmpRect.set(bodyRect.left + 1f, bodyRect.top + 1f, bodyRect.right - 1f, bodyRect.bottom - 1f)
        canvas.drawRoundRect(tmpRect, rad, rad, rimPaint)

        // 4. Содержимое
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
                drawCompact(canvas, bodyRect, ev, compactA)
                canvas.restore()
            } else {
                drawCompact(canvas, bodyRect, ev, compactA)
            }
        }
        if (expandA > 4) drawExpanded(canvas, bodyRect, ev, expandA)
        canvas.restore()
    }

    private fun drawCompact(canvas: Canvas, r: RectF, ev: FluidEvent, alpha: Int) {
        val cy = r.centerY()
        val pad = 16f
        val iconSz = (r.height() - 24f).coerceIn(36f, 48f)
        val leftX = r.left + pad
        val iconTop = cy - iconSz / 2f
        val leftZoneEnd = r.centerX() - cameraHalfClear
        val rightZoneStart = r.centerX() + cameraHalfClear
        val rightZoneEnd = r.right - pad - 4f

        when (ev.type) {
            FluidType.MEDIA -> {
                drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, iconSz * 0.28f, alpha)
                drawVoiceprint(canvas, r.right - pad - 44f, cy, 40f, iconSz * 0.62f, ev.accentColor, alpha, ev.isPlaying)
            }

            FluidType.CHARGING -> {
                drawBoltIcon(canvas, leftX + 16f, cy, iconSz * 0.38f, ColorOSAssets.COLOR_SUPERVOOC, alpha)
                chargePaint.color = ColorOSAssets.COLOR_SUPERVOOC
                chargePaint.alpha = alpha
                chargePaint.textSize = 29f
                chargePaint.textAlign = Paint.Align.LEFT
                val pctAvail = (leftZoneEnd - (leftX + 38f)).coerceAtLeast(0f)
                if (pctAvail > 16f) {
                    val pctTxt = TextUtils.ellipsize("${ev.batteryPct}%", chargePaint, pctAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(pctTxt, 0, pctTxt.length, leftX + 38f, cy + 10f, chargePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = Color.WHITE
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 26f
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
                    titlePaint.textSize = 26f
                    titlePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(ev.title, titlePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, titlePaint)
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

    private fun drawExpanded(canvas: Canvas, r: RectF, ev: FluidEvent, alpha: Int) {
        val pad = 42f
        val topY = r.top + 86f

        btnPrev.setEmpty()
        btnPlay.setEmpty()
        btnNext.setEmpty()
        btnOpen.setEmpty()
        sliderHit.setEmpty()
        mediaHeaderHit.setEmpty()

        when (ev.type) {
            FluidType.MEDIA -> {
                val artSz = 148f
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, artSz, 36f, alpha)
                mediaHeaderHit.set(r.left + pad, topY, r.right - pad, topY + artSz)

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

                fillPaint.color = Color.argb(alpha, 255, 255, 255)
                val progW = (sliderR - sliderL) * progress
                if (progW > 1f) {
                    tmpRect.set(sliderL, sliderY, sliderL + max(10f, progW), sliderY + 10f)
                    canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)
                }

                if (ev.durationMs > 0L) {
                    subPaint.textSize = 24f
                    subPaint.alpha = ((0x8A / 255f) * alpha).toInt()
                    canvas.drawText(formatTime(ev.positionMs), sliderL, sliderY + 38f, subPaint)
                    subPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText(formatTime(ev.durationMs), sliderR, sliderY + 38f, subPaint)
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

            FluidType.NOTIFICATION -> {
                val avSz = 104f
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, avSz / 2f, alpha)

                val tx = r.left + pad + avSz + 28f
                val maxW = (r.right - pad - tx).toInt().coerceAtLeast(80)

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 37f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW.toFloat(), TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 38f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.85f).toInt(), 255, 255, 255)
                subPaint.textSize = 30f
                val layout = if (cachedNotifLayout != null && cachedNotifText == ev.subtitle && cachedNotifMaxW == maxW) {
                    cachedNotifLayout!!
                } else {
                    StaticLayout.Builder.obtain(ev.subtitle, 0, ev.subtitle.length, subPaint, maxW)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setMaxLines(2)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .build()
                        .also {
                            cachedNotifText = ev.subtitle
                            cachedNotifMaxW = maxW
                            cachedNotifLayout = it
                        }
                }
                canvas.save()
                canvas.translate(tx, topY + 50f)
                layout.draw(canvas)
                canvas.restore()

                val btnTop = topY + avSz + 38f
                btnOpen.set(r.left + pad, btnTop, r.right - pad, btnTop + 84f)
                fillPaint.color = Color.argb((36 * alpha / 255f).toInt(), 255, 255, 255)
                canvas.drawRoundRect(btnOpen, 42f, 42f, fillPaint)

                titlePaint.textSize = 30f
                titlePaint.textAlign = Paint.Align.CENTER
                canvas.drawText("Открыть", btnOpen.centerX(), btnOpen.centerY() + 10f, titlePaint)
                titlePaint.textAlign = Paint.Align.LEFT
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

    private fun drawVoiceprint(canvas: Canvas, x: Float, cy: Float, w: Float, maxH: Float, color: Int, alpha: Int, playing: Boolean) {
        val bars = 4
        val barW = w / (bars * 2f - 1f)
        fillPaint.color = color
        fillPaint.alpha = alpha
        for (i in 0 until bars) {
            val phase = animTime * 7.8f + i * 1.45f
            val f = if (playing) (0.26f + 0.74f * (0.5f + 0.5f * sin(phase.toDouble()).toFloat())) else 0.24f
            val h = max(barW, maxH * f)
            val bx = x + i * barW * 2f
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

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return "%d:%02d".format(sec / 60L, sec % 60L)
    }

    private fun blendColor(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val r = (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt()
        val g = (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt()
        val bl = (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt()
        return Color.rgb(r, g, bl)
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
                if (mode == FluidMode.COMPACT && !compactHitRect.isEmpty && !compactHitRect.contains(x, y)) {
                    return false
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
                if (pressedCtrl != 0) invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val dx = x - downX
                val dy = y - downY
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    moved = true
                    if (pressedCtrl != 0) { pressedCtrl = 0; invalidate() }
                }
                spDragX.target = (dx * 0.16f).coerceIn(-48f, 48f)
                spDragY.target = if (mode == FluidMode.COMPACT) (dy * 0.30f).coerceIn(-14f, 80f) else (dy * 0.22f).coerceIn(-80f, 30f)
                driver.wake()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                if (pressedCtrl != 0) { pressedCtrl = 0; invalidate() }
                dragging = false
                moved = false
                spDragX.target = 0f
                spDragY.target = 0f
                driver.wake()
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (pressedCtrl != 0) { pressedCtrl = 0; invalidate() }
                if (!dragging) return false
                dragging = false
                val dx = x - downX
                val dy = y - downY
                spDragX.target = 0f
                spDragY.target = 0f
                driver.wake()

                val ev = active ?: return true
                val isDismissSwipe = mode == FluidMode.COMPACT && (dy < -44f || abs(dx) > 110f)
                val isCollapseSwipe = mode == FluidMode.EXPANDED && dy < -56f
                val isExpandSwipe = mode == FluidMode.COMPACT && dy > 44f

                when {
                    isDismissSwipe -> onDismissEvent?.invoke(ev)
                    isCollapseSwipe -> setExpanded(false)
                    isExpandSwipe -> {
                        if (ev.type == FluidType.RINGER) onDismissEvent?.invoke(ev)
                        else setExpanded(true)
                    }
                    abs(dx) <= 48f && abs(dy) <= 44f -> {
                        if (mode == FluidMode.EXPANDED) {
                            when {
                                btnPlay.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaPlayPause?.invoke() }
                                btnPrev.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaPrev?.invoke() }
                                btnNext.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaNext?.invoke() }
                                ev.type == FluidType.MEDIA && ev.durationMs > 0L && sliderHit.contains(x, y) -> {
                                    val frac = ((x - sliderHit.left) / sliderHit.width().coerceAtLeast(1f)).coerceIn(0f, 1f)
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onMediaSeek?.invoke((ev.durationMs * frac).toLong())
                                }
                                ev.type == FluidType.MEDIA && (mediaHeaderHit.contains(x, y) || mediaHeaderHit.isEmpty) -> {
                                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                    onOpenEvent?.invoke(ev)
                                }
                                btnOpen.contains(x, y) || ev.type == FluidType.NOTIFICATION -> {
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
