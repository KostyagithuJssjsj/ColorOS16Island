package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.AppleCamlEngine
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidEvent
import kotlin.math.max
import kotlin.math.min

/**
 * Модульная медиа-карточка Dynamic Island (1:1 iOS Now Playing).
 *
 * Shared-element morphing без 120Hz `requestLayout()`:
 * - Обложка (`artworkView`, базовый размер 54dp) плавно масштабируется от ~22dp на левом краю
 *   компактной пилюли (с клиренсом от выреза камеры) до 54dp в раскрытой карточке.
 * - 6-полосный эквалайзер (`waveformView`, базовый размер 26×20dp) плавно перелетает с правого края
 *   компактной пилюли в правый верхний угол раскрытой карточки.
 * - Векторные кнопки управления (Samsung One UI 8 vectors + чистый Canvas fallback, НИКАКИХ эмодзи!)
 *   + оригинальный Apple `AirPlay-D73.ca` с анимацией `"breathe"`.
 * - Интерактивный скруббер (`MediaScrubberView`) с `requestDisallowInterceptTouchEvent(true)`.
 */
class MediaIslandCard(context: Context) : BaseIslandCardView(context) {

    /** Интерактивный iOS-скруббер трека (утолщается с 4dp до 7dp при перетаскивании). */
    private inner class MediaScrubberView(ctx: Context) : View(ctx) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ColorOSAssets.COLOR_SLIDER_TRACK
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        private var progress = 0f
        private var durationMs = 0L
        var isScrubbing = false
            private set
        private var dragProgress = 0f

        var onPreviewProgress: ((previewMs: Long, durMs: Long) -> Unit)? = null
        var onCommitSeek: ((targetMs: Long) -> Unit)? = null

        fun setState(posMs: Long, durMs: Long) {
            durationMs = durMs.coerceAtLeast(0L)
            if (!isScrubbing) {
                val next = if (durMs > 0L) (posMs.toFloat() / durMs.toFloat()).coerceIn(0f, 1f) else 0f
                if (kotlin.math.abs(progress - next) > 0.001f) {
                    progress = next
                    invalidate()
                }
            }
        }

        private fun fractionForX(x: Float): Float {
            val pad = dp(4f)
            val usable = (width - pad * 2f).coerceAtLeast(1f)
            return ((x - pad) / usable).coerceIn(0f, 1f)
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (durationMs <= 0L) return false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    isScrubbing = true
                    dragProgress = fractionForX(ev.x)
                    onHapticTick?.invoke()
                    onPreviewProgress?.invoke((dragProgress * durationMs).toLong(), durationMs)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isScrubbing) return false
                    parent?.requestDisallowInterceptTouchEvent(true)
                    dragProgress = fractionForX(ev.x)
                    onPreviewProgress?.invoke((dragProgress * durationMs).toLong(), durationMs)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isScrubbing) return false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    isScrubbing = false
                    dragProgress = fractionForX(ev.x)
                    progress = dragProgress
                    val targetMs = (progress * durationMs).toLong().coerceIn(0L, durationMs)
                    onCommitSeek?.invoke(targetMs)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                    isScrubbing = false
                    invalidate()
                    return false
                }
            }
            return super.onTouchEvent(ev)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 8f || h <= 2f) return
            val pad = dp(4f)
            val trackH = if (isScrubbing) dp(6.5f) else dp(4.2f)
            val top = (h - trackH) * 0.5f
            val r = trackH * 0.5f
            val usableW = (w - pad * 2f).coerceAtLeast(1f)

            canvas.drawRoundRect(pad, top, pad + usableW, top + trackH, r, r, trackPaint)
            val frac = if (isScrubbing) dragProgress else progress
            val fillW = (usableW * frac).coerceIn(if (frac > 0.002f) trackH else 0f, usableW)
            if (fillW > 0.5f) {
                canvas.drawRoundRect(pad, top, pad + fillW, top + trackH, r, r, fillPaint)
            }
        }
    }

    /** Векторная кнопка управления медиа с чистым Canvas-фолбэком (без эмодзи). */
    private inner class MediaGlyphButton(ctx: Context, private var kind: Int) : View(ctx) {
        // 0 = prev, 1 = play, 2 = pause, 3 = next
        private var vecDrawable: Drawable? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val path = Path()

        init {
            reloadDrawable()
        }

        fun setKind(newKind: Int) {
            if (kind == newKind) return
            kind = newKind
            reloadDrawable()
            invalidate()
        }

        private fun reloadDrawable() {
            val resName = when (kind) {
                0 -> "oneui8_ic_media_prev"
                1 -> "oneui8_ic_media_play"
                2 -> "oneui8_ic_media_pause"
                else -> "oneui8_ic_media_next"
            }
            val loaded = ColorOSAssets.getOneUi8Icon(resName, context, "island_$resName")
            vecDrawable = loaded?.constantState?.newDrawable(resources)?.mutate()?.also {
                it.setTint(Color.WHITE)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 2f || h <= 2f) return
            val iconSize = (min(w, h) * 0.56f).toInt().coerceAtLeast(12)
            val d = vecDrawable
            if (d != null) {
                val l = (width - iconSize) / 2
                val t = (height - iconSize) / 2
                d.setBounds(l, t, l + iconSize, t + iconSize)
                d.draw(canvas)
                return
            }

            // Чистый геометрический Canvas-фолбэк в стиле SF Symbols
            val cx = w * 0.5f
            val cy = h * 0.5f
            val s = iconSize * 0.5f
            when (kind) {
                1 -> { // Play triangle
                    path.reset()
                    path.moveTo(cx - s * 0.45f, cy - s * 0.72f)
                    path.lineTo(cx + s * 0.72f, cy)
                    path.lineTo(cx - s * 0.45f, cy + s * 0.72f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
                2 -> { // Pause bars
                    val bw = s * 0.34f
                    val bh = s * 1.32f
                    val gap = s * 0.24f
                    val r = bw * 0.35f
                    canvas.drawRoundRect(cx - gap - bw, cy - bh * 0.5f, cx - gap, cy + bh * 0.5f, r, r, paint)
                    canvas.drawRoundRect(cx + gap, cy - bh * 0.5f, cx + gap + bw, cy + bh * 0.5f, r, r, paint)
                }
                0 -> { // Prev double-triangle
                    path.reset()
                    path.moveTo(cx - s * 0.78f, cy)
                    path.lineTo(cx - s * 0.02f, cy - s * 0.56f)
                    path.lineTo(cx - s * 0.02f, cy + s * 0.56f)
                    path.close()
                    path.moveTo(cx - s * 0.02f, cy)
                    path.lineTo(cx + s * 0.74f, cy - s * 0.56f)
                    path.lineTo(cx + s * 0.74f, cy + s * 0.56f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
                else -> { // Next double-triangle
                    path.reset()
                    path.moveTo(cx + s * 0.78f, cy)
                    path.lineTo(cx + s * 0.02f, cy - s * 0.56f)
                    path.lineTo(cx + s * 0.02f, cy + s * 0.56f)
                    path.close()
                    path.moveTo(cx + s * 0.02f, cy)
                    path.lineTo(cx - s * 0.74f, cy - s * 0.56f)
                    path.lineTo(cx - s * 0.74f, cy + s * 0.56f)
                    path.close()
                    canvas.drawPath(path, paint)
                }
            }
        }
    }

    private val expandedArtSizePx = dpInt(54f)
    private val expandedWaveW = dpInt(28f)
    private val expandedWaveH = dpInt(20f)

    // Shared-element views (перемещаются между compact и expanded через translation/scale)
    private val artworkView = RoundedArtworkView(context).apply {
        setCornerRadiusPx(dp(12f))
    }
    private val waveformView = AudioWaveformView(context)

    // Expanded-only контейнер (фиксированный layout, проявление через alpha + translationY)
    private val expandedLayer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(dpInt(18f), dpInt(16f), dpInt(18f), dpInt(12f))
    }

    private val titleView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        typeface = ColorOSAssets.sansBold
        setTextColor(Color.WHITE)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val artistView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = ColorOSAssets.sansRegular
        setTextColor(0xFFA8A8B0.toInt())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val elapsedView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = ColorOSAssets.sansMedium
        setTextColor(0xFF9898A0.toInt())
        fontFeatureSettings = "tnum"
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }
    private val remainingView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = ColorOSAssets.sansMedium
        setTextColor(0xFF9898A0.toInt())
        fontFeatureSettings = "tnum"
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }
    private val scrubberView = MediaScrubberView(context)

    private val btnPrev = MediaGlyphButton(context, 0)
    private val btnPlayPause = MediaGlyphButton(context, 1)
    private val btnNext = MediaGlyphButton(context, 3)
    private val airPlayView = CamlIconView(context)
    private var caAirPlay: AppleCamlEngine.CamlInstance? = null

    init {
        // 1. Expanded слой
        val headerSpacer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // Резервируем место слева под 54dp artwork и справа под 28dp waveform
            setPadding(dpInt(66f), 0, dpInt(36f), 0)
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(
                artistView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(2f)
                }
            )
        }
        headerSpacer.addView(textCol, LinearLayout.LayoutParams(0, dpInt(54f), 1f))
        expandedLayer.addView(headerSpacer, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(54f)))

        // Строка скруббера (время слева — ползунок — оставшееся справа)
        val scrubRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(elapsedView, LinearLayout.LayoutParams(dpInt(40f), LayoutParams.MATCH_PARENT))
            addView(
                scrubberView,
                LinearLayout.LayoutParams(0, dpInt(28f), 1f).apply {
                    marginStart = dpInt(6f)
                    marginEnd = dpInt(6f)
                }
            )
            addView(remainingView, LinearLayout.LayoutParams(dpInt(44f), LayoutParams.MATCH_PARENT))
        }
        expandedLayer.addView(
            scrubRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(30f)).apply {
                topMargin = dpInt(10f)
            }
        )

        // Строка кнопок: [пустой баланс]  Prev   Play/Pause   Next  [AirPlay]
        val controlsRow = FrameLayout(context)
        val centerControls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val btnSize = dpInt(44f)
            val mainBtnSize = dpInt(50f)
            addView(btnPrev, LinearLayout.LayoutParams(btnSize, btnSize))
            addView(
                btnPlayPause,
                LinearLayout.LayoutParams(mainBtnSize, mainBtnSize).apply {
                    marginStart = dpInt(18f)
                    marginEnd = dpInt(18f)
                }
            )
            addView(btnNext, LinearLayout.LayoutParams(btnSize, btnSize))
        }
        controlsRow.addView(
            centerControls,
            LayoutParams(LayoutParams.WRAP_CONTENT, dpInt(50f), Gravity.CENTER)
        )
        controlsRow.addView(
            airPlayView,
            LayoutParams(dpInt(28f), dpInt(28f), Gravity.END or Gravity.CENTER_VERTICAL).apply {
                marginEnd = dpInt(4f)
            }
        )
        expandedLayer.addView(
            controlsRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(50f)).apply {
                topMargin = dpInt(6f)
            }
        )

        addView(expandedLayer, LayoutParams(LayoutParams.MATCH_PARENT, dpInt(172f), Gravity.TOP or Gravity.START))

        // 2. Shared-element обложка и эквалайзер поверх (привязаны к TOP|START, сдвиг чисто через translationX/Y + scale)
        artworkView.pivotX = 0f
        artworkView.pivotY = 0f
        addView(artworkView, LayoutParams(expandedArtSizePx, expandedArtSizePx, Gravity.TOP or Gravity.START))

        waveformView.pivotX = 0f
        waveformView.pivotY = 0f
        addView(waveformView, LayoutParams(expandedWaveW, expandedWaveH, Gravity.TOP or Gravity.START))

        // Клик-обработчики с пружинным фидбэком
        applyPressFeedback(artworkView) {
            boundEvent?.let { onOpenEvent?.invoke(it) }
        }
        applyPressFeedback(btnPrev) { onMediaControl?.invoke("prev") }
        applyPressFeedback(btnPlayPause) { onMediaControl?.invoke("toggle") }
        applyPressFeedback(btnNext) { onMediaControl?.invoke("next") }
        applyPressFeedback(airPlayView) {
            boundEvent?.let { onOpenEvent?.invoke(it) }
        }

        scrubberView.onPreviewProgress = { previewMs, durMs ->
            elapsedView.text = formatTimeMs(previewMs)
            remainingView.text = "-${formatTimeMs((durMs - previewMs).coerceAtLeast(0L))}"
        }
        scrubberView.onCommitSeek = { targetMs ->
            onMediaSeek?.invoke(targetMs)
        }
    }

    override fun bind(event: FluidEvent, isUpdateInPlace: Boolean) {
        boundEvent = event

        val accent = ColorOSAssets.extractAccentColor(event.artwork).let {
            if (it == Color.WHITE) event.accentColor else it
        }
        artworkView.setArtwork(event.artwork, event.icon, accent)
        waveformView.setBarColor(accent)
        waveformView.setPlaying(event.isPlaying)

        titleView.text = event.title.ifBlank { "Музыка" }
        artistView.text = event.subtitle.ifBlank { "" }
        artistView.visibility = if (event.subtitle.isBlank()) GONE else VISIBLE

        btnPlayPause.setKind(if (event.isPlaying) 2 else 1)

        if (!scrubberView.isScrubbing) {
            updateTimeLabels(event.positionMs, event.durationMs)
            scrubberView.setState(event.positionMs, event.durationMs)
        }

        if (caAirPlay == null) {
            caAirPlay = ColorOSAssets.createCamlInstance(ColorOSAssets.CA_AIRPLAY, context)?.also { inst ->
                inst.setState("breathe", animated = true)
            }
        }
        airPlayView.setInstance(caAirPlay)
        if (event.isPlaying) airPlayView.wake()
    }

    private fun updateTimeLabels(posMs: Long, durMs: Long) {
        if (durMs > 0L) {
            val clampedPos = posMs.coerceIn(0L, durMs)
            elapsedView.text = formatTimeMs(clampedPos)
            remainingView.text = "-${formatTimeMs((durMs - clampedPos).coerceAtLeast(0L))}"
        } else {
            elapsedView.text = formatTimeMs(posMs.coerceAtLeast(0L))
            remainingView.text = ""
        }
    }

    override fun onMorphFrame(
        curW: Float,
        curH: Float,
        expandProgress: Float,
        cameraClearanceHalfW: Float
    ) {
        lastCurW = curW
        lastCurH = curH
        lastExpandProgress = expandProgress
        lastCamClearHalfW = cameraClearanceHalfW

        val p = expandProgress.coerceIn(0f, 1f)
        val bLeft = bodyLeftLocal(curW)
        val bRight = bLeft + curW
        val halfW = curW * 0.5f

        // 1. Shared-element обложка: в компактном виде аккуратно слева (не заезжает на камеру)
        val maxCompactSide = (halfW - cameraClearanceHalfW - dp(8f)).coerceAtLeast(dp(18f))
        val compactArtSize = min(curH * 0.64f, min(dp(23f), maxCompactSide)).coerceAtLeast(dp(16f))
        val compactArtX = bLeft + (curH - compactArtSize) * 0.5f
        val compactArtY = (curH - compactArtSize) * 0.5f

        val expArtX = bLeft + dp(18f)
        val expArtY = dp(16f)

        val artScaleCompact = (compactArtSize / expandedArtSizePx.toFloat()).coerceIn(0.25f, 1f)
        val artScale = artScaleCompact + (1f - artScaleCompact) * p
        artworkView.scaleX = artScale
        artworkView.scaleY = artScale
        artworkView.translationX = compactArtX + (expArtX - compactArtX) * p
        artworkView.translationY = compactArtY + (expArtY - compactArtY) * p
        artworkView.setCornerRadiusPx(dp(12f) + (dp(27f) - dp(12f)) * (1f - p) * 0.55f)

        // 2. Shared-element 6-полосный эквалайзер: справа в компактном -> правый верх в раскрытом
        val compactWaveW = min(dp(22f), maxCompactSide).coerceAtLeast(dp(16f))
        val compactWaveH = min(curH * 0.46f, dp(15f)).coerceAtLeast(dp(10f))
        val compactWaveX = bRight - (curH - compactWaveW) * 0.5f - compactWaveW
        val compactWaveY = (curH - compactWaveH) * 0.5f

        val expWaveX = bRight - dp(18f) - expandedWaveW
        val expWaveY = dp(16f) + (expandedArtSizePx - expandedWaveH) * 0.5f

        val wScaleX = (compactWaveW / expandedWaveW.toFloat()) + (1f - compactWaveW / expandedWaveW.toFloat()) * p
        val wScaleY = (compactWaveH / expandedWaveH.toFloat()) + (1f - compactWaveH / expandedWaveH.toFloat()) * p
        waveformView.scaleX = wScaleX
        waveformView.scaleY = wScaleY
        waveformView.translationX = compactWaveX + (expWaveX - compactWaveX) * p
        waveformView.translationY = compactWaveY + (expWaveY - compactWaveY) * p

        // 3. Expanded-слой (текст + скруббер + кнопки) плавно проявляется после 32% раскрытия
        val expAlpha = ((p - 0.30f) / 0.55f).coerceIn(0f, 1f)
        expandedLayer.alpha = expAlpha
        expandedLayer.translationY = (1f - expAlpha) * dp(8f)
        setViewVisible(expandedLayer, expAlpha > 0.02f)
    }

    override fun setSpectrumLevels(levels: FloatArray) {
        waveformView.setLevels(levels)
    }

    override fun setScreenOn(on: Boolean) {
        super.setScreenOn(on)
        waveformView.setScreenOn(on)
        airPlayView.setScreenOn(on)
    }

    override fun unbind() {
        super.unbind()
        waveformView.setPlaying(false)
    }
}
