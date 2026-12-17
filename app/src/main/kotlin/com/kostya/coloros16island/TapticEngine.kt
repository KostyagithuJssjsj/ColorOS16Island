package com.kostya.coloros16island

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Синтезатор тактильной отдачи в стиле Apple Taptic Engine (iOS) на базе
 * Android 13+ VibrationEffect.Composition (примитивы TICK / CLICK / THUD / QUICK_RISE / QUICK_FALL)
 * с мягким автоматическим фоллбэком для вибромоторов без поддержки композиций.
 */
class TapticEngine(context: Context) {

    private val vibrator: Vibrator? = runCatching {
        val vm = context.getSystemService(VibratorManager::class.java)
        vm?.defaultVibrator
    }.getOrNull()

    private val hasVibrator: Boolean = runCatching { vibrator?.hasVibrator() == true }.getOrDefault(false)

    private val supportsTick: Boolean = checkPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK)
    private val supportsClick: Boolean = checkPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK)
    private val supportsThud: Boolean = checkPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD)
    private val supportsRise: Boolean = checkPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_RISE)
    private val supportsFall: Boolean = checkPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL)

    private val effTap: VibrationEffect? = buildEffect {
        if (supportsTick) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.48f)
                .compose()
        } else {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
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
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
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
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        }
    }

    private val effSwitch: VibrationEffect? = buildEffect {
        if (supportsTick) {
            VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.42f)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.62f, 22)
                .compose()
        } else {
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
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
            VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
        }
    }

    private fun checkPrimitive(primitiveId: Int): Boolean {
        if (!hasVibrator || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            val res = vibrator?.areAllPrimitivesSupported(primitiveId)
            res == true
        }.getOrDefault(false)
    }

    private inline fun buildEffect(block: () -> VibrationEffect): VibrationEffect? {
        if (!hasVibrator) return null
        return runCatching(block).getOrNull()
    }

    private fun fire(effect: VibrationEffect?) {
        if (!hasVibrator || effect == null || !FluidConfig.current.tapticHaptics) return
        runCatching { vibrator?.vibrate(effect) }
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
