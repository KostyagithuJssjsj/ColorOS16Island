package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.drawable.GradientDrawable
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
 * Модульная карточка системных событий с оригинальными Apple CoreAnimation (.ca) пакетами:
 * [FluidType.CHARGING], [FluidType.LOW_BATTERY], [FluidType.UNLOCK], [FluidType.RINGER],
 * [FluidType.BLUETOOTH], [FluidType.TORCH], [FluidType.PRIVACY], [FluidType.HOTSPOT].
 */
class CamlEventCard(context: Context) : BaseIslandCardView(context) {

    private val camlExpandedPx = dpInt(42f)
    private val camlCompactPx = dp(24f)

    private val camlHolder = FrameLayout(context).apply {
        pivotX = 0f
        pivotY = 0f
    }

    private val camlView = CamlAssetView(context)

    private val privacyDot = View(context).apply {
        visibility = View.GONE
    }

    private val compactTrailingView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.chargeFont
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }

    private val titleView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        typeface = ColorOSAssets.sansBold
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val subtitleView = TextView(context).apply {
        setTextColor(ColorOSAssets.COLOR_TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansRegular
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val textColumn = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(titleView)
        addView(subtitleView, LinearLayout.LayoutParams(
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
    private var privacyCamActive = false
    private var privacyMicActive = false

    init {
        camlHolder.addView(camlView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        camlHolder.addView(privacyDot, LayoutParams(dpInt(14f), dpInt(14f), Gravity.CENTER))
        addView(camlHolder, LayoutParams(camlExpandedPx, camlExpandedPx, Gravity.TOP or Gravity.START))
        addView(compactTrailingView, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        addView(textColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        addView(actionsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        setExpandProgress(0f)
    }

    fun setPrivacyIndicators(cameraActive: Boolean, micActive: Boolean) {
        privacyCamActive = cameraActive
        privacyMicActive = micActive
        val ev = currentEvent
        if (ev != null && ev.type == FluidType.PRIVACY) {
            applyEventData(ev)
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
        titleView.text = event.title
        subtitleView.text = when {
            event.type == FluidType.CHARGING && event.wattsLabel.isNotBlank() ->
                if (event.subtitle.isNotBlank()) "${event.subtitle} • ${event.wattsLabel}" else event.wattsLabel
            else -> event.subtitle
        }

        val trailingText = when (event.type) {
            FluidType.CHARGING -> buildString {
                if (event.batteryPct > 0) append("${event.batteryPct}%")
                if (event.wattsLabel.isNotBlank()) {
                    if (isNotEmpty()) append(" ")
                    append(event.wattsLabel)
                }
            }.ifBlank { event.badge }
            FluidType.LOW_BATTERY -> if (event.batteryPct > 0) "${event.batteryPct}%" else event.badge
            FluidType.RINGER -> when (event.ringerMode) {
                0 -> "Без звука"
                1 -> "Вибрация"
                else -> "Звук"
            }
            FluidType.TORCH -> "Вкл"
            FluidType.UNLOCK -> if (event.isUnlocked) "Открыто" else ""
            FluidType.HOTSPOT -> if (event.connectedDevices > 0) "${event.connectedDevices}" else event.badge.ifBlank { "Точка" }
            else -> event.badge.ifBlank { event.shortCriticalText }
        }
        compactTrailingView.text = trailingText
        compactTrailingView.setTextColor(resolveAccent(event))

        if (event.type == FluidType.PRIVACY) {
            camlView.visibility = View.GONE
            privacyDot.visibility = View.VISIBLE
            val dotColor = if (privacyCamActive || event.accentColor == ColorOSAssets.COLOR_PRIVACY_CAMERA) {
                ColorOSAssets.COLOR_PRIVACY_CAMERA
            } else {
                ColorOSAssets.COLOR_PRIVACY_MIC
            }
            privacyDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(dotColor)
            }
        } else {
            privacyDot.visibility = View.GONE
            camlView.visibility = View.VISIBLE
            bindCamlForEvent(event)
        }

        populateActionButtons(actionsRow, event, maxButtons = 2)
    }

    private fun bindCamlForEvent(event: FluidEvent) {
        val (pkg, state) = when (event.type) {
            FluidType.CHARGING -> ColorOSAssets.CA_BATTERY to "Charging"
            FluidType.LOW_BATTERY -> ColorOSAssets.CA_LPM to (if (event.isLowPowerMode) "Active" else "Normal")
            FluidType.UNLOCK -> ColorOSAssets.CA_LOCK to (if (event.isUnlocked) "Unlocked" else "Locked")
            FluidType.RINGER -> ColorOSAssets.CA_RINGER_LEADING_D83 to (if (event.ringerMode == 0) "Silent" else "Ring")
            FluidType.BLUETOOTH -> ColorOSAssets.CA_AIRPLAY to null
            FluidType.TORCH -> (if (currentExpandProgress > 0.5f) ColorOSAssets.CA_FLASHLIGHT_EXPANDED else ColorOSAssets.CA_FLASHLIGHT_LEADING) to "On"
            FluidType.HOTSPOT -> ColorOSAssets.CA_TETHERING to null
            else -> ColorOSAssets.CA_BATTERY_MINIMAL to null
        }
        camlView.loadPackage(pkg, initialState = state, animated = true)
    }

    private fun resolveAccent(event: FluidEvent): Int {
        if (event.accentColor != 0) return event.accentColor
        return when (event.type) {
            FluidType.CHARGING -> ColorOSAssets.COLOR_SUPERVOOC
            FluidType.LOW_BATTERY -> ColorOSAssets.COLOR_CALL_RED
            FluidType.TORCH -> ColorOSAssets.COLOR_TORCH_AMBER
            FluidType.HOTSPOT -> ColorOSAssets.COLOR_HOTSPOT_TEAL
            FluidType.BLUETOOTH -> ColorOSAssets.COLOR_BT_BLUE
            FluidType.RINGER -> if (event.ringerMode == 0) ColorOSAssets.COLOR_CALL_RED else ColorOSAssets.COLOR_TEXT_PRIMARY
            FluidType.PRIVACY -> if (privacyCamActive) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
            else -> ColorOSAssets.COLOR_TEXT_PRIMARY
        }
    }

    override fun onScreenInteractive(interactive: Boolean) {
        super.onScreenInteractive(interactive)
        camlView.setScreenInteractive(interactive)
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

        val compactScale = (camlCompactPx / camlExpandedPx.toFloat()).coerceIn(0.25f, 1f)
        val scale = lerp(compactScale, 1f, p)
        val expX = dp(18f)
        val expY = dp(18f)

        camlHolder.scaleX = scale
        camlHolder.scaleY = scale
        camlHolder.translationX = lerp(dp(10f), expX, p)
        camlHolder.translationY = lerp((h - camlCompactPx) * 0.5f, expY, p)

        val compactAlpha = 1f - smoothAlpha(p, 0.05f, 0.40f)
        compactTrailingView.alpha = compactAlpha
        compactTrailingView.visibility = if (compactAlpha > 0.02f && compactTrailingView.text.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        val tw = compactTrailingView.measuredWidth.takeIf { it > 0 } ?: dpInt(56f)
        val th = compactTrailingView.measuredHeight.takeIf { it > 0 } ?: dpInt(18f)
        compactTrailingView.translationX = (w - tw - dp(12f)).coerceAtLeast(dp(12f))
        compactTrailingView.translationY = (h - th) * 0.5f

        val expAlpha = smoothAlpha(p, 0.35f, 0.90f)
        val textLeft = (expX + camlExpandedPx + dp(14f)).roundToInt()
        val textW = (w.roundToInt() - textLeft - dpInt(18f)).coerceAtLeast(0)
        val tLp = textColumn.layoutParams as LayoutParams
        if (tLp.width != textW) {
            tLp.width = textW
            textColumn.layoutParams = tLp
        }
        textColumn.translationX = textLeft.toFloat()
        textColumn.translationY = expY + dp(2f) + (1f - p) * dp(6f)
        textColumn.alpha = expAlpha
        textColumn.visibility = if (expAlpha > 0.02f) View.VISIBLE else View.INVISIBLE

        val padX = dpInt(18f)
        val actW = (w.roundToInt() - padX * 2).coerceAtLeast(0)
        val aLp = actionsRow.layoutParams as LayoutParams
        if (aLp.width != actW) {
            aLp.width = actW
            actionsRow.layoutParams = aLp
        }
        actionsRow.translationX = padX.toFloat()
        actionsRow.translationY = expY + camlExpandedPx + dp(16f) + (1f - p) * dp(8f)
        actionsRow.alpha = expAlpha
        actionsRow.visibility = if (expAlpha > 0.02f && actionsRow.childCount > 0) View.VISIBLE else View.INVISIBLE
    }

    override fun targetCompactWidthPx(portraitRefW: Int, cfg: FluidConfig): Float {
        val ev = currentEvent
        return when (ev?.type) {
            FluidType.UNLOCK, FluidType.PRIVACY -> pt(TapasDeviceProfile.IOS_IDLE_PILL_WIDTH_PT + 34f, portraitRefW)
            FluidType.CHARGING, FluidType.BLUETOOTH -> pt(TapasDeviceProfile.IOS_COMPACT_WIDE_WIDTH_PT, portraitRefW)
            else -> pt(TapasDeviceProfile.IOS_COMPACT_WIDTH_PT, portraitRefW)
        }
    }

    override fun targetExpandedHeightPx(portraitRefW: Int, cfg: FluidConfig): Float {
        val hasActions = currentEvent?.actions?.isNotEmpty() == true
        return if (hasActions) dp(132f) else dp(86f)
    }
}
