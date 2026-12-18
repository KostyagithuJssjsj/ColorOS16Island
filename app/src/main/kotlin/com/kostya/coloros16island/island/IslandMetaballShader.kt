package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.View
import com.kostya.coloros16island.TapasDeviceProfile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * GPU-рендерер корпуса Dynamic Island, вторичной капли и их жидкого метабол-слияния
 * на базе Android 13+ AGSL RuntimeShader (minSdk = 33).
 *
 * Особенности:
 *  - Считает SDF superellipse/squircle для главного корпуса (d1) и SDF круга для капли (d2).
 *  - Объединяет их через полиномиальный smooth-min smin(d1, d2, uSmoothK).
 *  - Рисует чистый OLED #000000 с антиалиасингом smoothstep(0.75, -0.75, d) и единый
 *    непрерывный 1px hairline-контур (abs(d) < 1.1) по всей объединённой фигуре без швов.
 *  - 0 аллокаций на кадр (один canvas.drawRect(unionBounds, shaderPaint)).
 *  - Безопасный fallback на TapasDeviceProfile.buildIosSquirclePath при любой ошибке шейдера.
 */
class IslandMetaballRenderer {

    companion object {
        private const val TAG = "IslandMetaballShader"
        const val DEFAULT_SQUIRCLE_POWER = 4.5f
        private const val EDGE_PAD_PX = 4f

        private const val AGSL_SOURCE = """
            uniform float4 uMainRect;     // (cx, cy, halfW, halfH)
            uniform float  uMainRadius;   // corner radius in px
            uniform float3 uDropCircle;   // (cx, cy, radius)
            uniform float  uSmoothK;      // polynomial smooth-min factor
            uniform float  uAlpha;        // overall opacity [0..1]
            uniform float  uRimAlpha;     // 1px hairline rim opacity [0..1]
            uniform float  uSquirclePower;// iOS continuous corner exponent (~4.2..4.8)

            float sdSquircleBox(float2 p, float2 halfSize, float r, float power) {
                float cr = clamp(r, 0.0, min(halfSize.x, halfSize.y));
                float2 inner = max(halfSize - float2(cr), float2(0.0));
                float2 q = abs(p) - inner;
                float2 posQ = max(q, float2(0.0));
                float outside = 0.0;
                if (posQ.x > 0.0 || posQ.y > 0.0) {
                    float px = (posQ.x > 0.0) ? pow(posQ.x, power) : 0.0;
                    float py = (posQ.y > 0.0) ? pow(posQ.y, power) : 0.0;
                    outside = pow(px + py, 1.0 / power);
                }
                float inside = min(max(q.x, q.y), 0.0);
                return outside + inside - cr;
            }

            float sminPoly(float a, float b, float k) {
                if (k <= 0.001) {
                    return min(a, b);
                }
                float h = max(k - abs(a - b), 0.0) / k;
                return min(a, b) - h * h * k * 0.25;
            }

            half4 main(float2 fragCoord) {
                float2 pMain = fragCoord - uMainRect.xy;
                float d1 = sdSquircleBox(pMain, uMainRect.zw, uMainRadius, uSquirclePower);

                float d = d1;
                if (uDropCircle.z > 0.5) {
                    float d2 = length(fragCoord - uDropCircle.xy) - uDropCircle.z;
                    d = sminPoly(d1, d2, uSmoothK);
                }

                float fillMask = smoothstep(0.75, -0.75, d);
                float rimMask = (1.0 - smoothstep(0.0, 1.1, abs(d))) * uRimAlpha;

                float outA = clamp(max(fillMask, rimMask) * uAlpha, 0.0, 1.0);
                float rimPremul = clamp(rimMask * uAlpha, 0.0, outA);
                return half4(rimPremul, rimPremul, rimPremul, outA);
            }
        """
    }

    private var shader: RuntimeShader? = null
    private var shaderFailed = false

    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.BLACK
    }
    private val fallbackRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = Color.WHITE
    }

    private val unionBounds = RectF()
    private val fallbackPath = Path()

    private fun ensureShader(): RuntimeShader? {
        if (shaderFailed) return null
        shader?.let { return it }
        return runCatching {
            RuntimeShader(AGSL_SOURCE).also {
                shader = it
                shaderPaint.shader = it
            }
        }.onFailure { err ->
            shaderFailed = true
            Log.w(TAG, "AGSL RuntimeShader unavailable, falling back to squircle Path", err)
        }.getOrNull()
    }

    /**
     * Вычисляет ограничивающий прямоугольник (с запасом под метабол-перешеек и AA)
     * и рисует корпус + каплю за 1 GPU draw call (0 аллокаций на кадр).
     */
    fun draw(
        canvas: Canvas,
        mainRect: RectF,
        mainRadius: Float,
        dropCx: Float = 0f,
        dropCy: Float = 0f,
        dropRadius: Float = 0f,
        smoothK: Float = 0f,
        alpha: Float = 1f,
        rimAlpha: Float = 0.12f,
        squirclePower: Float = DEFAULT_SQUIRCLE_POWER
    ) {
        val a = alpha.coerceIn(0f, 1f)
        if (a <= 0.002f) return
        val w = mainRect.width()
        val h = mainRect.height()
        if (w <= 0.5f || h <= 0.5f) return

        val hasDrop = dropRadius > 0.5f && dropCx.isFinite() && dropCy.isFinite()
        val k = if (hasDrop) smoothK.coerceAtLeast(0f) else 0f
        val rim = rimAlpha.coerceIn(0f, 1f)
        val power = squirclePower.coerceIn(2.0f, 8.0f)

        val rtShader = if (canvas.isHardwareAccelerated) ensureShader() else null
        if (rtShader != null) {
            val rendered = runCatching {
                val pad = EDGE_PAD_PX + k * 0.35f
                var l = mainRect.left
                var t = mainRect.top
                var r = mainRect.right
                var b = mainRect.bottom
                if (hasDrop) {
                    l = min(l, dropCx - dropRadius)
                    t = min(t, dropCy - dropRadius)
                    r = max(r, dropCx + dropRadius)
                    b = max(b, dropCy + dropRadius)
                }
                unionBounds.set(l - pad, t - pad, r + pad, b + pad)

                rtShader.setFloatUniform(
                    "uMainRect",
                    mainRect.centerX(),
                    mainRect.centerY(),
                    w * 0.5f,
                    h * 0.5f
                )
                rtShader.setFloatUniform("uMainRadius", mainRadius.coerceAtLeast(0f))
                rtShader.setFloatUniform(
                    "uDropCircle",
                    if (hasDrop) dropCx else -10000f,
                    if (hasDrop) dropCy else -10000f,
                    if (hasDrop) dropRadius else 0f
                )
                rtShader.setFloatUniform("uSmoothK", k)
                rtShader.setFloatUniform("uAlpha", a)
                rtShader.setFloatUniform("uRimAlpha", rim)
                rtShader.setFloatUniform("uSquirclePower", power)

                canvas.drawRect(unionBounds, shaderPaint)
            }
            if (rendered.isSuccess) return
            shaderFailed = true
            shader = null
            shaderPaint.shader = null
            Log.w(TAG, "AGSL RuntimeShader draw failed, switching to Path fallback", rendered.exceptionOrNull())
        }

        drawFallback(canvas, mainRect, mainRadius, hasDrop, dropCx, dropCy, dropRadius, a, rim)
    }

    private fun drawFallback(
        canvas: Canvas,
        mainRect: RectF,
        mainRadius: Float,
        hasDrop: Boolean,
        dropCx: Float,
        dropCy: Float,
        dropRadius: Float,
        alpha: Float,
        rimAlpha: Float
    ) {
        val fillA = (alpha * 255f).roundToInt().coerceIn(0, 255)
        fallbackFillPaint.alpha = fillA
        TapasDeviceProfile.buildIosSquirclePath(
            fallbackPath,
            mainRect.left,
            mainRect.top,
            mainRect.right,
            mainRect.bottom,
            mainRadius
        )
        canvas.drawPath(fallbackPath, fallbackFillPaint)
        if (hasDrop) {
            canvas.drawCircle(dropCx, dropCy, dropRadius, fallbackFillPaint)
        }
        val rimA = (alpha * rimAlpha * 255f).roundToInt().coerceIn(0, 255)
        if (rimA > 0) {
            fallbackRimPaint.alpha = rimA
            canvas.drawPath(fallbackPath, fallbackRimPaint)
            if (hasDrop) {
                canvas.drawCircle(dropCx, dropCy, dropRadius, fallbackRimPaint)
            }
        }
    }
}

/**
 * Лёгкий фоновый View для GPU-корпуса острова и капли (предназначен для IslandHostContainer).
 */
class IslandMetaballBackgroundView(context: Context) : View(context) {

    private val renderer = IslandMetaballRenderer()
    private val mainRect = RectF()
    private var mainRadius = 0f
    private var dropCx = 0f
    private var dropCy = 0f
    private var dropRadius = 0f
    private var smoothK = 0f
    private var bodyAlpha = 1f
    private var rimAlpha = 0.12f
    private var squirclePower = IslandMetaballRenderer.DEFAULT_SQUIRCLE_POWER

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun updateGeometry(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
        dropCx: Float = 0f,
        dropCy: Float = 0f,
        dropRadius: Float = 0f,
        smoothK: Float = 0f,
        alpha: Float = 1f,
        rimAlpha: Float = 0.12f,
        squirclePower: Float = IslandMetaballRenderer.DEFAULT_SQUIRCLE_POWER
    ) {
        val changed =
            abs(mainRect.left - left) > 0.05f ||
                abs(mainRect.top - top) > 0.05f ||
                abs(mainRect.right - right) > 0.05f ||
                abs(mainRect.bottom - bottom) > 0.05f ||
                abs(mainRadius - radius) > 0.05f ||
                abs(this.dropCx - dropCx) > 0.05f ||
                abs(this.dropCy - dropCy) > 0.05f ||
                abs(this.dropRadius - dropRadius) > 0.05f ||
                abs(this.smoothK - smoothK) > 0.05f ||
                abs(this.bodyAlpha - alpha) > 0.002f ||
                abs(this.rimAlpha - rimAlpha) > 0.002f ||
                abs(this.squirclePower - squirclePower) > 0.01f

        mainRect.set(left, top, right, bottom)
        mainRadius = radius
        this.dropCx = dropCx
        this.dropCy = dropCy
        this.dropRadius = dropRadius
        this.smoothK = smoothK
        this.bodyAlpha = alpha
        this.rimAlpha = rimAlpha
        this.squirclePower = squirclePower

        if (changed) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        renderer.draw(
            canvas = canvas,
            mainRect = mainRect,
            mainRadius = mainRadius,
            dropCx = dropCx,
            dropCy = dropCy,
            dropRadius = dropRadius,
            smoothK = smoothK,
            alpha = bodyAlpha,
            rimAlpha = rimAlpha,
            squirclePower = squirclePower
        )
    }
}

/**
 * Drawable-обёртка над IslandMetaballRenderer (0 аллокаций на кадр).
 */
class IslandMetaballDrawable : Drawable() {

    private val renderer = IslandMetaballRenderer()
    private val mainRect = RectF()
    private var mainRadius = 0f
    private var dropCx = 0f
    private var dropCy = 0f
    private var dropRadius = 0f
    private var smoothK = 0f
    private var bodyAlpha = 1f
    private var rimAlpha = 0.12f
    private var squirclePower = IslandMetaballRenderer.DEFAULT_SQUIRCLE_POWER

    fun updateGeometry(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
        dropCx: Float = 0f,
        dropCy: Float = 0f,
        dropRadius: Float = 0f,
        smoothK: Float = 0f,
        alpha: Float = bodyAlpha,
        rimAlpha: Float = 0.12f,
        squirclePower: Float = IslandMetaballRenderer.DEFAULT_SQUIRCLE_POWER
    ) {
        mainRect.set(left, top, right, bottom)
        mainRadius = radius
        this.dropCx = dropCx
        this.dropCy = dropCy
        this.dropRadius = dropRadius
        this.smoothK = smoothK
        this.bodyAlpha = alpha
        this.rimAlpha = rimAlpha
        this.squirclePower = squirclePower
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        renderer.draw(
            canvas = canvas,
            mainRect = mainRect,
            mainRadius = mainRadius,
            dropCx = dropCx,
            dropCy = dropCy,
            dropRadius = dropRadius,
            smoothK = smoothK,
            alpha = bodyAlpha,
            rimAlpha = rimAlpha,
            squirclePower = squirclePower
        )
    }

    override fun setAlpha(alpha: Int) {
        bodyAlpha = (alpha.coerceIn(0, 255)) / 255f
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        // Не применяется: корпус острова всегда чистый OLED #000000 + hairline rim.
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
