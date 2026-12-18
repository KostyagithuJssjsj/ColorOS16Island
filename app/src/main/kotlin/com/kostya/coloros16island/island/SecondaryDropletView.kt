package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import com.kostya.coloros16island.AppleCamlEngine
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidType

/**
 * Круглая вторичная капля Dynamic Island (для 2+ одновременных Live Activities).
 * Поддерживает точные состояния Apple CAML (`breathe`, `CA_BATTERY_MINIMAL`, `CA_RINGER_MINIMAL`),
 * обложку трека, векторные иконки и бейдж `+N` при 3+ активностях.
 */
class SecondaryDropletView(context: Context) : FrameLayout(context) {

    private val density: Float
        get() = resources.displayMetrics.density.coerceAtLeast(1f)

    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density + 0.5f).toInt()

    private val camlView = CamlIconView(context)
    private val artworkView = RoundedArtworkView(context)
    private val iconView = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val dotView = View(context)
    private val countBadge = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        typeface = ColorOSAssets.sansBold
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(6f)
            setColor(0xDD1C1C1E.toInt())
            setStroke(dpInt(0.75f).coerceAtLeast(1), 0x44FFFFFF)
        }
        setPadding(dpInt(3.5f), 0, dpInt(3.5f), 0)
        visibility = GONE
    }

    private var caInCall: AppleCamlEngine.CamlInstance? = null
    private var caVideoCall: AppleCamlEngine.CamlInstance? = null
    private var caAudioRecording: AppleCamlEngine.CamlInstance? = null
    private var caBatteryMinimal: AppleCamlEngine.CamlInstance? = null
    private var caRingerMinimal: AppleCamlEngine.CamlInstance? = null
    private var caNavigation: AppleCamlEngine.CamlInstance? = null
    private var caTethering: AppleCamlEngine.CamlInstance? = null
    private var caFlashlight: AppleCamlEngine.CamlInstance? = null

    init {
        clipChildren = false
        clipToPadding = false
        isClickable = false
        isFocusable = false

        val iconPx = dpInt(20f)
        val artPx = dpInt(21f)
        artworkView.setCornerRadiusPx(artPx * 0.5f)

        addView(camlView, LayoutParams(iconPx, iconPx, Gravity.CENTER))
        addView(artworkView, LayoutParams(artPx, artPx, Gravity.CENTER))
        addView(iconView, LayoutParams(dpInt(18f), dpInt(18f), Gravity.CENTER))
        addView(dotView, LayoutParams(dpInt(10f), dpInt(10f), Gravity.CENTER))
        addView(
            countBadge,
            LayoutParams(LayoutParams.WRAP_CONTENT, dpInt(13f), Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = -dpInt(2f)
                bottomMargin = -dpInt(1f)
            }
        )
        hideAllLayers()
    }

    private fun hideAllLayers() {
        camlView.visibility = GONE
        artworkView.visibility = GONE
        iconView.visibility = GONE
        dotView.visibility = GONE
    }

    private fun obtainCaml(
        cur: AppleCamlEngine.CamlInstance?,
        pkg: String,
        initState: String?,
        animated: Boolean = false,
        setter: (AppleCamlEngine.CamlInstance?) -> Unit
    ): AppleCamlEngine.CamlInstance? {
        if (cur != null) return cur
        val created = ColorOSAssets.createCamlInstance(pkg, context)
        if (created != null && !initState.isNullOrEmpty()) {
            created.setState(initState, animated = animated)
        }
        setter(created)
        return created
    }

    fun bind(event: FluidEvent?, extraCount: Int) {
        if (event == null) {
            hideAllLayers()
            camlView.setInstance(null)
            countBadge.visibility = GONE
            return
        }

        hideAllLayers()
        var shown = false

        when (event.type) {
            FluidType.CALL -> {
                val inst = if (event.isVideoCall) {
                    obtainCaml(caVideoCall, ColorOSAssets.CA_VIDEO_CALL, "breathe", animated = true) { caVideoCall = it }
                } else {
                    obtainCaml(caInCall, ColorOSAssets.CA_IN_CALL, "breathe", animated = true) { caInCall = it }
                }
                if (inst != null) {
                    camlView.setInstance(inst)
                    camlView.visibility = VISIBLE
                    shown = true
                }
            }
            FluidType.RECORDING -> {
                if (event.isVoiceRecording) {
                    val inst = obtainCaml(caAudioRecording, ColorOSAssets.CA_AUDIO_RECORDING, "breathe", animated = true) {
                        caAudioRecording = it
                    }
                    if (inst != null) {
                        camlView.setInstance(inst)
                        camlView.visibility = VISIBLE
                        shown = true
                    }
                }
            }
            FluidType.CHARGING -> {
                val pct = event.batteryPct.coerceIn(1, 100)
                val st = when {
                    event.isLowPowerMode -> "yellow"
                    pct <= 10 -> "red-low"
                    pct <= 20 -> "red"
                    else -> "green"
                }
                val inst = obtainCaml(caBatteryMinimal, ColorOSAssets.CA_BATTERY_MINIMAL, null) { caBatteryMinimal = it }
                if (inst != null) {
                    if (inst.currentState != st) inst.setState(st, animated = true)
                    inst.setDynamicValue("Fill", "bounds.size.width", 19.5f + 85.5f * (pct.coerceAtLeast(6) / 100f))
                    inst.setDynamicValue("battery percentage", "string", "$pct")
                    camlView.setInstance(inst)
                    camlView.visibility = VISIBLE
                    shown = true
                }
            }
            FluidType.RINGER -> {
                val muted = event.ringerMode != AudioManager.RINGER_MODE_NORMAL
                val target = if (muted) "silent" else "ringer"
                val inst = obtainCaml(caRingerMinimal, ColorOSAssets.CA_RINGER_MINIMAL, target) { caRingerMinimal = it }
                if (inst != null) {
                    if (inst.currentState != target) inst.setState(target, animated = true)
                    camlView.setInstance(inst)
                    camlView.visibility = VISIBLE
                    shown = true
                }
            }
            FluidType.NAVIGATION -> {
                val inst = obtainCaml(caNavigation, ColorOSAssets.CA_NAVIGATION, "breathe", animated = true) { caNavigation = it }
                if (inst != null) {
                    camlView.setInstance(inst)
                    camlView.visibility = VISIBLE
                    shown = true
                }
            }
            FluidType.HOTSPOT -> {
                val inst = obtainCaml(caTethering, ColorOSAssets.CA_TETHERING, "breathe", animated = true) { caTethering = it }
                if (inst != null) {
                    camlView.setInstance(inst)
                    camlView.visibility = VISIBLE
                    shown = true
                }
            }
            FluidType.TORCH -> {
                val inst = obtainCaml(caFlashlight, ColorOSAssets.CA_FLASHLIGHT_LEADING, "OFF") { caFlashlight = it }
                if (inst != null) {
                    if (inst.currentState != "ON") inst.setState("ON", animated = true)
                    camlView.setInstance(inst)
                    camlView.visibility = VISIBLE
                    shown = true
                }
            }
            FluidType.MEDIA -> {
                val bmp = event.artwork
                if (bmp != null && !bmp.isRecycled) {
                    artworkView.setArtwork(bmp, event.icon, event.accentColor)
                    artworkView.visibility = VISIBLE
                    shown = true
                }
            }
            FluidType.TIMER -> {
                val d = ColorOSAssets.getOneUi8Icon("oneui8_ic_timer", context, "droplet_timer")
                if (d != null) {
                    val m = d.constantState?.newDrawable(resources)?.mutate() ?: d.mutate()
                    m.setTint(if (event.isStopwatch) ColorOSAssets.COLOR_STOPWATCH_CYAN else ColorOSAssets.COLOR_TIMER_ORANGE)
                    iconView.setImageDrawable(m)
                    iconView.visibility = VISIBLE
                    shown = true
                }
            }
            else -> {}
        }

        if (!shown) {
            val bmp = event.artwork
            val d = event.icon
            if (bmp != null && !bmp.isRecycled) {
                artworkView.setArtwork(bmp, d, event.accentColor)
                artworkView.visibility = VISIBLE
            } else if (d != null) {
                iconView.setImageDrawable(d)
                iconView.visibility = VISIBLE
            } else {
                dotView.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(event.accentColor)
                }
                dotView.visibility = VISIBLE
            }
        }

        if (extraCount > 0) {
            countBadge.text = "+$extraCount"
            countBadge.visibility = VISIBLE
        } else {
            countBadge.visibility = GONE
        }
    }

    fun setScreenOn(on: Boolean) {
        camlView.setScreenOn(on)
    }
}
