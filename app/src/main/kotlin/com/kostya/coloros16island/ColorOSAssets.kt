package com.kostya.coloros16island

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.provider.Settings

object ColorOSAssets {
    const val MODULE_PKG = "com.kostya.coloros16island"
    const val ACTION_TEST = "com.kostya.coloros16island.TEST_EVENT"
    const val ACTION_RELOAD = "com.kostya.coloros16island.RELOAD_CONFIG"

    // Оригинальные цвета ColorOS 16 Fluid Cloud
    const val COLOR_BG_AMOLED = 0xFF000000.toInt()
    const val COLOR_TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    const val COLOR_TEXT_SECONDARY = 0x8AFFFFFF.toInt()
    const val COLOR_SLIDER_TRACK = 0x26FFFFFF
    const val COLOR_GLASS_RIM = 0x24FFFFFF
    const val COLOR_SUPERVOOC = 0xFF2CE574.toInt()
    const val COLOR_RING_ACCENT = 0xFF38BDF8.toInt()
    const val COLOR_CALL_GREEN = 0xFF30D158.toInt()
    const val COLOR_CALL_RED = 0xFFFF453A.toInt()
    const val COLOR_TIMER_ORANGE = 0xFFFF9F0A.toInt()
    const val COLOR_STOPWATCH_CYAN = 0xFF32D2FF.toInt()
    const val COLOR_RECORD_RED = 0xFFFF3B30.toInt()
    const val COLOR_NAVI_BLUE = 0xFF3B82F6.toInt()
    const val COLOR_TORCH_AMBER = 0xFFFFD60A.toInt()
    const val COLOR_BT_BLUE = 0xFF0A84FF.toInt()
    const val COLOR_LIVE_MINT = 0xFF00E5A0.toInt()
    const val COLOR_HOTSPOT_TEAL = 0xFF2DD4BF.toInt()

    @Volatile var sansRegular: Typeface = Typeface.SANS_SERIF
    @Volatile var sansMedium: Typeface = Typeface.create(Typeface.SANS_SERIF, 500, false)
    @Volatile var sansBold: Typeface = Typeface.create(Typeface.SANS_SERIF, 700, false)
    @Volatile var chargeFont: Typeface = Typeface.create(Typeface.SANS_SERIF, 700, false)

    fun loadFromModule(sysuiContext: Context) {
        runCatching {
            val modCtx = sysuiContext.createPackageContext(MODULE_PKG, Context.CONTEXT_IGNORE_SECURITY)
            val assets = modCtx.assets
            val baseSans = Typeface.createFromAsset(assets, "fonts/OPlusSans3_NoGX.ttf")
            sansRegular = baseSans
            sansMedium = Typeface.create(baseSans, 500, false)
            sansBold = Typeface.create(baseSans, 700, false)
            chargeFont = Typeface.createFromAsset(assets, "fonts/OPPOSans4.0Charge.ttf")
        }
    }

    // Палитра X (Twitter) монохром для длинных комет
    const val COLOR_X_BLACK = 0xFF000000.toInt()
    const val COLOR_X_WHITE = 0xFFFFFFFF.toInt()
    const val COLOR_X_SILVER = 0xFFE7E9EA.toInt()
    const val COLOR_X_GRAY = 0xFF71767B.toInt()

    // iOS Dynamic Island индикаторы приватности (Камера = зелёный, Микрофон = оранжевый)
    const val COLOR_PRIVACY_CAMERA = 0xFF30D158.toInt()
    const val COLOR_PRIVACY_MIC = 0xFFFF9F0A.toInt()

    // Кольцевой кэш акцента обложек (0 мс на повторных вызовах) + переиспользуемый HSV-буфер
    private const val ACCENT_CACHE_SIZE = 8
    private val accentCacheIds = IntArray(ACCENT_CACHE_SIZE)
    private val accentCacheDims = IntArray(ACCENT_CACHE_SIZE)
    private val accentCacheColors = IntArray(ACCENT_CACHE_SIZE)
    private var accentCacheCursor = 0
    private val accentLock = Any()
    private val accentHsv = FloatArray(3)

    /** Извлечение сочного акцентного цвета из обложки альбома (15×15 центрированная сетка + кэш по Bitmap). */
    fun extractAccentColor(bmp: Bitmap?): Int {
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return COLOR_RING_ACCENT
        val id = System.identityHashCode(bmp)
        val dimKey = (bmp.width shl 16) xor bmp.height
        synchronized(accentLock) {
            for (i in 0 until ACCENT_CACHE_SIZE) {
                if (accentCacheIds[i] == id && accentCacheDims[i] == dimKey) {
                    return accentCacheColors[i]
                }
            }
        }
        val computed = runCatching {
            val w = bmp.width
            val h = bmp.height
            val grid = 15 // Нечётная сетка гарантированно попадает ровно в центр (50%) обложки
            var bestColor = COLOR_RING_ACCENT
            var bestScore = -1f
            var fallbackColor = COLOR_RING_ACCENT
            var fallbackBright = -1f
            synchronized(accentLock) {
                for (gy in 0 until grid) {
                    val y = ((gy + 0.5f) * h / grid).toInt().coerceIn(0, h - 1)
                    for (gx in 0 until grid) {
                        val x = ((gx + 0.5f) * w / grid).toInt().coerceIn(0, w - 1)
                        val c = bmp.getPixel(x, y)
                        if (Color.alpha(c) > 180) {
                            Color.colorToHSV(c, accentHsv)
                            val sat = accentHsv[1]
                            val valB = accentHsv[2]
                            if (sat > 0.16f && valB > 0.18f) {
                                val score = sat * 0.85f + valB * 0.15f
                                if (score > bestScore) {
                                    bestScore = score
                                    bestColor = c
                                }
                            } else if (valB in 0.18f..0.90f && valB > fallbackBright) {
                                fallbackBright = valB
                                fallbackColor = c
                            }
                        }
                    }
                }
                val chosen = if (bestScore > 0f) bestColor else fallbackColor
                Color.colorToHSV(chosen, accentHsv)
                accentHsv[1] = if (bestScore > 0f) accentHsv[1].coerceIn(0.62f, 0.98f) else accentHsv[1].coerceIn(0.14f, 0.38f)
                accentHsv[2] = accentHsv[2].coerceIn(0.76f, 1.0f)
                Color.HSVToColor(accentHsv)
            }
        }.getOrDefault(COLOR_RING_ACCENT)

        synchronized(accentLock) {
            accentCacheIds[accentCacheCursor] = id
            accentCacheDims[accentCacheCursor] = dimKey
            accentCacheColors[accentCacheCursor] = computed
            accentCacheCursor = (accentCacheCursor + 1) % ACCENT_CACHE_SIZE
        }
        return computed
    }

    fun darkTintFromAccent(accent: Int): Int {
        val r = (Color.red(accent) * 0.32f).toInt().coerceIn(10, 88)
        val g = (Color.green(accent) * 0.32f).toInt().coerceIn(10, 88)
        val b = (Color.blue(accent) * 0.32f).toInt().coerceIn(12, 92)
        return Color.rgb(r, g, b)
    }
}

data class FluidConfig(
    val enabled: Boolean = true,
    val hideHeadsUp: Boolean = true,
    val hideStatusBarIcons: Boolean = true, // Скрывать все значки статус-бара и шторки пока открыт остров
    val liquidGlass: Boolean = true,        // ColorOS 17 Liquid Acrylic (стекло, блики, желе-физика и контурное свечение)
    val tapticHaptics: Boolean = true,      // Apple Taptic Engine через VibrationEffect.Composition
    val showPrivacyDots: Boolean = true,    // iOS-индикаторы камеры (зелёный) и микрофона (оранжевый)
    val showOnLockscreen: Boolean = true,   // Отображение Dynamic Island на экране блокировки
    val showMusicFireworks: Boolean = true, // Длинные ч/б кометы X под музыку (batch GPU)
    val alwaysShowOnAudio: Boolean = true,  // Показывать остров при любом звуке (даже не сворачивая YouTube)
    val showLiveUpdates: Boolean = true,    // Android 17 Live Updates (ProgressStyle/MetricStyle) + точка доступа
    val showCalls: Boolean = true,
    val showTimers: Boolean = true,
    val showRecording: Boolean = true,
    val showLiveExtras: Boolean = true, // Навигация и загрузки
    val showMedia: Boolean = true,
    val showNotif: Boolean = true,
    val showCharging: Boolean = true,
    val showRinger: Boolean = true,
    val showBluetooth: Boolean = true,
    val showTorch: Boolean = true,
    val centerYPx: Int = 52,   // Точный центр выреза камеры tapas (51.75px)
    val pillHeightPx: Int = 74 // Компактная высота капсулы ColorOS 17
) {
    companion object {
        const val KEY_ENABLED = "cos16_island_enabled"
        const val KEY_HIDE_HEADSUP = "cos16_island_hide_headsup"
        const val KEY_HIDE_SB_ICONS = "cos16_island_hide_sb_icons"
        const val KEY_LIQUID_GLASS = "cos17_island_liquid_glass"
        const val KEY_TAPTIC = "ios_island_taptic"
        const val KEY_PRIVACY_DOTS = "ios_island_privacy_dots"
        const val KEY_LOCKSCREEN = "ios_island_lockscreen"
        const val KEY_MUSIC_FIREWORKS = "cos16_island_fireworks"
        const val KEY_ALWAYS_AUDIO = "cos16_island_always_audio"
        const val KEY_LIVE_UPDATES = "cos17_island_live_updates"
        const val KEY_CALLS = "cos16_island_calls"
        const val KEY_TIMERS = "cos16_island_timers"
        const val KEY_RECORDING = "cos16_island_recording"
        const val KEY_LIVE_EXTRAS = "cos16_island_live_extras"
        const val KEY_MEDIA = "cos16_island_media"
        const val KEY_NOTIF = "cos16_island_notif"
        const val KEY_CHARGING = "cos16_island_charging"
        const val KEY_RINGER = "cos16_island_ringer"
        const val KEY_BLUETOOTH = "cos16_island_bluetooth"
        const val KEY_TORCH = "cos16_island_torch"
        const val KEY_CENTER_Y = "cos16_island_center_y"
        const val KEY_PILL_H = "cos16_island_pill_h"

        @Volatile var current = FluidConfig()

        fun reload(ctx: Context): FluidConfig {
            val cr = ctx.contentResolver
            val cfg = FluidConfig(
                enabled = Settings.Global.getInt(cr, KEY_ENABLED, 1) == 1,
                hideHeadsUp = Settings.Global.getInt(cr, KEY_HIDE_HEADSUP, 1) == 1,
                hideStatusBarIcons = Settings.Global.getInt(cr, KEY_HIDE_SB_ICONS, 1) == 1,
                liquidGlass = Settings.Global.getInt(cr, KEY_LIQUID_GLASS, 1) == 1,
                tapticHaptics = Settings.Global.getInt(cr, KEY_TAPTIC, 1) == 1,
                showPrivacyDots = Settings.Global.getInt(cr, KEY_PRIVACY_DOTS, 1) == 1,
                showOnLockscreen = Settings.Global.getInt(cr, KEY_LOCKSCREEN, 1) == 1,
                showMusicFireworks = Settings.Global.getInt(cr, KEY_MUSIC_FIREWORKS, 1) == 1,
                alwaysShowOnAudio = Settings.Global.getInt(cr, KEY_ALWAYS_AUDIO, 1) == 1,
                showLiveUpdates = Settings.Global.getInt(cr, KEY_LIVE_UPDATES, 1) == 1,
                showCalls = Settings.Global.getInt(cr, KEY_CALLS, 1) == 1,
                showTimers = Settings.Global.getInt(cr, KEY_TIMERS, 1) == 1,
                showRecording = Settings.Global.getInt(cr, KEY_RECORDING, 1) == 1,
                showLiveExtras = Settings.Global.getInt(cr, KEY_LIVE_EXTRAS, 1) == 1,
                showMedia = Settings.Global.getInt(cr, KEY_MEDIA, 1) == 1,
                showNotif = Settings.Global.getInt(cr, KEY_NOTIF, 1) == 1,
                showCharging = Settings.Global.getInt(cr, KEY_CHARGING, 1) == 1,
                showRinger = Settings.Global.getInt(cr, KEY_RINGER, 1) == 1,
                showBluetooth = Settings.Global.getInt(cr, KEY_BLUETOOTH, 1) == 1,
                showTorch = Settings.Global.getInt(cr, KEY_TORCH, 1) == 1,
                centerYPx = Settings.Global.getInt(cr, KEY_CENTER_Y, 52).coerceIn(28, 100),
                pillHeightPx = Settings.Global.getInt(cr, KEY_PILL_H, 74).coerceIn(60, 96),
            )
            current = cfg
            return cfg
        }
    }
}
