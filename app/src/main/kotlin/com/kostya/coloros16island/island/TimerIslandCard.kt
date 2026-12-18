package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidType
import com.kostya.coloros16island.TapasDeviceProfile
import kotlin.math.roundToInt

/**
 * Модульная карточка таймера, секундомера и записи экрана/голоса
 * ([FluidType.TIMER], [FluidType.RECORDING]).
 *  - Живой отсчёт времени (1 раз в секунду, полностью останавливается при SCREEN_OFF / detach).
 *  - Apple CoreAnimation [ColorOSAssets.CA_AUDIO_RECORDING] для записи или кольцевой индикатор
 *    для таймера/секундомера.
 *  - Нативные кнопки Пауза / Стоп / Возобновить в EXPANDED.
 */
class TimerIslandCard(context: Context) : BaseIslandCardView(context) {

    private val handler = Handler(Looper.getMainLooper())
    private val glyphExpandedPx = dpInt(42f)
    private val glyphCompactPx = dp(24f)

    private val glyphHolder = FrameLayout(context).apply {
        pivotX = 0f
        pivotY = 0f
    }

    private val recordingCaml = CamlAssetView(context)
    private val timerRingView = TimerRingGlyphView(context)

    private val compactTimeView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TIMER_ORANGE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = ColorOSAssets.chargeFont
        maxLines = 1
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }

    private val titleView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansMedium
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val bigTimeView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TIMER_ORANGE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
        typeface = ColorOSAssets.chargeFont
        maxLines = 1
    }

    private val headerColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(titleView)
        addView(bigTimeView)
    }

    private val actionsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private var lastBodyW = 0f
    private var lastBodyH = 0f
    private var tickerActive = false

    private val clockTicker = object : Runnable {
        override fun run() {
            if (!tickerActive || !screenInteractive || !isAttachedToWindow) return
            updateClockText()
            handler.postDelayed(this, 1000L)
        }
    }

    init {
        glyphHolder.addView(recordingCaml, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        glyphHolder.addView(timerRingView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(glyphHolder, LayoutParams(glyphExpandedPx, glyphExpandedPx, Gravity.TOP or Gravity.START))
        addView(compactTimeView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        addView(headerColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        addView(actionsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        setExpandProgress(0f)
    }

    override fun bind(event: FluidEvent) {
        currentEvent = event
        applyEventData(event)
    }

    override fun updateInPlace(event: FluidEvent) {
        currentEvent = event
        applyEventData(event)
    }

    private fun applyEventData(event: FluidEvent) {
        val isRec = event.type == FluidType.RECORDING
        val accent = when {
            isRec -> ColorOSAssets.COLOR_RECORD_RED
            event.isStopwatch -> ColorOSAssets.COLOR_STOPWATCH_CYAN
            else -> ColorOSAssets.COLOR_TIMER_ORANGE
        }
        compactTimeView.setTextColor(accent)
        bigTimeView.setTextColor(accent)
        titleView.text = event.title.ifBlank {
            when {
                isRec -> if (event.isVoiceRecording) "Диктофон" else "Запись экрана"
                event.isStopwatch -> "Секундомер"
                else -> "Таймер"
            }
        }

        if (isRec) {
            recordingCaml.visibility = View.VISIBLE
            timerRingView.visibility = View.GONE
            recordingCaml.loadPackage(ColorOSAssets.CA_AUDIO_RECORDING, animated = true)
        } else {
            recordingCaml.visibility = View.GONE
            timerRingView.visibility = View.VISIBLE
            timerRingView.setAccent(accent)
        }

        populateActionButtons(actionsRow, event, maxButtons = 2)
        updateClockText()
        syncTicker()
    }

    private fun updateClockText() {
        val ev = currentEvent ?: return
        val text = if (ev.chronometerEnabled && ev.chronometerBaseEpochMs > 0L) {
            val now = System.currentTimeMillis()
            val delta = if (ev.chronometerCountDown) {
                (ev.chronometerBaseEpochMs - now).coerceAtLeast(0L)
            } else {
                (now - ev.chronometerBaseEpochMs).coerceAtLeast(0L)
            }
            formatDurationMs(delta)
        } else {
            ev.badge.ifBlank { ev.subtitle.ifBlank { "0:00" } }
        }
        compactTimeView.text = text
        bigTimeView.text = text
    }

    private fun syncTicker() {
        val ev = currentEvent
        val want = screenInteractive && isAttachedToWindow &&
            ev != null && ev.chronometerEnabled && !ev.isPaused && ev.chronometerBaseEpochMs > 0L
        if (want && !tickerActive) {
            tickerActive = true
            handler.removeCallbacks(clockTicker)
            handler.postDelayed(clockTicker, 1000L)
        } else if (!want && tickerActive) {
            tickerActive = false
            handler.removeCallbacks(clockTicker)
        }
    }

    override fun onScreenInteractive(interactive: Boolean) {
        super.onScreenInteractive(interactive)
        recordingCaml.setScreenInteractive(interactive)
        syncTicker()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        tickerActive = false
        handler.removeCallbacks(clockTicker)
    }

    override fun onContainerGeometryChanged(bodyWidthPx: Float, bodyHeightPx: Float, expandProgress: Float) {
        lastBodyW = bodyWidthPx
        lastBodyH = bodyHeightPx
        setExpandProgress(expandProgress)
    }

    override fun setExpandProgress(progress: Float) {
        val p = progress.coerceIn(0f, 1f)
        currentExpandProgress = p
        val w = if (lastBodyW > 1f) lastBodyW else width.toFloat()
        val h = if (lastBodyH > 1f) lastBodyH else height.toFloat()
        if (w <= 1f || h <= 1f) return

        val compactScale = (glyphCompactPx / glyphExpandedPx.toFloat()).coerceIn(0.25f, 1f)
        val scale = lerp(compactScale, 1f, p)
        val expX = dp(18f)
        val expY = dp(18f)

        glyphHolder.scaleX = scale
        glyphHolder.scaleY = scale
        glyphHolder.translationX = lerp(dp(10f), expX, p)
        glyphHolder.translationY = lerp((h - glyphCompactPx) * 0.5f, expY, p)

        val compactAlpha = 1f - smoothAlpha(p, 0.05f, 0.40f)
        compactTimeView.alpha = compactAlpha
        compactTimeView.visibility = if (compactAlpha > 0.02f) View.VISIBLE else View.INVISIBLE
        val tw = compactTimeView.measuredWidth.takeIf { it > 0 } ?: dpInt(52f)
        val th = compactTimeView.measuredHeight.takeIf { it > 0 } ?: dpInt(18f)
        compactTimeView.translationX = (w - tw - dp(12f)).coerceAtLeast(dp(12f))
        compactTimeView.translationY = (h - th) * 0.5f

        val expAlpha = smoothAlpha(p, 0.35f, 0.90f)
        val textLeft = (expX + glyphExpandedPx + dp(14f)).roundToInt()
        val textW = (w.roundToInt() - textLeft - dpInt(18f)).coerceAtLeast(0)
        val hLp = headerColumn.layoutParams as LayoutParams
        if (hLp.width != textW) {
            hLp.width = textW
            headerColumn.layoutParams = hLp
        }
        headerColumn.translationX = textLeft.toFloat()
        headerColumn.translationY = expY - dp(2f) + (1f - p) * dp(6f)
        headerColumn.alpha = expAlpha
        headerColumn.visibility = if (expAlpha > 0.02f) View.VISIBLE else View.INVISIBLE

        val padX = dpInt(18f)
        val actW = (w.roundToInt() - padX * 2).coerceAtLeast(0)
        val aLp = actionsRow.layoutParams as LayoutParams
        if (aLp.width != actW) {
            aLp.width = actW
            actionsRow.layoutParams = aLp
        }
        actionsRow.translationX = padX.toFloat()
        actionsRow.translationY = expY + glyphExpandedPx + dp(16f) + (1f - p) * dp(8f)
        actionsRow.alpha = expAlpha
        actionsRow.visibility = if (expAlpha > 0.02f && actionsRow.childCount > 0) View.VISIBLE else View.INVISIBLE
    }

    override fun targetCompactWidthPx(portraitRefW: Int, cfg: FluidConfig): Float =
        pt(TapasDeviceProfile.IOS_COMPACT_WIDTH_PT, portraitRefW)

    override fun targetExpandedHeightPx(portraitRefW: Int, cfg: FluidConfig): Float {
        val hasActions = currentEvent?.actions?.isNotEmpty() == true
        return if (hasActions) dp(134f) else dp(86f)
    }

    private class TimerRingGlyphView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
            color = 0x33FFFFFF
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 3f * density
            color = ColorOSAssets.COLOR_TIMER_ORANGE
        }
        private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = 2.2f * density
            color = Color.WHITE
        }
        private val rect = RectF()

        fun setAccent(color: Int) {
            arcPaint.color = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val pad = 3.5f * density
            rect.set(pad, pad, width - pad, height - pad)
            canvas.drawOval(rect, trackPaint)
            canvas.drawArc(rect, -90f, 250f, false, arcPaint)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = (width * 0.5f - pad * 1.9f).coerceAtLeast(2f)
            canvas.drawLine(cx, cy, cx, cy - r * 0.72f, handPaint)
            canvas.drawLine(cx, cy, cx + r * 0.52f, cy + r * 0.25f, handPaint)
        }
    }
}
