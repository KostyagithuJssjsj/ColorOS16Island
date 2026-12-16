package com.kostya.coloros16island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.text.TextPaint
import android.text.TextUtils
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class FluidCloudView(context: Context) : View(context) {

    var onRequestWindowBounds: ((w: Int, h: Int, watchOutside: Boolean, touchable: Boolean) -> Unit)? = null
    var onMediaPlayPause: (() -> Unit)? = null
    var onMediaPrev: (() -> Unit)? = null
    var onMediaNext: (() -> Unit)? = null
    var onOpenEvent: ((FluidEvent) -> Unit)? = null
    var onDismissEvent: ((FluidEvent) -> Unit)? = null

    private val screenW = resources.displayMetrics.widthPixels
    private val cameraDia = 48f

    private var cfg = FluidConfig.current
    private var mode = FluidMode.HIDDEN
    private var active: FluidEvent? = null

    // Пружины 120 Гц
    private val spW = SpringFloat(cameraDia, 330f, 0.80f)
    private val spH = SpringFloat(cameraDia, 330f, 0.80f)
    private val spTop = SpringFloat(cfg.centerYPx - cameraDia / 2f, 350f, 0.82f)
    private val spRad = SpringFloat(cameraDia / 2f, 330f, 0.82f)
    private val spAlpha = SpringFloat(0f, 400f, 0.90f, epsilon = 0.005f)
    private val spExp = SpringFloat(0f, 310f, 0.82f, epsilon = 0.004f)
    private val spDragX = SpringFloat(0f, 420f, 0.78f)
    private val spDragY = SpringFloat(0f, 420f, 0.76f)

    private var animTime = 0f
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var moved = false
    private var shrinkOnSettle = false

    private val bodyRect = RectF()
    private val tmpRect = RectF()
    private val clipPath = Path()
    private val artPath = Path()

    // Hit-зоны в раскрытой карточке
    private val btnPrev = RectF()
    private val btnPlay = RectF()
    private val btnNext = RectF()
    private val btnOpen = RectF()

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

        if (!busy && shrinkOnSettle) {
            shrinkOnSettle = false
            syncWindowBounds()
        }
        val ev = active
        val liveAnim = mode != FluidMode.HIDDEN && ev != null &&
            ((ev.type == FluidType.MEDIA && ev.isPlaying) || ev.type == FluidType.CHARGING)
        busy || liveAnim
    }

    fun applyConfig(next: FluidConfig) {
        cfg = next
        refreshFonts()
        applyTargets()
    }

    fun refreshFonts() {
        titlePaint.typeface = ColorOSAssets.sansBold
        subPaint.typeface = ColorOSAssets.sansMedium
        chargePaint.typeface = ColorOSAssets.chargeFont
    }

    fun bind(event: FluidEvent?, expand: Boolean = false) {
        refreshFonts()
        active = event
        mode = when {
            event == null -> FluidMode.HIDDEN
            expand -> FluidMode.EXPANDED
            else -> FluidMode.COMPACT
        }
        if (mode == FluidMode.HIDDEN) {
            shrinkOnSettle = true
        } else {
            shrinkOnSettle = false
            syncWindowBounds()
        }
        applyTargets()
    }

    fun updateInPlace(event: FluidEvent) {
        active = event
        if (mode == FluidMode.COMPACT) {
            applyTargets()
        }
        driver.wake()
        invalidate()
    }

    fun setExpanded(expand: Boolean) {
        val ev = active ?: return
        if (ev.type == FluidType.RINGER) return
        val next = if (expand) FluidMode.EXPANDED else FluidMode.COMPACT
        if (mode == next) return
        mode = next
        if (expand) {
            shrinkOnSettle = false
            syncWindowBounds()
        } else {
            shrinkOnSettle = true
        }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        applyTargets()
    }

    fun currentMode(): FluidMode = mode
    fun currentEvent(): FluidEvent? = active

    private fun compactWidthFor(ev: FluidEvent?): Float = when (ev?.type) {
        FluidType.MEDIA -> 356f       // Компактная пилюля: обложка + камера + эквалайзер
        FluidType.CHARGING -> 418f    // Молния + процент + ватты
        FluidType.RINGER -> 372f      // Иконка режима + статус
        FluidType.NOTIFICATION -> 580f // Иконка + короткий заголовок
        null -> cameraDia
    }.coerceAtMost(screenW - 80f)

    private fun expandedHeightFor(ev: FluidEvent?): Float = when (ev?.type) {
        FluidType.MEDIA -> 436f
        FluidType.NOTIFICATION -> 310f
        FluidType.CHARGING -> 276f
        else -> 260f
    }

    private fun syncWindowBounds() {
        val topBase = (cfg.centerYPx - cfg.pillHeightPx / 2).coerceAtLeast(8)
        when (mode) {
            FluidMode.HIDDEN -> {
                onRequestWindowBounds?.invoke(2, 2, false, false)
            }
            FluidMode.COMPACT -> {
                val w = (compactWidthFor(active) + 64f).toInt().coerceAtMost(screenW)
                val h = topBase + cfg.pillHeightPx + 36
                onRequestWindowBounds?.invoke(w, h, false, true)
            }
            FluidMode.EXPANDED -> {
                val h = topBase + expandedHeightFor(active).toInt() + 64
                onRequestWindowBounds?.invoke(screenW, h, true, true)
            }
        }
    }

    private fun applyTargets() {
        val compactH = cfg.pillHeightPx.toFloat()
        val compactTop = (cfg.centerYPx - compactH / 2f).coerceAtLeast(8f)

        when (mode) {
            FluidMode.HIDDEN -> {
                spW.target = cameraDia
                spH.target = cameraDia
                spTop.target = cfg.centerYPx - cameraDia / 2f
                spRad.target = cameraDia / 2f
                spAlpha.target = 0f
                spExp.target = 0f
            }
            FluidMode.COMPACT -> {
                spW.target = compactWidthFor(active)
                spH.target = compactH
                spTop.target = compactTop
                spRad.target = compactH / 2f
                spAlpha.target = 1f
                spExp.target = 0f
            }
            FluidMode.EXPANDED -> {
                spW.target = (screenW - 56f)
                spH.target = expandedHeightFor(active)
                spTop.target = compactTop
                spRad.target = 78f // 28dp на 2.75x — фирменное скругление карточек ColorOS 16
                spAlpha.target = 1f
                spExp.target = 1f
            }
        }
        driver.wake()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        driver.stop()
    }

    override fun onDraw(canvas: Canvas) {
        val a = spAlpha.value.coerceIn(0f, 1f)
        if (a <= 0.01f) return
        val ev = active ?: return

        val cx = width / 2f + spDragX.value
        val curW = spW.value.coerceAtLeast(cameraDia)
        val curH = (spH.value + spDragY.value).coerceAtLeast(cameraDia)
        val top = spTop.value
        val rad = spRad.value.coerceAtMost(min(curW, curH) / 2f)
        val exp = spExp.value.coerceIn(0f, 1f)

        bodyRect.set(cx - curW / 2f, top, cx + curW / 2f, top + curH)

        // 1. Мягкая тень (усиливается при раскрытии карточки)
        shadowPaint.alpha = (a * (40f + 90f * exp)).toInt().coerceIn(0, 255)
        tmpRect.set(bodyRect.left + 4f, bodyRect.top + 8f, bodyRect.right - 4f, bodyRect.bottom + 14f)
        canvas.drawRoundRect(tmpRect, rad, rad, shadowPaint)

        // 2. Корпус: чисто-чёрный в компактном виде, мягкое тонирование от обложки в раскрытом плеере ColorOS 16
        if (ev.type == FluidType.MEDIA && exp > 0.08f) {
            val tint = ColorOSAssets.darkTintFromAccent(ev.accentColor)
            val grad = LinearGradient(
                bodyRect.left, bodyRect.top, bodyRect.right, bodyRect.bottom,
                blendColor(Color.BLACK, tint, exp * 0.9f),
                blendColor(Color.BLACK, Color.rgb(12, 14, 18), exp),
                Shader.TileMode.CLAMP
            )
            bodyPaint.shader = grad
        } else {
            bodyPaint.shader = null
            bodyPaint.color = ColorOSAssets.COLOR_BG_AMOLED
        }
        bodyPaint.alpha = (255 * a).toInt()
        canvas.drawRoundRect(bodyRect, rad, rad, bodyPaint)
        bodyPaint.shader = null

        // 3. Тончайшая стеклянная грань ColorOS 16
        rimPaint.color = if (ev.type == FluidType.CHARGING) {
            Color.argb((72 * a).toInt(), 44, 229, 116)
        } else {
            Color.argb(((34f + 22f * exp) * a).toInt(), 255, 255, 255)
        }
        tmpRect.set(bodyRect.left + 1f, bodyRect.top + 1f, bodyRect.right - 1f, bodyRect.bottom - 1f)
        canvas.drawRoundRect(tmpRect, rad, rad, rimPaint)

        // 4. Содержимое внутри с клипом по контуру
        canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(bodyRect, rad, rad, Path.Direction.CW)
        canvas.clipPath(clipPath)

        val compactA = ((1f - exp * 2.3f).coerceIn(0f, 1f) * a * 255f).toInt()
        val expandA = (((exp - 0.30f) / 0.70f).coerceIn(0f, 1f) * a * 255f).toInt()

        if (compactA > 4) drawCompact(canvas, bodyRect, ev, compactA)
        if (expandA > 4) drawExpanded(canvas, bodyRect, ev, expandA)
        canvas.restore()
    }

    private fun drawCompact(canvas: Canvas, r: RectF, ev: FluidEvent, alpha: Int) {
        val cy = r.centerY()
        val pad = 16f
        val iconSz = (r.height() - 24f).coerceIn(36f, 48f)
        val leftX = r.left + pad
        val iconTop = cy - iconSz / 2f

        when (ev.type) {
            FluidType.MEDIA -> {
                // Левая зона: мини-обложка альбома (скруглённый квадрат как в ColorOS 16)
                drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, iconSz * 0.28f, alpha)
                // Правая зона: фирменный 4-полосный эквалайзер ColorOS (voiceprint)
                drawVoiceprint(canvas, r.right - pad - 44f, cy, 40f, iconSz * 0.62f, ev.accentColor, alpha, ev.isPlaying)
            }

            FluidType.CHARGING -> {
                // Зелёная молния слева
                drawBoltIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.42f, ColorOSAssets.COLOR_SUPERVOOC, alpha)
                // Справа: процент + ватты фирменным шрифтом OPPOSans4.0Charge
                chargePaint.color = ColorOSAssets.COLOR_SUPERVOOC
                chargePaint.alpha = alpha
                chargePaint.textSize = 30f
                chargePaint.textAlign = Paint.Align.RIGHT
                val label = if (ev.wattsLabel.isNotEmpty()) "${ev.batteryPct}% · ${ev.wattsLabel}" else "${ev.batteryPct}%"
                canvas.drawText(label, r.right - pad - 4f, cy + 10f, chargePaint)
                chargePaint.textAlign = Paint.Align.LEFT
            }

            FluidType.RINGER -> {
                drawRingerIcon(canvas, leftX + iconSz / 2f, cy, iconSz * 0.36f, ev.ringerMode, ev.accentColor, alpha)
                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 27f
                titlePaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(ev.title, r.right - pad - 6f, cy + 9f, titlePaint)
                titlePaint.textAlign = Paint.Align.LEFT
            }

            FluidType.NOTIFICATION -> {
                // Левая зона: иконка приложения
                drawRoundedArtwork(canvas, ev, leftX, iconTop, iconSz, iconSz / 2f, alpha)
                // Правая зона (справа от камеры): аккуратно обрезанный заголовок
                val rightZoneStart = r.centerX() + 42f
                val rightZoneEnd = r.right - pad - 4f
                val avail = (rightZoneEnd - rightZoneStart).coerceAtLeast(0f)
                if (avail > 20f) {
                    titlePaint.color = Color.WHITE
                    titlePaint.alpha = alpha
                    titlePaint.textSize = 27f
                    val ellip = TextUtils.ellipsize(ev.title, titlePaint, avail, TextUtils.TruncateAt.END)
                    canvas.drawText(ellip, 0, ellip.length, rightZoneStart, cy + 9f, titlePaint)
                }
            }
        }
    }

    private fun drawExpanded(canvas: Canvas, r: RectF, ev: FluidEvent, alpha: Int) {
        val pad = 42f
        val topY = r.top + 86f // Ниже выреза камеры, чтобы камера сидела в тёмной верхней кромке

        btnPrev.setEmpty()
        btnPlay.setEmpty()
        btnNext.setEmpty()
        btnOpen.setEmpty()

        when (ev.type) {
            FluidType.MEDIA -> {
                // Верхний ряд: обложка 148px + название/артист + эквалайзер
                val artSz = 148f
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, artSz, 36f, alpha)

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

                // Ползунок перемотки в точных цветах MediaControl.upk (#26FFFFFF трек, #FFFFFF прогресс)
                val sliderY = topY + artSz + 46f
                val sliderL = r.left + pad
                val sliderR = r.right - pad
                val progress = if (ev.durationMs > 0L) (ev.positionMs.toFloat() / ev.durationMs.toFloat()).coerceIn(0f, 1f) else 0.35f

                fillPaint.color = Color.argb(((0x26 / 255f) * alpha).toInt(), 255, 255, 255)
                tmpRect.set(sliderL, sliderY, sliderR, sliderY + 10f)
                canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)

                fillPaint.color = Color.argb(alpha, 255, 255, 255)
                tmpRect.set(sliderL, sliderY, sliderL + (sliderR - sliderL) * progress, sliderY + 10f)
                canvas.drawRoundRect(tmpRect, 5f, 5f, fillPaint)

                if (ev.durationMs > 0L) {
                    subPaint.textSize = 24f
                    subPaint.alpha = ((0x8A / 255f) * alpha).toInt()
                    canvas.drawText(formatTime(ev.positionMs), sliderL, sliderY + 38f, subPaint)
                    subPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText(formatTime(ev.durationMs), sliderR, sliderY + 38f, subPaint)
                    subPaint.textAlign = Paint.Align.LEFT
                }

                // Нижний ряд: чистые векторные кнопки управления ColorOS 16
                val ctrlY = sliderY + 88f
                val cx = r.centerX()
                val hitR = 54f
                btnPrev.set(cx - 178f - hitR, ctrlY - hitR, cx - 178f + hitR, ctrlY + hitR)
                btnPlay.set(cx - hitR, ctrlY - hitR, cx + hitR, ctrlY + hitR)
                btnNext.set(cx + 178f - hitR, ctrlY - hitR, cx + 178f + hitR, ctrlY + hitR)

                drawSkipGlyph(canvas, btnPrev.centerX(), ctrlY, next = false, alpha = alpha)
                drawPlayPauseGlyph(canvas, btnPlay.centerX(), ctrlY, playing = ev.isPlaying, alpha = alpha)
                drawSkipGlyph(canvas, btnNext.centerX(), ctrlY, next = true, alpha = alpha)
            }

            FluidType.NOTIFICATION -> {
                val avSz = 104f
                drawRoundedArtwork(canvas, ev, r.left + pad, topY, avSz, avSz / 2f, alpha)

                val tx = r.left + pad + avSz + 28f
                val maxW = (r.right - pad - tx).coerceAtLeast(80f)

                titlePaint.color = Color.WHITE
                titlePaint.alpha = alpha
                titlePaint.textSize = 38f
                val tShown = TextUtils.ellipsize(ev.title, titlePaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(tShown, 0, tShown.length, tx, topY + 42f, titlePaint)

                subPaint.color = Color.argb((alpha * 0.85f).toInt(), 255, 255, 255)
                subPaint.textSize = 31f
                val sShown = TextUtils.ellipsize(ev.subtitle, subPaint, maxW, TextUtils.TruncateAt.END)
                canvas.drawText(sShown, 0, sShown.length, tx, topY + 88f, subPaint)

                // Кнопка «Открыть» внизу карточки
                btnOpen.set(r.left + pad, topY + avSz + 30f, r.right - pad, topY + avSz + 102f)
                fillPaint.color = Color.argb((34 * alpha / 255f).toInt(), 255, 255, 255)
                canvas.drawRoundRect(btnOpen, 36f, 36f, fillPaint)

                titlePaint.textSize = 31f
                titlePaint.textAlign = Paint.Align.CENTER
                canvas.drawText("Открыть", btnOpen.centerX(), btnOpen.centerY() + 11f, titlePaint)
                titlePaint.textAlign = Paint.Align.LEFT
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

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return "%d:%02d".format(sec / 60L, sec % 60L)
    }

    private fun blendColor(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        val r = (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt()
        val g = (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt()
        val bl = (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt()
        return Color.rgb(r, g, bl)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_OUTSIDE) {
            if (mode == FluidMode.EXPANDED) setExpanded(false)
            return true
        }
        val x = event.x
        val y = event.y
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                downX = x; downY = y
                dragging = true; moved = false
                if (mode == FluidMode.EXPANDED && !bodyRect.contains(x, y)) {
                    setExpanded(false)
                    dragging = false
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) return false
                val dx = x - downX
                val dy = y - downY
                if (abs(dx) > 16f || abs(dy) > 16f) moved = true
                spDragX.target = dx * 0.18f
                spDragY.target = if (mode == FluidMode.COMPACT) (dy * 0.30f).coerceIn(-14f, 80f) else (dy * 0.22f).coerceIn(-80f, 30f)
                driver.wake()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!dragging) return false
                dragging = false
                val dx = x - downX
                val dy = y - downY
                spDragX.target = 0f
                spDragY.target = 0f
                driver.wake()

                val ev = active ?: return true
                if (!moved) {
                    if (mode == FluidMode.EXPANDED) {
                        when {
                            btnPlay.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaPlayPause?.invoke() }
                            btnPrev.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaPrev?.invoke() }
                            btnNext.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onMediaNext?.invoke() }
                            btnOpen.contains(x, y) -> { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); onOpenEvent?.invoke(ev) }
                            else -> setExpanded(false)
                        }
                    } else if (mode == FluidMode.COMPACT) {
                        if (ev.type == FluidType.RINGER) onDismissEvent?.invoke(ev)
                        else setExpanded(true)
                    }
                } else {
                    if (mode == FluidMode.COMPACT && dy > 65f) setExpanded(true)
                    else if (mode == FluidMode.EXPANDED && dy < -65f) setExpanded(false)
                    else if (mode == FluidMode.COMPACT && (dy < -45f || abs(dx) > 120f)) onDismissEvent?.invoke(ev)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
