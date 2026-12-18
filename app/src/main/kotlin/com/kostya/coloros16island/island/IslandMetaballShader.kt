package com.kostya.coloros16island.island

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.kostya.coloros16island.TapasDeviceProfile
import kotlin.math.max
import kotlin.math.min

/**
 * GPU-ускоренный рендерер оболочки Dynamic Island на AGSL RuntimeShader (API 33+).
 *
 * Особенности реализации под Redmi Note 12 4G (Adreno 610, 120Hz AMOLED):
 * - Безопасный суперэллипс без `pow(0.0, n)` (исключает NaN-артефакты Adreno GLSL).
 * - Плавный переход показателя скругления от `2.0` (идеальные полукруглые торцы iOS pill)
 *   к `4.3` (непрерывный Apple squircle при раскрытии карточки).
 * - Полиномиальный smooth-minimum (`smin`) для жидкого метаболл-перешейка со второй каплей.
 * - Субпиксельный антиалиасинг и тонкий 1px iOS glass rim с мягким вертикальным градиентом.
 * - Отрисовка строго в минимальном bounding-box вокруг тела и капли (экономия GPU fillrate).
 */
class IslandMetaballShader {

    companion object {
        private const val TAG = "FluidCloud16"

        private const val AGSL_SOURCE = """
            uniform float4 uBodyRect;     // left, top, right, bottom
            uniform float uBodyRadius;    // corner radius in px
            uniform float3 uDropCircle;   // cx, cy, radius
            uniform float uDropActive;    // 0..1 visibility of secondary droplet
            uniform float uSmoothK;       // metaball bridge smoothness in px
            uniform float uAlpha;         // master alpha 0..1
            uniform float uRimStrength;   // 1px rim intensity 0..1
            uniform float uRimWidth;      // rim thickness in px (~1.25px)

            // Adreno-safe SDF: blends smoothly from true circle capsule (n=2.0) to Apple squircle (n=4.3)
            float sdIosIsland(vec2 p, vec2 halfSize, float radius) {
                float minHalf = max(min(halfSize.x, halfSize.y), 1.0);
                float r = clamp(radius, 0.5, minHalf);
                vec2 q = abs(p) - (halfSize - vec2(r));
                float inside = min(max(q.x, q.y), 0.0);
                vec2 posQ = max(q, vec2(0.0));

                float pillRatio = r / minHalf;
                float pillFactor = smoothstep(0.84, 0.99, pillRatio);
                float pwr = mix(4.3, 2.0, pillFactor);

                float outer = 0.0;
                if (posQ.x > 0.0 || posQ.y > 0.0) {
                    const float eps = 1e-4;
                    float ax = pow(posQ.x + eps, pwr);
                    float ay = pow(posQ.y + eps, pwr);
                    outer = pow(ax + ay, 1.0 / pwr) - eps;
                }
                return inside + outer - r;
            }

            float sminPoly(float a, float b, float k) {
                float safeK = max(k, 0.001);
                float h = clamp(0.5 + 0.5 * (b - a) / safeK, 0.0, 1.0);
                return mix(b, a, h) - safeK * h * (1.0 - h);
            }

            half4 main(float2 fragCoord) {
                if (uAlpha <= 0.002) {
                    return half4(0.0);
                }

                vec2 bodyCenter = 0.5 * (uBodyRect.xy + uBodyRect.zw);
                vec2 bodyHalf = max(0.5 * (uBodyRect.zw - uBodyRect.xy), vec2(0.5));
                float dBody = sdIosIsland(fragCoord - bodyCenter, bodyHalf, uBodyRadius);

                float d = dBody;
                if (uDropActive > 0.004 && uDropCircle.z > 0.5) {
                    float dDrop = length(fragCoord - uDropCircle.xy) - uDropCircle.z;
                    if (uSmoothK > 0.25) {
                        d = sminPoly(dBody, dDrop, uSmoothK);
                    } else {
                        d = min(dBody, dDrop);
                    }
                }

                // Crisp sub-pixel AA edge
                float aa = 0.85;
                float fillCov = clamp(0.5 - d / aa, 0.0, 1.0) * uAlpha;
                if (fillCov <= 0.001) {
                    return half4(0.0);
                }

                // Subtle 1px inner iOS glass rim (slightly brighter on top edge, fading toward bottom)
                float vNorm = clamp((fragCoord.y - uBodyRect.y) / max(uBodyRect.w - uBodyRect.y, 1.0), 0.0, 1.0);
                float topBias = mix(0.17, 0.065, vNorm);
                float innerBand = smoothstep(-(uRimWidth + 0.85), -0.35, d) * (1.0 - smoothstep(-0.35, 0.55, d));
                float rimLum = clamp(innerBand * topBias * uRimStrength, 0.0, 0.26);

                // Pure AMOLED black body (#000000) + subtle specular rim (premultiplied alpha)
                float rgb = rimLum * fillCov;
                return half4(half(rgb), half(rgb), half(rgb), half(fillCov));
            }
        """
    }

    private var shader: RuntimeShader? = null
    private var shaderReady = false
    private var shaderInitAttempted = false

    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val fallbackRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x24FFFFFF
    }
    private val fallbackBodyPath = Path()
    private val fallbackBridgePath = Path()
    private val drawBounds = RectF()

    val isGpuShaderActive: Boolean
        get() = shaderReady && shader != null

    private fun ensureShaderInitialized() {
        if (shaderInitAttempted) return
        shaderInitAttempted = true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        initShaderApi33()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun initShaderApi33() {
        runCatching {
            val rs = RuntimeShader(AGSL_SOURCE)
            shader = rs
            shaderPaint.shader = rs
            shaderReady = true
            Log.i(TAG, "IslandMetaballShader AGSL RuntimeShader initialized")
        }.onFailure { err ->
            shader = null
            shaderReady = false
            Log.w(TAG, "AGSL RuntimeShader unavailable, using Path fallback: ${err.message}")
        }
    }

    /**
     * Рисует чёрную AMOLED-капсулу, опциональную вторичную каплю и жидкий метаболл-перешеек.
     */
    fun draw(
        canvas: Canvas,
        bodyRect: RectF,
        bodyRadius: Float,
        dropCx: Float,
        dropCy: Float,
        dropRadius: Float,
        dropActive: Float,
        smoothK: Float,
        alpha: Float,
        rimStrength: Float,
        density: Float
    ) {
        if (alpha <= 0.005f || bodyRect.width() <= 0.5f || bodyRect.height() <= 0.5f) return

        ensureShaderInitialized()

        val pad = max(8f, smoothK * 0.45f + 6f)
        var left = bodyRect.left - pad
        var top = bodyRect.top - pad
        var right = bodyRect.right + pad
        var bottom = bodyRect.bottom + pad
        if (dropActive > 0.004f && dropRadius > 0.5f) {
            left = min(left, dropCx - dropRadius - pad)
            top = min(top, dropCy - dropRadius - pad)
            right = max(right, dropCx + dropRadius + pad)
            bottom = max(bottom, dropCy + dropRadius + pad)
        }
        drawBounds.set(left, top, right, bottom)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && shaderReady && canvas.isHardwareAccelerated) {
            val rs = shader
            if (rs != null) {
                val drawn = drawGpuApi33(
                    canvas = canvas,
                    rs = rs,
                    bodyRect = bodyRect,
                    bodyRadius = bodyRadius,
                    dropCx = dropCx,
                    dropCy = dropCy,
                    dropRadius = dropRadius,
                    dropActive = dropActive,
                    smoothK = smoothK,
                    alpha = alpha,
                    rimStrength = rimStrength,
                    density = density
                )
                if (drawn) return
            }
        }

        drawPathFallback(
            canvas = canvas,
            bodyRect = bodyRect,
            bodyRadius = bodyRadius,
            dropCx = dropCx,
            dropCy = dropCy,
            dropRadius = dropRadius,
            dropActive = dropActive,
            smoothK = smoothK,
            alpha = alpha,
            rimStrength = rimStrength,
            density = density
        )
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun drawGpuApi33(
        canvas: Canvas,
        rs: RuntimeShader,
        bodyRect: RectF,
        bodyRadius: Float,
        dropCx: Float,
        dropCy: Float,
        dropRadius: Float,
        dropActive: Float,
        smoothK: Float,
        alpha: Float,
        rimStrength: Float,
        density: Float
    ): Boolean {
        return runCatching {
            rs.setFloatUniform("uBodyRect", bodyRect.left, bodyRect.top, bodyRect.right, bodyRect.bottom)
            rs.setFloatUniform("uBodyRadius", bodyRadius.coerceAtLeast(0.5f))
            rs.setFloatUniform("uDropCircle", dropCx, dropCy, dropRadius.coerceAtLeast(0f))
            rs.setFloatUniform("uDropActive", dropActive.coerceIn(0f, 1f))
            rs.setFloatUniform("uSmoothK", smoothK.coerceAtLeast(0f))
            rs.setFloatUniform("uAlpha", alpha.coerceIn(0f, 1f))
            rs.setFloatUniform("uRimStrength", rimStrength.coerceIn(0f, 1f))
            rs.setFloatUniform("uRimWidth", (density * 0.48f).coerceIn(1.0f, 2.0f))
            canvas.drawRect(drawBounds, shaderPaint)
            true
        }.onFailure { err ->
            shaderReady = false
            shader = null
            Log.w(TAG, "AGSL RuntimeShader draw failed, switching to Path fallback: ${err.message}")
        }.getOrDefault(false)
    }

    private fun drawPathFallback(
        canvas: Canvas,
        bodyRect: RectF,
        bodyRadius: Float,
        dropCx: Float,
        dropCy: Float,
        dropRadius: Float,
        dropActive: Float,
        smoothK: Float,
        alpha: Float,
        rimStrength: Float,
        density: Float
    ) {
        val aInt = (alpha * 255f).toInt().coerceIn(0, 255)
        fallbackFillPaint.alpha = aInt

        TapasDeviceProfile.buildIosSquirclePath(
            out = fallbackBodyPath,
            left = bodyRect.left,
            top = bodyRect.top,
            right = bodyRect.right,
            bottom = bodyRect.bottom,
            radius = bodyRadius
        )
        canvas.drawPath(fallbackBodyPath, fallbackFillPaint)

        if (dropActive > 0.004f && dropRadius > 0.5f) {
            val dropA = (alpha * dropActive * 255f).toInt().coerceIn(0, 255)
            fallbackFillPaint.alpha = dropA
            canvas.drawCircle(dropCx, dropCy, dropRadius, fallbackFillPaint)

            // Простой органичный мост при разделении капель
            val gap = (dropCx - dropRadius) - bodyRect.right
            if (smoothK > 1f && gap < bodyRect.height() * 0.65f) {
                val bridgeHalfH = (dropRadius * 0.62f * (1f - (gap / (bodyRect.height() * 0.7f)).coerceIn(0f, 1f)))
                    .coerceAtLeast(0f)
                if (bridgeHalfH > 1f) {
                    val x1 = bodyRect.right - bodyRadius * 0.45f
                    val x2 = dropCx
                    val midX = (bodyRect.right + (dropCx - dropRadius)) * 0.5f
                    val cy = dropCy
                    fallbackBridgePath.reset()
                    fallbackBridgePath.moveTo(x1, cy - dropRadius * 0.78f)
                    fallbackBridgePath.quadTo(midX, cy - bridgeHalfH * 0.45f, x2, cy - dropRadius * 0.78f)
                    fallbackBridgePath.lineTo(x2, cy + dropRadius * 0.78f)
                    fallbackBridgePath.quadTo(midX, cy + bridgeHalfH * 0.45f, x1, cy + dropRadius * 0.78f)
                    fallbackBridgePath.close()
                    canvas.drawPath(fallbackBridgePath, fallbackFillPaint)
                }
            }
        }

        if (rimStrength > 0.01f) {
            fallbackRimPaint.strokeWidth = (density * 0.45f).coerceIn(1f, 1.8f)
            fallbackRimPaint.alpha = (alpha * rimStrength * 34f).toInt().coerceIn(0, 60)
            canvas.drawPath(fallbackBodyPath, fallbackRimPaint)
        }
    }
}
