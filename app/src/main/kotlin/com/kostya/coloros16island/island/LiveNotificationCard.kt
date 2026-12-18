package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidSegment
import com.kostya.coloros16island.FluidType
import com.kostya.coloros16island.TapasDeviceProfile
import kotlin.math.roundToInt

/**
 * Модульная карточка уведомлений, навигации, прогресса и Android 15/16 Live Updates
 * ([FluidType.NOTIFICATION], [FluidType.LIVE_UPDATE], [FluidType.NAVIGATION], [FluidType.PROGRESS]).
 *
 * Поддерживает:
 *  - Shared-element морфинг иконки приложения (или Navigation-D73.ca CAML для навигации).
 *  - Сегментированный / линейный прогресс-бар.
 *  - Нативные кнопки действий [FluidEvent.actions].
 *  - Встраивание системных [FluidEvent.contentRemoteViews] при их наличии.
 */
class LiveNotificationCard(context: Context) : BaseIslandCardView(context) {

    companion object {
        private const val TAG = "LiveNotificationCard"
    }

    private val iconExpandedPx = dpInt(42f)
    private val iconCompactPx = dp(22f)

    private val iconHolder = FrameLayout(context).apply {
        pivotX = 0f
        pivotY = 0f
    }

    private val iconView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
    }

    private val navCamlView = CamlAssetView(context).apply {
        visibility = View.GONE
    }

    private val compactBadgeView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansBold
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }

    private val titleView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = ColorOSAssets.sansBold
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val subtitleView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = ColorOSAssets.sansRegular
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val headerColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(titleView)
        addView(subtitleView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dpInt(2f) })
    }

    private val progressView = SegmentedProgressView(context).apply {
        visibility = View.GONE
    }

    private val remoteViewsHost = FrameLayout(context).apply {
        visibility = View.GONE
    }

    private val actionsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private var lastBodyW = 0f
    private var lastBodyH = 0f
    private var hasProgressBar = false
    private var hasRemoteContent = false

    init {
        iconHolder.addView(iconView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        iconHolder.addView(navCamlView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(iconHolder, LayoutParams(iconExpandedPx, iconExpandedPx, Gravity.TOP or Gravity.START))
        addView(compactBadgeView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        addView(headerColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        addView(progressView, LayoutParams(LayoutParams.MATCH_PARENT, dpInt(6f), Gravity.TOP or Gravity.START))
        addView(remoteViewsHost, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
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
        titleView.text = event.title.ifBlank { "Уведомление" }
        subtitleView.text = event.subtitle

        val accent = if (event.accentColor != 0) event.accentColor else ColorOSAssets.COLOR_RING_ACCENT
        compactBadgeView.setTextColor(accent)
        compactBadgeView.text = when {
            event.shortCriticalText.isNotBlank() -> event.shortCriticalText
            event.badge.isNotBlank() -> event.badge
            event.progressMax > 0 -> "${((event.progress * 100f) / event.progressMax).roundToInt().coerceIn(0, 100)}%"
            else -> event.title.take(12)
        }

        if (event.type == FluidType.NAVIGATION) {
            iconView.visibility = View.GONE
            navCamlView.visibility = View.VISIBLE
            navCamlView.loadPackage(ColorOSAssets.CA_NAVIGATION, animated = true)
        } else {
            navCamlView.visibility = View.GONE
            iconView.visibility = View.VISIBLE
            if (event.artwork != null && !event.artwork.isRecycled) {
                iconView.setImageBitmap(event.artwork)
                iconView.background = null
            } else if (event.icon != null) {
                iconView.setImageDrawable(event.icon)
                iconView.background = null
            } else {
                iconView.setImageDrawable(null)
                iconView.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(accent)
                }
            }
        }

        hasProgressBar = event.progressMax > 0
        if (hasProgressBar) {
            progressView.visibility = View.VISIBLE
            progressView.setData(event.progress, event.progressMax, accent, event.progressSegments)
        } else {
            progressView.visibility = View.GONE
        }

        remoteViewsHost.removeAllViews()
        val rv = event.contentRemoteViews
        hasRemoteContent = false
        if (rv != null) {
            runCatching {
                val applied = rv.apply(context, remoteViewsHost)
                remoteViewsHost.addView(applied)
                remoteViewsHost.visibility = View.VISIBLE
                hasRemoteContent = true
            }.onFailure { err ->
                Log.w(TAG, "RemoteViews.apply failed safely: ${err.message}")
                remoteViewsHost.visibility = View.GONE
            }
        } else {
            remoteViewsHost.visibility = View.GONE
        }

        populateActionButtons(actionsRow, event, maxButtons = 3)
    }

    override fun onScreenInteractive(interactive: Boolean) {
        super.onScreenInteractive(interactive)
        navCamlView.setScreenInteractive(interactive)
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

        val compactScale = (iconCompactPx / iconExpandedPx.toFloat()).coerceIn(0.25f, 1f)
        val scale = lerp(compactScale, 1f, p)
        val expX = dp(18f)
        val expY = dp(16f)

        iconHolder.scaleX = scale
        iconHolder.scaleY = scale
        iconHolder.translationX = lerp(dp(10f), expX, p)
        iconHolder.translationY = lerp((h - iconCompactPx) * 0.5f, expY, p)

        val compactAlpha = 1f - smoothAlpha(p, 0.05f, 0.40f)
        compactBadgeView.alpha = compactAlpha
        compactBadgeView.visibility = if (compactAlpha > 0.02f && compactBadgeView.text.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        val bw = compactBadgeView.measuredWidth.takeIf { it > 0 } ?: dpInt(64f)
        val bh = compactBadgeView.measuredHeight.takeIf { it > 0 } ?: dpInt(18f)
        compactBadgeView.translationX = (w - bw - dp(12f)).coerceAtLeast(dp(12f))
        compactBadgeView.translationY = (h - bh) * 0.5f

        val expAlpha = smoothAlpha(p, 0.35f, 0.90f)
        val textLeft = (expX + iconExpandedPx + dp(12f)).roundToInt()
        val textW = (w.roundToInt() - textLeft - dpInt(18f)).coerceAtLeast(0)
        val hLp = headerColumn.layoutParams as LayoutParams
        if (hLp.width != textW) {
            hLp.width = textW
            headerColumn.layoutParams = hLp
        }
        headerColumn.translationX = textLeft.toFloat()
        headerColumn.translationY = expY + (1f - p) * dp(6f)
        headerColumn.alpha = expAlpha
        headerColumn.visibility = if (expAlpha > 0.02f) View.VISIBLE else View.INVISIBLE

        var cursorY = expY + iconExpandedPx + dp(12f)
        val padX = dpInt(18f)
        val fullW = (w.roundToInt() - padX * 2).coerceAtLeast(0)

        if (hasProgressBar) {
            val pLp = progressView.layoutParams as LayoutParams
            if (pLp.width != fullW) {
                pLp.width = fullW
                progressView.layoutParams = pLp
            }
            progressView.translationX = padX.toFloat()
            progressView.translationY = cursorY + (1f - p) * dp(6f)
            progressView.alpha = expAlpha
            progressView.visibility = if (expAlpha > 0.02f) View.VISIBLE else View.INVISIBLE
            cursorY += dp(16f)
        }

        if (hasRemoteContent) {
            val rLp = remoteViewsHost.layoutParams as LayoutParams
            if (rLp.width != fullW) {
                rLp.width = fullW
                remoteViewsHost.layoutParams = rLp
            }
            remoteViewsHost.translationX = padX.toFloat()
            remoteViewsHost.translationY = cursorY + (1f - p) * dp(6f)
            remoteViewsHost.alpha = expAlpha
            remoteViewsHost.visibility = if (expAlpha > 0.02f) View.VISIBLE else View.INVISIBLE
            cursorY += dp(48f)
        }

        val aLp = actionsRow.layoutParams as LayoutParams
        if (aLp.width != fullW) {
            aLp.width = fullW
            actionsRow.layoutParams = aLp
        }
        actionsRow.translationX = padX.toFloat()
        actionsRow.translationY = cursorY + (1f - p) * dp(8f)
        actionsRow.alpha = expAlpha
        actionsRow.visibility = if (expAlpha > 0.02f && actionsRow.childCount > 0) View.VISIBLE else View.INVISIBLE
    }

    override fun targetCompactWidthPx(portraitRefW: Int, cfg: FluidConfig): Float =
        pt(TapasDeviceProfile.IOS_COMPACT_WIDE_WIDTH_PT, portraitRefW)

    override fun targetExpandedHeightPx(portraitRefW: Int, cfg: FluidConfig): Float {
        var h = 92f
        if (hasProgressBar) h += 18f
        if (hasRemoteContent) h += 50f
        if (currentEvent?.actions?.isNotEmpty() == true) h += 48f
        return dp(h)
    }

    private class SegmentedProgressView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorOSAssets.COLOR_SLIDER_TRACK }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ColorOSAssets.COLOR_LIVE_MINT }
        private val rect = RectF()
        private var progress = 0
        private var maxVal = 100
        private var segments: List<FluidSegment> = emptyList()

        fun setData(cur: Int, max: Int, accent: Int, segs: List<FluidSegment>) {
            progress = cur.coerceAtLeast(0)
            maxVal = max.coerceAtLeast(1)
            fillPaint.color = accent
            segments = segs
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 1f || h <= 1f) return
            val r = h * 0.5f
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, trackPaint)

            if (segments.isEmpty()) {
                val frac = (progress.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
                val fw = (w * frac).coerceAtLeast(if (frac > 0f) h else 0f)
                if (fw > 0f) {
                    rect.set(0f, 0f, fw, h)
                    canvas.drawRoundRect(rect, r, r, fillPaint)
                }
                return
            }

            val totalLen = segments.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
            val gap = 2f * density
            var curX = 0f
            var remaining = progress
            for (seg in segments) {
                val segW = (w * (seg.length.toFloat() / totalLen.toFloat()) - gap).coerceAtLeast(h)
                val filledLen = remaining.coerceIn(0, seg.length)
                remaining -= filledLen
                val segFrac = filledLen.toFloat() / seg.length.coerceAtLeast(1).toFloat()
                if (segFrac > 0f) {
                    fillPaint.color = if (seg.color != 0) seg.color else ColorOSAssets.COLOR_LIVE_MINT
                    rect.set(curX, 0f, (curX + segW * segFrac).coerceAtMost(w), h)
                    canvas.drawRoundRect(rect, r, r, fillPaint)
                }
                curX += segW + gap
            }
        }
    }
}
