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
    var onTriggerAction: ((FluidEvent, FluidAction) -> Unit)? = null
    var onCycleLiveActivity: ((delta: Int) -> Unit)? = null

    private val screenW: Int
        get() = resources.displayMetrics.widthPixels

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        .toFloat().coerceAtLeast(24f)

    private val cameraDia = 48f
    private val cameraHalfClear = 34f // Гарантированный зазор от центра камеры до любого текста

    private var cfg = FluidConfig.current
    private var mode = FluidMode.HIDDEN
    private var active: FluidEvent? = null
    private var renderEvent: FluidEvent? = null
    private var hidingFromExpanded = false
    private var liveCount = 0
    private var liveIndex = 0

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
    private var pressedActionIdx = -1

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
    private val cardHeaderHit = RectF()
    private val actionRects = Array(3) { RectF() }
    private var activeActions: List<FluidAction> = emptyList()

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
        val liveAnim = mode != FluidMode.HIDDEN && ev != null && (
            (ev.type == FluidType.MEDIA && ev.isPlaying) ||
                ev.type == FluidType.CALL ||
                (ev.type == FluidType.RECORDING && !ev.isPaused)
            )
        busy || liveAnim
    }

    fun isTouchableRegionSupported(): Boolean = touchableRegionSupported

    fun recommendedWindowHeight(): Int {
        val topBase = (cfg.centerYPx - cfg.pillHeightPx / 2).coerceAtLeast(8)
        return topBase + 540
    }

    fun setLiveActivityMeta(count: Int, index: Int) {
        if (liveCount != count || liveIndex != index) {
            liveCount = count
            liveIndex = index
            if (mode == FluidMode.COMPACT) invalidate()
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
            pressedCtrl = 0
            pressedActionIdx = -1
            bodyRect.setEmpty()
            compactHitRect.setEmpty()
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

    private fun compactWidthFor(ev: FluidEvent?): Float = when (ev?.type) {
        FluidType.MEDIA -> 360f
        FluidType.CALL -> 440f
        FluidType.TIMER -> 426f
        FluidType.RECORDING -> 408f
        FluidType.NAVIGATION -> 520f
        FluidType.PROGRESS -> 436f
        FluidType.TORCH -> 372f
        FluidType.BLUETOOTH -> 510f
        FluidType.CHARGING -> 456f
        FluidType.RINGER -> 426f
        FluidType.NOTIFICATION -> 600f
        null -> cameraDia
    }.coerceAtMost(screenW - 72f)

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

        // 2. Корпус AMOLED-чёрный + мягкий акцентный градиент в раскрытой карточке
        val useGrad = exp > 0.08f && (
            ev.type == FluidType.MEDIA || ev.type == FluidType.CALL ||
                ev.type == FluidType.TIMER || ev.type == FluidType.RECORDING ||
                ev.type == FluidType.TORCH || ev.type == FluidType.BLUETOOTH
            )
        if (useGrad) {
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
                    blendColor(Color.BLACK, tint, exp * 0.86f),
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

        // 3. Тончайшая стеклянная грань ColorOS 16 с мягким цветным отблеском
        rimPaint.color = when (ev.type) {
            FluidType.CHARGING -> Color.argb((84f * chromeA).toInt().coerceIn(0, 255), 44, 229, 116)
            FluidType.CALL -> Color.argb((92f * chromeA).toInt().coerceIn(0, 255), 48, 209, 88)
            FluidType.RECORDING -> Color.argb((92f * chromeA).toInt().coerceIn(0, 255), 255, 59, 48)
            FluidType.TIMER -> Color.argb(
                (76f * chromeA).toInt().coerceIn(0, 255),
                Color.red(ev.accentColor), Color.green(ev.accentColor), Color.blue(ev.accentColor)
            )
            FluidType.TORCH -> Color.argb((84f * chromeA).toInt().coerceIn(0, 255), 255, 214, 10)
            FluidType.BLUETOOTH -> Color.argb((76f * chromeA).toInt().coerceIn(0, 255), 10, 132, 255)
            else -> Color.argb(((34f + 22f * exp) * chromeA).toInt().coerceIn(0, 255), 255, 255, 255)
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

            FluidType.CALL -> {
                val pulse = 0.5f + 0.5f * sin((animTime * 6.0f).toDouble()).toFloat()
                drawPhoneBadge(canvas, leftX + iconSz / 2f, cy, iconSz * 0.48f, ev.isIncomingCall, pulse, alpha)

                val leftTextX = leftX + iconSz + 10f
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > 24f) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 24f
                    val shown = TextUtils.ellipsize(ev.title, titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, leftTextX, cy + 8.5f, titlePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    val rightTxt = if (ev.isIncomingCall) "Вызов" else liveClockText(ev)
                    chargePaint.color = ColorOSAssets.COLOR_CALL_GREEN
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 27f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(rightTxt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9.5f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.TIMER -> {
                drawTimerIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.42f, ev.isStopwatch, ev.accentColor, alpha)
                val leftTextX = leftX + iconSz + 8f
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > 22f) {
                    subPaint.color = Color.argb((alpha * 0.78f).toInt(), 255, 255, 255)
                    subPaint.textSize = 22f
                    val label = if (ev.isPaused) "Пауза" else ev.title
                    val shown = TextUtils.ellipsize(label, subPaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, leftTextX, cy + 8f, subPaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = ev.accentColor
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 28f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(liveClockText(ev), chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 10f, chargePaint)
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
                    chargePaint.textSize = 27f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val txt = if (ev.isPaused) "Пауза" else liveClockText(ev)
                    val shown = TextUtils.ellipsize(txt, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9.5f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.NAVIGATION -> {
                drawNavigationIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.46f, ev.accentColor, alpha)
                val leftTextX = leftX + iconSz + 10f
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > 24f) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 24f
                    val shown = TextUtils.ellipsize(ev.title, titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, leftTextX, cy + 8.5f, titlePaint)
                }

                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    subPaint.color = ColorOSAssets.COLOR_RING_ACCENT
                    subPaint.alpha = alpha
                    subPaint.textSize = 24f
                    subPaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(ev.badge.ifBlank { ev.subtitle }, subPaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 8.5f, subPaint)
                    subPaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.PROGRESS -> {
                val frac = if (ev.progressMax > 0) (ev.progress.toFloat() / ev.progressMax).coerceIn(0f, 1f) else 0f
                drawProgressRing(canvas, leftX + iconSz / 2f, cy, iconSz * 0.42f, frac, ev.accentColor, alpha)

                val leftTextX = leftX + iconSz + 10f
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > 24f) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 24f
                    val shown = TextUtils.ellipsize(ev.title, titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, leftTextX, cy + 8.5f, titlePaint)
                }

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
                    titlePaint.textSize = 25f
                    titlePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize("Фонарик", titlePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, titlePaint)
                    titlePaint.textAlign = Paint.Align.LEFT
                }
            }

            FluidType.BLUETOOTH -> {
                drawBluetoothIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.44f, alpha)
                val leftTextX = leftX + iconSz + 10f
                val leftAvail = (leftZoneEnd - leftTextX).coerceAtLeast(0f)
                if (leftAvail > 24f) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 25f
                    val shown = TextUtils.ellipsize(ev.title, titlePaint, leftAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, leftTextX, cy + 9f, titlePaint)
                }
                val rightAvail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (rightAvail > 20f) {
                    chargePaint.color = if (ev.batteryPct > 0) ColorOSAssets.COLOR_SUPERVOOC else ColorOSAssets.COLOR_BT_BLUE
                    chargePaint.alpha = alpha
                    chargePaint.textSize = 26f
                    chargePaint.textAlign = Paint.Align.RIGHT
                    val shown = TextUtils.ellipsize(ev.badge.ifBlank { "BT" }, chargePaint, rightAvail, TextUtils.TruncateAt.END)
                    canvas.drawText(shown, 0, shown.length, rightZoneEnd, cy + 9f, chargePaint)
                    chargePaint.textAlign = Paint.Align.LEFT
                }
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

        // Индикатор нескольких активных живых активностей (свайп влево/вправо переключает их)
        if (liveCount > 1) {
            val dots = liveCount.coerceAtMost(4)
            val gap = 10f
            val totalW = (dots - 1) * gap
            val startX = r.centerX() - totalW / 2f
            val dotY = r.bottom - 7.5f
            for (i in 0 until dots) {
                val isCur = (i == liveIndex.coerceIn(0, dots - 1))
                fillPaint.color = Color.argb(
                    ((if (isCur) 210 else 75) * alpha / 255f).toInt().coerceIn(0, 255),
                    255, 255, 255
                )
                canvas.drawCircle(startX + i * gap, dotY, if (isCur) 2.7f else 2.0f, fillPaint)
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
        cardHeaderHit.setEmpty()
        for (ar in actionRects) ar.setEmpty()
        activeActions = emptyList()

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

                fillPaint.color = Color.argb(alpha, 255, 255, 255)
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
                    drawVoiceprint(canvas, r.right - pad - 56f, topY + 54f, 52f, 44f, ColorOSAssets.COLOR_CALL_GREEN, alpha, true)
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
                dragging = false
                val dx = x - downX
                val dy = y - downY
                spDragX.target = 0f
                spDragY.target = 0f
                driver.wake()

                val ev = active ?: return true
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
                            val hitAct = findHitActionIndex(x, y)
                            when {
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
