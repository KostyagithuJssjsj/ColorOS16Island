package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.AppleCamlEngine
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidAction
import com.kostya.coloros16island.FluidEvent
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Базовый класс модульных карточек Dynamic Island.
 *
 * Архитектурный принцип (Zero-Jank 120Hz):
 * - Все дочерние View создаются один раз и размещаются в фиксированных границах [BaseIslandCardView].
 * - В [onMorphFrame] изменяются ТОЛЬКО GPU-свойства (`translationX/Y`, `scaleX/Y`, `alpha`, `visibility`).
 * - Никаких `requestLayout()` или пересоздания `LayoutParams` в 120Hz-цикле анимации!
 */
abstract class BaseIslandCardView(context: Context) : FrameLayout(context) {

    var onTriggerAction: ((FluidEvent, FluidAction) -> Unit)? = null
    var onOpenEvent: ((FluidEvent) -> Unit)? = null
    var onMediaControl: ((cmd: String) -> Unit)? = null
    var onMediaSeek: ((targetMs: Long) -> Unit)? = null
    var onHapticTick: (() -> Unit)? = null

    protected var boundEvent: FluidEvent? = null
    protected var isScreenOnNow: Boolean = true
    protected var lastExpandProgress: Float = 0f
    protected var lastCurW: Float = 0f
    protected var lastCurH: Float = 0f
    protected var lastCamClearHalfW: Float = 0f

    protected val density: Float
        get() = resources.displayMetrics.density.coerceAtLeast(1f)

    protected fun dp(v: Float): Float = v * density
    protected fun dpInt(v: Float): Int = (v * density + 0.5f).toInt()

    init {
        clipChildren = false
        clipToPadding = false
        isClickable = false
        isFocusable = false
    }

    abstract fun bind(event: FluidEvent, isUpdateInPlace: Boolean)

    open fun unbind() {
        boundEvent = null
    }

    /**
     * Обновляет позиции/масштаб/прозрачность элементов при 120Hz пружинном морфинге.
     * Координатная система [BaseIslandCardView]:
     * - ширина View = `expandedWidthPx`, высота View = `maxExpandedHeightPx`
     * - живая капсула всегда отцентрирована по X внутри View:
     *   `bodyLeft = (width - curW) * 0.5f`, `bodyRight = bodyLeft + curW`, `bodyTop = 0f`, `bodyBottom = curH`.
     */
    abstract fun onMorphFrame(
        curW: Float,
        curH: Float,
        expandProgress: Float,
        cameraClearanceHalfW: Float
    )

    open fun onClockTick() {}

    open fun setScreenOn(on: Boolean) {
        isScreenOnNow = on
    }

    open fun setSpectrumLevels(levels: FloatArray) {}

    protected fun bodyLeftLocal(curW: Float): Float {
        val w = if (width > 0) width.toFloat() else curW
        return (w - curW) * 0.5f
    }

    protected fun setViewVisible(v: View, visible: Boolean) {
        val target = if (visible) View.VISIBLE else View.INVISIBLE
        if (v.visibility != target) v.visibility = target
    }

    protected fun applyPressFeedback(v: View, onClick: () -> Unit) {
        v.isClickable = true
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.animate().cancel()
                    view.animate().scaleX(0.90f).scaleY(0.90f).setDuration(80L).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.animate().cancel()
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                }
            }
            false
        }
        v.setOnClickListener {
            onHapticTick?.invoke()
            onClick()
        }
    }

    protected fun buildActionSignature(actions: List<FluidAction>): String {
        if (actions.isEmpty()) return ""
        val sb = StringBuilder(actions.size * 16)
        for (a in actions) {
            sb.append(a.label).append('|').append(a.style).append('|').append(a.customActionId ?: "").append(';')
        }
        return sb.toString()
    }

    protected fun actionBgColor(style: Int): Int = when (style) {
        1 -> ColorOSAssets.COLOR_CALL_GREEN
        2 -> ColorOSAssets.COLOR_CALL_RED
        3 -> ColorOSAssets.COLOR_TORCH_AMBER
        else -> ColorOSAssets.COLOR_IOS_BUTTON_DARK
    }

    protected fun actionFgColor(style: Int): Int = when (style) {
        3 -> Color.BLACK
        else -> Color.WHITE
    }

    protected fun createIosPillButton(action: FluidAction, ev: FluidEvent, heightDp: Float = 36f): TextView {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(heightDp * 0.5f)
            setColor(actionBgColor(action.style))
        }
        return TextView(context).apply {
            text = action.label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = ColorOSAssets.sansBold
            setTextColor(actionFgColor(action.style))
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            background = bg
            setPadding(dpInt(14f), 0, dpInt(14f), 0)
            applyPressFeedback(this) {
                onTriggerAction?.invoke(ev, action)
            }
        }
    }

    protected fun createIosCircleActionButton(
        action: FluidAction,
        ev: FluidEvent,
        sizeDp: Float = 44f,
        iconDrawable: Drawable? = null,
        fallbackGlyph: String = ""
    ): FrameLayout {
        val sizePx = dpInt(sizeDp)
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(actionBgColor(action.style))
        }
        val box = FrameLayout(context).apply {
            background = bg
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        }
        if (iconDrawable != null) {
            val iconSize = dpInt(sizeDp * 0.48f)
            val iv = ImageView(context).apply {
                val mutated = iconDrawable.constantState?.newDrawable(resources)?.mutate() ?: iconDrawable.mutate()
                mutated.setTint(actionFgColor(action.style))
                setImageDrawable(mutated)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            box.addView(iv, LayoutParams(iconSize, iconSize, Gravity.CENTER))
        } else {
            val tv = TextView(context).apply {
                text = fallbackGlyph.ifEmpty { action.label.take(4) }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (fallbackGlyph.length <= 2) 16f else 11.5f)
                typeface = ColorOSAssets.sansBold
                setTextColor(actionFgColor(action.style))
                gravity = Gravity.CENTER
                maxLines = 1
            }
            box.addView(tv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        }
        applyPressFeedback(box) {
            onTriggerAction?.invoke(ev, action)
        }
        return box
    }

    companion object {
        fun formatTimeMs(ms: Long): String {
            val totalSec = (ms.coerceAtLeast(0L) / 1000L)
            val hours = totalSec / 3600L
            val mins = (totalSec % 3600L) / 60L
            val secs = totalSec % 60L
            return if (hours > 0L) {
                String.format("%d:%02d:%02d", hours, mins, secs)
            } else {
                String.format("%d:%02d", mins, secs)
            }
        }

        fun formatChronometer(ev: FluidEvent): String {
            if (!ev.chronometerEnabled || ev.chronometerBaseEpochMs <= 0L) {
                return ev.badge.ifBlank { "" }
            }
            val now = System.currentTimeMillis()
            val diff = if (ev.chronometerCountDown) {
                (ev.chronometerBaseEpochMs - now).coerceAtLeast(0L)
            } else {
                (now - ev.chronometerBaseEpochMs).coerceAtLeast(0L)
            }
            return formatTimeMs(diff)
        }
    }
}

/**
 * Нативный View-хост для Apple CoreAnimation (.ca/main.caml).
 * Работает на Choreographer только пока View прикреплён, видим, экран включён и анимация активна.
 */
class CamlIconView(context: Context) : View(context) {

    private var instance: AppleCamlEngine.CamlInstance? = null
    private var running = false
    private var screenOn = true
    private var lastFrameNs = 0L
    private val dstRect = RectF()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val inst = instance
            if (inst == null || !isAttachedToWindow || visibility != VISIBLE || alpha <= 0.01f || !screenOn) {
                running = false
                lastFrameNs = 0L
                return
            }
            val dt = if (lastFrameNs == 0L) {
                1f / 60f
            } else {
                ((frameTimeNanos - lastFrameNs) * 1e-9f).coerceIn(0.001f, 0.05f)
            }
            lastFrameNs = frameTimeNanos
            val stillMoving = runCatching { inst.step(dt) }.getOrDefault(false)
            invalidate()
            if (stillMoving) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                running = false
                lastFrameNs = 0L
            }
        }
    }

    fun setInstance(inst: AppleCamlEngine.CamlInstance?) {
        if (instance === inst) {
            wake()
            return
        }
        instance = inst
        invalidate()
        wake()
    }

    fun getInstance(): AppleCamlEngine.CamlInstance? = instance

    fun wake() {
        val inst = instance ?: return
        if (!isAttachedToWindow || visibility != VISIBLE || !screenOn) return
        invalidate()
        if (!running && inst.isAnimating()) {
            running = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    fun setScreenOn(on: Boolean) {
        if (screenOn == on) return
        screenOn = on
        if (!on) {
            stopLoop()
        } else {
            wake()
        }
    }

    private fun stopLoop() {
        if (running) {
            running = false
            lastFrameNs = 0L
            runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) wake() else stopLoop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        wake()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val inst = instance ?: return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 1f || h <= 1f) return
        dstRect.set(0f, 0f, w, h)
        runCatching {
            inst.draw(canvas, dstRect, 1f)
        }
        if (screenOn && isAttachedToWindow && visibility == VISIBLE && alpha > 0.01f && !running && inst.isAnimating()) {
            wake()
        }
    }
}

/**
 * Скруглённая обложка / иконка приложения с аппаратным Outline clip (без BitmapShader на каждый кадр).
 */
class RoundedArtworkView(context: Context) : View(context) {

    private var bitmap: Bitmap? = null
    private var drawable: Drawable? = null
    private var placeholderColor: Int = ColorOSAssets.COLOR_IOS_BUTTON_DARK
    private var cornerRadiusPx: Float = 0f

    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dstRect = RectF()
    private val srcRect = android.graphics.Rect()

    init {
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val r = cornerRadiusPx.coerceIn(0f, min(view.width, view.height) * 0.5f)
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
    }

    fun setCornerRadiusPx(r: Float) {
        if (abs(cornerRadiusPx - r) > 0.25f) {
            cornerRadiusPx = r
            invalidateOutline()
        }
    }

    fun setArtwork(bmp: Bitmap?, fallbackDrawable: Drawable?, accent: Int = ColorOSAssets.COLOR_IOS_BUTTON_DARK) {
        val safeBmp = if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) bmp else null
        if (bitmap === safeBmp && drawable === fallbackDrawable && placeholderColor == accent) return
        bitmap = safeBmp
        drawable = fallbackDrawable
        placeholderColor = accent
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) {
            val bw = bmp.width.toFloat()
            val bh = bmp.height.toFloat()
            val scale = max(w / bw, h / bh)
            val cropW = (w / scale).toInt().coerceIn(1, bmp.width)
            val cropH = (h / scale).toInt().coerceIn(1, bmp.height)
            val left = ((bmp.width - cropW) / 2).coerceAtLeast(0)
            val top = ((bmp.height - cropH) / 2).coerceAtLeast(0)
            srcRect.set(left, top, left + cropW, top + cropH)
            dstRect.set(0f, 0f, w, h)
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
            return
        }

        val d = drawable
        if (d != null) {
            bgPaint.color = 0x22FFFFFF
            canvas.drawRect(0f, 0f, w, h, bgPaint)
            val pad = (min(w, h) * 0.12f).toInt()
            d.setBounds(pad, pad, width - pad, height - pad)
            d.draw(canvas)
            return
        }

        bgPaint.color = ColorOSAssets.darkTintFromAccent(placeholderColor)
        canvas.drawRect(0f, 0f, w, h, bgPaint)
    }
}

/**
 * 6-полосный iOS-эквалайзер Dynamic Island с плавным затуханием, реальным спектром и органическим фолбэком.
 */
class AudioWaveformView(context: Context) : View(context) {

    private val barCount = 6
    private val displayBars = FloatArray(barCount) { 0.18f }
    private val targetBars = FloatArray(barCount) { 0.18f }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private var playing = false
    private var screenOn = true
    private var running = false
    private var phase = 0f
    private var lastFrameNs = 0L
    private var lastSpectrumMs = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (!isAttachedToWindow || visibility != VISIBLE || alpha <= 0.01f || !screenOn) {
                running = false
                lastFrameNs = 0L
                return
            }
            val dt = if (lastFrameNs == 0L) 1f / 60f else ((frameTimeNanos - lastFrameNs) * 1e-9f).coerceIn(0.001f, 0.05f)
            lastFrameNs = frameTimeNanos

            val nowMs = SystemClock.uptimeMillis()
            val hasFreshSpectrum = playing && (nowMs - lastSpectrumMs < 350L)
            if (playing) {
                phase += dt * 7.2f
            }

            var moving = playing
            val smooth = (1f - kotlin.math.exp(-dt * 18f))
            for (i in 0 until barCount) {
                val target = when {
                    !playing -> 0.16f
                    hasFreshSpectrum -> targetBars[i].coerceIn(0.18f, 1.0f)
                    else -> {
                        val s1 = sin(phase + i * 1.18f) * 0.5f + 0.5f
                        val s2 = sin(phase * 1.67f + i * 2.05f) * 0.5f + 0.5f
                        val centerWeight = 1f - abs(i - 2.5f) * 0.14f
                        (0.22f + (s1 * 0.52f + s2 * 0.36f) * centerWeight).coerceIn(0.18f, 0.96f)
                    }
                }
                displayBars[i] += (target - displayBars[i]) * smooth
                if (abs(displayBars[i] - target) > 0.008f) moving = true
            }
            invalidate()

            if (moving) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                running = false
                lastFrameNs = 0L
            }
        }
    }

    fun setBarColor(color: Int) {
        if (paint.color != color) {
            paint.color = color
            invalidate()
        }
    }

    fun setPlaying(isPlaying: Boolean) {
        if (playing == isPlaying) return
        playing = isPlaying
        if (isPlaying) {
            wake()
        } else {
            wake() // плавно опустить полоски в состояние покоя
        }
    }

    fun setLevels(levels: FloatArray) {
        val count = min(barCount, levels.size)
        for (i in 0 until count) {
            targetBars[i] = levels[i].coerceIn(0.16f, 1.0f)
        }
        lastSpectrumMs = SystemClock.uptimeMillis()
        if (playing) wake()
    }

    fun setScreenOn(on: Boolean) {
        screenOn = on
        if (!on) stopLoop() else if (playing) wake()
    }

    private fun wake() {
        if (!isAttachedToWindow || visibility != VISIBLE || !screenOn) return
        if (!running) {
            running = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    private fun stopLoop() {
        if (running) {
            running = false
            lastFrameNs = 0L
            runCatching { Choreographer.getInstance().removeFrameCallback(frameCallback) }
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && playing) wake() else if (visibility != VISIBLE) stopLoop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (playing) wake()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 2f || h <= 2f) return

        val gap = (w * 0.085f).coerceAtLeast(1.5f)
        val barW = ((w - gap * (barCount - 1)) / barCount).coerceAtLeast(2f)
        val totalW = barW * barCount + gap * (barCount - 1)
        var x = (w - totalW) * 0.5f
        val r = barW * 0.5f
        val cy = h * 0.5f

        for (i in 0 until barCount) {
            val barH = (h * displayBars[i]).coerceIn(barW, h)
            val top = cy - barH * 0.5f
            canvas.drawRoundRect(x, top, x + barW, top + barH, r, r, paint)
            x += barW + gap
        }
    }
}
