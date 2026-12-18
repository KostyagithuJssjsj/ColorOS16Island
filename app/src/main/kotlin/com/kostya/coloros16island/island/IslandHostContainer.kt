package com.kostya.coloros16island.island

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.FrameLayout
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidMode
import com.kostya.coloros16island.SpringDriver
import com.kostya.coloros16island.SpringFloat
import com.kostya.coloros16island.TapasDeviceProfile
import com.kostya.coloros16island.TapticEngine
import java.lang.reflect.Proxy
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Нативный контейнер-хост Dynamic Island (Option 1: модульная архитектура Android 15/16).
 *
 * Ответственность:
 * 1. 120Hz аналитическая пружинная физика ([Spring1D] + [SpringDriver]) для геометрии капсулы и капли.
 * 2. GPU-рендеринг оболочки и жидкого метаболл-перешейка через [IslandMetaballShader].
 * 3. Аппаратный squircle-клиппинг дочерней карточки [BaseIslandCardView] без 120Hz `requestLayout()`.
 * 4. Точный `OnComputeInternalInsetsListener` (zero-resize touchable region) — ноль блокировки касаний вне капсулы.
 * 5. Жесты с [VelocityTracker] и уважением `requestDisallowInterceptTouchEvent` (скруббер работает идеально).
 */
class IslandHostContainer(context: Context) : FrameLayout(context) {

    companion object {
        private const val TAG = "FluidCloud16"
        private const val LONG_PRESS_EXPAND_MS = 280L
        private const val MAX_CONTENT_HEIGHT_DP = 196f
    }

    /** Внутренний слой с точным iOS squircle-клиппингом под живую геометрию капсулы. */
    private class SquircleClipFrameLayout(context: Context) : FrameLayout(context) {
        private val clipPath = Path()
        private var hasClip = false

        init {
            clipChildren = false
            clipToPadding = false
        }

        fun setClipSquircle(left: Float, top: Float, right: Float, bottom: Float, radius: Float) {
            if (right - left <= 1f || bottom - top <= 1f) {
                hasClip = false
                return
            }
            TapasDeviceProfile.buildIosSquirclePath(clipPath, left, top, right, bottom, radius)
            hasClip = true
        }

        override fun dispatchDraw(canvas: Canvas) {
            if (!hasClip) {
                super.dispatchDraw(canvas)
                return
            }
            val save = canvas.save()
            canvas.clipPath(clipPath)
            super.dispatchDraw(canvas)
            canvas.restoreToCount(save)
        }
    }

    // Callbacks в IslandSlotController / FluidWindowManager
    var onRequestWindowBounds: ((w: Int, h: Int, watchOutside: Boolean, touchable: Boolean) -> Unit)? = null
    var onCompactTap: (() -> Unit)? = null
    var onExpandedBodyTap: (() -> Unit)? = null
    var onRequestExpand: (() -> Unit)? = null
    var onRequestCollapse: (() -> Unit)? = null
    var onHorizontalSwipe: ((direction: Int) -> Unit)? = null
    var onTapDroplet: (() -> Unit)? = null
    var onSettledHidden: (() -> Unit)? = null

    private val density: Float
        get() = resources.displayMetrics.density.coerceAtLeast(1f)

    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density + 0.5f).toInt()

    val screenWidthPx: Int
        get() = resources.displayMetrics.widthPixels.coerceAtLeast(320)

    val portraitRefWidthPx: Int
        get() = min(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels).coerceAtLeast(320)

    private val cfg: FluidConfig
        get() = FluidConfig.current

    private val taptic = TapticEngine(context)
    private val metaballShader = IslandMetaballShader()

    // Геометрия выреза камеры (измеряется из DisplayCutout)
    private var cutoutCx = -1f
    private var cutoutCy = -1f
    private var cutoutDiameter = 52f
    private var cutoutMeasured = false

    // Пружинные каналы (120Hz closed-form Double)
    private val spW = SpringFloat(52f, 390f, 0.75f, 0.25f)
    private val spH = SpringFloat(52f, 390f, 0.77f, 0.25f)
    private val spTop = SpringFloat(24f, 410f, 0.84f, 0.25f)
    private val spRad = SpringFloat(26f, 390f, 0.78f, 0.25f)
    private val spExp = SpringFloat(0f, 440f, 0.86f, 0.002f)
    private val spAlpha = SpringFloat(0f, 420f, 0.96f, 0.002f)
    private val spDragX = SpringFloat(0f, 520f, 0.82f, 0.25f)
    private val spDragY = SpringFloat(0f, 520f, 0.82f, 0.25f)
    private val spDrop = SpringFloat(0f, 430f, 0.84f, 0.002f)
    private val spShiftX = SpringFloat(0f, 420f, 0.88f, 0.25f)

    private val allSprings = arrayOf(spW, spH, spTop, spRad, spExp, spAlpha, spDragX, spDragY, spDrop, spShiftX)
    private val springDriver = SpringDriver { dt, _ ->
        var anyMoving = false
        for (s in allSprings) {
            if (s.step(dt)) anyMoving = true
        }
        onSpringStep(settled = !anyMoving)
        anyMoving
    }

    // Актуальная геометрия для рендера и hit-testing
    private val bodyRect = RectF()
    private val dropletRect = RectF()
    private var dropCx = 0f
    private var dropCy = 0f
    private var dropRadius = 0f
    private var dropActive = 0f
    private var lastAppliedPillH = -1
    private var lastContentW = -1

    // Состояние режима и видимости
    private var currentMode: FluidMode = FluidMode.HIDDEN
    private var idlePillShowing: Boolean = false
    private var hasSecondaryDroplet: Boolean = false
    private var canExpandCurrent: Boolean = false
    private var screenOn: Boolean = true
    private var shadeExpansion: Float = 0f
    private var shrinkOnSettle: Boolean = false

    // Дочерние слои
    private val contentLayer = SquircleClipFrameLayout(context)
    val dropletView = SecondaryDropletView(context)
    private var activeCard: BaseIslandCardView? = null

    // OnComputeInternalInsetsListener (zero-resize touchable region)
    private val touchableRect = Rect()
    private val nextTouchRect = Rect()
    private var touchableRegionSupported = false
    private var insetsListenerProxy: Any? = null
    private var insetsListenerClass: Class<*>? = null

    // Жесты и VelocityTracker
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.coerceAtLeast(10)
    private var velocityTracker: VelocityTracker? = null
    private var touchDownX = 0f
    private var touchDownY = 0f
    private var trackingBody = false
    private var trackingDroplet = false
    private var isDragging = false
    private var longPressFired = false
    private var childDisallowedIntercept = false

    private val longPressTask = Runnable {
        if (trackingBody && !isDragging && currentMode == FluidMode.COMPACT) {
            longPressFired = true
            if (cfg.iosLongPressExpand) {
                if (canExpandCurrent) {
                    taptic.expand()
                    onRequestExpand?.invoke()
                } else {
                    playJindoBounce()
                }
            } else {
                taptic.tap()
                onCompactTap?.invoke()
            }
        }
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO

        val initContentW = computeExpandedWidthPx().toInt().coerceAtLeast(240)
        val initContentH = dpInt(MAX_CONTENT_HEIGHT_DP)
        lastContentW = initContentW
        addView(contentLayer, LayoutParams(initContentW, initContentH, Gravity.TOP or Gravity.START))

        val initPillH = cfg.pillHeightPx.coerceIn(48, 160)
        lastAppliedPillH = initPillH
        addView(dropletView, LayoutParams(initPillH, initPillH, Gravity.TOP or Gravity.START))
        dropletView.visibility = INVISIBLE
        dropletView.alpha = 0f

        snapToCutoutCenter()
    }

    fun isTouchableRegionSupported(): Boolean = touchableRegionSupported

    fun recommendedWindowHeight(): Int = dpInt(248f)

    fun effectiveCenterX(): Float {
        val w = if (width > 0) width.toFloat() else screenWidthPx.toFloat()
        return if (cutoutMeasured && abs(cutoutCx - w * 0.5f) < w * 0.08f) {
            w * 0.5f
        } else if (cutoutMeasured) {
            cutoutCx
        } else {
            w * 0.5f
        }
    }

    fun effectiveCenterY(): Float {
        val base = if (cfg.autoCutoutAlign && cutoutMeasured) {
            cutoutCy
        } else if (cfg.centerYPx > 0) {
            cfg.centerYPx.toFloat()
        } else {
            TapasDeviceProfile.TAPAS_DEFAULT_CENTER_Y_PX.toFloat()
        }
        return base.coerceAtLeast(dp(14f))
    }

    fun playTapHaptic() {
        taptic.tap()
    }

    fun cameraClearanceHalfWidth(): Float = max(cutoutDiameter * 0.56f, dp(15f))

    fun dropletGapPx(): Float = TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_DROPLET_GAP_PT, portraitRefWidthPx)

    fun idlePillWidthPx(): Float = TapasDeviceProfile.ptToPx(58f, portraitRefWidthPx)

    fun computeExpandedWidthPx(): Float =
        min(screenWidthPx - dp(22f), TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_EXPANDED_WIDTH_PT, portraitRefWidthPx))

    private fun snapToCutoutCenter() {
        val dia = cutoutDiameter.coerceIn(36f, 84f)
        val cy = effectiveCenterY()
        spW.snapTo(dia)
        spH.snapTo(dia)
        spTop.snapTo((cy - dia * 0.5f).coerceAtLeast(dp(4f)))
        spRad.snapTo(dia * 0.5f)
        spExp.snapTo(0f)
        spAlpha.snapTo(0f)
        spDragX.snapTo(0f)
        spDragY.snapTo(0f)
        spDrop.snapTo(0f)
        spShiftX.snapTo(0f)
        updateGeometryAndChildren()
    }

    fun setActiveCard(card: BaseIslandCardView?) {
        if (activeCard === card) return
        contentLayer.removeAllViews()
        activeCard = card
        if (card != null) {
            card.setScreenOn(screenOn)
            contentLayer.addView(
                card,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            )
            // Применяем текущую геометрию сразу, без ожидания следующего кадра
            card.onMorphFrame(
                curW = spW.value,
                curH = spH.value,
                expandProgress = spExp.value.coerceIn(0f, 1f),
                cameraClearanceHalfW = cameraClearanceHalfWidth()
            )
        }
    }

    fun getActiveCard(): BaseIslandCardView? = activeCard

    /**
     * Задаёт целевые геометрические параметры от [IslandSlotController].
     */
    fun animateToTarget(
        mode: FluidMode,
        previousMode: FluidMode,
        targetW: Float,
        targetH: Float,
        targetRadius: Float,
        showIdlePill: Boolean,
        hasDroplet: Boolean,
        canExpand: Boolean,
        impulseBounce: Boolean = false
    ) {
        currentMode = mode
        idlePillShowing = showIdlePill
        hasSecondaryDroplet = hasDroplet
        canExpandCurrent = canExpand

        val pillH = cfg.pillHeightPx.coerceIn(48, 160)
        ensureChildSizes(pillH)

        val cy = effectiveCenterY()
        val compactH = pillH.toFloat()
        val topTarget = (cy - compactH * 0.5f).coerceAtLeast(dp(6f))

        // Если выплываем из полностью скрытого состояния — стартуем ровно из отверстия камеры
        val wasFullyHidden = spAlpha.value <= 0.02f && visibility != VISIBLE
        if (wasFullyHidden && (mode != FluidMode.HIDDEN || showIdlePill)) {
            val dia = cutoutDiameter.coerceIn(36f, 84f)
            spW.snapTo(dia)
            spH.snapTo(dia)
            spTop.snapTo((cy - dia * 0.5f).coerceAtLeast(dp(4f)))
            spRad.snapTo(dia * 0.5f)
            spExp.snapTo(0f)
            spAlpha.snapTo(0f)
            spDrop.snapTo(0f)
            spShiftX.snapTo(0f)
        }

        if (mode != FluidMode.HIDDEN || showIdlePill) {
            if (visibility != VISIBLE) visibility = VISIBLE
            shrinkOnSettle = false
        }

        when (mode) {
            FluidMode.HIDDEN -> {
                if (showIdlePill) {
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

                    spW.target = idlePillWidthPx()
                    spH.target = compactH
                    spTop.target = topTarget
                    spRad.target = compactH * 0.5f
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

                    val dia = cutoutDiameter.coerceIn(36f, 84f)
                    spW.target = dia
                    spH.target = dia
                    spTop.target = (cy - dia * 0.5f).coerceAtLeast(dp(4f))
                    spRad.target = dia * 0.5f
                    spAlpha.target = 0f
                    spExp.target = 0f
                    spDragX.target = 0f
                    spDragY.target = 0f
                    spDrop.target = 0f
                    spShiftX.target = 0f
                    shrinkOnSettle = true
                }
            }

            FluidMode.COMPACT -> {
                if (previousMode == FluidMode.EXPANDED) {
                    spW.configure(410f, 0.79f)
                    spH.configure(410f, 0.79f)
                    spTop.configure(420f, 0.84f)
                    spRad.configure(410f, 0.80f)
                    spExp.configure(440f, 0.86f)
                    shrinkOnSettle = true
                } else {
                    spW.configure(370f, 0.72f)
                    spH.configure(370f, 0.74f)
                    spTop.configure(400f, 0.80f)
                    spRad.configure(380f, 0.76f)
                    spExp.configure(440f, 0.88f)
                }
                spAlpha.configure(460f, 0.95f)
                spDragX.configure(520f, 0.82f)
                spDragY.configure(520f, 0.82f)
                spDrop.configure(400f, 0.74f)
                spShiftX.configure(410f, 0.80f)

                spW.target = targetW
                spH.target = targetH
                spTop.target = topTarget
                spRad.target = targetRadius
                spAlpha.target = 1f
                spExp.target = 0f
                spDragX.target = 0f
                spDragY.target = 0f
                spDrop.target = if (hasDroplet) 1f else 0f
                spShiftX.target = if (hasDroplet) -(compactH * 0.24f) else 0f

                if (impulseBounce && previousMode != FluidMode.EXPANDED) {
                    spW.velocity += 240f
                }
            }

            FluidMode.EXPANDED -> {
                spW.configure(350f, 0.74f)
                spH.configure(340f, 0.74f)
                spTop.configure(390f, 0.82f)
                spRad.configure(360f, 0.78f)
                spExp.configure(380f, 0.82f)
                spAlpha.configure(480f, 0.96f)
                spDragX.configure(520f, 0.82f)
                spDragY.configure(520f, 0.82f)
                spDrop.configure(450f, 0.92f)
                spShiftX.configure(420f, 0.86f)

                spW.target = targetW
                spH.target = targetH
                spTop.target = topTarget
                spRad.target = targetRadius
                spAlpha.target = 1f
                spExp.target = 1f
                spDragX.target = 0f
                spDragY.target = 0f
                spDrop.target = 0f
                spShiftX.target = 0f
                shrinkOnSettle = false
            }
        }

        updateTouchableRegion()
        if (!shrinkOnSettle) {
            syncWindowBounds()
        }
        if (screenOn) {
            springDriver.wake()
        } else {
            // Если экран выключен, применяем цели мгновенно без цикла анимации
            spW.snapTo(spW.target)
            spH.snapTo(spH.target)
            spTop.snapTo(spTop.target)
            spRad.snapTo(spRad.target)
            spExp.snapTo(spExp.target)
            spAlpha.snapTo(spAlpha.target)
            spDrop.snapTo(spDrop.target)
            spShiftX.snapTo(spShiftX.target)
            onSpringStep(settled = true)
        }
    }

    /** Игривый упругий отскок iOS ("Jindo") при тапе по пустой idle-капсуле. */
    fun playJindoBounce() {
        spW.configure(380f, 0.62f)
        spH.configure(380f, 0.64f)
        spW.velocity += 340f
        spH.velocity += 140f
        taptic.tap()
        if (screenOn) springDriver.wake()
    }

    fun setScreenOn(on: Boolean) {
        if (screenOn == on) return
        screenOn = on
        activeCard?.setScreenOn(on)
        dropletView.setScreenOn(on)
        if (!on) {
            springDriver.stop()
        } else if (currentMode != FluidMode.HIDDEN || idlePillShowing) {
            springDriver.wake()
        }
    }

    /**
     * Плавное скрытие острова при вытягивании шторки уведомлений / Quick Settings.
     * Вызывается [FluidWindowManager] ТОЛЬКО когда экран разблокирован (на экране блокировки остров всегда виден!).
     */
    fun setShadeExpansion(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (abs(shadeExpansion - clamped) < 0.005f) return
        shadeExpansion = clamped
        val visFactor = (1f - ((clamped - 0.06f) / 0.28f)).coerceIn(0f, 1f)
        alpha = visFactor
        scaleX = 0.92f + 0.08f * visFactor
        scaleY = 0.92f + 0.08f * visFactor
        pivotX = effectiveCenterX()
        pivotY = effectiveCenterY()
    }

    private fun ensureChildSizes(pillH: Int) {
        val expW = computeExpandedWidthPx().toInt().coerceAtLeast(240)
        if (lastContentW != expW) {
            lastContentW = expW
            val lp = contentLayer.layoutParams
            if (lp != null && lp.width != expW) {
                lp.width = expW
                contentLayer.layoutParams = lp
            }
        }
        if (lastAppliedPillH != pillH) {
            lastAppliedPillH = pillH
            val lp = dropletView.layoutParams
            if (lp != null && (lp.width != pillH || lp.height != pillH)) {
                lp.width = pillH
                lp.height = pillH
                dropletView.layoutParams = lp
            }
        }
    }

    private fun onSpringStep(settled: Boolean) {
        updateGeometryAndChildren()
        invalidate()

        if (settled) {
            if (shrinkOnSettle) {
                shrinkOnSettle = false
                syncWindowBounds()
            }
            if (currentMode == FluidMode.HIDDEN && !idlePillShowing && spAlpha.value <= 0.015f) {
                if (visibility != INVISIBLE) visibility = INVISIBLE
                onSettledHidden?.invoke()
            }
        }
    }

    private fun updateGeometryAndChildren() {
        val w = spW.value.coerceAtLeast(1f)
        val h = spH.value.coerceAtLeast(1f)
        val cx = effectiveCenterX() + spShiftX.value + spDragX.value
        val top = (spTop.value + spDragY.value).coerceAtLeast(dp(2f))
        val left = cx - w * 0.5f
        val right = cx + w * 0.5f
        val bottom = top + h
        bodyRect.set(left, top, right, bottom)

        val pillH = cfg.pillHeightPx.coerceIn(48, 160).toFloat()
        val dropP = spDrop.value.coerceIn(0f, 1.15f)
        dropActive = dropP.coerceIn(0f, 1f)
        val gap = dropletGapPx()
        val dropDia = pillH * dropActive
        dropRadius = (dropDia * 0.5f).coerceAtLeast(0f)
        // При появлении капля мягко "вытекает" из правого торца капсулы
        val startCx = right - pillH * 0.35f
        val endCx = right + gap + pillH * 0.5f
        dropCx = startCx + (endCx - startCx) * dropP
        dropCy = top + min(h, pillH) * 0.5f

        if (dropActive > 0.02f) {
            dropletRect.set(
                dropCx - dropRadius,
                dropCy - dropRadius,
                dropCx + dropRadius,
                dropCy + dropRadius
            )
            if (dropletView.visibility != VISIBLE) dropletView.visibility = VISIBLE
            dropletView.translationX = dropCx - pillH * 0.5f
            dropletView.translationY = dropCy - pillH * 0.5f
            dropletView.scaleX = (0.35f + 0.65f * dropActive).coerceIn(0.35f, 1.05f)
            dropletView.scaleY = (0.35f + 0.65f * dropActive).coerceIn(0.35f, 1.05f)
            dropletView.alpha = (spAlpha.value * dropActive).coerceIn(0f, 1f)
        } else {
            dropletRect.setEmpty()
            if (dropletView.visibility != INVISIBLE) dropletView.visibility = INVISIBLE
            dropletView.alpha = 0f
        }

        // Позиционируем contentLayer через GPU translationX/Y (НОЛЬ requestLayout!)
        val layerW = (if (contentLayer.width > 0) contentLayer.width else lastContentW).toFloat()
        contentLayer.translationX = cx - layerW * 0.5f
        contentLayer.translationY = top

        val contentAlpha = if (currentMode == FluidMode.HIDDEN) {
            0f
        } else {
            spAlpha.value.coerceIn(0f, 1f)
        }
        contentLayer.alpha = contentAlpha
        val shouldShowContent = activeCard != null && contentAlpha > 0.01f
        if (shouldShowContent) {
            if (contentLayer.visibility != VISIBLE) contentLayer.visibility = VISIBLE
            val localLeft = (layerW - w) * 0.5f
            contentLayer.setClipSquircle(
                left = localLeft,
                top = 0f,
                right = localLeft + w,
                bottom = h,
                radius = spRad.value.coerceIn(1f, min(w, h) * 0.5f)
            )
            activeCard?.onMorphFrame(
                curW = w,
                curH = h,
                expandProgress = spExp.value.coerceIn(0f, 1f),
                cameraClearanceHalfW = cameraClearanceHalfWidth()
            )
        } else {
            if (contentLayer.visibility != INVISIBLE) contentLayer.visibility = INVISIBLE
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        val alphaVal = spAlpha.value.coerceIn(0f, 1f)
        if (alphaVal > 0.005f && bodyRect.width() > 1f && bodyRect.height() > 1f) {
            // Метаболл-перешеек активен в момент отделения/слияния капли (sin-пик в середине перехода)
            val bridgePulse = sin(dropActive.coerceIn(0f, 1f) * Math.PI.toFloat())
            val smoothK = if (dropActive > 0.01f && dropActive < 0.99f) {
                dp(16f) * bridgePulse
            } else {
                0f
            }
            val rimStrength = if (currentMode == FluidMode.EXPANDED) 1.0f else 0.72f
            metaballShader.draw(
                canvas = canvas,
                bodyRect = bodyRect,
                bodyRadius = spRad.value.coerceIn(1f, min(bodyRect.width(), bodyRect.height()) * 0.5f),
                dropCx = dropCx,
                dropCy = dropCy,
                dropRadius = dropRadius,
                dropActive = dropActive,
                smoothK = smoothK,
                alpha = alphaVal,
                rimStrength = rimStrength,
                density = density
            )
        }
        super.dispatchDraw(canvas)
    }

    // ── DisplayCutout & Lifecycle ──

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val metrics = TapasDeviceProfile.measureCutout(
                cutout = insets.displayCutout,
                screenWidthPx = screenWidthPx,
                fallbackCenterY = cfg.centerYPx
            )
            cutoutCx = metrics.centerXPx
            cutoutCy = metrics.centerYPx
            cutoutDiameter = max(metrics.cutoutWidthPx, metrics.cutoutHeightPx).coerceIn(36f, 88f)
            cutoutMeasured = metrics.detected
            updateTouchableRegion(forceLayout = false)
            if (currentMode != FluidMode.HIDDEN || idlePillShowing) {
                val compactH = cfg.pillHeightPx.coerceIn(48, 160).toFloat()
                spTop.target = (effectiveCenterY() - compactH * 0.5f).coerceAtLeast(dp(6f))
                if (screenOn) springDriver.wake()
            }
        }
        return super.onApplyWindowInsets(insets)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        touchableRegionSupported = installTouchableInsetsListener()
        requestApplyInsets()
        updateTouchableRegion(forceLayout = true)
        syncWindowBounds()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressTask)
        recycleVelocityTracker()
        springDriver.stop()
        removeTouchableInsetsListener()
        touchableRegionSupported = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) {
            ensureChildSizes(cfg.pillHeightPx.coerceIn(48, 160))
            updateTouchableRegion(forceLayout = false)
            updateGeometryAndChildren()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        ensureChildSizes(cfg.pillHeightPx.coerceIn(48, 160))
        requestApplyInsets()
        updateTouchableRegion(forceLayout = true)
        syncWindowBounds()
    }

    // ── Zero-Resize Touchable Insets (защита касаний по всему остальному экрану) ──

    private fun installTouchableInsetsListener(): Boolean {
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
                    "toString" -> "IslandHostInsetsListener"
                    else -> null
                }
            }

            val addMethod = ViewTreeObserver::class.java.getMethod("addOnComputeInternalInsetsListener", listenerCls)
            addMethod.invoke(vto, proxy)
            insetsListenerProxy = proxy
            insetsListenerClass = listenerCls
            Log.i(TAG, "IslandHostContainer OnComputeInternalInsetsListener active")
            true
        }.onFailure { err ->
            Log.w(TAG, "OnComputeInternalInsetsListener unavailable: ${err.message}")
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

    fun updateTouchableRegion(forceLayout: Boolean = false) {
        val cx = effectiveCenterX()
        val compactH = cfg.pillHeightPx.coerceIn(48, 160).toFloat()
        val topBase = (effectiveCenterY() - compactH * 0.5f).coerceAtLeast(dp(6f))
        val sw = if (width > 0) width else screenWidthPx

        when (currentMode) {
            FluidMode.HIDDEN -> {
                if (idlePillShowing) {
                    val w = idlePillWidthPx()
                    nextTouchRect.set(
                        (cx - w * 0.5f - dp(6f)).toInt().coerceAtLeast(0),
                        (topBase - dp(4f)).toInt().coerceAtLeast(0),
                        (cx + w * 0.5f + dp(6f)).toInt().coerceAtMost(sw),
                        (topBase + compactH + dp(8f)).toInt()
                    )
                } else {
                    nextTouchRect.setEmpty()
                }
            }
            FluidMode.COMPACT -> {
                val w = spW.target.coerceAtLeast(compactH)
                val shift = if (hasSecondaryDroplet) -(compactH * 0.24f) else 0f
                val extraRight = if (hasSecondaryDroplet) (dropletGapPx() + compactH + dp(12f)) else dp(10f)
                nextTouchRect.set(
                    (cx + shift - w * 0.5f - dp(10f)).toInt().coerceAtLeast(0),
                    (topBase - dp(6f)).toInt().coerceAtLeast(0),
                    (cx + shift + w * 0.5f + extraRight).toInt().coerceAtMost(sw),
                    (topBase + compactH + dp(12f)).toInt()
                )
            }
            FluidMode.EXPANDED -> {
                val w = spW.target.coerceAtLeast(computeExpandedWidthPx())
                val h = spH.target.coerceAtLeast(compactH)
                nextTouchRect.set(
                    (cx - w * 0.5f - dp(6f)).toInt().coerceAtLeast(0),
                    (topBase - dp(6f)).toInt().coerceAtLeast(0),
                    (cx + w * 0.5f + dp(6f)).toInt().coerceAtMost(sw),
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

    fun syncWindowBounds() {
        val maxH = recommendedWindowHeight()
        if (touchableRegionSupported) {
            when (currentMode) {
                FluidMode.HIDDEN -> onRequestWindowBounds?.invoke(screenWidthPx, maxH, false, idlePillShowing)
                FluidMode.COMPACT -> onRequestWindowBounds?.invoke(screenWidthPx, maxH, false, true)
                FluidMode.EXPANDED -> onRequestWindowBounds?.invoke(screenWidthPx, maxH, true, true)
            }
            return
        }

        val compactH = cfg.pillHeightPx.coerceIn(48, 160)
        val topBase = (effectiveCenterY().toInt() - compactH / 2).coerceAtLeast(8)
        when (currentMode) {
            FluidMode.HIDDEN -> {
                if (idlePillShowing) {
                    val w = (idlePillWidthPx() + dp(20f)).toInt().coerceAtMost(screenWidthPx)
                    val h = topBase + compactH + dpInt(16f)
                    onRequestWindowBounds?.invoke(w, h, false, true)
                } else {
                    onRequestWindowBounds?.invoke(2, 2, false, false)
                }
            }
            FluidMode.COMPACT -> {
                val dropExtra = if (hasSecondaryDroplet) (dropletGapPx() + compactH + dp(16f)) else 0f
                val w = (spW.target + dp(28f) + dropExtra).toInt().coerceAtMost(screenWidthPx)
                val h = topBase + compactH + dpInt(20f)
                onRequestWindowBounds?.invoke(w, h, false, true)
            }
            FluidMode.EXPANDED -> {
                val h = topBase + spH.target.toInt() + dpInt(30f)
                onRequestWindowBounds?.invoke(screenWidthPx, h, true, true)
            }
        }
    }

    // ── Жесты (с полным уважением интерактивных дочерних View, таких как MediaScrubberView) ──

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        childDisallowedIntercept = disallowIntercept
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    private fun hitBody(x: Float, y: Float): Boolean {
        val pad = dp(8f)
        return x >= bodyRect.left - pad && x <= bodyRect.right + pad &&
            y >= bodyRect.top - pad && y <= bodyRect.bottom + pad
    }

    private fun hitDroplet(x: Float, y: Float): Boolean {
        if (dropActive < 0.25f || dropletRect.isEmpty) return false
        val pad = dp(10f)
        return x >= dropletRect.left - pad && x <= dropletRect.right + pad &&
            y >= dropletRect.top - pad && y <= dropletRect.bottom + pad
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            if (currentMode == FluidMode.EXPANDED) {
                onRequestCollapse?.invoke()
                return true
            }
            return false
        }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            childDisallowedIntercept = false
            // Если тап мимо карточки в EXPANDED — сворачиваем
            if (currentMode == FluidMode.EXPANDED && !hitBody(ev.x, ev.y)) {
                onRequestCollapse?.invoke()
                return false
            }
            if (currentMode == FluidMode.HIDDEN && !idlePillShowing) {
                return false
            }
            if (currentMode != FluidMode.EXPANDED && !hitBody(ev.x, ev.y) && !hitDroplet(ev.x, ev.y)) {
                return false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(longPressTask)
                touchDownX = ev.x
                touchDownY = ev.y
                isDragging = false
                longPressFired = false
                trackingDroplet = (currentMode == FluidMode.COMPACT && hitDroplet(ev.x, ev.y))
                trackingBody = !trackingDroplet && hitBody(ev.x, ev.y)

                if (trackingBody || trackingDroplet) {
                    initVelocityTracker(ev)
                }

                // В COMPACT и HIDDEN(idle) все касания обрабатываем сами (карточка не интерактивна в свернутом виде)
                if (currentMode == FluidMode.COMPACT || currentMode == FluidMode.HIDDEN) {
                    if (trackingBody && currentMode == FluidMode.COMPACT) {
                        postDelayed(longPressTask, LONG_PRESS_EXPAND_MS)
                    }
                    return trackingBody || trackingDroplet
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (childDisallowedIntercept) return false
                if (currentMode == FluidMode.EXPANDED && trackingBody) {
                    val dx = ev.x - touchDownX
                    val dy = ev.y - touchDownY
                    // В раскрытой карточке перехватываем ТОЛЬКО явный вертикальный свайп вверх для сворачивания
                    if (dy < -touchSlopPx * 1.35f && abs(dy) > abs(dx) * 1.35f) {
                        isDragging = true
                        return true
                    }
                }
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressTask)
                if (!isDragging) {
                    recycleVelocityTracker()
                }
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!trackingBody && !trackingDroplet) {
                    trackingDroplet = (currentMode == FluidMode.COMPACT && hitDroplet(ev.x, ev.y))
                    trackingBody = !trackingDroplet && hitBody(ev.x, ev.y)
                    touchDownX = ev.x
                    touchDownY = ev.y
                    isDragging = false
                    longPressFired = false
                    if (trackingBody || trackingDroplet) {
                        initVelocityTracker(ev)
                    }
                }
                return trackingBody || trackingDroplet
            }

            MotionEvent.ACTION_MOVE -> {
                if (!trackingBody && !trackingDroplet) return false
                velocityTracker?.addMovement(ev)
                val dx = ev.x - touchDownX
                val dy = ev.y - touchDownY
                if (!isDragging && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                    isDragging = true
                    removeCallbacks(longPressTask)
                }
                if (isDragging && trackingBody) {
                    // Упругий rubber-band отклик за пальцем
                    val dampX = dx * 0.24f
                    val dampY = if (currentMode == FluidMode.EXPANDED) {
                        (dy * 0.22f).coerceIn(-dp(36f), dp(14f))
                    } else {
                        (dy * 0.28f).coerceIn(-dp(10f), dp(34f))
                    }
                    spDragX.target = dampX.coerceIn(-dp(40f), dp(40f))
                    spDragY.target = dampY
                    if (screenOn) springDriver.wake()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressTask)
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                val vy = velocityTracker?.yVelocity ?: 0f
                recycleVelocityTracker()

                val dx = ev.x - touchDownX
                val dy = ev.y - touchDownY
                val wasBody = trackingBody
                val wasDroplet = trackingDroplet
                val wasDragging = isDragging
                val wasLongPress = longPressFired

                resetDragTargets()
                trackingBody = false
                trackingDroplet = false
                isDragging = false
                longPressFired = false

                if (wasDroplet && !wasDragging) {
                    taptic.tap()
                    onTapDroplet?.invoke()
                    return true
                }
                if (!wasBody || wasLongPress) return true

                when (currentMode) {
                    FluidMode.HIDDEN -> {
                        if (idlePillShowing && !wasDragging) {
                            playJindoBounce()
                        }
                    }
                    FluidMode.COMPACT -> {
                        if (wasDragging) {
                            val swipeDown = (dy > dp(26f) || vy > 480f) && dy > 0f && abs(dy) >= abs(dx) * 0.85f
                            val swipeHoriz = (abs(dx) > dp(34f) || abs(vx) > 580f) && abs(dx) > abs(dy)
                            when {
                                swipeDown && canExpandCurrent -> {
                                    taptic.expand()
                                    onRequestExpand?.invoke()
                                }
                                swipeHoriz -> {
                                    taptic.switchActivity()
                                    onHorizontalSwipe?.invoke(if (dx > 0f) 1 else -1)
                                }
                            }
                        } else {
                            if (cfg.iosLongPressExpand) {
                                taptic.tap()
                                onCompactTap?.invoke()
                            } else if (canExpandCurrent) {
                                taptic.expand()
                                onRequestExpand?.invoke()
                            } else {
                                taptic.tap()
                                onCompactTap?.invoke()
                            }
                        }
                    }
                    FluidMode.EXPANDED -> {
                        if (wasDragging) {
                            if (dy < -dp(26f) || vy < -480f) {
                                taptic.collapse()
                                onRequestCollapse?.invoke()
                            }
                        } else {
                            onExpandedBodyTap?.invoke()
                        }
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressTask)
                recycleVelocityTracker()
                resetDragTargets()
                trackingBody = false
                trackingDroplet = false
                isDragging = false
                longPressFired = false
                return false
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun resetDragTargets() {
        if (spDragX.target != 0f || spDragY.target != 0f) {
            spDragX.target = 0f
            spDragY.target = 0f
            if (screenOn) springDriver.wake()
        }
    }

    private fun initVelocityTracker(ev: MotionEvent) {
        recycleVelocityTracker()
        velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
