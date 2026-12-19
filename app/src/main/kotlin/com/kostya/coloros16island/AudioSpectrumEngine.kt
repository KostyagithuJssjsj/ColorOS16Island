package com.kostya.coloros16island

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Оптимизированный анализатор аудиоспектра (Visualizer session 0 = глобальный аудиовыход).
 * Zero-allocation на горячем пути: без copyOf(), без Math.hypot(), без частых Binder IPC
 * на главном потоке SystemUI.
 *
 * Во время VoIP/телефонных звонков или активной записи микрофона/r_submix реальный
 * Visualizer(0) мгновенно отключается через OnModeChangedListener / AudioRecordingCallback,
 * чтобы не создавать xrun/треск в AudioFlinger.
 */
class AudioSpectrumEngine(
    private val context: Context,
    private val onFrame: (bands: FloatArray, energy: Float, beatImpulse: Float, trebleSpark: Float) -> Unit
) {

    companion object {
        private const val TAG = "FluidCloud16"
        private const val BEAT_COOLDOWN_MS = 320L
        private const val SPARK_COOLDOWN_MS = 160L
        private const val REAL_FFT_STALE_MS = 1400L
        private const val AUDIBLE_POLL_INTERVAL_MS = 750L
    }

    private val main = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(AudioManager::class.java)

    private var visualizer: Visualizer? = null
    @Volatile private var active = false
    @Volatile private var demoPreview = false
    private var realVisualizerAttached = false
    @Volatile private var lastRealFftMs = 0L

    // Адаптивная нормализация и детектор битов (раздельные переиспользуемые буферы, 0 аллокаций)
    private val rawBands = FloatArray(5)
    private val fftWorkBands = FloatArray(5)
    private val fftNormBands = FloatArray(5)
    private val dispatchBands = FloatArray(5)
    private val fallbackBands = FloatArray(5)
    private val bandPeaks = FloatArray(5) { 8f }
    private val dispatchLock = Any()

    @Volatile private var pendingDispatch = false
    private var pendingEnergy = 0f
    private var pendingBeat = 0f
    private var pendingSpark = 0f

    private var avgBass = 0.15f
    private var avgTreble = 0.15f
    private var lastBeatMs = 0L
    private var lastSparkMs = 0L

    // Кэширование состояния аудио + мгновенные системные слушатели VoIP/записи
    private var lastAudibleCheckMs = 0L
    private var cachedAudible = false
    private var cachedInVoiceOrRec = false
    private var detachedForVoiceOrRec = false
    private var listenersRegistered = false

    private val modeChangedListener = AudioManager.OnModeChangedListener { mode ->
        if (!active) return@OnModeChangedListener
        val inCall = isVoiceOrCallMode(mode)
        if (inCall != cachedInVoiceOrRec) {
            lastAudibleCheckMs = 0L
            refreshAudioStateIfNeeded(SystemClock.elapsedRealtime())
            syncVisualizerForVoiceState()
        }
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            if (!active) return
            lastAudibleCheckMs = 0L
            refreshAudioStateIfNeeded(SystemClock.elapsedRealtime())
            syncVisualizerForVoiceState()
        }
    }

    // Один переиспользуемый Runnable вместо аллокации лямбды на каждый FFT-кадр
    private val dispatchRunnable = Runnable {
        var e = 0f
        var b = 0f
        var s = 0f
        var shouldEmit = false
        synchronized(dispatchLock) {
            pendingDispatch = false
            if (active) {
                e = pendingEnergy
                b = pendingBeat
                s = pendingSpark
                pendingBeat = 0f
                pendingSpark = 0f
                for (i in 0 until 5) {
                    dispatchBands[i] = fftNormBands[i]
                }
                shouldEmit = true
            }
        }
        if (shouldEmit) {
            onFrame(dispatchBands, e, b, s)
        }
    }

    // Состояние фоллбэка (используется при аппаратном offload, VoIP-звонке или недоступности Visualizer)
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
            refreshAudioStateIfNeeded(now)
            syncVisualizerForVoiceState()

            val hasFreshRealFft = realVisualizerAttached && (now - lastRealFftMs) < REAL_FFT_STALE_MS
            if (!hasFreshRealFft) {
                emitOrganicFallbackFrame(now)
            }
            main.postDelayed(this, if (hasFreshRealFft) 250L else 55L)
        }
    }

    @Volatile private var desiredActive = false
    @Volatile private var desiredDemoMode = false
    private val applyActiveRunnable = Runnable {
        applyActiveOnMain(desiredActive, desiredDemoMode)
    }

    fun setActive(enabled: Boolean, demoMode: Boolean = false) {
        desiredActive = enabled
        desiredDemoMode = demoMode
        main.removeCallbacks(applyActiveRunnable)
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(applyActiveRunnable)
            return
        }
        applyActiveOnMain(enabled, demoMode)
    }

    private fun applyActiveOnMain(enabled: Boolean, demoMode: Boolean) {
        val demoChanged = (demoPreview != demoMode)
        demoPreview = demoMode
        if (active == enabled) {
            if (enabled && demoChanged) {
                lastAudibleCheckMs = 0L
                refreshAudioStateIfNeeded(SystemClock.elapsedRealtime())
                if (demoPreview) {
                    detachedForVoiceOrRec = false
                    releaseVisualizer()
                } else if (!cachedInVoiceOrRec) {
                    detachedForVoiceOrRec = false
                    attachVisualizer()
                } else {
                    detachedForVoiceOrRec = true
                }
            }
            return
        }
        active = enabled
        if (enabled) {
            lastRealFftMs = 0L
            lastAudibleCheckMs = 0L
            registerAudioListeners()
            refreshAudioStateIfNeeded(SystemClock.elapsedRealtime())
            if (!cachedInVoiceOrRec && !demoPreview) {
                detachedForVoiceOrRec = false
                attachVisualizer()
            } else {
                detachedForVoiceOrRec = cachedInVoiceOrRec
                releaseVisualizer()
            }
            startFallbackMonitor()
        } else {
            stopFallbackMonitor()
            unregisterAudioListeners()
            releaseVisualizer()
            synchronized(dispatchLock) {
                pendingDispatch = false
                pendingEnergy = 0f
                pendingBeat = 0f
                pendingSpark = 0f
                for (i in fftNormBands.indices) fftNormBands[i] = 0f
            }
            main.removeCallbacks(dispatchRunnable)
            lastRealFftMs = 0L
            avgBass = 0.15f
            avgTreble = 0.15f
            for (i in bandPeaks.indices) bandPeaks[i] = 8f
            for (i in fallbackBands.indices) fallbackBands[i] = 0f
            onFrame(fallbackBands, 0f, 0f, 0f)
        }
    }

    fun release() {
        setActive(false)
    }

    private fun registerAudioListeners() {
        if (listenersRegistered) return
        val am = audioManager ?: return
        listenersRegistered = true
        runCatching { am.addOnModeChangedListener({ r -> main.post(r) }, modeChangedListener) }
        runCatching { am.registerAudioRecordingCallback(recordingCallback, main) }
    }

    private fun unregisterAudioListeners() {
        if (!listenersRegistered) return
        listenersRegistered = false
        val am = audioManager ?: return
        runCatching { am.removeOnModeChangedListener(modeChangedListener) }
        runCatching { am.unregisterAudioRecordingCallback(recordingCallback) }
    }

    private fun isVoiceOrCallMode(mode: Int): Boolean =
        mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_RINGTONE ||
            mode == AudioManager.MODE_CALL_SCREENING ||
            mode == AudioManager.MODE_CALL_REDIRECT ||
            mode == AudioManager.MODE_COMMUNICATION_REDIRECT

    private fun syncVisualizerForVoiceState() {
        if (!active) return
        if (cachedInVoiceOrRec) {
            if (realVisualizerAttached) {
                Log.i(TAG, "AudioSpectrumEngine: voice/recording active, detaching Visualizer(0) to avoid AudioFlinger crackle")
                releaseVisualizer()
            }
            detachedForVoiceOrRec = true
        } else if (detachedForVoiceOrRec && !realVisualizerAttached && !demoPreview) {
            detachedForVoiceOrRec = false
            attachVisualizer()
        }
    }

    private fun refreshAudioStateIfNeeded(now: Long) {
        if (now - lastAudibleCheckMs < AUDIBLE_POLL_INTERVAL_MS && lastAudibleCheckMs != 0L) return
        lastAudibleCheckMs = now
        val mode = runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }
            .getOrDefault(AudioManager.MODE_NORMAL)
        val activeRec = runCatching {
            audioManager?.activeRecordingConfigurations?.any { !it.isClientSilenced } == true
        }.getOrDefault(false)
        cachedInVoiceOrRec = isVoiceOrCallMode(mode) || activeRec
        cachedAudible = if (demoPreview) {
            true
        } else {
            runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
        }
    }

    private fun attachVisualizer() {
        releaseVisualizer()
        if (cachedInVoiceOrRec) {
            Log.i(TAG, "AudioSpectrumEngine: skipping Visualizer(0) during voice call/recording")
            return
        }
        var created: Visualizer? = null
        val ok = runCatching {
            val v = Visualizer(0)
            created = v
            v.setEnabled(false)
            val range = Visualizer.getCaptureSizeRange()
            val size = 128.coerceIn(range[0], range[1])
            val csRes = v.setCaptureSize(size)
            if (csRes != Visualizer.SUCCESS) error("setCaptureSize failed ($csRes)")
            runCatching {
                v.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED)
            }
            val maxRate = Visualizer.getMaxCaptureRate()
            if (maxRate <= 0) error("invalid maxCaptureRate ($maxRate)")
            val rate = maxRate.coerceAtMost(15_000)
            val listenerRes = v.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) = Unit
                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (!active || fft == null || fft.size < 32) return
                        processFft(fft)
                    }
                },
                rate,
                false,
                true
            )
            if (listenerRes != Visualizer.SUCCESS) error("setDataCaptureListener failed ($listenerRes)")
            val enRes = v.setEnabled(true)
            if (enRes != Visualizer.SUCCESS) error("setEnabled(true) failed ($enRes)")
            visualizer = v
            realVisualizerAttached = true
            Log.i(TAG, "AudioSpectrumEngine: Visualizer(0) attached (size=$size, rate=${rate / 1000}Hz)")
            true
        }.onFailure {
            runCatching { created?.setEnabled(false) }
            runCatching { created?.setDataCaptureListener(null, 0, false, false) }
            runCatching { created?.release() }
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
        main.postDelayed(fallbackTicker, 140L)
    }

    private fun stopFallbackMonitor() {
        fallbackRunning = false
        main.removeCallbacks(fallbackTicker)
    }

    private fun processFft(fft: ByteArray) {
        val binCount = fft.size ushr 1
        if (binCount < 16) return
        val lastBin = binCount - 1
        // Proportional logarithmic band edges (matches 1..2, 3..6, 7..14, 15..28, 29..56 at binCount == 64)
        val scale = binCount / 64f

        var maxRaw = 0f
        var prevHi = 0
        for (b in 0 until 5) {
            val targetHi = when (b) {
                0 -> (2f * scale).roundToInt()
                1 -> (6f * scale).roundToInt()
                2 -> (14f * scale).roundToInt()
                3 -> (28f * scale).roundToInt()
                else -> (56f * scale).roundToInt()
            }
            val lo = (prevHi + 1).coerceIn(1, lastBin)
            val hi = targetHi.coerceIn(lo, lastBin)
            prevHi = hi
            var sum = 0f
            var cnt = 0
            for (k in lo..hi) {
                val re = fft[k shl 1].toFloat()
                val im = fft[(k shl 1) + 1].toFloat()
                sum += sqrt(re * re + im * im)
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
            val prevPeak = bandPeaks[b]
            val nextPeak = max(v, max(6.5f, prevPeak * 0.965f))
            bandPeaks[b] = nextPeak
            val scaled = sqrt((v / nextPeak).coerceIn(0f, 1.35f)).coerceIn(0f, 1f)
            fftWorkBands[b] = scaled
            energySum += scaled
        }
        val energy = (energySum * 0.2f).coerceIn(0f, 1f)

        val bassNow = fftWorkBands[0] * 0.65f + fftWorkBands[1] * 0.35f
        val bassFlux = (bassNow - avgBass * 1.24f).coerceAtLeast(0f)
        avgBass = avgBass * 0.86f + bassNow * 0.14f

        var beatImpulse = 0f
        if (bassFlux > 0.13f && bassNow > 0.38f && (now - lastBeatMs) >= BEAT_COOLDOWN_MS) {
            beatImpulse = (bassFlux * 2.8f).coerceIn(0.32f, 1f)
            lastBeatMs = now
        }

        val trebleNow = fftWorkBands[3] * 0.45f + fftWorkBands[4] * 0.55f
        val trebleFlux = (trebleNow - avgTreble * 1.22f).coerceAtLeast(0f)
        avgTreble = avgTreble * 0.85f + trebleNow * 0.15f

        var trebleSpark = 0f
        if (trebleFlux > 0.10f && trebleNow > 0.30f && (now - lastSparkMs) >= SPARK_COOLDOWN_MS) {
            trebleSpark = (trebleFlux * 2.5f).coerceIn(0.28f, 1f)
            lastSparkMs = now
        }

        var shouldPost = false
        synchronized(dispatchLock) {
            if (!active) return
            for (b in 0 until 5) {
                fftNormBands[b] = fftWorkBands[b]
            }
            pendingEnergy = energy
            if (beatImpulse > pendingBeat) pendingBeat = beatImpulse
            if (trebleSpark > pendingSpark) pendingSpark = trebleSpark
            shouldPost = !pendingDispatch
            pendingDispatch = true
        }
        if (shouldPost) {
            main.post(dispatchRunnable)
        }
    }

    private fun emitOrganicFallbackFrame(now: Long) {
        refreshAudioStateIfNeeded(now)

        if (!cachedAudible) {
            for (i in fallbackBands.indices) fallbackBands[i] *= 0.65f
            onFrame(fallbackBands, 0.03f, 0f, 0f)
            return
        }

        fallbackPhase += 0.28f
        if (fallbackPhase > 10_000f) fallbackPhase -= 10_000f
        var beat = 0f
        if (now >= fallbackNextBeatAt) {
            beat = (0.48f + 0.44f * abs(sin(fallbackPhase * 0.73f))).coerceIn(0.40f, 0.96f)
            fallbackNextBeatAt = now + (520L + ((abs(sin(fallbackPhase * 1.9f)) * 160f).toLong()))
        }
        val spark = if (sin(fallbackPhase * 3.7f) > 0.88f) 0.50f else 0f

        for (i in 0 until 5) {
            val h1 = 0.5f + 0.5f * sin(fallbackPhase * (1.35f + i * 0.41f) + i * 1.7f)
            val h2 = 0.5f + 0.5f * sin(fallbackPhase * (2.65f - i * 0.22f) + i * 2.9f)
            val kickBoost = if (i <= 1) beat * 0.52f else spark * 0.32f
            fallbackBands[i] = (0.18f + (h1 * 0.45f + h2 * 0.25f) + kickBoost).coerceIn(0.10f, 1f)
        }
        val energy = (fallbackBands[0] + fallbackBands[1] + fallbackBands[2] + fallbackBands[3] + fallbackBands[4]) * 0.2f
        onFrame(fallbackBands, energy, beat, spark)
    }
}
