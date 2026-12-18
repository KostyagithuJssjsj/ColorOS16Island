package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.AppleCamlEngine
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidAction
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidType

/**
 * Карточка таймера, секундомера и записи (экран / голос).
 *
 * - Для голосовой записи использует оригинальный Apple `AudioRecording-D73.ca` (`"breathe"`).
 * - Для таймера/секундомера — чистый вектор `oneui8_ic_timer` + моноширинные `tnum` цифры.
 * - Семантический подбор кнопок Pause/Resume и Stop/Cancel (никогда не путает «+1:00» со «Стоп»).
 * - Кэширование сигнатуры кнопок (не перестраивает View на каждый 1Hz тик).
 */
class TimerIslandCard(context: Context) : BaseIslandCardView(context) {

    private var caRecording: AppleCamlEngine.CamlInstance? = null
    private var lastActionSignature: String = ""

    // Компактные элементы
    private val compactCaml = CamlIconView(context)
    private val compactIcon = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val compactTime = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansBold
        setTextColor(ColorOSAssets.COLOR_TIMER_ORANGE)
        fontFeatureSettings = "tnum"
        maxLines = 1
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }

    // Раскрытая 86dp капсула (1:1 iOS Timer / Recording capsule)
    private val expandedRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpInt(16f), dpInt(10f), dpInt(16f), dpInt(10f))
    }
    private val expIconBg = FrameLayout(context)
    private val expCaml = CamlIconView(context)
    private val expVectorIcon = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val expLabel = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = ColorOSAssets.sansMedium
        setTextColor(0xFFB0B0B8.toInt())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val expTimeBig = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        typeface = ColorOSAssets.sansBold
        setTextColor(ColorOSAssets.COLOR_TIMER_ORANGE)
        fontFeatureSettings = "tnum"
        maxLines = 1
    }
    private val actionsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }

    init {
        val iconPx = dpInt(22f)
        addView(compactCaml, LayoutParams(iconPx, iconPx, Gravity.TOP or Gravity.START))
        addView(compactIcon, LayoutParams(dpInt(19f), dpInt(19f), Gravity.TOP or Gravity.START))
        addView(compactTime, LayoutParams(dpInt(76f), dpInt(24f), Gravity.TOP or Gravity.START))

        expIconBg.addView(expCaml, LayoutParams(dpInt(32f), dpInt(32f), Gravity.CENTER))
        expIconBg.addView(expVectorIcon, LayoutParams(dpInt(24f), dpInt(24f), Gravity.CENTER))
        expandedRow.addView(expIconBg, LinearLayout.LayoutParams(dpInt(44f), dpInt(44f)))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(expLabel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(expTimeBig, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        expandedRow.addView(
            textCol,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dpInt(12f)
                marginEnd = dpInt(10f)
            }
        )
        expandedRow.addView(actionsRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(expandedRow, LayoutParams(LayoutParams.MATCH_PARENT, dpInt(86f), Gravity.TOP or Gravity.START))
    }

    override fun bind(event: FluidEvent, isUpdateInPlace: Boolean) {
        boundEvent = event

        val accent = when {
            event.type == FluidType.RECORDING -> ColorOSAssets.COLOR_RECORD_RED
            event.isStopwatch -> ColorOSAssets.COLOR_STOPWATCH_CYAN
            else -> ColorOSAssets.COLOR_TIMER_ORANGE
        }
        compactTime.setTextColor(accent)
        expTimeBig.setTextColor(accent)

        expIconBg.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor((accent and 0x00FFFFFF) or 0x2E000000)
        }

        val useVoiceCaml = event.type == FluidType.RECORDING && event.isVoiceRecording
        if (useVoiceCaml) {
            val inst = caRecording ?: ColorOSAssets.createCamlInstance(ColorOSAssets.CA_AUDIO_RECORDING, context)?.also {
                it.setState("breathe", animated = true)
                caRecording = it
            }
            if (inst != null) {
                compactCaml.setInstance(inst)
                expCaml.setInstance(inst)
                compactCaml.visibility = VISIBLE
                expCaml.visibility = VISIBLE
                compactIcon.visibility = GONE
                expVectorIcon.visibility = GONE
            } else {
                setupFallbackIcon(event, accent)
            }
        } else {
            setupFallbackIcon(event, accent)
        }

        expLabel.text = when {
            event.title.isNotBlank() -> event.title
            event.type == FluidType.RECORDING -> if (event.isVoiceRecording) "Диктофон" else "Запись экрана"
            event.isStopwatch -> "Секундомер"
            else -> "Таймер"
        }
        updateTimeDisplay(event)

        val selected = selectTimerActions(event)
        val sig = buildActionSignature(selected)
        if (sig != lastActionSignature || !isUpdateInPlace) {
            lastActionSignature = sig
            rebuildActionButtons(selected, event)
        }
    }

    private fun setupFallbackIcon(event: FluidEvent, accent: Int) {
        compactCaml.visibility = GONE
        expCaml.visibility = GONE
        compactIcon.visibility = VISIBLE
        expVectorIcon.visibility = VISIBLE

        val resName = if (event.type == FluidType.RECORDING) "oneui8_ic_smart_capture" else "oneui8_ic_timer"
        val loaded = ColorOSAssets.getOneUi8Icon(resName, context, "timer_card_$resName")
        val d1 = loaded?.constantState?.newDrawable(resources)?.mutate()?.also { it.setTint(accent) } ?: event.icon
        val d2 = loaded?.constantState?.newDrawable(resources)?.mutate()?.also { it.setTint(accent) } ?: event.icon
        compactIcon.setImageDrawable(d1)
        expVectorIcon.setImageDrawable(d2)
    }

    private fun selectTimerActions(ev: FluidEvent): List<FluidAction> {
        if (ev.actions.isEmpty()) return emptyList()
        val pauseResume = ev.actions.firstOrNull { a ->
            val l = a.label.lowercase()
            l.contains("пауз") || l.contains("pause") || l.contains("продолж") || l.contains("resume") || l.contains("старт")
        }
        val stopCancel = ev.actions.firstOrNull { a ->
            val l = a.label.lowercase()
            a.style == 2 || l.contains("стоп") || l.contains("stop") || l.contains("отмен") || l.contains("cancel") ||
                l.contains("удалить") || l.contains("delete") || l.contains("сброс") || l.contains("reset") ||
                l.contains("заверш") || l.contains("finish")
        }
        val out = ArrayList<FluidAction>(2)
        if (pauseResume != null) out.add(pauseResume)
        if (stopCancel != null && stopCancel !== pauseResume) out.add(stopCancel)
        if (out.isEmpty()) {
            out.addAll(ev.actions.take(2))
        }
        return out
    }

    private fun rebuildActionButtons(actions: List<FluidAction>, ev: FluidEvent) {
        actionsRow.removeAllViews()
        actions.forEachIndexed { idx, action ->
            val l = action.label.lowercase()
            val isPause = l.contains("пауз") || l.contains("pause")
            val isResume = l.contains("продолж") || l.contains("resume") || l.contains("старт")
            val isStop = action.style == 2 || l.contains("стоп") || l.contains("stop") ||
                l.contains("отмен") || l.contains("cancel") || l.contains("заверш")

            val iconName = when {
                isPause -> "oneui8_ic_media_pause"
                isResume -> "oneui8_ic_media_play"
                else -> null
            }
            val iconDrawable = iconName?.let { ColorOSAssets.getOneUi8Icon(it, context, "timer_btn_$it") }
            val glyph = when {
                isStop -> "✕"
                isPause -> "Ⅱ"
                isResume -> "▶"
                else -> action.label.take(3)
            }
            val styledAction = if (isStop && action.style == 0) {
                action.copy(style = 2)
            } else if ((isPause || isResume) && action.style == 0) {
                action.copy(style = 3)
            } else {
                action
            }
            val btn = createIosCircleActionButton(
                action = styledAction,
                ev = ev,
                sizeDp = 42f,
                iconDrawable = iconDrawable,
                fallbackGlyph = glyph
            )
            if (idx > 0) {
                (btn.layoutParams as? LinearLayout.LayoutParams)?.marginStart = dpInt(10f)
            }
            actionsRow.addView(btn)
        }
    }

    private fun updateTimeDisplay(ev: FluidEvent) {
        val text = when {
            ev.isPaused && ev.badge.isNotBlank() -> ev.badge
            ev.chronometerEnabled -> formatChronometer(ev).ifBlank { ev.badge.ifBlank { "0:00" } }
            ev.badge.isNotBlank() -> ev.badge
            else -> "0:00"
        }
        compactTime.text = text
        expTimeBig.text = text
    }

    override fun onClockTick() {
        val ev = boundEvent ?: return
        if (ev.chronometerEnabled && !ev.isPaused) {
            updateTimeDisplay(ev)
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
        val compactAlpha = (1f - p * 2.4f).coerceIn(0f, 1f)

        val camlW = compactCaml.layoutParams.width.toFloat()
        val padCaml = maxOf(dp(10f), (curH - camlW) * 0.5f)
        compactCaml.translationX = bLeft + padCaml
        compactCaml.translationY = (curH - camlW) * 0.5f
        compactCaml.alpha = compactAlpha

        val icoW = compactIcon.layoutParams.width.toFloat()
        val padIco = maxOf(dp(11f), (curH - icoW) * 0.5f)
        compactIcon.translationX = bLeft + padIco
        compactIcon.translationY = (curH - icoW) * 0.5f
        compactIcon.alpha = compactAlpha

        val timeW = compactTime.layoutParams.width.toFloat()
        val timeH = compactTime.layoutParams.height.toFloat()
        compactTime.translationX = bRight - dp(12f) - timeW
        compactTime.translationY = (curH - timeH) * 0.5f
        compactTime.alpha = compactAlpha
        setViewVisible(compactTime, compactAlpha > 0.02f)

        val expAlpha = ((p - 0.30f) / 0.55f).coerceIn(0f, 1f)
        expandedRow.alpha = expAlpha
        expandedRow.translationY = (1f - expAlpha) * dp(6f)
        setViewVisible(expandedRow, expAlpha > 0.02f)
    }

    override fun setScreenOn(on: Boolean) {
        super.setScreenOn(on)
        compactCaml.setScreenOn(on)
        expCaml.setScreenOn(on)
    }
}
