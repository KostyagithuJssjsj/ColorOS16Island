package com.kostya.coloros16island

import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.DisplayCutout
import kotlin.math.min

/**
 * Hardware geometry profile for Redmi Note 12 4G (`tapas` / `topaz`) mapped 1:1 from
 * Apple iPhone 15 Pro (`D83` / `D73`, 393pt viewport) SystemAperture specifications.
 *
 * Redmi Note 12 4G (`tapas`) physical screen:
 *  - Resolution: 1080 x 2400 px (AMOLED 120Hz, centered punch-hole camera)
 *  - Typical logical density: 2.75 (440 dpi) -> 392.73 dp wide — virtually identical to iPhone 15 Pro's 393pt!
 *  - Physical punch-hole center Y: ~52px from top edge (top ~24px, bottom ~80px, diameter ~56px).
 *
 * Also handles non-tapas devices gracefully by dynamically scaling against actual screenWidthPx
 * and auto-reading WindowInsets DisplayCutout.boundingRectTop when available.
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
            return d.contains("tapas") || d.contains("topaz") ||
                p.contains("tapas") || p.contains("topaz") ||
                m.contains("23021raaeg") || m.contains("23021ra2yl") ||
                m.contains("23028ra60l") || m.contains("redmi note 12")
        }

    /**
     * Converts iPhone 15 Pro points (`pt`) into exact pixels on the host screen
     * so Dynamic Island proportions match iOS 1:1 on Redmi Note 12 4G (1080px / 393pt = 2.748 px/pt).
     */
    fun ptToPx(pt: Float, screenWidthPx: Int): Float {
        val refW = screenWidthPx.coerceAtLeast(720).toFloat()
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
        val defaultCx = screenWidthPx * 0.5f
        if (cutout != null) {
            val topRect: Rect? = runCatching { cutout.boundingRectTop }.getOrNull()
            if (topRect != null && !topRect.isEmpty && topRect.height() in 16..180) {
                // MIUI/HyperOS sometimes reports top=0 for boundingRectTop even when there is a top bezel gap above the hole.
                // If top == 0 and bottom is around 75..95px on tapas, the real camera circle sits near the bottom half of the rect.
                val rectH = topRect.height().toFloat()
                val rectW = topRect.width().toFloat()
                val rawCy = if (topRect.top == 0 && rectW > 0f && rectH > rectW * 1.15f) {
                    // Top bezel + circle: center of circle is bottom - radius
                    topRect.bottom - (rectW * 0.5f)
                } else {
                    topRect.exactCenterY()
                }
                val safeCy = rawCy.coerceIn(24f, 120f)
                val cx = if (kotlin.math.abs(topRect.exactCenterX() - defaultCx) < screenWidthPx * 0.08f) {
                    defaultCx // Keep symmetrically centered for punch-hole phones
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
        val cy = if (fallbackCenterY > 0) fallbackCenterY.toFloat() else TAPAS_DEFAULT_CENTER_Y_PX.toFloat()
        return CutoutMetrics(
            centerXPx = defaultCx,
            centerYPx = cy,
            cutoutHeightPx = ptToPx(24f, screenWidthPx),
            cutoutWidthPx = ptToPx(24f, screenWidthPx),
            detected = false
        )
    }

    /**
     * Builds an Apple `cornerCurve = "continuous"` squircle rounded-rectangle Path.
     *
     * Unlike Android's circular `Path.addRoundRect` (G1 continuity), Apple's continuous corner
     * curve uses elongated cubic Bezier shoulders (`handleRatio ≈ 1.28` clamped to half-edge) for
     * G2 curvature continuity — the signature optical smoothness of iOS Dynamic Island & widgets.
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
        val w = (right - left).coerceAtLeast(0f)
        val h = (bottom - top).coerceAtLeast(0f)
        if (w <= 0.1f || h <= 0.1f) return

        val halfW = w * 0.5f
        val halfH = h * 0.5f
        val r = radius.coerceIn(0f, min(halfW, halfH))

        // For full pills (r >= 0.96 * halfH), pure capsule circle caps match iOS compact Dynamic Island exactly
        if (r >= halfH * 0.96f && r >= halfW * 0.96f) {
            out.addOval(left, top, right, bottom, Path.Direction.CW)
            return
        }
        if (r >= halfH * 0.96f) {
            out.addRoundRect(left, top, right, bottom, r, r, Path.Direction.CW)
            return
        }

        // Apple continuous curvature shoulder extension (1.28x radius, smoothly clamped to edge midpoint)
        val sX = min(r * 1.28f, halfW)
        val sY = min(r * 1.28f, halfH)
        // Cubic Bezier control points tuned to Apple's G2 continuous squircle curve
        val c1X = r * 0.62f
        val c1Y = r * 0.62f
        val c2X = r * 0.12f
        val c2Y = r * 0.12f

        // Start on top edge after top-left shoulder
        out.moveTo(left + sX, top)
        // Top straight edge
        out.lineTo(right - sX, top)
        // Top-right continuous corner
        out.cubicTo(right - c1X, top, right - c2X, top + c2Y, right, top + sY)
        // Right straight edge
        out.lineTo(right, bottom - sY)
        // Bottom-right continuous corner
        out.cubicTo(right, bottom - c1Y, right - c2X, bottom - c2Y, right - sX, bottom)
        // Bottom straight edge
        out.lineTo(left + sX, bottom)
        // Bottom-left continuous corner
        out.cubicTo(left + c1X, bottom, left + c2X, bottom - c2Y, left, bottom - sY)
        // Left straight edge
        out.lineTo(left, top + sY)
        // Top-left continuous corner
        out.cubicTo(left, top + c1Y, left + c2X, top + c2Y, left + sX, top)
        out.close()
    }
}
