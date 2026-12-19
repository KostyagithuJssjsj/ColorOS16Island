package com.kostya.coloros16island

import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.DisplayCutout
import kotlin.math.abs
import kotlin.math.min

/**
 * Hardware geometry profile for Redmi Note 12 4G (`tapas` / `topaz`) mapped 1:1 from
 * Apple iPhone 15 Pro (`D83` / `D73`, 393pt viewport) SystemAperture specifications.
 */
object TapasDeviceProfile {
    // iPhone 15 Pro (D83) reference width in points
    const val IPHONE_15_PRO_WIDTH_PT = 393f

    // iOS SystemAperture reference metrics in points (extracted from D73/D83)
    const val IOS_IDLE_PILL_WIDTH_PT = 126f
    const val IOS_IDLE_PILL_HEIGHT_PT = 36.67f
    const val IOS_COMPACT_WIDTH_PT = 212f
    const val IOS_COMPACT_WIDE_WIDTH_PT = 236f
    const val IOS_COMPACT_HEIGHT_PT = 36.67f
    const val IOS_EXPANDED_SIDE_MARGIN_PT = 11f
    const val IOS_EXPANDED_WIDTH_PT = IPHONE_15_PRO_WIDTH_PT - IOS_EXPANDED_SIDE_MARGIN_PT * 2f // 371pt
    const val IOS_EXPANDED_CORNER_RADIUS_PT = 43.5f
    const val IOS_DROPLET_GAP_PT = 6.5f
    const val IOS_TOP_INSET_PT = 11.33f

    // Tapas hardware fallback defaults (1080x2400, компактная посадка под небольшой вырез камеры)
    const val TAPAS_DEFAULT_CENTER_Y_PX = 48
    const val TAPAS_DEFAULT_PILL_HEIGHT_PX = 76

    val isTapasDevice: Boolean
        get() {
            val d = (Build.DEVICE ?: "").lowercase()
            val p = (Build.PRODUCT ?: "").lowercase()
            val m = (Build.MODEL ?: "").lowercase()
            val exactNote12 = m.contains("redmi note 12") &&
                !m.contains("pro") && !m.contains("5g") &&
                !m.contains("turbo") && !m.contains("12s") && !m.contains("12r")
            return d.contains("tapas") || d.contains("topaz") ||
                p.contains("tapas") || p.contains("topaz") ||
                m.contains("23021raaeg") || m.contains("23021ra2yl") ||
                m.contains("23028ra60l") || exactNote12
        }

    /**
     * Converts iPhone 15 Pro points (`pt`) into pixels relative to portrait reference width.
     * Callers in landscape should pass the portrait short edge (`min(widthPixels, heightPixels)`).
     */
    fun ptToPx(pt: Float, screenWidthPx: Int): Float {
        if (!pt.isFinite()) return 0f
        val refW = screenWidthPx.coerceAtLeast(320).toFloat()
        return pt * (refW / IPHONE_15_PRO_WIDTH_PT)
    }

    /**
     * Measured hardware punch-hole geometry from DisplayCutout.
     */
    data class CutoutMetrics(
        val centerXPx: Float,
        val centerYPx: Float,
        val cutoutHeightPx: Float,
        val cutoutWidthPx: Float,
        val detected: Boolean
    )

    fun measureCutout(cutout: DisplayCutout?, screenWidthPx: Int, fallbackCenterY: Int): CutoutMetrics {
        val safeScreenW = screenWidthPx.coerceAtLeast(320)
        val defaultCx = safeScreenW * 0.5f
        val minCy = (safeScreenW * 0.018f).coerceAtLeast(16f)
        val maxCy = (safeScreenW * 0.14f).coerceAtLeast(120f)
        val maxCutoutH = (safeScreenW * 0.22f).toInt().coerceAtLeast(180)

        if (cutout != null) {
            val topRect: Rect? = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cutout.boundingRectTop
                } else {
                    cutout.boundingRects.firstOrNull { it.top <= 4 && !it.isEmpty }
                }
            }.getOrNull()

            // API 31+: cutoutPath gives the actual physical hole without top bezel padding,
            // но используем его только если действительно есть верхний вырез (иначе в landscape боковой вырез сбивает centerY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && topRect != null && !topRect.isEmpty) {
                val topRectF = RectF(topRect)
                val pathBounds = runCatching {
                    val path = cutout.cutoutPath ?: return@runCatching null
                    val rf = RectF()
                    @Suppress("DEPRECATION")
                    path.computeBounds(rf, true)
                    if (!rf.isEmpty && RectF.intersects(rf, topRectF) && rf.top < safeScreenW * 0.20f && rf.height() in 10f..maxCutoutH.toFloat()) rf else null
                }.getOrNull()
                if (pathBounds != null) {
                    val safeCy = pathBounds.centerY().coerceIn(minCy, maxCy)
                    val cx = if (abs(pathBounds.centerX() - defaultCx) < safeScreenW * 0.08f) {
                        defaultCx
                    } else {
                        pathBounds.centerX()
                    }
                    return CutoutMetrics(
                        centerXPx = cx,
                        centerYPx = safeCy,
                        cutoutHeightPx = pathBounds.height(),
                        cutoutWidthPx = pathBounds.width(),
                        detected = true
                    )
                }
            }

            if (topRect != null && !topRect.isEmpty && topRect.height() in 12..maxCutoutH) {
                val rectH = topRect.height().toFloat()
                val rectW = topRect.width().toFloat()
                val rawCy = if (topRect.top == 0 && rectW > 0f && rectH > rectW * 1.15f) {
                    topRect.bottom - (rectW * 0.5f)
                } else {
                    topRect.exactCenterY()
                }
                val safeCy = rawCy.coerceIn(minCy, maxCy)
                val cx = if (abs(topRect.exactCenterX() - defaultCx) < safeScreenW * 0.08f) {
                    defaultCx
                } else {
                    topRect.exactCenterX()
                }
                return CutoutMetrics(
                    centerXPx = cx,
                    centerYPx = safeCy,
                    cutoutHeightPx = rectH,
                    cutoutWidthPx = rectW,
                    detected = true
                )
            }
        }
        val cy = if (fallbackCenterY > 0) fallbackCenterY.toFloat() else ptToPx(17.5f, safeScreenW)
        return CutoutMetrics(
            centerXPx = defaultCx,
            centerYPx = cy,
            cutoutHeightPx = ptToPx(24f, safeScreenW),
            cutoutWidthPx = ptToPx(24f, safeScreenW),
            detected = false
        )
    }

    /**
     * Builds a symmetric, tangent-continuous (G1) Apple-style continuous squircle Path
     * that smoothly blends into a true circular capsule as corner radius approaches half-edge.
     */
    fun buildIosSquirclePath(
        out: Path,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float
    ) {
        out.reset()
        if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return
        val w = (right - left).coerceAtLeast(0f)
        val h = (bottom - top).coerceAtLeast(0f)
        if (w <= 0.1f || h <= 0.1f) return

        val halfW = w * 0.5f
        val halfH = h * 0.5f
        val minHalf = min(halfW, halfH)
        val safeRadius = if (radius.isFinite()) radius else 0f
        val r = safeRadius.coerceIn(0f, minHalf)

        if (r <= 0.05f) {
            out.addRect(left, top, right, bottom, Path.Direction.CW)
            return
        }
        if (r >= halfH * 0.99f && r >= halfW * 0.99f) {
            out.addOval(left, top, right, bottom, Path.Direction.CW)
            return
        }
        if (r >= halfH * 0.99f || r >= halfW * 0.99f) {
            out.addRoundRect(left, top, right, bottom, r, r, Path.Direction.CW)
            return
        }

        // Smoothly blend shoulder extension (1.28 -> 1.0) and handle ratio (0.74 -> 0.55228475 circle)
        // as r -> minHalf so morphing between compact pill and expanded card has zero pop/snap.
        val ratio = (r / minHalf).coerceIn(0f, 1f)
        val rawBlend = ((ratio - 0.70f) / 0.29f).coerceIn(0f, 1f)
        val pillBlend = rawBlend * rawBlend * (3f - 2f * rawBlend)
        val ext = 1.28f + (1.0f - 1.28f) * pillBlend
        val handle = 0.74f + (0.55228475f - 0.74f) * pillBlend

        val sX = min(r * ext, halfW)
        val sY = min(r * ext, halfH)
        // P1 lies strictly on the departing edge, P2 strictly on the arriving edge -> exact G1 & 4-way symmetry
        val cX = sX * (1f - handle)
        val cY = sY * (1f - handle)

        out.moveTo(left + sX, top)
        out.lineTo(right - sX, top)
        out.cubicTo(right - cX, top, right, top + cY, right, top + sY)
        out.lineTo(right, bottom - sY)
        out.cubicTo(right, bottom - cY, right - cX, bottom, right - sX, bottom)
        out.lineTo(left + sX, bottom)
        out.cubicTo(left + cX, bottom, left, bottom - cY, left, bottom - sY)
        out.lineTo(left, top + sY)
        out.cubicTo(left, top + cY, left + cX, top, left + sX, top)
        out.close()
    }
}
