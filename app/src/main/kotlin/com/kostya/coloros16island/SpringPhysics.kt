package com.kostya.coloros16island

import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Оптимизированная физика затухающей пружины ColorOS 17 Fluid Cloud.
 * Кэширует коэффициент демпфирования c (без sqrt на каждый кадр) и ограничивает подшаги.
 */
class SpringFloat(
    initial: Float,
    stiffness: Float = 340f,
    dampingRatio: Float = 0.80f,
    private val epsilon: Float = 0.12f
) {
    var stiffness: Float = stiffness
        private set
    var dampingRatio: Float = dampingRatio
        private set
    private var dampingCoeff: Float = 2f * dampingRatio * sqrt(stiffness)

    var value: Float = initial
    var target: Float = initial
    var velocity: Float = 0f

    fun configure(stiffness: Float, dampingRatio: Float) {
        if (this.stiffness != stiffness || this.dampingRatio != dampingRatio) {
            this.stiffness = stiffness
            this.dampingRatio = dampingRatio
            this.dampingCoeff = 2f * dampingRatio * sqrt(stiffness)
        }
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
        val clamped = dtSec.coerceIn(0.001f, 0.042f)
        val steps = ceil(clamped / 0.006f).toInt().coerceIn(1, 6)
        val subDt = clamped / steps
        val k = stiffness
        val c = dampingCoeff
        var v = value
        var vel = velocity
        val tgt = target
        var i = 0
        while (i < steps) {
            val acc = -k * (v - tgt) - c * vel
            vel += acc * subDt
            v += vel * subDt
            i++
        }
        value = v
        velocity = vel
        if (isSettled()) {
            value = tgt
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

    /**
     * Минимальный интервал между отрисовками (в нс).
     * 0L = нативные 120 Гц (пружины/жесты/кометы),
     * 22_000_000L (~45 Гц) = спокойный фоновый пульс/эквалайзер без лишней нагрузки на Adreno.
     */
    var minFrameIntervalNs: Long = 0L
    private var lastTickNs = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            val minInt = minFrameIntervalNs
            if (minInt > 0L && lastTickNs != 0L && (frameTimeNanos - lastTickNs) < minInt) {
                choreographer.postFrameCallback(this)
                return
            }
            val dt = if (lastNs == 0L) {
                0.00833f
            } else {
                ((frameTimeNanos - lastNs) / 1_000_000_000f).coerceIn(0.001f, 0.050f)
            }
            lastNs = frameTimeNanos
            lastTickNs = frameTimeNanos
            elapsedSec += dt

            if (onTick(dt, elapsedSec) && running) {
                choreographer.postFrameCallback(this)
            } else {
                running = false
                lastNs = 0L
                lastTickNs = 0L
            }
        }
    }

    fun wake() {
        if (!running) {
            running = true
            lastNs = 0L
            lastTickNs = 0L
            choreographer.postFrameCallback(frameCallback)
        }
    }

    fun stop() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
        lastNs = 0L
        lastTickNs = 0L
    }
}
