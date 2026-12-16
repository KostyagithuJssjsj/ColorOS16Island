package com.kostya.coloros16island

import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * 120 Гц физика затухающей пружины в стиле ColorOS 16 Fluid Cloud
 * с адаптивным подшагом (<= 4 мс) для плавности даже при просадках FPS при выходе из приложений.
 */
class SpringFloat(
    initial: Float,
    var stiffness: Float = 340f,
    var dampingRatio: Float = 0.80f,
    private val epsilon: Float = 0.12f
) {
    var value: Float = initial
    var target: Float = initial
    var velocity: Float = 0f

    fun configure(stiffness: Float, dampingRatio: Float) {
        this.stiffness = stiffness
        this.dampingRatio = dampingRatio
    }

    fun snapTo(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    fun isSettled(): Boolean =
        abs(target - value) <= epsilon && abs(velocity) <= epsilon * 4f

    fun step(dtSec: Float): Boolean {
        if (isSettled()) {
            value = target
            velocity = 0f
            return false
        }
        val clamped = dtSec.coerceIn(0.001f, 0.050f)
        val steps = ceil(clamped / 0.004f).toInt().coerceIn(1, 12)
        val subDt = clamped / steps
        val omega = sqrt(stiffness)
        val c = 2f * dampingRatio * omega
        repeat(steps) {
            val acc = -stiffness * (value - target) - c * velocity
            velocity += acc * subDt
            value += velocity * subDt
        }
        if (isSettled()) {
            value = target
            velocity = 0f
            return false
        }
        return true
    }
}

class SpringDriver(private val onTick: (dtSec: Float, timeSec: Float) -> Boolean) {
    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var lastNs = 0L
    private var elapsedSec = 0f

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val dt = if (lastNs == 0L) {
                0.00833f // Номинальный первый шаг 120 Гц без микрофриза на 1-м кадре
            } else {
                ((frameTimeNanos - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.050f)
            }
            lastNs = frameTimeNanos
            elapsedSec += dt

            if (onTick(dt, elapsedSec) && running) {
                choreographer.postFrameCallback(this)
            } else {
                running = false
                lastNs = 0L
            }
        }
    }

    fun wake() {
        if (!running) {
            running = true
            lastNs = 0L
            choreographer.postFrameCallback(frameCallback)
        }
    }

    fun stop() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
        lastNs = 0L
    }
}
