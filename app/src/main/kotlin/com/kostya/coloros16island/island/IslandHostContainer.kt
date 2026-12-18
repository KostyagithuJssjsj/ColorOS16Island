package com.kostya.coloros16island.island

import android.content.Context
import android.content.res.Configuration
import android.graphics.Outline
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.widget.FrameLayout
import com.kostya.coloros16island.FluidCloudView
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidMode
import com.kostya.coloros16island.SpringDriver
import com.kostya.coloros16island.SpringFloat
import com.kostya.coloros16island.TapasDeviceProfile
import com.kostya.coloros16island.TapticEngine
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Нативный контейнер Dynamic Island, встраиваемый прямо в дерево SystemUI
 * (NotificationShadeWindowView / StatusBarWindowView) вместо отдельного WindowManager-окна.
 *
 * Ответственности:
 *  - Слой 0: [IslandMetaballBackgroundView] (AGSL RuntimeShader GPU-корпус + капля).
 *  - Слой 1: [contentLayer] с аппаратным [ViewOutlineProvider] (clipToOutline = true),
 *    синхронизированным с текущим [bodyRect] и радиусом скругления.
 *  - Слой 2: [dropletLayer] для контента вторичной капли.
 *  - Пружинная геометрия [SpringFloat] + [SpringDriver] (120Hz Choreographer) с полной
 *    остановкой при SCREEN_OFF / HIDDEN / onDetachedFromWindow.
 *  - Нативный [dispatchTouchEvent]: касания вне [bodyRect]/[dropletRect] (когда остров
 *    не раскрыт) немедленно возвращают false и проходят в статус-бар и приложения без
 *    рефлексии OnComputeInternalInsetsListener.
 *  - Инерциальные жесты на базе [VelocityTracker] (drag-to-expand, drag-to-collapse,
 *    горизонтальный свайп стека, смахивание, тап, лонг-пресс по корпусу и капле).
 *  - Плавное скрытие при раскрытии системной шторки (expansion > 0.15f) или открытии
 *    панели One UI 8.
 */
class IslandHostContainer(context: Context) : FrameLayout(context) {

    companion object {
        private const val TAG = "IslandHostContainer"
        const val SHADE_HIDE_THRESHOLD = 0.15f
        private const val LONG_PRESS_TIMEOUT_MS = 260L
        private const val EXPAND_VELOCITY_DP_S = 520f
        private const val COLLAPSE_VELOCITY_DP_S = 460f
        private const val SWIPE_VELOCITY_DP_S = 580f
        private const val MAX_SHADE_FLICKER_EPS = 0.004f
    }

    private val density: Float = resources.displayMetrics.density.coerceAtLeast(1f)
    private fun dp(v: Float): Float = v * density

    private val taptic = TapticEngine(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlopPx: Float = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(dp(8f))

    /** GPU-слой чёрного корпуса острова, капли и их метабол-слияния. */
    val metaballView = IslandMetaballBackgroundView(context)

    /** Контейнер содержимого главного корпуса с аппаратной обрезкой по ViewOutlineProvider. */
    val contentLayer = FrameLayout(context)

    /** Контейнер содержимого вторичной капли. */
    val dropletLayer = FrameLayout(context)

    /** Текущие экранные координаты корпуса и капли (без аллокаций). */
    val bodyRect = RectF()
    val dropletRect = RectF()

    private val tmpLegacyBody = RectF()
    private val tmpLegacyDrop = RectF()

    private var legacyChild: FluidCloudView? = null
    private var measuredCutoutY: Float = -1f
    private var cfg: FluidConfig = FluidConfig.current

    @Volatile private var screenInteractive = true
    private var mode: FluidMode = FluidMode.HIDDEN
    private var hasSecondaryDroplet = false
    private var shadeExpansion: Float = 0f
    private var shadeHidden = false
    private var panelHidden = false

    // Пружинная геометрия контейнера (используется в модульном режиме Commit 3+ и для плавного скрытия шторки)
    val spW = SpringFloat(0f, stiffness = 420f, dampingRatio = 0.80f, epsilon = 0.35f)
    val spH = SpringFloat(0f, stiffness = 420f, dampingRatio = 0.80f, epsilon = 0.35f)
    val spTop = SpringFloat(0f, stiffness = 420f, dampingRatio = 0.82f, epsilon = 0.35f)
    val spRad = SpringFloat(0f, stiffness = 420f, dampingRatio = 0.82f, epsilon = 0.35f)
    val spExp = SpringFloat(0f, stiffness = 360f, dampingRatio = 0.80f, epsilon = 0.004f)
    val spDrop = SpringFloat(0f, stiffness = 360f, dampingRatio = 0.76f, epsilon = 0.004f)
    val spBodyAlpha = SpringFloat(0f, stiffness = 340f, dampingRatio = 0.90f, epsilon = 0.005f)
    val spPressScale = SpringFloat(1f, stiffness = 560f, dampingRatio = 0.72f, epsilon = 0.002f)
    val spDragX = SpringFloat(0f, stiffness = 440f, dampingRatio = 0.82f, epsilon = 0.35f)
    val spDragY = SpringFloat(0f, stiffness = 440f, dampingRatio = 0.82f, epsilon = 0.35f)
    val spShadeAlpha = SpringFloat(1f, stiffness = 480f, dampingRatio = 0.92f, epsilon = 0.005f)

    // Коллбэки для контроллера слотов (Commit 3)
    var onExpandRequest: (() -> Unit)? = null
    var onCollapseRequest: (() -> Unit)? = null
    var onCycleStack: ((delta: Int) -> Unit)? = null
    var onDismissRequest: (() -> Unit)? = null
    var onBodyTap: (() -> Unit)? = null
    var onBodyLongPress: (() -> Unit)? = null
    var onDropletTap: (() -> Unit)? = null
    var onDropletLongPress: (() -> Unit)? = null
    var onGeometryChanged: ((body: RectF, drop: RectF, expandProgress: Float, dropProgress: Float) -> Unit)? = null

    private var currentRadiusPx: Float = 0f
    private var velocityTracker: VelocityTracker? = null
    private var trackingGesture = false
    private var gestureStartedOnDroplet = false
    private var gestureStartedOutside = false
    private var gestureDragging = false
    private var longPressFired = false
    private var downX = 0f
    private var downY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private val longPressTask = Runnable {
        if (!trackingGesture || gestureDragging || gestureStartedOutside) return@Runnable
        longPressFired = true
        spPressScale.target = 1f
        wakeDriver()
        if (gestureStartedOnDroplet) {
            taptic.switchActivity()
            onDropletLongPress?.invoke()
        } else if (mode == FluidMode.COMPACT) {
            taptic.expand()
            onBodyLongPress?.invoke() ?: onExpandRequest?.invoke()
        } else if (mode == FluidMode.EXPANDED) {
            taptic.tap()
            onBodyLongPress?.invoke()
        }
    }

    private val driver = SpringDriver { dt, _ -> stepSprings(dt) }

    private val bodyOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            if (bodyRect.width() <= 1f || bodyRect.height() <= 1f) {
                outline.setEmpty()
                return
            }
            val l = bodyRect.left.roundToInt()
            val t = bodyRect.top.roundToInt()
            val r = bodyRect.right.roundToInt().coerceAtLeast(l + 1)
            val b = bodyRect.bottom.roundToInt().coerceAtLeast(t + 1)
            val rad = currentRadiusPx.coerceIn(0f, min((r - l) * 0.5f, (b - t) * 0.5f))
            outline.setRoundRect(l, t, r, b, rad)
        }
    }

    init {
        clipChildren = false
        clipToPadding = false
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO

        addView(
            metaballView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        contentLayer.apply {
            clipChildren = true
            clipToPadding = false
            outlineProvider = bodyOutlineProvider
            clipToOutline = true
        }
        addView(
            contentLayer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        dropletLayer.apply {
            clipChildren = false
            clipToPadding = false
        }
        addView(
            dropletLayer,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    /**
     * Временный мост для Этапа 2: встраивает существующий [FluidCloudView] внутрь
     * [IslandHostContainer] в дереве SystemUI, отключая его WindowManager-костыль
     * OnComputeInternalInsetsListener. В Этапе 3 заменяется модульными карточками.
     */
    fun attachLegacyFluidView(fluidView: FluidCloudView) {
        if (legacyChild === fluidView && fluidView.parent === this) return
        detachLegacyFluidView()
        (fluidView.parent as? ViewGroup)?.removeView(fluidView)
        fluidView.embeddedInSystemUi = true
        legacyChild = fluidView
        metaballView.visibility = View.GONE
        contentLayer.visibility = View.GONE
        dropletLayer.visibility = View.GONE
        val lp = LayoutParams(
            LayoutParams.MATCH_PARENT,
            fluidView.recommendedWindowHeight().coerceAtLeast(1),
            Gravity.TOP or Gravity.START
        )
        addView(fluidView, lp)
        applyEffectiveVisibility()
    }

    fun detachLegacyFluidView() {
        val child = legacyChild ?: return
        legacyChild = null
        child.embeddedInSystemUi = false
        if (child.parent === this) {
            removeView(child)
        }
        metaballView.visibility = View.VISIBLE
        contentLayer.visibility = View.VISIBLE
        dropletLayer.visibility = View.VISIBLE
    }

    fun hasLegacyFluidView(): Boolean = legacyChild != null

    fun syncLegacyChildHeight() {
        val child = legacyChild ?: return
        val desiredH = child.recommendedWindowHeight().coerceAtLeast(1)
        val lp = child.layoutParams
        if (lp != null && lp.height != desiredH) {
            lp.height = desiredH
            child.layoutParams = lp
        }
    }

    fun applyConfig(newCfg: FluidConfig) {
        cfg = newCfg
        syncLegacyChildHeight()
        if (legacyChild == null && mode != FluidMode.HIDDEN) {
            updateModularGeometry()
        }
    }

    /**
     * Синхронизация видимости со шторкой уведомлений / Quick Settings SystemUI.
     * При expansion > 0.15f плавно скрывает остров.
     */
    fun setShadeExpansion(expansion: Float) {
        val clamped = if (expansion.isFinite()) expansion.coerceIn(0f, 1f) else 0f
        if (abs(shadeExpansion - clamped) < MAX_SHADE_FLICKER_EPS && shadeHidden == (clamped > SHADE_HIDE_THRESHOLD)) {
            return
        }
        shadeExpansion = clamped
        val shouldHide = clamped > SHADE_HIDE_THRESHOLD
        if (shadeHidden != shouldHide) {
            shadeHidden = shouldHide
            if (shouldHide) cancelGesture()
            applyEffectiveVisibility()
        }
    }

    /** Синхронизация с панелью One UI 8 Quick Panel. */
    fun setPanelHidden(hidden: Boolean) {
        if (panelHidden == hidden) return
        panelHidden = hidden
        if (hidden) cancelGesture()
        applyEffectiveVisibility()
    }

    fun isHiddenBySystemOverlay(): Boolean = shadeHidden || panelHidden

    fun setScreenInteractive(interactive: Boolean) {
        screenInteractive = interactive
        if (!interactive) {
            cancelGesture()
            driver.stop()
        } else if (needsSpringStep()) {
            wakeDriver()
        }
    }

    /**
     * Устанавливает целевую геометрию корпуса и капли в модульном режиме (Этап 3+).
     */
    fun setTargetState(
        newMode: FluidMode,
        targetWidthPx: Float,
        targetHeightPx: Float,
        targetRadiusPx: Float,
        showDroplet: Boolean = false
    ) {
        mode = newMode
        hasSecondaryDroplet = showDroplet && newMode == FluidMode.COMPACT
        val centerY = effectiveCenterY()
        val topTarget = if (newMode == FluidMode.EXPANDED) {
            (centerY - cfg.pillHeightPx * 0.5f).coerceAtLeast(dp(6f))
        } else {
            (centerY - targetHeightPx * 0.5f).coerceAtLeast(dp(4f))
        }

        spW.target = targetWidthPx.coerceAtLeast(0f)
        spH.target = targetHeightPx.coerceAtLeast(0f)
        spTop.target = topTarget
        spRad.target = targetRadiusPx.coerceAtLeast(0f)
        spExp.target = if (newMode == FluidMode.EXPANDED) 1f else 0f
        spDrop.target = if (hasSecondaryDroplet) 1f else 0f
        spBodyAlpha.target = if (newMode == FluidMode.HIDDEN) 0f else 1f

        if (newMode != FluidMode.HIDDEN && !isHiddenBySystemOverlay() && visibility != View.VISIBLE) {
            visibility = View.VISIBLE
        }
        wakeDriver()
    }

    private fun applyEffectiveVisibility() {
        val wantAlpha = if (shadeHidden || panelHidden) 0f else 1f
        spShadeAlpha.target = wantAlpha
        if (wantAlpha > 0.01f && visibility != View.VISIBLE) {
            visibility = View.VISIBLE
        }
        if (!screenInteractive) {
            spShadeAlpha.snapTo(wantAlpha)
            alpha = wantAlpha
            if (wantAlpha <= 0.01f) visibility = View.INVISIBLE
            return
        }
        wakeDriver()
    }

    private fun wakeDriver() {
        if (!screenInteractive || !isAttachedToWindow) return
        driver.wake()
    }

    private fun needsSpringStep(): Boolean {
        if (!spShadeAlpha.isSettled) return true
        if (legacyChild != null) return false
        return !spW.isSettled ||
            !spH.isSettled ||
            !spTop.isSettled ||
            !spRad.isSettled ||
            !spExp.isSettled ||
            !spDrop.isSettled ||
            !spBodyAlpha.isSettled ||
            !spPressScale.isSettled ||
            !spDragX.isSettled ||
            !spDragY.isSettled
    }

    private fun stepSprings(dt: Float): Boolean {
        if (!screenInteractive || !isAttachedToWindow) return false
        var active = spShadeAlpha.step(dt)
        val effAlpha = spShadeAlpha.value.coerceIn(0f, 1f)
        alpha = effAlpha
        if (effAlpha <= 0.01f && spShadeAlpha.target <= 0.01f) {
            if (visibility != View.INVISIBLE) visibility = View.INVISIBLE
        } else if (visibility != View.VISIBLE && (legacyChild != null || mode != FluidMode.HIDDEN)) {
            visibility = View.VISIBLE
        }

        if (legacyChild != null) {
            return active
        }

        active = spW.step(dt) || active
        active = spH.step(dt) || active
        active = spTop.step(dt) || active
        active = spRad.step(dt) || active
        active = spExp.step(dt) || active
        active = spDrop.step(dt) || active
        active = spBodyAlpha.step(dt) || active
        active = spPressScale.step(dt) || active
        active = spDragX.step(dt) || active
        active = spDragY.step(dt) || active

        updateModularGeometry()

        if (!active && mode == FluidMode.HIDDEN && spBodyAlpha.value <= 0.01f) {
            if (visibility != View.INVISIBLE) visibility = View.INVISIBLE
        }
        return active
    }

    private fun updateModularGeometry() {
        val viewW = (if (width > 0) width else resources.displayMetrics.widthPixels).toFloat()
        val cx = viewW * 0.5f + spDragX.value
        val curW = (spW.value * spPressScale.value).coerceAtLeast(0f)
        val curH = (spH.value * spPressScale.value).coerceAtLeast(0f)
        val top = (spTop.value + spDragY.value).coerceAtLeast(dp(2f))
        currentRadiusPx = spRad.value.coerceIn(0f, min(curW, curH) * 0.5f)

        bodyRect.set(cx - curW * 0.5f, top, cx + curW * 0.5f, top + curH)

        val dropP = spDrop.value.coerceIn(0f, 1f)
        val portraitRefW = min(
            resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels
        ).coerceAtLeast(1)
        val dropGap = TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_DROPLET_GAP_PT, portraitRefW)
        val dropDia = (curH * dropP).coerceAtLeast(0f)
        val dropRadius = dropDia * 0.5f
        val dropCx = if (dropRadius > 0.5f) {
            bodyRect.right + dropGap * dropP + dropRadius
        } else 0f
        val dropCy = bodyRect.centerY()
        if (dropRadius > 0.5f) {
            dropletRect.set(dropCx - dropRadius, dropCy - dropRadius, dropCx + dropRadius, dropCy + dropRadius)
        } else {
            dropletRect.setEmpty()
        }

        val smoothK = if (dropRadius > 0.5f) {
            val bridgeFactor = (1f - abs(dropP * 2f - 1f)).coerceIn(0f, 1f)
            dp(14f) * bridgeFactor + dp(3.5f) * dropP
        } else 0f

        metaballView.updateGeometry(
            left = bodyRect.left,
            top = bodyRect.top,
            right = bodyRect.right,
            bottom = bodyRect.bottom,
            radius = currentRadiusPx,
            dropCx = dropCx,
            dropCy = dropCy,
            dropRadius = dropRadius,
            smoothK = smoothK,
            alpha = spBodyAlpha.value.coerceIn(0f, 1f),
            rimAlpha = 0.12f
        )

        contentLayer.invalidateOutline()
        onGeometryChanged?.invoke(bodyRect, dropletRect, spExp.value.coerceIn(0f, 1f), dropP)
    }

    private fun effectiveCenterY(): Float {
        return if (cfg.autoCutoutAlign && measuredCutoutY > 0f) {
            measuredCutoutY
        } else {
            cfg.centerYPx.toFloat()
        }
    }

    private fun isPointInHitRect(x: Float, y: Float, rect: RectF, padPx: Float): Boolean {
        if (rect.isEmpty) return false
        return x >= rect.left - padPx &&
            x <= rect.right + padPx &&
            y >= rect.top - padPx &&
            y <= rect.bottom + padPx
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (visibility != View.VISIBLE || alpha <= 0.02f || isHiddenBySystemOverlay()) {
            return false
        }

        val legacy = legacyChild
        if (legacy != null) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                val curMode = legacy.copyTouchBounds(tmpLegacyBody, tmpLegacyDrop)
                if (curMode == FluidMode.HIDDEN && tmpLegacyBody.isEmpty) {
                    return false
                }
                val pad = dp(10f)
                val inBody = isPointInHitRect(ev.x, ev.y, tmpLegacyBody, pad)
                val inDrop = isPointInHitRect(ev.x, ev.y, tmpLegacyDrop, pad)
                if (!inBody && !inDrop && curMode != FluidMode.EXPANDED) {
                    return false
                }
            }
            return super.dispatchTouchEvent(ev)
        }

        return handleModularTouch(ev)
    }

    private fun handleModularTouch(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        val pad = dp(10f)
        val x = ev.x
        val y = ev.y

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                if (mode == FluidMode.HIDDEN) return false
                val inBody = isPointInHitRect(x, y, bodyRect, pad)
                val inDrop = isPointInHitRect(x, y, dropletRect, pad)
                if (!inBody && !inDrop && mode != FluidMode.EXPANDED) {
                    return false
                }
                trackingGesture = true
                gestureStartedOnDroplet = inDrop && !inBody
                gestureStartedOutside = !inBody && !inDrop
                gestureDragging = false
                longPressFired = false
                downX = x
                downY = y
                activePointerId = ev.getPointerId(0)

                recycleVelocityTracker()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }

                if (!gestureStartedOutside) {
                    spPressScale.target = 0.965f
                    wakeDriver()
                    mainHandler.removeCallbacks(longPressTask)
                    mainHandler.postDelayed(longPressTask, LONG_PRESS_TIMEOUT_MS)
                }

                // Даём дочерним кнопкам (в EXPANDED) получить событие, если касание внутри корпуса
                if (mode == FluidMode.EXPANDED && inBody) {
                    super.dispatchTouchEvent(ev)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!trackingGesture) return false
                velocityTracker?.addMovement(ev)
                val dx = x - downX
                val dy = y - downY

                if (!gestureDragging && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                    gestureDragging = true
                    mainHandler.removeCallbacks(longPressTask)
                    spPressScale.target = 1f
                    if (mode == FluidMode.EXPANDED) {
                        val cancelEv = MotionEvent.obtain(ev).apply { this.action = MotionEvent.ACTION_CANCEL }
                        super.dispatchTouchEvent(cancelEv)
                        cancelEv.recycle()
                    }
                }

                if (gestureDragging && !gestureStartedOutside) {
                    val dampX = (dx * 0.28f).coerceIn(-dp(36f), dp(36f))
                    val dampY = if (mode == FluidMode.COMPACT) {
                        (dy * 0.30f).coerceIn(-dp(18f), dp(42f))
                    } else {
                        (dy * 0.30f).coerceIn(-dp(42f), dp(18f))
                    }
                    spDragX.target = dampX
                    spDragY.target = dampY
                    wakeDriver()
                } else if (mode == FluidMode.EXPANDED && !gestureStartedOutside) {
                    super.dispatchTouchEvent(ev)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!trackingGesture) return false
                velocityTracker?.addMovement(ev)
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.getXVelocity(activePointerId) ?: 0f
                val vy = velocityTracker?.getYVelocity(activePointerId) ?: 0f
                val dx = x - downX
                val dy = y - downY

                val wasDragging = gestureDragging
                val wasLongPress = longPressFired
                val onDrop = gestureStartedOnDroplet
                val outside = gestureStartedOutside

                if (!wasDragging && mode == FluidMode.EXPANDED && !outside) {
                    val childHandled = super.dispatchTouchEvent(ev)
                    finishGestureSprings()
                    if (childHandled) return true
                }

                finishGestureSprings()

                if (wasLongPress) return true

                if (outside && mode == FluidMode.EXPANDED) {
                    taptic.collapse()
                    onCollapseRequest?.invoke()
                    return true
                }

                if (wasDragging) {
                    handleInertialRelease(dx, dy, vx, vy)
                } else {
                    if (onDrop) {
                        taptic.switchActivity()
                        onDropletTap?.invoke()
                    } else {
                        taptic.tap()
                        onBodyTap?.invoke()
                    }
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (!trackingGesture) return false
                if (mode == FluidMode.EXPANDED && !gestureStartedOutside) {
                    super.dispatchTouchEvent(ev)
                }
                cancelGesture()
                return true
            }

            else -> return trackingGesture
        }
    }

    private fun handleInertialRelease(dx: Float, dy: Float, vx: Float, vy: Float) {
        val expandDist = dp(26f)
        val collapseDist = dp(28f)
        val swipeDist = dp(42f)
        val expandVel = dp(EXPAND_VELOCITY_DP_S)
        val collapseVel = dp(COLLAPSE_VELOCITY_DP_S)
        val swipeVel = dp(SWIPE_VELOCITY_DP_S)

        val mostlyVertical = abs(dy) >= abs(dx) * 0.9f || abs(vy) > abs(vx) * 1.15f
        if (mostlyVertical) {
            if (mode == FluidMode.COMPACT && (dy > expandDist || vy > expandVel)) {
                taptic.expand()
                onExpandRequest?.invoke()
                return
            }
            if (mode == FluidMode.EXPANDED && (dy < -collapseDist || vy < -collapseVel)) {
                taptic.collapse()
                onCollapseRequest?.invoke()
                return
            }
            if (mode == FluidMode.COMPACT && (dy < -collapseDist || vy < -collapseVel)) {
                taptic.collapse()
                onDismissRequest?.invoke()
                return
            }
        } else {
            if (abs(dx) > swipeDist || abs(vx) > swipeVel) {
                val delta = if (dx < 0f || vx < -swipeVel) 1 else -1
                taptic.switchActivity()
                onCycleStack?.invoke(delta)
                return
            }
        }
    }

    private fun finishGestureSprings() {
        mainHandler.removeCallbacks(longPressTask)
        recycleVelocityTracker()
        trackingGesture = false
        gestureDragging = false
        gestureStartedOnDroplet = false
        gestureStartedOutside = false
        longPressFired = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        spPressScale.target = 1f
        spDragX.target = 0f
        spDragY.target = 0f
        wakeDriver()
    }

    private fun cancelGesture() {
        mainHandler.removeCallbacks(longPressTask)
        recycleVelocityTracker()
        trackingGesture = false
        gestureDragging = false
        gestureStartedOnDroplet = false
        gestureStartedOutside = false
        longPressFired = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        spPressScale.target = 1f
        spDragX.target = 0f
        spDragY.target = 0f
        if (screenInteractive && isAttachedToWindow) {
            wakeDriver()
        } else {
            spPressScale.snapTo(1f)
            spDragX.snapTo(0f)
            spDragY.snapTo(0f)
        }
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val res = super.onApplyWindowInsets(insets)
        val screenW = (if (width > 0) width else resources.displayMetrics.widthPixels).coerceAtLeast(1)
        val m = TapasDeviceProfile.measureCutout(insets.displayCutout, screenW, cfg.centerYPx)
        measuredCutoutY = if (m.detected) m.centerYPx else -1f
        if (legacyChild == null && mode != FluidMode.HIDDEN) {
            updateModularGeometry()
        }
        return res
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        syncLegacyChildHeight()
        if (legacyChild == null && mode != FluidMode.HIDDEN) {
            updateModularGeometry()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        runCatching {
            val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(1)
            val m = TapasDeviceProfile.measureCutout(rootWindowInsets?.displayCutout, screenW, cfg.centerYPx)
            if (m.detected) measuredCutoutY = m.centerYPx
        }
        applyEffectiveVisibility()
        Log.i(TAG, "IslandHostContainer attached to SystemUI view hierarchy")
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelGesture()
        driver.stop()
    }
}
