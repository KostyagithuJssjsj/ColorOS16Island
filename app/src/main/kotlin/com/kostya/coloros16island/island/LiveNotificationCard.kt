package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RemoteViews
import android.widget.TextView
import com.kostya.coloros16island.AppleCamlEngine
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidSegment
import com.kostya.coloros16island.FluidType
import kotlin.math.max

/**
 * Карточка уведомлений, навигации, загрузок и Android 16/17 Live Updates.
 *
 * - Для навигации использует Apple `Navigation-D73.ca` (`"breathe"`, animated = true).
 * - Сегментированный прогресс-бар для Live Updates / доставок / загрузок.
 * - Безопасный опциональный хост для нативных `RemoteViews` (инфлейт ТОЛЬКО при смене RemoteViews,
 *   с изоляцией через `runCatching` и ограничением высоты — никогда не роняет SystemUI!).
 * - Кэширование кнопок действий (не перестраивает при обновлениях).
 */
class LiveNotificationCard(context: Context) : BaseIslandCardView(context) {

    companion object {
        private const val TAG = "FluidCloud16"
    }

    /** Сегментированный прогресс-бар (Live Updates / Progress / Navigation). */
    private inner class SegmentedProgressBar(ctx: Context) : View(ctx) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x2EFFFFFF
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = ColorOSAssets.COLOR_LIVE_MINT
        }
        private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        private var progress = 0
        private var maxVal = 0
        private var accent = ColorOSAssets.COLOR_LIVE_MINT
        private var segments: List<FluidSegment> = emptyList()
        private var points: List<Int> = emptyList()

        fun update(prog: Int, maxV: Int, color: Int, segs: List<FluidSegment>, pts: List<Int>) {
            progress = prog
            maxVal = maxV
            accent = color
            segments = segs
            points = pts
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 4f || h <= 2f) return
            val barH = dp(5f)
            val top = (h - barH) * 0.5f
            val r = barH * 0.5f

            val total = if (segments.isNotEmpty()) {
                segments.sumOf { it.length.coerceAtLeast(1) }.coerceAtLeast(1)
            } else {
                maxVal.coerceAtLeast(1)
            }
            val clampedProg = progress.coerceIn(0, total)

            if (segments.isNotEmpty()) {
                val gap = dp(3f)
                val usableW = (w - gap * (segments.size - 1)).coerceAtLeast(1f)
                var x = 0f
                var consumed = 0
                for (seg in segments) {
                    val segLen = seg.length.coerceAtLeast(1)
                    val segW = usableW * (segLen.toFloat() / total.toFloat())
                    bgPaint.color = (seg.color and 0x00FFFFFF) or 0x38000000
                    canvas.drawRoundRect(x, top, x + segW, top + barH, r, r, bgPaint)

                    val segFill = (clampedProg - consumed).coerceIn(0, segLen)
                    if (segFill > 0) {
                        fillPaint.color = seg.color
                        val fw = (segW * (segFill.toFloat() / segLen.toFloat())).coerceIn(barH, segW)
                        canvas.drawRoundRect(x, top, x + fw, top + barH, r, r, fillPaint)
                    }
                    consumed += segLen
                    x += segW + gap
                }
            } else {
                bgPaint.color = 0x2EFFFFFF
                canvas.drawRoundRect(0f, top, w, top + barH, r, r, bgPaint)
                if (clampedProg > 0) {
                    fillPaint.color = accent
                    val fw = (w * (clampedProg.toFloat() / total.toFloat())).coerceIn(barH, w)
                    canvas.drawRoundRect(0f, top, fw, top + barH, r, r, fillPaint)
                }
            }

            if (points.isNotEmpty()) {
                val dotR = dp(3.5f)
                val cy = h * 0.5f
                for (pt in points) {
                    val frac = (pt.toFloat() / total.toFloat()).coerceIn(0.02f, 0.98f)
                    canvas.drawCircle(w * frac, cy, dotR, pointPaint)
                }
            }
        }
    }

    private var caNavigation: AppleCamlEngine.CamlInstance? = null
    private var lastActionSignature: String = ""
    private var lastRemoteViews: RemoteViews? = null
    private var lastRemoteKey: String? = null

    // Компактные элементы
    private val compactNavCaml = CamlIconView(context)
    private val compactAppIcon = RoundedArtworkView(context).apply {
        setCornerRadiusPx(dp(6f))
    }
    private val compactTrailing = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = ColorOSAssets.sansBold
        setTextColor(Color.WHITE)
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }

    // Раскрытая карточка (138–150dp)
    private val expandedRoot = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dpInt(16f), dpInt(14f), dpInt(16f), dpInt(12f))
    }
    private val headerRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val expIconBox = FrameLayout(context)
    private val expNavCaml = CamlIconView(context)
    private val expAppIcon = RoundedArtworkView(context).apply {
        setCornerRadiusPx(dp(11f))
    }
    private val expTitle = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = ColorOSAssets.sansBold
        setTextColor(Color.WHITE)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val expBadge = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = ColorOSAssets.sansMedium
        setTextColor(0xFFA0A0A8.toInt())
        fontFeatureSettings = "tnum"
        maxLines = 1
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }
    private val expSubtitle = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = ColorOSAssets.sansRegular
        setTextColor(0xFFB8B8C0.toInt())
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val progressBar = SegmentedProgressBar(context)
    private val remoteViewsHost = FrameLayout(context).apply {
        visibility = GONE
    }
    private val actionsRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    init {
        val leadSize = dpInt(22f)
        addView(compactNavCaml, LayoutParams(leadSize, leadSize, Gravity.TOP or Gravity.START))
        addView(compactAppIcon, LayoutParams(leadSize, leadSize, Gravity.TOP or Gravity.START))
        addView(compactTrailing, LayoutParams(dpInt(96f), dpInt(24f), Gravity.TOP or Gravity.START))

        expIconBox.addView(expNavCaml, LayoutParams(dpInt(34f), dpInt(34f), Gravity.CENTER))
        expIconBox.addView(expAppIcon, LayoutParams(dpInt(38f), dpInt(38f), Gravity.CENTER))
        headerRow.addView(expIconBox, LinearLayout.LayoutParams(dpInt(40f), dpInt(40f)))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val topLine = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(expTitle, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(
                    expBadge,
                    LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                        marginStart = dpInt(8f)
                    }
                )
            }
            addView(topLine, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(
                expSubtitle,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(2f)
                }
            )
        }
        headerRow.addView(
            textCol,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dpInt(12f)
            }
        )

        expandedRoot.addView(headerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        expandedRoot.addView(
            progressBar,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(14f)).apply {
                topMargin = dpInt(8f)
            }
        )
        expandedRoot.addView(
            remoteViewsHost,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(64f)).apply {
                topMargin = dpInt(6f)
            }
        )
        expandedRoot.addView(
            actionsRow,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dpInt(36f)).apply {
                topMargin = dpInt(10f)
            }
        )

        addView(expandedRoot, LayoutParams(LayoutParams.MATCH_PARENT, dpInt(160f), Gravity.TOP or Gravity.START))
    }

    override fun bind(event: FluidEvent, isUpdateInPlace: Boolean) {
        boundEvent = event

        val isNav = event.type == FluidType.NAVIGATION
        if (isNav) {
            val inst = caNavigation ?: ColorOSAssets.createCamlInstance(ColorOSAssets.CA_NAVIGATION, context)?.also {
                it.setState("breathe", animated = true)
                caNavigation = it
            }
            if (inst != null) {
                compactNavCaml.setInstance(inst)
                expNavCaml.setInstance(inst)
                compactNavCaml.visibility = VISIBLE
                expNavCaml.visibility = VISIBLE
                compactAppIcon.visibility = GONE
                expAppIcon.visibility = GONE
            } else {
                showAppIcon(event)
            }
        } else {
            showAppIcon(event)
        }

        val pct = if (event.progressMax > 0) {
            ((event.progress * 100) / event.progressMax).coerceIn(0, 100)
        } else {
            -1
        }
        val compactText = when {
            event.shortCriticalText.isNotBlank() -> event.shortCriticalText
            event.badge.isNotBlank() -> event.badge
            pct >= 0 -> "$pct%"
            else -> event.title.take(10)
        }
        compactTrailing.text = compactText
        compactTrailing.setTextColor(
            if (event.type == FluidType.NOTIFICATION) Color.WHITE else event.accentColor
        )

        expTitle.text = event.title.ifBlank { "Уведомление" }
        expBadge.text = when {
            event.shortCriticalText.isNotBlank() -> event.shortCriticalText
            event.badge.isNotBlank() -> event.badge
            pct >= 0 -> "$pct%"
            else -> ""
        }
        expBadge.visibility = if (expBadge.text.isNotEmpty()) VISIBLE else GONE
        expSubtitle.text = event.subtitle
        expSubtitle.visibility = if (event.subtitle.isNotBlank()) VISIBLE else GONE

        val hasProgress = event.progressMax > 0 || event.progressSegments.isNotEmpty()
        if (hasProgress) {
            progressBar.update(
                prog = event.progress,
                maxV = event.progressMax,
                color = event.accentColor,
                segs = event.progressSegments,
                pts = event.progressPoints
            )
            progressBar.visibility = VISIBLE
        } else {
            progressBar.visibility = GONE
        }

        // Опциональные RemoteViews (только если действительно пришли и изменились)
        bindOptionalRemoteViews(event)

        // Кнопки действий (с кэшированием сигнатуры)
        val sig = buildActionSignature(event.actions)
        if (sig != lastActionSignature || !isUpdateInPlace) {
            lastActionSignature = sig
            actionsRow.removeAllViews()
            val shownActions = event.actions.take(3)
            if (shownActions.isEmpty()) {
                actionsRow.visibility = GONE
            } else {
                actionsRow.visibility = VISIBLE
                shownActions.forEachIndexed { idx, action ->
                    val btn = createIosPillButton(action, event, heightDp = 34f)
                    val lp = LinearLayout.LayoutParams(0, dpInt(34f), 1f)
                    if (idx > 0) lp.marginStart = dpInt(8f)
                    actionsRow.addView(btn, lp)
                }
            }
        }
    }

    private fun showAppIcon(ev: FluidEvent) {
        compactNavCaml.visibility = GONE
        expNavCaml.visibility = GONE
        compactAppIcon.setArtwork(ev.artwork, ev.icon, ev.accentColor)
        expAppIcon.setArtwork(ev.artwork, ev.icon, ev.accentColor)
        compactAppIcon.visibility = VISIBLE
        expAppIcon.visibility = VISIBLE
    }

    private fun bindOptionalRemoteViews(ev: FluidEvent) {
        val rv = ev.customContentView
        if (rv == null) {
            if (lastRemoteViews != null) {
                remoteViewsHost.removeAllViews()
                remoteViewsHost.visibility = GONE
                lastRemoteViews = null
                lastRemoteKey = null
            }
            return
        }
        if (rv === lastRemoteViews && ev.key == lastRemoteKey) return
        lastRemoteViews = rv
        lastRemoteKey = ev.key

        val inflated: View? = runCatching {
            val targetCtx = ev.packageName?.let { pkg ->
                runCatching { context.createPackageContext(pkg, Context.CONTEXT_IGNORE_SECURITY) }.getOrNull()
            } ?: context
            rv.apply(targetCtx, remoteViewsHost)
        }.onFailure { err ->
            Log.w(TAG, "Safe RemoteViews.apply skipped for ${ev.packageName}: ${err.message}")
        }.getOrNull()

        remoteViewsHost.removeAllViews()
        if (inflated != null) {
            remoteViewsHost.addView(
                inflated,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            )
            remoteViewsHost.visibility = VISIBLE
        } else {
            remoteViewsHost.visibility = GONE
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

        val leadW = compactAppIcon.layoutParams.width.toFloat()
        val padLead = max(dp(10f), (curH - leadW) * 0.5f)
        compactAppIcon.translationX = bLeft + padLead
        compactAppIcon.translationY = (curH - leadW) * 0.5f
        compactAppIcon.alpha = compactAlpha

        compactNavCaml.translationX = bLeft + padLead
        compactNavCaml.translationY = (curH - leadW) * 0.5f
        compactNavCaml.alpha = compactAlpha

        val trW = compactTrailing.layoutParams.width.toFloat()
        val trH = compactTrailing.layoutParams.height.toFloat()
        compactTrailing.translationX = bRight - dp(12f) - trW
        compactTrailing.translationY = (curH - trH) * 0.5f
        compactTrailing.alpha = compactAlpha
        setViewVisible(compactTrailing, compactAlpha > 0.02f)

        val expAlpha = ((p - 0.30f) / 0.55f).coerceIn(0f, 1f)
        expandedRoot.alpha = expAlpha
        expandedRoot.translationY = (1f - expAlpha) * dp(8f)
        setViewVisible(expandedRoot, expAlpha > 0.02f)
    }

    override fun setScreenOn(on: Boolean) {
        super.setScreenOn(on)
        compactNavCaml.setScreenOn(on)
        expNavCaml.setScreenOn(on)
    }

    override fun unbind() {
        remoteViewsHost.removeAllViews()
        remoteViewsHost.visibility = GONE
        lastRemoteViews = null
        lastRemoteKey = null
        super.unbind()
    }
}
