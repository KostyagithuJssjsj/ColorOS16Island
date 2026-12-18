package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.AppleCamlEngine
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidAction
import com.kostya.coloros16island.FluidEvent

/**
 * Карточка звонка Dynamic Island (входящий и активный вызов, аудио и видео).
 *
 * Особенности:
 * - Оригинальные Apple CAML `InCall-D73.ca` и `VideoCall-D73.ca` с анимацией `"breathe"`.
 * - Семантический подбор кнопок по `action.style` по всему списку `event.actions`
 *   (никогда не теряет кнопку «Сбросить» на индексе 2!).
 * - Кэш сигнатуры кнопок: при 1Hz-тике таймера звонка кнопки НЕ пересоздаются.
 */
class CallIslandCard(context: Context) : BaseIslandCardView(context) {

    private var caInCall: AppleCamlEngine.CamlInstance? = null
    private var caVideoCall: AppleCamlEngine.CamlInstance? = null
    private var lastActionSignature: String = ""

    // Компактные элементы
    private val compactIcon = CamlIconView(context)
    private val compactTime = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansBold
        setTextColor(ColorOSAssets.COLOR_CALL_GREEN)
        fontFeatureSettings = "tnum"
        maxLines = 1
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }

    // Раскрытая 86dp капсула (1:1 iOS Call Capsule)
    private val expandedRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpInt(16f), dpInt(10f), dpInt(16f), dpInt(10f))
    }
    private val expAvatar = RoundedArtworkView(context).apply {
        setCornerRadiusPx(dp(24f))
    }
    private val expCaml = CamlIconView(context)
    private val expTitle = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        typeface = ColorOSAssets.sansBold
        setTextColor(Color.WHITE)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val expSubtitle = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansMedium
        setTextColor(ColorOSAssets.COLOR_CALL_GREEN)
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val actionsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }

    init {
        val iconSize = dpInt(22f)
        addView(compactIcon, LayoutParams(iconSize, iconSize, Gravity.TOP or Gravity.START))
        addView(compactTime, LayoutParams(dpInt(72f), dpInt(24f), Gravity.TOP or Gravity.START))

        val avatarBox = FrameLayout(context).apply {
            addView(expAvatar, LayoutParams(dpInt(46f), dpInt(46f), Gravity.CENTER))
            addView(expCaml, LayoutParams(dpInt(34f), dpInt(34f), Gravity.CENTER))
        }
        expandedRow.addView(avatarBox, LinearLayout.LayoutParams(dpInt(48f), dpInt(48f)))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(expTitle, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(
                expSubtitle,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(2f)
                }
            )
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

        val inst = if (event.isVideoCall) {
            caVideoCall ?: ColorOSAssets.createCamlInstance(ColorOSAssets.CA_VIDEO_CALL, context)?.also {
                it.setState("breathe", animated = true)
                caVideoCall = it
            }
        } else {
            caInCall ?: ColorOSAssets.createCamlInstance(ColorOSAssets.CA_IN_CALL, context)?.also {
                it.setState("breathe", animated = true)
                caInCall = it
            }
        }
        compactIcon.setInstance(inst)
        expCaml.setInstance(inst)

        val hasBmp = event.artwork != null && !event.artwork.isRecycled
        if (hasBmp) {
            expAvatar.setArtwork(event.artwork, event.icon, ColorOSAssets.COLOR_CALL_GREEN)
            expAvatar.visibility = VISIBLE
            expCaml.visibility = GONE
        } else {
            expAvatar.visibility = GONE
            expCaml.visibility = VISIBLE
        }

        expTitle.text = event.title.ifBlank { if (event.isIncomingCall) "Входящий вызов" else "Активный вызов" }
        updateCallTimeText(event)

        // Семантический подбор кнопок: никогда не теряем Сбросить/Ответить
        val selectedActions = selectCallActions(event)
        val sig = buildActionSignature(selectedActions)
        if (sig != lastActionSignature || !isUpdateInPlace) {
            lastActionSignature = sig
            rebuildActionButtons(selectedActions, event)
        }
    }

    private fun selectCallActions(ev: FluidEvent): List<FluidAction> {
        if (ev.actions.isEmpty()) return emptyList()
        val decline = ev.actions.firstOrNull { it.style == 2 }
        val accept = ev.actions.firstOrNull { it.style == 1 }
        val utility = ev.actions.firstOrNull { it.style == 0 || it.style == 3 }

        val out = ArrayList<FluidAction>(2)
        if (ev.isIncomingCall) {
            if (decline != null) out.add(decline)
            if (accept != null) out.add(accept)
        } else {
            if (utility != null) out.add(utility)
            if (decline != null) out.add(decline)
        }
        if (out.isEmpty()) {
            out.addAll(ev.actions.take(2))
        }
        return out
    }

    private fun rebuildActionButtons(actions: List<FluidAction>, ev: FluidEvent) {
        actionsRow.removeAllViews()
        actions.forEachIndexed { idx, action ->
            val glyph = when (action.style) {
                1 -> "✓"
                2 -> "✕"
                else -> action.label.take(3)
            }
            val btn = createIosCircleActionButton(
                action = action,
                ev = ev,
                sizeDp = 44f,
                iconDrawable = null,
                fallbackGlyph = glyph
            )
            if (idx > 0) {
                (btn.layoutParams as? LinearLayout.LayoutParams)?.marginStart = dpInt(10f)
            }
            actionsRow.addView(btn)
        }
    }

    private fun updateCallTimeText(ev: FluidEvent) {
        val chrono = formatChronometer(ev)
        val color = if (ev.isIncomingCall) ColorOSAssets.COLOR_CALL_GREEN else ColorOSAssets.COLOR_CALL_GREEN
        compactTime.setTextColor(color)
        expSubtitle.setTextColor(if (ev.isIncomingCall) 0xFFB0B0B8.toInt() else ColorOSAssets.COLOR_CALL_GREEN)

        compactTime.text = when {
            chrono.isNotBlank() -> chrono
            ev.isIncomingCall -> "Вызов"
            else -> "0:00"
        }
        expSubtitle.text = when {
            ev.isIncomingCall && ev.subtitle.isNotBlank() -> ev.subtitle
            ev.isIncomingCall -> "Входящий вызов"
            chrono.isNotBlank() -> chrono
            ev.subtitle.isNotBlank() -> ev.subtitle
            else -> "Активный вызов"
        }
    }

    override fun onClockTick() {
        val ev = boundEvent ?: return
        if (ev.chronometerEnabled) {
            updateCallTimeText(ev)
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

        val iconW = compactIcon.layoutParams.width.toFloat()
        val pad = maxOf(dp(10f), (curH - iconW) * 0.5f)
        compactIcon.translationX = bLeft + pad
        compactIcon.translationY = (curH - iconW) * 0.5f
        compactIcon.alpha = compactAlpha
        setViewVisible(compactIcon, compactAlpha > 0.02f)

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
        compactIcon.setScreenOn(on)
        expCaml.setScreenOn(on)
    }
}
