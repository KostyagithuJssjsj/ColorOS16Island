package com.kostya.coloros16island

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Closed-form analytical damped harmonic oscillator solver (unconditionally stable
 * for any mass > 0, stiffness > 0, damping >= 0, and dt > 0, computed in Double to
 * prevent IEEE-754 Float32 ULP stalling on large pixel coordinates).
 */
private object AnalyticalSpringSolver {
    inline fun step(
        value: Float,
        target: Float,
        velocity: Float,
        mass: Float,
        stiffness: Float,
        damping: Float,
        dtSec: Float,
        onResult: (newValue: Float, newVelocity: Float) -> Unit
    ) {
        val m = mass.toDouble().coerceAtLeast(0.01)
        val k = stiffness.toDouble().coerceAtLeast(1.0)
        val c = damping.toDouble().coerceAtLeast(0.0)
        val t = dtSec.toDouble().coerceAtLeast(0.0)
        val tgt = target.toDouble()
        val x0 = value.toDouble() - tgt
        val v0 = velocity.toDouble()

        val w0 = sqrt(k / m)
        val zeta = c / (2.0 * sqrt(k * m))

        val xNew: Double
        val vNew: Double
        when {
            zeta < 1.0 - 1e-4 -> {
                val wd = w0 * sqrt(1.0 - zeta * zeta)
                val decay = exp(-zeta * w0 * t)
                val a = x0
                val b = (v0 + zeta * w0 * x0) / wd
                val cosWt = cos(wd * t)
                val sinWt = sin(wd * t)
                xNew = decay * (a * cosWt + b * sinWt)
                vNew = decay * ((-zeta * w0 * a + wd * b) * cosWt + (-zeta * w0 * b - wd * a) * sinWt)
            }
            zeta <= 1.0 + 1e-4 -> {
                val decay = exp(-w0 * t)
                val a = x0
                val b = v0 + w0 * x0
                xNew = decay * (a + b * t)
                vNew = decay * (b - w0 * (a + b * t))
            }
            else -> {
                val s = w0 * sqrt(zeta * zeta - 1.0)
                val r1 = -zeta * w0 + s
                val r2 = -zeta * w0 - s
                val c1 = (v0 - r2 * x0) / (2.0 * s)
                val c2 = x0 - c1
                val e1 = exp(r1 * t)
                val e2 = exp(r2 * t)
                xNew = c1 * e1 + c2 * e2
                vNew = c1 * r1 * e1 + c2 * r2 * e2
            }
        }

        val outX = (tgt + xNew).toFloat()
        val outV = vNew.toFloat()
        if (outX.isFinite() && outV.isFinite()) {
            onResult(outX, outV)
        } else {
            onResult(target, 0f)
        }
    }
}

/**
 * Authentic Apple CoreAnimation CASpringAnimation + damped harmonic spring physics
 * and 120Hz Choreographer SpringDriver.
 */
class SpringFloat(
    initial: Float = 0f,
    var stiffness: Float = 300f,
    var dampingRatio: Float = 0.85f,
    var epsilon: Float = 0.25f
) {
    var value: Float = if (initial.isFinite()) initial else 0f
    var target: Float = value
    var velocity: Float = 0f
    var mass: Float = 1f

    /** Optional explicit damping coefficient (when > 0, uses Apple's mass/stiffness/damping directly). */
    var explicitDamping: Float = -1f

    val isSettled: Boolean
        get() {
            val d = value - target
            if (!d.isFinite() || !velocity.isFinite()) return false
            val effEps = max(epsilon.coerceAtLeast(1e-5f), abs(target) * 5e-5f)
            return abs(d) <= effEps && abs(velocity) <= effEps * 4f
        }

    fun configure(newStiffness: Float, newDampingRatio: Float) {
        stiffness = if (newStiffness.isFinite()) newStiffness.coerceAtLeast(1f) else 300f
        dampingRatio = if (newDampingRatio.isFinite()) newDampingRatio.coerceAtLeast(0.05f) else 0.85f
        explicitDamping = -1f
    }

    fun configureApple(newMass: Float, newStiffness: Float, newDamping: Float) {
        mass = if (newMass.isFinite()) newMass.coerceAtLeast(0.05f) else 1f
        stiffness = if (newStiffness.isFinite()) newStiffness.coerceAtLeast(1f) else 300f
        explicitDamping = if (newDamping.isFinite()) newDamping.coerceAtLeast(0.1f) else 20f
    }

    fun snapTo(v: Float) {
        val safe = if (v.isFinite()) v else 0f
        value = safe
        target = safe
        velocity = 0f
    }

    fun step(dtSeconds: Float): Boolean {
        if (!target.isFinite()) {
            snapTo(0f)
            return false
        }
        if (!value.isFinite() || !velocity.isFinite() || !dtSeconds.isFinite()) {
            value = target
            velocity = 0f
            return false
        }
        if (isSettled) {
            value = target
            velocity = 0f
            return false
        }
        val totalDt = dtSeconds.coerceIn(0.0005f, 0.05f)
        val m = if (mass.isFinite()) mass.coerceAtLeast(0.05f) else 1f
        val k = if (stiffness.isFinite()) stiffness.coerceAtLeast(1f) else 300f
        val dr = if (dampingRatio.isFinite()) dampingRatio.coerceAtLeast(0.05f) else 0.85f
        val c = if (explicitDamping.isFinite() && explicitDamping > 0f) {
            explicitDamping
        } else {
            2f * dr * sqrt(k * m)
        }

        AnalyticalSpringSolver.step(value, target, velocity, m, k, c, totalDt) { nx, nv ->
            value = nx
            velocity = nv
        }

        if (isSettled) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }
}

/**
 * Adaptive 120Hz Choreographer driver for spring physics & Apple CoreAnimation playback.
 */
class SpringDriver(
    private val onTick: (dtSeconds: Float, elapsedSeconds: Float) -> Boolean
) : Choreographer.FrameCallback {

    companion object {
        private const val TAG = "FluidCloud16"
        private const val ELAPSED_WRAP_NS = 3_600_000_000_000L // Wrap hourly to keep Float32 sub-ms precision
        private const val VSYNC_TOLERANCE_NS = 1_500_000L
    }

    @Volatile var minFrameIntervalNs: Long = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var running = false
    private var frameScheduled = false
    private var wokenInTick = false
    private var lastFrameNs = 0L
    private var startNs = 0L
    private val wakeRunnable = Runnable { wake() }
    private val stopRunnable = Runnable { stop() }

    fun wake() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.removeCallbacks(stopRunnable)
            mainHandler.removeCallbacks(wakeRunnable)
            mainHandler.post(wakeRunnable)
            return
        }
        mainHandler.removeCallbacks(stopRunnable)
        mainHandler.removeCallbacks(wakeRunnable)
        wokenInTick = true
        if (running && frameScheduled) return
        running = true
        lastFrameNs = 0L
        if (!frameScheduled) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun stop() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.removeCallbacks(wakeRunnable)
            mainHandler.removeCallbacks(stopRunnable)
            mainHandler.post(stopRunnable)
            return
        }
        mainHandler.removeCallbacks(wakeRunnable)
        mainHandler.removeCallbacks(stopRunnable)
        running = false
        wokenInTick = false
        if (frameScheduled) {
            frameScheduled = false
            Choreographer.getInstance().removeFrameCallback(this)
        }
        lastFrameNs = 0L
    }

    override fun doFrame(frameTimeNanos: Long) {
        frameScheduled = false
        if (!running) return
        if (startNs == 0L || frameTimeNanos < startNs) startNs = frameTimeNanos
        val wrappedElapsedNs = (frameTimeNanos - startNs) % ELAPSED_WRAP_NS
        val elapsed = (wrappedElapsedNs * 1e-9).toFloat()

        if (lastFrameNs == 0L) {
            lastFrameNs = frameTimeNanos
            dispatchTick(1f / 120f, elapsed)
            return
        }
        val deltaNs = frameTimeNanos - lastFrameNs
        if (deltaNs <= 0L) {
            scheduleNextIfRunning()
            return
        }
        val minInt = minFrameIntervalNs
        if (minInt > 0L && deltaNs < (minInt - VSYNC_TOLERANCE_NS).coerceAtLeast(0L)) {
            scheduleNextIfRunning()
            return
        }
        lastFrameNs = frameTimeNanos
        val dt = (deltaNs * 1e-9).toFloat().coerceIn(0.001f, 0.033f)
        dispatchTick(dt, elapsed)
    }

    private fun dispatchTick(dt: Float, elapsed: Float) {
        wokenInTick = false
        val keepGoing = try {
            onTick(dt, elapsed)
        } catch (t: Throwable) {
            Log.e(TAG, "SpringDriver tick failed", t)
            running = false
            wokenInTick = false
            lastFrameNs = 0L
            false
        }
        if ((keepGoing || wokenInTick) && running) {
            scheduleNextIfRunning()
        } else if (!keepGoing && !wokenInTick) {
            running = false
            if (frameScheduled) {
                frameScheduled = false
                Choreographer.getInstance().removeFrameCallback(this)
            }
            lastFrameNs = 0L
        }
    }

    private fun scheduleNextIfRunning() {
        if (running && !frameScheduled) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
}

/**
 * Exact Apple CASpringAnimation evaluator for scalar & vector CAML transitions.
 */
class AppleSpringState(
    var value: Float,
    var target: Float,
    var mass: Float = 2f,
    var stiffness: Float = 300f,
    var damping: Float = 50f,
    var velocity: Float = 0f,
    var epsilon: Float = 0.0005f
) {
    private val effectiveEpsilon: Float
        get() = max(epsilon.coerceAtLeast(1e-5f), max(abs(target), abs(value)) * 5e-5f)

    val isSettled: Boolean
        get() {
            val d = value - target
            if (!d.isFinite() || !velocity.isFinite()) return false
            val eps = effectiveEpsilon
            return abs(d) <= eps && abs(velocity) <= eps * 4f
        }

    fun step(dtSec: Float): Boolean {
        if (!target.isFinite()) {
            value = 0f
            target = 0f
            velocity = 0f
            return false
        }
        if (!value.isFinite() || !velocity.isFinite() || !dtSec.isFinite()) {
            value = target
            velocity = 0f
            return false
        }
        if (isSettled) {
            value = target
            velocity = 0f
            return false
        }
        // Analytical solver is unconditionally stable even when dtSec is pre-multiplied by CAML speed (>2x)
        val totalDt = dtSec.coerceIn(0.0002f, 0.25f)
        val m = if (mass.isFinite()) mass.coerceAtLeast(0.05f) else 2f
        val k = if (stiffness.isFinite()) stiffness.coerceAtLeast(1f) else 300f
        val c = if (damping.isFinite()) damping.coerceAtLeast(0.1f) else 50f

        AnalyticalSpringSolver.step(value, target, velocity, m, k, c, totalDt) { nx, nv ->
            value = nx
            velocity = nv
        }

        if (isSettled) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }
}

/**
 * Apple CAMediaTimingFunction cubic Bezier solver (c1x, c1y, c2x, c2y).
 */
data class CubicBezierTiming(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float
) {
    fun evaluate(t: Float): Float {
        if (!t.isFinite() || t <= 0f) return 0f
        if (t >= 1f) return 1f
        if (x1 == y1 && x2 == y2) return t

        var u = t
        for (i in 0 until 6) {
            val x = sampleX(u) - t
            if (abs(x) < 1e-4f) break
            val dx = sampleDerivX(u)
            if (abs(dx) < 1e-5f) break
            u = (u - x / dx).coerceIn(0f, 1f)
        }
        if (abs(sampleX(u) - t) > 1e-3f) {
            var lo = 0f
            var hi = 1f
            u = 0.5f
            for (i in 0 until 14) {
                val x = sampleX(u)
                if (x < t) lo = u else hi = u
                u = 0.5f * (lo + hi)
            }
        }
        val res = sampleY(u)
        return if (res.isFinite()) res else t
    }

    private fun sampleX(u: Float): Float {
        val inv = 1f - u
        return 3f * inv * inv * u * x1 + 3f * inv * u * u * x2 + u * u * u
    }

    private fun sampleY(u: Float): Float {
        val inv = 1f - u
        return 3f * inv * inv * u * y1 + 3f * inv * u * u * y2 + u * u * u
    }

    private fun sampleDerivX(u: Float): Float {
        val inv = 1f - u
        return 3f * inv * inv * x1 + 6f * inv * u * (x2 - x1) + 3f * u * u * (1f - x2)
    }

    companion object {
        val LINEAR = CubicBezierTiming(0f, 0f, 1f, 1f)
        val DEFAULT = CubicBezierTiming(0.25f, 0.1f, 0.25f, 1f)
        val EASE_IN = CubicBezierTiming(0.42f, 0f, 1f, 1f)
        val EASE_OUT = CubicBezierTiming(0f, 0f, 0.58f, 1f)
        val EASE_IN_EASE_OUT = CubicBezierTiming(0.42f, 0f, 0.58f, 1f)

        private fun parseFinite(s: String, fallback: Float): Float =
            s.toFloatOrNull()?.takeIf { it.isFinite() } ?: fallback

        fun parse(spec: String?): CubicBezierTiming {
            if (spec.isNullOrBlank()) return DEFAULT
            return when (spec.trim()) {
                "linear" -> LINEAR
                "easeIn" -> EASE_IN
                "easeOut" -> EASE_OUT
                "easeInEaseOut" -> EASE_IN_EASE_OUT
                "default" -> DEFAULT
                else -> {
                    val parts = spec.trim().split(Regex("\\s+"))
                    if (parts.size >= 4) {
                        CubicBezierTiming(
                            parseFinite(parts[0], 0.25f).coerceIn(0f, 1f),
                            parseFinite(parts[1], 0.1f),
                            parseFinite(parts[2], 0.25f).coerceIn(0f, 1f),
                            parseFinite(parts[3], 1f)
                        )
                    } else DEFAULT
                }
            }
        }
    }
}

/**
 * Smoothly interpolated ARGB color driven by an internal spring.
 */
class ColorSpring(initialColor: Int = 0xFF000000.toInt()) {
    private var fromColor = initialColor
    private var toColor = initialColor
    private val progress = SpringFloat(1f, stiffness = 240f, dampingRatio = 0.90f, epsilon = 0.002f)

    var currentColor: Int = initialColor
        private set

    fun setTarget(color: Int) {
        if (color == toColor) return
        fromColor = currentColor
        toColor = color
        progress.snapTo(0f)
        progress.target = 1f
    }

    fun snapTo(color: Int) {
        fromColor = color
        toColor = color
        currentColor = color
        progress.snapTo(1f)
    }

    fun step(dt: Float): Boolean {
        val active = progress.step(dt)
        val t = progress.value.coerceIn(0f, 1f)
        currentColor = lerpColor(fromColor, toColor, t)
        return active
    }

    companion object {
        fun lerpColor(a: Int, b: Int, t: Float): Int {
            val tc = if (t.isFinite()) t.coerceIn(0f, 1f) else 1f
            val aA = (a ushr 24) and 0xFF; val aR = (a ushr 16) and 0xFF
            val aG = (a ushr 8) and 0xFF;  val aB = a and 0xFF
            val bA = (b ushr 24) and 0xFF; val bR = (b ushr 16) and 0xFF
            val bG = (b ushr 8) and 0xFF;  val bB = b and 0xFF
            val rA = (aA + (bA - aA) * tc).roundToInt().coerceIn(0, 255)
            val rR = (aR + (bR - aR) * tc).roundToInt().coerceIn(0, 255)
            val rG = (aG + (bG - aG) * tc).roundToInt().coerceIn(0, 255)
            val rB = (aB + (bB - aB) * tc).roundToInt().coerceIn(0, 255)
            return (rA shl 24) or (rR shl 16) or (rG shl 8) or rB
        }
    }
}
