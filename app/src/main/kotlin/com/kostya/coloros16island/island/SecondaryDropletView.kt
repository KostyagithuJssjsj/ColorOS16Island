package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Outline
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidType
import kotlin.math.roundToInt

/**
 * Вторичная «капля» справа от основного Dynamic Island для фоновой активности.
 * Размещается в [IslandHostContainer.dropletLayer], синхронизируется с [dropletRect]
 * и плавно появляется/исчезает синхронно с метабол-перешейком AGSL-шейдера.
 */
class SecondaryDropletView(context: Context) : FrameLayout(context) {

    private val density = resources.displayMetrics.density.coerceAtLeast(1f)
    private fun dpInt(v: Float): Int = (v * density).roundToInt()

    private val iconImage = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        clipToOutline = true
    }

    private val camlView = CamlAssetView(context).apply {
        visibility = View.GONE
    }

    private val spectrumView = SpectrumBarsView(context, barCount = 4).apply {
        visibility = View.GONE
    }

    private var currentEvent: FluidEvent? = null

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE

        addView(iconImage, LayoutParams(dpInt(22f), dpInt(22f), Gravity.CENTER))
        addView(camlView, LayoutParams(dpInt(22f), dpInt(22f), Gravity.CENTER))
        addView(spectrumView, LayoutParams(dpInt(18f), dpInt(13f), Gravity.CENTER))
    }

    fun bind(event: FluidEvent?) {
        currentEvent = event
        if (event == null) {
            visibility = View.GONE
            return
        }

        val accent = if (event.accentColor != 0) event.accentColor else ColorOSAssets.COLOR_RING_ACCENT
        when (event.type) {
            FluidType.MEDIA -> {
                camlView.visibility = View.GONE
                if (event.artwork != null && !event.artwork.isRecycled) {
                    iconImage.visibility = View.VISIBLE
                    iconImage.setImageBitmap(event.artwork)
                    iconImage.background = null
                    spectrumView.visibility = View.GONE
                } else {
                    iconImage.visibility = View.GONE
                    spectrumView.visibility = View.VISIBLE
                    spectrumView.setAccentColor(accent)
                    spectrumView.setPlaying(event.isPlaying)
                }
            }
            FluidType.CALL -> {
                iconImage.visibility = View.GONE
                spectrumView.visibility = View.GONE
                camlView.visibility = View.VISIBLE
                val pkg = if (event.isVideoCall) ColorOSAssets.CA_VIDEO_CALL else ColorOSAssets.CA_IN_CALL
                camlView.loadPackage(pkg, animated = true)
            }
            FluidType.RECORDING -> {
                iconImage.visibility = View.GONE
                spectrumView.visibility = View.GONE
                camlView.visibility = View.VISIBLE
                camlView.loadPackage(ColorOSAssets.CA_AUDIO_RECORDING, animated = true)
            }
            else -> {
                camlView.visibility = View.GONE
                spectrumView.visibility = View.GONE
                iconImage.visibility = View.VISIBLE
                if (event.artwork != null && !event.artwork.isRecycled) {
                    iconImage.setImageBitmap(event.artwork)
                    iconImage.background = null
                } else if (event.icon != null) {
                    iconImage.setImageDrawable(event.icon)
                    iconImage.background = null
                } else {
                    iconImage.setImageDrawable(null)
                    iconImage.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(accent)
                    }
                }
            }
        }
    }

    fun updateAudioSpectrum(bands: FloatArray) {
        if (currentEvent?.type == FluidType.MEDIA && spectrumView.visibility == View.VISIBLE) {
            spectrumView.updateSpectrum(bands)
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        camlView.setScreenInteractive(interactive)
    }

    fun syncGeometry(dropRect: RectF, dropProgress: Float) {
        if (currentEvent == null || dropRect.isEmpty || dropProgress <= 0.04f) {
            if (visibility != View.GONE) visibility = View.GONE
            return
        }
        val size = dropRect.width().roundToInt().coerceAtLeast(1)
        val lp = layoutParams as? LayoutParams
        if (lp != null && (lp.width != size || lp.height != size)) {
            lp.width = size
            lp.height = size
            layoutParams = lp
        }
        translationX = dropRect.left
        translationY = dropRect.top
        alpha = ((dropProgress - 0.15f) / 0.75f).coerceIn(0f, 1f)
        val s = (0.72f + 0.28f * dropProgress).coerceIn(0.5f, 1f)
        scaleX = s
        scaleY = s
        if (visibility != View.VISIBLE) visibility = View.VISIBLE
    }
}
