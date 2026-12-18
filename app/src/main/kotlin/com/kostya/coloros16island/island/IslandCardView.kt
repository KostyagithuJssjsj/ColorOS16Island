package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.AppleCamlEngine
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidAction
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.SpringDriver
import com.kostya.coloros16island.TapasDeviceProfile
import com.kostya.coloros16island.TapticEngine
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Единый контракт для всех модульных карточек Dynamic Island (Этап 3).
 * Каждая карточка отвечает за свой тип события и выполняет настоящий
 * shared-element морфинг через [setExpandProgress] (0f = COMPACT, 1f = EXPANDED).
 */
interface IslandCardView {
    val cardView: View

    fun bind(event: FluidEvent)
    fun updateInPlace(event: FluidEvent)
    fun setExpandProgress(progress: Float)
    fun onContainerGeometryChanged(bodyWidthPx: Float, bodyHeightPx: Float, expandProgress: Float)
    fun onScreenInteractive(interactive: Boolean)
    fun targetCompactWidthPx(portraitRefW: Int, cfg: FluidConfig): Float
    fun targetExpandedHeightPx(portraitRefW: Int, cfg: FluidConfig): Float

    fun updateAudioSpectrum(bands: FloatArray, energy: Float, beat: Float, spark: Float) {}
}

/**
 * Базовый класс модульной карточки с общими хелперами dp/pt, форматтером времени
 * и фабрикой нативных iOS-кнопок действий.
 */
abstract class BaseIslandCardView(context: Context) : FrameLayout(context), IslandCardView {

    override val cardView: View get() = this

    protected val density: Float = resources.displayMetrics.density.coerceAtLeast(1f)
    protected val taptic: TapticEngine = TapticEngine(context)

    protected var currentEvent: FluidEvent? = null
    protected var currentExpandProgress: Float = 0f
    protected var screenInteractive: Boolean = true

    var onActionClicked: ((FluidEvent, FluidAction) -> Unit)? = null
    var onOpenClicked: ((FluidEvent) -> Unit)? = null

    init {
        clipChildren = false
        clipToPadding = false
    }

    protected fun dp(v: Float): Float = v * density
    protected fun dpInt(v: Float): Int = (v * density).roundToInt()

    protected fun pt(ptVal: Float, portraitRefW: Int): Float =
        TapasDeviceProfile.ptToPx(ptVal, portraitRefW.coerceAtLeast(1))

    protected fun portraitWidthPx(): Int =
        min(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels).coerceAtLeast(1)

    protected fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    protected fun smoothAlpha(p: Float, start: Float, end: Float): Float {
        if (end <= start) return if (p >= end) 1f else 0f
        return ((p - start) / (end - start)).coerceIn(0f, 1f)
    }

    override fun onContainerGeometryChanged(bodyWidthPx: Float, bodyHeightPx: Float, expandProgress: Float) {
        setExpandProgress(expandProgress)
    }

    override fun onScreenInteractive(interactive: Boolean) {
        screenInteractive = interactive
    }

    protected fun populateActionButtons(container: LinearLayout, event: FluidEvent, maxButtons: Int = 3) {
        container.removeAllViews()
        val actions = event.actions.take(maxButtons)
        if (actions.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        val gap = dpInt(8f)
        val btnHeight = dpInt(40f)
        actions.forEachIndexed { idx, action ->
            val btn = TextView(context).apply {
                text = action.label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = ColorOSAssets.sansBold
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dpInt(14f), 0, dpInt(14f), 0)

                val bgColor = when (action.style) {
                    1 -> ColorOSAssets.COLOR_CALL_GREEN
                    2 -> ColorOSAssets.COLOR_CALL_RED
                    3 -> ColorOSAssets.COLOR_TIMER_ORANGE
                    else -> ColorOSAssets.COLOR_IOS_BUTTON_DARK
                }
                val txtColor = if (action.style == 3) Color.BLACK else Color.WHITE
                setTextColor(txtColor)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(20f)
                    setColor(bgColor)
                }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    taptic.impact()
                    onActionClicked?.invoke(event, action)
                }
            }
            val lp = LinearLayout.LayoutParams(0, btnHeight, 1f).apply {
                if (idx > 0) marginStart = gap
            }
            container.addView(btn, lp)
        }
    }

    companion object {
        fun formatDurationMs(ms: Long): String {
            val totalSec = (ms.coerceAtLeast(0L) / 1000L)
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0L) {
                String.format("%d:%02d:%02d", h, m, s)
            } else {
                String.format("%d:%02d", m, s)
            }
        }
    }
}

/**
 * Лёгкий View для воспроизведения портированных Apple CoreAnimation пакетов (.ca/main.caml).
 * Полностью останавливает [SpringDriver] при SCREEN_OFF, скрытии или отсоединении от окна.
 */
class CamlAssetView(context: Context) : View(context) {

    private var currentPkgName: String? = null
    private var instance: AppleCamlEngine.CamlInstance? = null
    private val dstRect = RectF()
    private var screenInteractive = true
    private var drawAlpha = 1f

    private val driver = SpringDriver { dt, _ ->
        val inst = instance ?: return@SpringDriver false
        if (!screenInteractive || !isAttachedToWindow || visibility != View.VISIBLE) {
            return@SpringDriver false
        }
        val keepGoing = inst.step(dt)
        invalidate()
        keepGoing
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun loadPackage(packageName: String, initialState: String? = null, animated: Boolean = true): Boolean {
        if (currentPkgName != packageName || instance == null) {
            currentPkgName = packageName
            instance = ColorOSAssets.createCamlInstance(packageName, context)
        }
        val inst = instance ?: return false
        if (initialState != null) {
            inst.setState(initialState, animated = animated)
        }
        wakeIfActive()
        invalidate()
        return true
    }

    fun setState(stateName: String, animated: Boolean = true) {
        val inst = instance ?: return
        inst.setState(stateName, animated = animated)
        wakeIfActive()
        invalidate()
    }

    fun setDynamicValue(targetId: String, keyPath: String, value: Any) {
        val inst = instance ?: return
        inst.setDynamicValue(targetId, keyPath, value)
        invalidate()
    }

    fun setRenderAlpha(a: Float) {
        val clamped = a.coerceIn(0f, 1f)
        if (abs(drawAlpha - clamped) > 0.005f) {
            drawAlpha = clamped
            invalidate()
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        screenInteractive = interactive
        if (!interactive) {
            driver.stop()
        } else {
            wakeIfActive()
        }
    }

    fun hasPackage(): Boolean = instance != null

    private fun wakeIfActive() {
        if (instance != null && screenInteractive && isAttachedToWindow && visibility == View.VISIBLE) {
            driver.wake()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != View.VISIBLE) {
            driver.stop()
        } else {
            wakeIfActive()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        wakeIfActive()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        driver.stop()
    }

    override fun onDraw(canvas: Canvas) {
        val inst = instance ?: return
        if (width <= 0 || height <= 0 || drawAlpha <= 0.01f) return
        dstRect.set(0f, 0f, width.toFloat(), height.toFloat())
        inst.draw(canvas, dstRect, drawAlpha)
    }
}

/**
 * 6-полосный iOS-эквалайзер для музыкальной карточки и вторичной капли (0 аллокаций на кадр).
 */
class SpectrumBarsView(context: Context, private val barCount: Int = 6) : View(context) {

    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ColorOSAssets.COLOR_RING_ACCENT
    }
    private val levels = FloatArray(barCount) { 0.22f }
    private val barRect = RectF()
    private var playing = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun setAccentColor(color: Int) {
        if (paint.color != color) {
            paint.color = color
            invalidate()
        }
    }

    fun setPlaying(isPlaying: Boolean) {
        if (playing == isPlaying) return
        playing = isPlaying
        if (!isPlaying) {
            for (i in levels.indices) levels[i] = 0.20f
        }
        invalidate()
    }

    fun updateSpectrum(bands: FloatArray) {
        if (!playing || bands.isEmpty()) return
        for (i in levels.indices) {
            val srcIdx = (i * bands.size / barCount).coerceIn(0, bands.lastIndex)
            val target = bands[srcIdx].coerceIn(0.18f, 1f)
            levels[i] = levels[i] * 0.45f + target * 0.55f
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        val gap = (1.8f * density).coerceAtLeast(1.5f)
        val barW = ((w - gap * (barCount - 1)) / barCount).coerceAtLeast(2f)
        val rad = barW * 0.5f
        val minH = (barW * 1.15f).coerceAtMost(h)

        for (i in 0 until barCount) {
            val lvl = if (playing) levels[i] else 0.20f
            val bh = (minH + (h - minH) * lvl).coerceIn(minH, h)
            val left = i * (barW + gap)
            val top = (h - bh) * 0.5f
            barRect.set(left, top, left + barW, top + bh)
            canvas.drawRoundRect(barRect, rad, rad, paint)
        }
    }
}
