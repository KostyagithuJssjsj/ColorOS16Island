package com.kostya.coloros16island

import android.content.Context
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Синтезатор тактильной отдачи в стиле Apple Taptic Engine (iOS) на базе
 * Android 13+ VibrationEffect.Composition (примитивы TICK / CLICK / THUD / QUICK_RISE / QUICK_FALL)
 * с мягким автоматическим фоллбэком (predefined -> oneShot) для вибромоторов без композиций.
 */
class TapticEngine(context: Context) {

    companion object {
        private const val TAG = "FluidCloud16"
        @Volatile private var loggedFailure = false
    }

    private val vibrator: Vibrator? = runCatching {
        val vm = context.getSystemService(VibratorManager::class.java)
        vm?.defaultVibrator
    }.getOrNull()

    private val hasVibrator: Boolean = runCatching { vibrator?.hasVibrator() == true }.getOrDefault(false)
    private val hasAmpControl: Boolean = runCatching { vibrator?.hasAmplitudeControl() == true }.getOrDefault(false)
    private val touchAttrs: VibrationAttributes =
        VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)

    private val supportsTick: Boolean
    private val supportsClick: Boolean
    private val supportsThud: Boolean
    private val supportsRise: Boolean
    private val supportsFall: Boolean

    init {
        val primSupport = if (hasVibrator) {
            runCatching {
                vibrator?.arePrimitivesSupported(
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                    VibrationEffect.Composition.PRIMITIVE_THUD,
                    VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                    VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
                )
            }.getOrNull()
        } else null
        supportsTick = primSupport?.getOrNull(0) == true
        supportsClick = primSupport?.getOrNull(1) == true
        supportsThud = primSupport?.getOrNull(2) == true
        supportsRise = primSupport?.getOrNull(3) == true
        supportsFall = primSupport?.getOrNull(4) == true
    }

    private fun predefinedOrOneShot(effectId: Int, durationMs: Long, amplitude: Int): VibrationEffect {
        val supported = runCatching {
            vibrator?.areAllEffectsSupported(effectId) == Vibrator.VIBRATION_EFFECT_SUPPORT_YES
        }.getOrDefault(false)
        if (supported) {
            return VibrationEffect.createPredefined(effectId)
        }
        val amp = if (hasAmpControl) amplitude.coerceIn(1, 255) else VibrationEffect.DEFAULT_AMPLITUDE
        return VibrationEffect.createOneShot(durationMs, amp)
    }

    private val effTap: VibrationEffect? = buildEffect {
        if (supportsTick) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.48f)
                .compose()
        } else {
            predefinedOrOneShot(VibrationEffect.EFFECT_TICK, 12L, 90)
        }
    }

    private val effExpand: VibrationEffect? = buildEffect {
        if (supportsRise && supportsTick) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.58f)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.65f, 18)
                .compose()
        } else if (supportsClick) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.68f)
                .compose()
        } else {
            predefinedOrOneShot(VibrationEffect.EFFECT_CLICK, 18L, 140)
        }
    }

    private val effCollapse: VibrationEffect? = buildEffect {
        if (supportsFall) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL, 0.45f)
                .compose()
        } else if (supportsTick) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.36f)
                .compose()
        } else {
            predefinedOrOneShot(VibrationEffect.EFFECT_TICK, 10L, 75)
        }
    }

    private val effSwitch: VibrationEffect? = buildEffect {
        if (supportsTick) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.42f)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.62f, 22)
                .compose()
        } else {
            predefinedOrOneShot(VibrationEffect.EFFECT_DOUBLE_CLICK, 22L, 130)
        }
    }

    private val effImpact: VibrationEffect? = buildEffect {
        if (supportsClick && supportsThud) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.72f)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, 0.40f, 8)
                .compose()
        } else if (supportsClick) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, 0.75f)
                .compose()
        } else {
            predefinedOrOneShot(VibrationEffect.EFFECT_HEAVY_CLICK, 24L, 175)
        }
    }

    private inline fun buildEffect(block: () -> VibrationEffect): VibrationEffect? {
        if (!hasVibrator) return null
        return runCatching(block).getOrNull()
    }

    private fun fire(effect: VibrationEffect?) {
        if (!hasVibrator || effect == null || !FluidConfig.current.tapticHaptics) return
        runCatching {
            vibrator?.vibrate(effect, touchAttrs)
        }.onFailure { err ->
            if (!loggedFailure) {
                loggedFailure = true
                Log.w(TAG, "TapticEngine vibrate failed: ${err.message}")
            }
        }
    }

    /** Лёгкий точечный отклик iOS (выбор, ползунок, переключение чипов). */
    fun tap() = fire(effTap)

    /** Упругое раскрытие Dynamic Island / Control Center. */
    fun expand() = fire(effExpand)

    /** Мягкое сворачивание капсулы назад. */
    fun collapse() = fire(effCollapse)

    /** Двойной микро-клик при переключении активностей свайпом или тапом по капле. */
    fun switchActivity() = fire(effSwitch)

    /** Чёткий средний удар Taptic Engine (кнопки плеера, действия уведомлений, плитки). */
    fun impact() = fire(effImpact)
}
