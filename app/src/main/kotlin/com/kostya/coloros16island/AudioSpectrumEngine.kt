package com.kostya.coloros16island

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Реальный анализатор аудиоспектра (Visualizer session 0 = глобальный аудиовыход).
 * Разбивает FFT на 5 музыкальных полос (sub-bass, bass, vocals, presence, treble)
 * и вычисляет импульс удара (beatImpulse) + высокочастотные искры (trebleSpark)
 * для точной синхронизации полосок и оптоволоконного фейерверка на 120 Гц.
 *
 * Если на устройстве активен аппаратный audio-offload (Visualizer отдаёт нули) или
 * прошивка не дала доступ к session 0, автоматически включает живой органичный
 * музыкальный фоллбэк только пока реально играет звук.
 */
class AudioSpectrumEngine(
    private val context: Context,
    private val onFrame: (bands: FloatArray, energy: Float, beatImpulse: Float, trebleSpark: Float) -> Unit
) {

    companion object {
        private const val TAG = "FluidCloud16"
        private const val BEAT_COOLDOWN_MS = 280L
        private const val SPARK_COOLDOWN_MS = 120L
        private const val REAL_FFT_STALE_MS = 1400L
    }

    private val main = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private var visualizer: Visualizer? = null
    @Volatile private var active = false
    @Volatile private var demoPreview = false
    private var realVisualizerAttached = false
    @Volatile private var lastRealFftMs = 0L

    // Адаптивная нормализация и детектор битов (раздельные буферы для Binder- и Main-потоков)
    private val rawBands = FloatArray(5)
    private val fftNormBands = FloatArray(5)
    private val fallbackBands = FloatArray(5)
    private val bandPeaks = FloatArray(5) { 8f }
    private var avgBass = 0.15f
    private var avgTreble = 0.15f
    private var lastBeatMs = 0L
    private var lastSparkMs = 0L

    // Состояние фоллбэка (используется ТОЛЬКО при аппаратном offload / недоступности Visualizer)
    private var fallbackPhase = 0f
    private var fallbackNextBeatAt = 0L
    private var fallbackRunning = false
    private val fallbackTicker = object : Runnable {
        override fun run() {
            if (!active) {
                fallbackRunning = false
                return
            }
            val now = SystemClock.elapsedRealtime()
            val hasFreshRealFft = realVisualizerAttached && (now - lastRealFftMs) < REAL_FFT_STALE_MS
            if (!hasFreshRealFft) {
                emitOrganicFallbackFrame(now)
            }
            main.postDelayed(this, 45L)
        }
    }

    fun setActive(enabled: Boolean, demoMode: Boolean = false) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { setActive(enabled, demoMode) }
            return
        }
        demoPreview = demoMode
        if (active == enabled) return
        active = enabled
        if (enabled) {
            attachVisualizer()
            startFallbackMonitor()
        } else {
            stopFallbackMonitor()
            releaseVisualizer()
            for (i in fallbackBands.indices) fallbackBands[i] = 0f
            onFrame(fallbackBands.copyOf(), 0f, 0f, 0f)
        }
    }

    fun release() {
        setActive(false)
    }

    private fun attachVisualizer() {
        releaseVisualizer()
        val ok = runCatching {
            val v = Visualizer(0)
            v.setEnabled(false)
            val range = Visualizer.getCaptureSizeRange()
            val size = 256.coerceIn(range[0], range[1])
            v.setCaptureSize(size)
            runCatching {
                v.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED)
            }
            val rate = Visualizer.getMaxCaptureRate().coerceAtMost(20_000)
            v.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit
                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (!active || fft == null || fft.size < 16) return
                        processFft(fft)
                    }
                },
                rate,
                false,
                true
            )
            v.setEnabled(true)
            visualizer = v
            realVisualizerAttached = true
            Log.i(TAG, "AudioSpectrumEngine: Visualizer(0) attached (size=$size, rate=${rate / 1000}Hz)")
            true
        }.onFailure {
            realVisualizerAttached = false
            Log.w(TAG, "AudioSpectrumEngine: Visualizer(0) unavailable (${it.message}), using organic fallback")
        }.getOrDefault(false)
        if (!ok) visualizer = null
    }

    private fun releaseVisualizer() {
        val v = visualizer ?: return
        visualizer = null
        realVisualizerAttached = false
        runCatching { v.setEnabled(false) }
        runCatching { v.setDataCaptureListener(null, 0, false, false) }
        runCatching { v.release() }
    }

    private fun startFallbackMonitor() {
        if (fallbackRunning) return
        fallbackRunning = true
        main.removeCallbacks(fallbackTicker)
        main.postDelayed(fallbackTicker, 120L)
    }

    private fun stopFallbackMonitor() {
        fallbackRunning = false
        main.removeCallbacks(fallbackTicker)
    }

    private fun processFft(fft: ByteArray) {
        val binCount = fft.size / 2
        if (binCount < 16) return

        // Логарифмические границы 5 музыкальных диапазонов
        val ranges = intArrayOf(
            1, minOf(3, binCount - 1),
            4, minOf(8, binCount - 1),
            9, minOf(18, binCount - 1),
            19, minOf(36, binCount - 1),
            37, minOf(62, binCount - 1)
        )

        var maxRaw = 0f
        for (b in 0 until 5) {
            val lo = ranges[b * 2]
            val hi = ranges[b * 2 + 1]
            var sum = 0f
            var cnt = 0
            for (k in lo..hi) {
                val re = fft[k * 2].toFloat()
                val im = fft[k * 2 + 1].toFloat()
                val mag = hypot(re, im)
                sum += mag
                cnt++
            }
            val avg = if (cnt > 0) sum / cnt else 0f
            rawBands[b] = avg
            if (avg > maxRaw) maxRaw = avg
        }

        // Если поток абсолютно тихий (offload) — не обновляем lastRealFftMs, дадим фоллбэку подхватить
        if (maxRaw < 1.8f) return

        val now = SystemClock.elapsedRealtime()
        lastRealFftMs = now

        var energySum = 0f
        for (b in 0 until 5) {
            val v = rawBands[b]
            // Адаптивный пик с быстрой атакой и плавным спадом (подстраивается под тихую и громкую музыку)
            val prevPeak = bandPeaks[b]
            val nextPeak = max(v, max(6.5f, prevPeak * 0.965f))
            bandPeaks[b] = nextPeak
            val scaled = sqrt((v / nextPeak).coerceIn(0f, 1.35f)).coerceIn(0f, 1f)
            fftNormBands[b] = scaled
            energySum += scaled
        }
        val energy = (energySum / 5f).coerceIn(0f, 1f)

        // Строгий детектор реального бита (кик / бас-удар — без ложных срабатываний между ударами)
        val bassNow = fftNormBands[0] * 0.65f + fftNormBands[1] * 0.35f
        val bassFlux = (bassNow - avgBass * 1.22f).coerceAtLeast(0f)
        avgBass = avgBass * 0.86f + bassNow * 0.14f

        var beatImpulse = 0f
        if (bassFlux > 0.12f && bassNow > 0.36f && (now - lastBeatMs) >= BEAT_COOLDOWN_MS) {
            beatImpulse = (bassFlux * 2.8f).coerceIn(0.30f, 1f)
            lastBeatMs = now
        }

        // Детектор высокочастотных искр (хэты / снейр / вокальные акценты)
        val trebleNow = fftNormBands[3] * 0.45f + fftNormBands[4] * 0.55f
        val trebleFlux = (trebleNow - avgTreble * 1.22f).coerceAtLeast(0f)
        avgTreble = avgTreble * 0.85f + trebleNow * 0.15f

        var trebleSpark = 0f
        if (trebleFlux > 0.09f && trebleNow > 0.28f && (now - lastSparkMs) >= SPARK_COOLDOWN_MS) {
            trebleSpark = (trebleFlux * 2.6f).coerceIn(0.28f, 1f)
            lastSparkMs = now
        }

        val copy = fftNormBands.copyOf()
        main.post {
            if (active) onFrame(copy, energy, beatImpulse, trebleSpark)
        }
    }

    private fun emitOrganicFallbackFrame(now: Long) {
        val audible = demoPreview || runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
        if (!audible) {
            for (i in fallbackBands.indices) fallbackBands[i] *= 0.65f
            onFrame(fallbackBands.copyOf(), 0.04f, 0f, 0f)
            return
        }

        fallbackPhase += 0.24f
        var beat = 0f
        if (now >= fallbackNextBeatAt) {
            beat = (0.45f + 0.45f * abs(sin(fallbackPhase * 0.73f))).coerceIn(0.38f, 0.95f)
            fallbackNextBeatAt = now + (480L + ((abs(sin(fallbackPhase * 1.9f)) * 140f).toLong()))
        }
        val spark = if (sin(fallbackPhase * 3.7f) > 0.86f) 0.55f else 0f

        for (i in 0 until 5) {
            val h1 = 0.5f + 0.5f * sin(fallbackPhase * (1.35f + i * 0.41f) + i * 1.7f)
            val h2 = 0.5f + 0.5f * sin(fallbackPhase * (2.65f - i * 0.22f) + i * 2.9f)
            val kickBoost = if (i <= 1) beat * 0.52f else spark * 0.35f
            fallbackBands[i] = (0.18f + (h1 * 0.45f + h2 * 0.25f) + kickBoost).coerceIn(0.10f, 1f)
        }
        val energy = (fallbackBands[0] + fallbackBands[1] + fallbackBands[2] + fallbackBands[3] + fallbackBands[4]) / 5f
        onFrame(fallbackBands.copyOf(), energy, beat, spark)
    }
}
