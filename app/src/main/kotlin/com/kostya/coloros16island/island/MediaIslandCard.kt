package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.TapasDeviceProfile
import kotlin.math.roundToInt

/**
 * Модульная карточка медиаплеера с настоящим shared-element морфингом:
 *  - Обложка альбома [artworkView] — один и тот же View, который плавно морфится
 *    из левого слота COMPACT (24dp) в крупную обложку EXPANDED (56dp) через
 *    translationX/Y, scaleX/Y и плавный радиус скругления.
 *  - Живой 6-полосный эквалайзер [spectrumView] справа в COMPACT и в шапке EXPANDED.
 *  - Интерактивный ползунок прогресса [seekBar] (тап + перетаскивание) и кнопки
 *    Prev / Play-Pause / Next.
 */
class MediaIslandCard(context: Context) : BaseIslandCardView(context) {

    var onPlayPause: (() -> Unit)? = null
    var onPrev: (() -> Unit)? = null
    var onNext: (() -> Unit)? = null
    var onSeek: ((Long) -> Unit)? = null

    private val artExpandedSizePx = dpInt(56f)
    private val artCompactSizePx = dp(24f)
    private var artCornerPx = dp(6f)

    private val artworkView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12f)
            setColor(0xFF1C1C1E.toInt())
        }
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, artCornerPx)
            }
        }
        clipToOutline = true
        pivotX = 0f
        pivotY = 0f
    }

    private val spectrumView = SpectrumBarsView(context, barCount = 6)

    private val titleView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        typeface = ColorOSAssets.sansBold
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val artistView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = ColorOSAssets.sansRegular
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val textColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(titleView)
        addView(artistView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dpInt(2f) })
    }

    private val timeElapsedView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = ColorOSAssets.sansMedium
        text = "0:00"
    }

    private val timeRemainingView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = ColorOSAssets.sansMedium
        text = "-0:00"
    }

    private val seekBar = MediaScrubberView(context) { fraction ->
        val ev = currentEvent ?: return@MediaScrubberView
        if (ev.durationMs > 0L) {
            val targetMs = (ev.durationMs * fraction).toLong().coerceIn(0L, ev.durationMs)
            taptic.tap()
            onSeek?.invoke(targetMs)
        }
    }

    private val scrubberRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(timeElapsedView)
        addView(seekBar, LinearLayout.LayoutParams(0, dpInt(24f), 1f).apply {
            marginStart = dpInt(8f)
            marginEnd = dpInt(8f)
        })
        addView(timeRemainingView)
    }

    private val prevBtn = createTransportButton("⏮") {
        taptic.impact()
        onPrev?.invoke()
    }

    private val playPauseBtn = createTransportButton("⏸", large = true) {
        taptic.impact()
        onPlayPause?.invoke()
    }

    private val nextBtn = createTransportButton("⏭") {
        taptic.impact()
        onNext?.invoke()
    }

    private val controlsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        addView(prevBtn, LinearLayout.LayoutParams(dpInt(48f), dpInt(44f)))
        addView(playPauseBtn, LinearLayout.LayoutParams(dpInt(58f), dpInt(48f)).apply {
            marginStart = dpInt(18f)
            marginEnd = dpInt(18f)
        })
        addView(nextBtn, LinearLayout.LayoutParams(dpInt(48f), dpInt(44f)))
    }

    private val expandedSection = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(scrubberRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        addView(controlsRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dpInt(6f) })
    }

    private var lastBodyW: Float = 0f
    private var lastBodyH: Float = 0f

    init {
        addView(artworkView, LayoutParams(artExpandedSizePx, artExpandedSizePx, Gravity.TOP or Gravity.START))
        addView(spectrumView, LayoutParams(dpInt(24f), dpInt(15f), Gravity.TOP or Gravity.START))
        addView(textColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        addView(expandedSection, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        setExpandProgress(0f)
    }

    private fun createTransportButton(symbol: String, large: Boolean = false, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = symbol
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (large) 24f else 19f)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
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
        titleView.text = event.title.ifBlank { "Музыка" }
        artistView.text = event.subtitle.ifBlank { event.badge }
        playPauseBtn.text = if (event.isPlaying) "⏸" else "▶"

        if (event.artwork != null && !event.artwork.isRecycled) {
            artworkView.setImageBitmap(event.artwork)
        } else if (event.icon != null) {
            artworkView.setImageDrawable(event.icon)
        } else {
            artworkView.setImageDrawable(null)
        }

        val accent = if (event.accentColor != 0) event.accentColor else ColorOSAssets.COLOR_RING_ACCENT
        spectrumView.setAccentColor(accent)
        spectrumView.setPlaying(event.isPlaying)

        if (event.durationMs > 0L) {
            val pos = event.positionMs.coerceIn(0L, event.durationMs)
            val rem = (event.durationMs - pos).coerceAtLeast(0L)
            timeElapsedView.text = formatDurationMs(pos)
            timeRemainingView.text = "-${formatDurationMs(rem)}"
            seekBar.setProgress(pos.toFloat() / event.durationMs.toFloat(), accent)
            scrubberRow.visibility = View.VISIBLE
        } else {
            scrubberRow.visibility = View.INVISIBLE
        }
    }

    override fun updateAudioSpectrum(bands: FloatArray, energy: Float, beat: Float, spark: Float) {
        spectrumView.updateSpectrum(bands)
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

        val compactArtScale = (artCompactSizePx / artExpandedSizePx.toFloat()).coerceIn(0.25f, 1f)
        val scale = lerp(compactArtScale, 1f, p)
        val compactX = dp(10f)
        val compactY = (h - artCompactSizePx) * 0.5f
        val expX = dp(20f)
        val expY = dp(18f)

        artworkView.scaleX = scale
        artworkView.scaleY = scale
        artworkView.translationX = lerp(compactX, expX, p)
        artworkView.translationY = lerp(compactY, expY, p)
        val desiredCorner = lerp(dp(6f) / scale.coerceAtLeast(0.25f), dp(14f), p)
        if (kotlin.math.abs(artCornerPx - desiredCorner) > 0.4f) {
            artCornerPx = desiredCorner
            artworkView.invalidateOutline()
        }

        val specW = dp(24f)
        val specH = dp(15f)
        val specCompactX = (w - specW - dp(12f)).coerceAtLeast(dp(12f))
        val specCompactY = (h - specH) * 0.5f
        val specExpX = (w - specW - dp(22f)).coerceAtLeast(dp(22f))
        val specExpY = expY + (artExpandedSizePx - specH) * 0.5f
        spectrumView.translationX = lerp(specCompactX, specExpX, p)
        spectrumView.translationY = lerp(specCompactY, specExpY, p)

        val expContentAlpha = smoothAlpha(p, 0.35f, 0.92f)
        val textLeft = (expX + artExpandedSizePx + dp(14f)).roundToInt()
        val textRight = (specW + dp(34f)).roundToInt()
        val textW = (w.roundToInt() - textLeft - textRight).coerceAtLeast(0)
        val textLp = textColumn.layoutParams as LayoutParams
        if (textLp.width != textW) {
            textLp.width = textW
            textColumn.layoutParams = textLp
        }
        textColumn.translationX = textLeft.toFloat()
        textColumn.translationY = expY + dp(8f) + (1f - p) * dp(6f)
        textColumn.alpha = expContentAlpha
        textColumn.visibility = if (expContentAlpha > 0.02f) View.VISIBLE else View.INVISIBLE

        val secPad = dpInt(20f)
        val secW = (w.roundToInt() - secPad * 2).coerceAtLeast(0)
        val secLp = expandedSection.layoutParams as LayoutParams
        if (secLp.width != secW) {
            secLp.width = secW
            expandedSection.layoutParams = secLp
        }
        expandedSection.translationX = secPad.toFloat()
        expandedSection.translationY = expY + artExpandedSizePx + dp(14f) + (1f - p) * dp(10f)
        expandedSection.alpha = expContentAlpha
        expandedSection.visibility = if (expContentAlpha > 0.02f) View.VISIBLE else View.INVISIBLE
    }

    override fun targetCompactWidthPx(portraitRefW: Int, cfg: FluidConfig): Float =
        pt(TapasDeviceProfile.IOS_COMPACT_WIDTH_PT, portraitRefW)

    override fun targetExpandedHeightPx(portraitRefW: Int, cfg: FluidConfig): Float =
        dp(174f)

    /** Интерактивный ползунок прогресса в стиле iOS 18 Dynamic Island. */
    private class MediaScrubberView(
        context: Context,
        private val onSeekFraction: (Float) -> Unit
    ) : View(context) {

        private val density = resources.displayMetrics.density.coerceAtLeast(1f)
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ColorOSAssets.COLOR_SLIDER_TRACK
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }
        private val trackRect = RectF()
        private val fillRect = RectF()
        private var progress = 0f
        private var dragging = false

        fun setProgress(fraction: Float, accentColor: Int) {
            if (dragging) return
            progress = fraction.coerceIn(0f, 1f)
            fillPaint.color = accentColor
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (width <= 0) return false
            val frac = (event.x / width.toFloat()).coerceIn(0f, 1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    dragging = true
                    progress = frac
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    progress = frac
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    dragging = false
                    progress = frac
                    invalidate()
                    onSeekFraction(frac)
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            val h = if (dragging) 7f * density else 4.5f * density
            val cy = height * 0.5f
            val r = h * 0.5f
            trackRect.set(0f, cy - r, width.toFloat(), cy + r)
            canvas.drawRoundRect(trackRect, r, r, trackPaint)
            val fillW = (width * progress).coerceIn(r * 2f, width.toFloat())
            fillRect.set(0f, cy - r, fillW, cy + r)
            canvas.drawRoundRect(fillRect, r, r, fillPaint)
        }
    }
}
