package com.kostya.coloros16island

import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 120 Гц физика затухающей пружины в стиле ColorOS 16 Fluid Cloud (2 подшага на кадр).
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
        val clamped = dtSec.coerceIn(0.001f, 0.024f)
        val subDt = clamped * 0.5f
        val omega = sqrt(stiffness)
        val c = 2f * dampingRatio * omega
        repeat(2) {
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
    private var startNs = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (lastNs == 0L) {
                lastNs = frameTimeNanos
                startNs = frameTimeNanos
            }
            val dt = (frameTimeNanos - lastNs) / 1_000_000_000f
            val t = (frameTimeNanos - startNs) / 1_000_000_000f
            lastNs = frameTimeNanos

            if (onTick(dt, t) && running) {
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
