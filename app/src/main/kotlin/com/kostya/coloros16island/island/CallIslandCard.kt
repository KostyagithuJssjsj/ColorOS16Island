package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.TapasDeviceProfile
import kotlin.math.roundToInt

/**
 * Модульная карточка входящего и активного звонка:
 *  - Shared-element морфинг аватара/CAML-иконки звонка (InCall-D73.ca / VideoCall-D73.ca).
 *  - Живой счётчик длительности звонка (обновляется раз в секунду только при активном экране).
 *  - Кнопки действий (Принять / Сбросить / Микрофон / Громкая связь) из [FluidEvent.actions].
 */
class CallIslandCard(context: Context) : BaseIslandCardView(context) {

    private val handler = Handler(Looper.getMainLooper())
    private val avatarExpandedPx = dpInt(46f)
    private val avatarCompactPx = dp(24f)

    private val avatarContainer = FrameLayout(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ColorOSAssets.COLOR_CALL_GREEN)
        }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        clipToOutline = true
        pivotX = 0f
        pivotY = 0f
    }

    private val avatarImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }

    private val callCamlView = CamlAssetView(context)

    private val compactTimerView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_CALL_GREEN)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.chargeFont
        maxLines = 1
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }

    private val callerNameView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = ColorOSAssets.sansBold
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val callerStatusView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansMedium
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val headerColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(callerStatusView)
        addView(callerNameView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dpInt(2f) })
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
            updateCallClockText()
            handler.postDelayed(this, 1000L)
        }
    }

    init {
        avatarContainer.addView(avatarImage, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        avatarContainer.addView(callCamlView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(avatarContainer, LayoutParams(avatarExpandedPx, avatarExpandedPx, Gravity.TOP or Gravity.START))
        addView(compactTimerView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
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
        callerNameView.text = event.title.ifBlank { "Вызов" }

        if (event.artwork != null && !event.artwork.isRecycled) {
            avatarImage.setImageBitmap(event.artwork)
            avatarImage.visibility = View.VISIBLE
            callCamlView.visibility = View.GONE
        } else {
            avatarImage.visibility = View.GONE
            callCamlView.visibility = View.VISIBLE
            val pkg = if (event.isVideoCall) ColorOSAssets.CA_VIDEO_CALL else ColorOSAssets.CA_IN_CALL
            callCamlView.loadPackage(pkg, initialState = null, animated = true)
        }

        val accent = if (event.isIncomingCall) ColorOSAssets.COLOR_CALL_GREEN else ColorOSAssets.COLOR_CALL_GREEN
        compactTimerView.setTextColor(accent)
        populateActionButtons(actionsRow, event, maxButtons = 3)
        updateCallClockText()
        syncTicker()
    }

    private fun updateCallClockText() {
        val ev = currentEvent ?: return
        if (ev.isIncomingCall) {
            compactTimerView.text = if (ev.isVideoCall) "Видео" else "Вызов"
            callerStatusView.text = ev.subtitle.ifBlank { if (ev.isVideoCall) "Входящий видеовызов" else "Входящий вызов" }
        } else if (ev.chronometerEnabled && ev.chronometerBaseEpochMs > 0L) {
            val elapsed = (System.currentTimeMillis() - ev.chronometerBaseEpochMs).coerceAtLeast(0L)
            val formatted = formatDurationMs(elapsed)
            compactTimerView.text = formatted
            callerStatusView.text = if (ev.subtitle.isNotBlank()) "${ev.subtitle} • $formatted" else formatted
        } else {
            compactTimerView.text = ev.badge.ifBlank { "Вызов" }
            callerStatusView.text = ev.subtitle.ifBlank { "Активный вызов" }
        }
    }

    private fun syncTicker() {
        val ev = currentEvent
        val want = screenInteractive && isAttachedToWindow &&
            ev != null && !ev.isIncomingCall && ev.chronometerEnabled && ev.chronometerBaseEpochMs > 0L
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
        callCamlView.setScreenInteractive(interactive)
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

        val compactScale = (avatarCompactPx / avatarExpandedPx.toFloat()).coerceIn(0.25f, 1f)
        val scale = lerp(compactScale, 1f, p)
        val compactX = dp(10f)
        val compactY = (h - avatarCompactPx) * 0.5f
        val expX = dp(18f)
        val expY = dp(18f)

        avatarContainer.scaleX = scale
        avatarContainer.scaleY = scale
        avatarContainer.translationX = lerp(compactX, expX, p)
        avatarContainer.translationY = lerp(compactY, expY, p)

        val compactAlpha = 1f - smoothAlpha(p, 0.05f, 0.40f)
        compactTimerView.alpha = compactAlpha
        compactTimerView.visibility = if (compactAlpha > 0.02f) View.VISIBLE else View.INVISIBLE
        val timerW = compactTimerView.measuredWidth.takeIf { it > 0 } ?: dpInt(56f)
        val timerH = compactTimerView.measuredHeight.takeIf { it > 0 } ?: dpInt(18f)
        compactTimerView.translationX = (w - timerW - dp(12f)).coerceAtLeast(dp(12f))
        compactTimerView.translationY = (h - timerH) * 0.5f

        val expAlpha = smoothAlpha(p, 0.35f, 0.90f)
        val textLeft = (expX + avatarExpandedPx + dp(12f)).roundToInt()
        val textW = (w.roundToInt() - textLeft - dpInt(18f)).coerceAtLeast(0)
        val hLp = headerColumn.layoutParams as LayoutParams
        if (hLp.width != textW) {
            hLp.width = textW
            headerColumn.layoutParams = hLp
        }
        headerColumn.translationX = textLeft.toFloat()
        headerColumn.translationY = expY + dp(3f) + (1f - p) * dp(6f)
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
        actionsRow.translationY = expY + avatarExpandedPx + dp(14f) + (1f - p) * dp(8f)
        actionsRow.alpha = expAlpha
        actionsRow.visibility = if (expAlpha > 0.02f && actionsRow.childCount > 0) View.VISIBLE else View.INVISIBLE
    }

    override fun targetCompactWidthPx(portraitRefW: Int, cfg: FluidConfig): Float =
        pt(TapasDeviceProfile.IOS_COMPACT_WIDE_WIDTH_PT, portraitRefW)

    override fun targetExpandedHeightPx(portraitRefW: Int, cfg: FluidConfig): Float {
        val hasActions = currentEvent?.actions?.isNotEmpty() == true
        return if (hasActions) dp(134f) else dp(88f)
    }
}
