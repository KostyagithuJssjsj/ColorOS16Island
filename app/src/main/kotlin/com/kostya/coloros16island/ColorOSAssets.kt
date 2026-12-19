package com.kostya.coloros16island

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

object ColorOSAssets {
    private const val TAG = "FluidCloud16"
    const val MODULE_PKG = "com.kostya.coloros16island"
    const val ACTION_TEST = "com.kostya.coloros16island.TEST_EVENT"
    const val ACTION_RELOAD = "com.kostya.coloros16island.RELOAD_CONFIG"

    // Официальная палитра ColorOS 16 Fluid Cloud (извлечена из MediaControl.upk, Flashlight.upk, SystemUI)
    const val COLOR_BG_AMOLED = 0xFF000000.toInt()
    const val COLOR_TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    const val COLOR_TEXT_SECONDARY = 0x8AFFFFFF.toInt() // ColorOS 16 #8affffff (MediaControl.upk)
    const val COLOR_SLIDER_TRACK = 0x26FFFFFF           // ColorOS 16 #26ffffff (MediaControl.upk)
    const val COLOR_GLASS_RIM = 0x24FFFFFF              // Тонкий 1px контур ColorOS 16 Fluid Cloud
    const val COLOR_IOS_BUTTON_DARK = 0xFF262629.toInt() // ColorOS 16 dark capsule button
    const val COLOR_SUPERVOOC = 0xFF00D26A.toInt()      // ColorOS 16 SuperVOOC emerald green
    const val COLOR_RING_ACCENT = 0xFF0066FF.toInt()    // ColorOS 16 accent blue (dnd_on.svg)
    const val COLOR_CALL_GREEN = 0xFF00D26A.toInt()     // ColorOS 16 call green
    const val COLOR_CALL_RED = 0xFFFF3B30.toInt()       // Call red
    const val COLOR_TIMER_ORANGE = 0xFFFF9F0A.toInt()   // Timer orange
    const val COLOR_STOPWATCH_CYAN = 0xFF38C6FF.toInt() // Stopwatch cyan
    const val COLOR_RECORD_RED = 0xFFFF3B30.toInt()     // Recording red
    const val COLOR_NAVI_BLUE = 0xFF0066FF.toInt()      // ColorOS 16 navigation blue
    const val COLOR_TORCH_AMBER = 0xFFE7D38C.toInt()    // ColorOS 16 #E7D38C (Flashlight.upk)
    const val COLOR_BT_BLUE = 0xFF0A84FF.toInt()        // Bluetooth blue
    const val COLOR_LIVE_MINT = 0xFF00D26A.toInt()      // ColorOS 16 Fluid Cloud mint
    const val COLOR_HOTSPOT_TEAL = 0xFF00D26A.toInt()   // ColorOS 16 Hotspot green

    // Официальные ассеты ColorOS 16 Fluid Cloud (из ColorOS16_SystemUI.apk)
    const val COS16_FONT_CHARGE = "coloros16/fonts/OPPOSans4.0Charge.ttf"
    const val COS16_LOTTIE_VOICEPRINT = "coloros16/lottie/voiceprintDark.json"
    const val COS16_LOTTIE_PLAY_TRANS = "coloros16/lottie/playTransitionDark.json"
    const val COS16_LOTTIE_PAUSE_TRANS = "coloros16/lottie/pauseTransitionDark.json"
    const val COS16_LOTTIE_NEXT = "coloros16/lottie/next_anim.json"
    const val COS16_LOTTIE_PREV = "coloros16/lottie/previous_anim.json"
    const val COS16_LOTTIE_RING = "coloros16/lottie/op_ring.json"
    const val COS16_LOTTIE_SILENCE = "coloros16/lottie/op_silence.json"
    const val COS16_LOTTIE_VIBRATE = "coloros16/lottie/op_vibrate.json"
    const val COS16_LOTTIE_FLASHLIGHT = "coloros16/lottie/qs_flashlight_lottie.json"
    const val COS16_LOTTIE_HOTSPOT = "coloros16/lottie/qs_hotspot_lottie.json"
    const val COS16_ICON_FLASHLIGHT_OPEN = "coloros16/icons/flashlight_open.png"

    @Volatile var sansRegular: Typeface = Typeface.SANS_SERIF
    @Volatile var sansMedium: Typeface = Typeface.create(Typeface.SANS_SERIF, 500, false)
    @Volatile var sansBold: Typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
    @Volatile var chargeFont: Typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)

    // Реестр портированных Apple CoreAnimation (.ca/main.caml) пакетов из дампа iOS 24C69 (D73/D83)
    const val CA_DIR = "ios_ca"
    const val CA_AIRPLAY = "AirPlay-D73.ca"
    const val CA_AUDIO_RECORDING = "AudioRecording-D73.ca"
    const val CA_BATTERY = "Battery-D73.ca"
    const val CA_BATTERY_MINIMAL = "Battery-Minimal-D73.ca"
    const val CA_FACE_ID = "FaceID-Trailing.ca"
    const val CA_FLASHLIGHT_LEADING = "Flashlight-Leading-D83.ca"
    const val CA_FLASHLIGHT_EXPANDED = "Flashlight-Leading-Expanded-D83.ca"
    const val CA_IN_CALL = "InCall-D73.ca"
    const val CA_NAVIGATION = "Navigation-D73.ca"
    const val CA_RINGER_LEADING_D73 = "Ringer-Leading-D73.ca"
    const val CA_RINGER_LEADING_D83 = "Ringer-Leading-D83.ca"
    const val CA_RINGER_MINIMAL = "Ringer-Minimal-D73.ca"
    const val CA_TETHERING = "Tethering-D73.ca"
    const val CA_VIDEO_CALL = "VideoCall-D73.ca"
    const val CA_LPM = "lpm-asset-v1.ca"
    const val CA_LOCK = "lock-3x-d73.ca"

    private const val MODULE_LOAD_RETRY_MS = 10_000L

    private val camlCache = ConcurrentHashMap<String, AppleCamlEngine.CamlPackageDef>()
    private val missingCamlKeys = ConcurrentHashMap.newKeySet<String>()
    private val moduleLoadLock = Any()
    private val preloadExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "FluidAssetsPreload").apply { isDaemon = true }
    }
    @Volatile private var moduleAssetManager: android.content.res.AssetManager? = null
    @Volatile private var moduleContext: Context? = null
    @Volatile private var lastModuleLoadAttemptMs = 0L
    private val oneUiStateCache = ConcurrentHashMap<String, Drawable.ConstantState>()
    private val oneUiDrawableCache = ConcurrentHashMap<String, Drawable>()
    private val missingOneUiIcons = ConcurrentHashMap.newKeySet<String>()

    fun loadFromModule(sysuiContext: Context) {
        if (moduleContext != null && moduleAssetManager != null) return
        val assetsToPreload: android.content.res.AssetManager? = synchronized(moduleLoadLock) {
            if (moduleContext != null && moduleAssetManager != null) return@synchronized null
            val now = SystemClock.elapsedRealtime()
            if (lastModuleLoadAttemptMs != 0L && now - lastModuleLoadAttemptMs < MODULE_LOAD_RETRY_MS) {
                return@synchronized null
            }
            lastModuleLoadAttemptMs = now

            runCatching {
                val baseCtx = sysuiContext.applicationContext ?: sysuiContext
                val modCtx = if (baseCtx.packageName == MODULE_PKG) {
                    baseCtx
                } else {
                    baseCtx.createPackageContext(MODULE_PKG, Context.CONTEXT_IGNORE_SECURITY)
                }
                val assets = modCtx.assets
                missingCamlKeys.clear()
                missingOneUiIcons.clear()
                ColorOSLottieEngine.clearFailed()
                sansRegular = Typeface.create(Typeface.SANS_SERIF, 400, false)
                sansMedium = Typeface.create(Typeface.SANS_SERIF, 500, false)
                sansBold = Typeface.create(Typeface.SANS_SERIF, 600, false)
                chargeFont = runCatching {
                    Typeface.createFromAsset(assets, COS16_FONT_CHARGE)
                }.getOrElse {
                    Typeface.create(Typeface.SANS_SERIF, 600, false)
                }
                // Публикуем moduleContext/moduleAssetManager только ПОСЛЕ загрузки шрифтов
                moduleAssetManager = assets
                moduleContext = modCtx
                assets
            }.onFailure { err ->
                Log.w(TAG, "ColorOSAssets.loadFromModule failed: ${err.message}")
            }.getOrNull()
        }
        if (assetsToPreload != null) {
            preloadExecutor.execute {
                runCatching { preloadColorOsLotties(assetsToPreload) }
                runCatching { preloadCamlPackages(assetsToPreload) }
            }
        }
    }

    private fun preloadColorOsLotties(assets: android.content.res.AssetManager) {
        val paths = arrayOf(
            COS16_LOTTIE_VOICEPRINT,
            COS16_LOTTIE_PLAY_TRANS,
            COS16_LOTTIE_PAUSE_TRANS,
            COS16_LOTTIE_NEXT,
            COS16_LOTTIE_PREV,
            COS16_LOTTIE_RING,
            COS16_LOTTIE_SILENCE,
            COS16_LOTTIE_VIBRATE,
            COS16_LOTTIE_FLASHLIGHT,
            COS16_LOTTIE_HOTSPOT
        )
        for (path in paths) {
            ColorOSLottieEngine.preload(assets, path)
        }
    }

    /** Создаёт живой плеер официальной Lottie-анимации ColorOS 16 Fluid Cloud. */
    fun createColorOsLottie(
        assetPath: String,
        loop: Boolean = false,
        fallbackContext: Context? = null
    ): ColorOSLottieEngine.LottiePlayer? {
        if (moduleAssetManager == null && fallbackContext != null) {
            loadFromModule(fallbackContext)
        }
        val am = moduleAssetManager ?: return null
        return ColorOSLottieEngine.createPlayer(am, assetPath, loop)
    }

    private fun preloadCamlPackages(assets: android.content.res.AssetManager) {
        val pkgs = arrayOf(
            CA_BATTERY, CA_BATTERY_MINIMAL, CA_RINGER_LEADING_D83,
            CA_RINGER_MINIMAL, CA_FLASHLIGHT_LEADING, CA_FLASHLIGHT_EXPANDED,
            CA_IN_CALL, CA_VIDEO_CALL, CA_AUDIO_RECORDING, CA_NAVIGATION,
            CA_TETHERING, CA_AIRPLAY, CA_FACE_ID, CA_LOCK, CA_LPM
        )
        for (name in pkgs) {
            if (!camlCache.containsKey(name) && !missingCamlKeys.contains(name)) {
                val loaded = AppleCamlEngine.loadPackage(assets, CA_DIR, name)
                if (loaded != null) {
                    val prev = camlCache.putIfAbsent(name, loaded)
                    if (prev != null) {
                        for (bmp in loaded.bitmaps.values) {
                            runCatching { if (!bmp.isRecycled) bmp.recycle() }
                        }
                    }
                } else {
                    missingCamlKeys.add(name)
                }
            }
        }
    }

    /** Возвращает новый живой экземпляр Apple CoreAnimation пакета или null если недоступен. */
    fun createCamlInstance(packageName: String, fallbackContext: Context? = null): AppleCamlEngine.CamlInstance? {
        return createCamlInstanceFromDir(CA_DIR, packageName, packageName, fallbackContext)
    }

    private fun createCamlInstanceFromDir(
        baseDir: String,
        packageName: String,
        cacheKey: String,
        fallbackContext: Context?
    ): AppleCamlEngine.CamlInstance? {
        var def = camlCache[cacheKey]
        if (def == null) {
            if (missingCamlKeys.contains(cacheKey)) return null
            if (moduleAssetManager == null && fallbackContext != null) {
                loadFromModule(fallbackContext)
            }
            val am = moduleAssetManager
            if (am != null) {
                val loaded = AppleCamlEngine.loadPackage(am, baseDir, packageName)
                if (loaded != null) {
                    val prev = camlCache.putIfAbsent(cacheKey, loaded)
                    if (prev != null) {
                        for (bmp in loaded.bitmaps.values) {
                            runCatching { if (!bmp.isRecycled) bmp.recycle() }
                        }
                        def = prev
                    } else {
                        def = loaded
                    }
                } else {
                    missingCamlKeys.add(cacheKey)
                }
            }
        }
        return def?.let { AppleCamlEngine.CamlInstance(it) }
    }

    // Палитра X (Twitter) монохром для опциональных комет (выключено по умолчанию для 1:1 iOS)
    const val COLOR_X_BLACK = 0xFF000000.toInt()
    const val COLOR_X_WHITE = 0xFFFFFFFF.toInt()
    const val COLOR_X_SILVER = 0xFFE7E9EA.toInt()
    const val COLOR_X_GRAY = 0xFF71767B.toInt()

    // iOS Dynamic Island индикаторы приватности (Камера = зелёный, Микрофон = оранжевый)
    const val COLOR_PRIVACY_CAMERA = 0xFF30D158.toInt()
    const val COLOR_PRIVACY_MIC = 0xFFFF9F0A.toInt()

    // Кольцевой кэш акцента обложек (0 мс на повторных вызовах)
    private const val ACCENT_CACHE_SIZE = 8
    private val accentCacheIds = IntArray(ACCENT_CACHE_SIZE)
    private val accentCacheDims = IntArray(ACCENT_CACHE_SIZE)
    private val accentCacheGens = IntArray(ACCENT_CACHE_SIZE)
    private val accentCacheColors = IntArray(ACCENT_CACHE_SIZE)
    private var accentCacheCursor = 0
    private val accentLock = Any()

    /** Извлечение сочного акцентного цвета из обложки альбома для iOS-эквалайзера (15×15 сетка, lock-free sampling). */
    fun extractAccentColor(bmp: Bitmap?): Int {
        if (bmp == null || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return COLOR_TEXT_PRIMARY
        val id = System.identityHashCode(bmp)
        val dimKey = (bmp.width shl 16) xor bmp.height
        val genId = runCatching { bmp.generationId }.getOrDefault(0)
        synchronized(accentLock) {
            for (i in 0 until ACCENT_CACHE_SIZE) {
                if (accentCacheIds[i] == id && accentCacheDims[i] == dimKey && accentCacheGens[i] == genId) {
                    return accentCacheColors[i]
                }
            }
        }
        val computed: Int? = runCatching {
            val isHw = bmp.config == Bitmap.Config.HARDWARE
            val sampleBmp = if (isHw) {
                bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return@runCatching null
            } else {
                bmp
            }
            try {
                val w = sampleBmp.width
                val h = sampleBmp.height
                val grid = 15
                val hsv = FloatArray(3)
                var bestColor = COLOR_TEXT_PRIMARY
                var bestScore = -1f
                var fallbackColor = COLOR_TEXT_PRIMARY
                var fallbackBright = -1f
                for (gy in 0 until grid) {
                    val y = ((gy + 0.5f) * h / grid).toInt().coerceIn(0, h - 1)
                    for (gx in 0 until grid) {
                        val x = ((gx + 0.5f) * w / grid).toInt().coerceIn(0, w - 1)
                        val c = sampleBmp.getPixel(x, y)
                        if (Color.alpha(c) > 180) {
                            Color.colorToHSV(c, hsv)
                            val sat = hsv[1]
                            val valB = hsv[2]
                            if (sat > 0.16f && valB > 0.20f) {
                                val score = sat * 0.80f + valB * 0.20f
                                if (score > bestScore) {
                                    bestScore = score
                                    bestColor = c
                                }
                            } else if (valB in 0.22f..0.95f && valB > fallbackBright) {
                                fallbackBright = valB
                                fallbackColor = c
                            }
                        }
                    }
                }
                val chosen = if (bestScore > 0f) bestColor else fallbackColor
                Color.colorToHSV(chosen, hsv)
                hsv[1] = if (bestScore > 0f) hsv[1].coerceIn(0.45f, 0.92f) else hsv[1].coerceAtMost(0.25f)
                hsv[2] = hsv[2].coerceIn(0.84f, 1.0f)
                Color.HSVToColor(hsv)
            } finally {
                if (sampleBmp !== bmp) sampleBmp.recycle()
            }
        }.getOrNull()

        if (computed == null) return COLOR_TEXT_PRIMARY

        synchronized(accentLock) {
            accentCacheIds[accentCacheCursor] = id
            accentCacheDims[accentCacheCursor] = dimKey
            accentCacheGens[accentCacheCursor] = genId
            accentCacheColors[accentCacheCursor] = computed
            accentCacheCursor = (accentCacheCursor + 1) % ACCENT_CACHE_SIZE
        }
        return computed
    }

    fun darkTintFromAccent(accent: Int): Int {
        val r = (Color.red(accent) * 0.28f).toInt().coerceIn(10, 72)
        val g = (Color.green(accent) * 0.28f).toInt().coerceIn(10, 72)
        val b = (Color.blue(accent) * 0.28f).toInt().coerceIn(12, 76)
        return Color.rgb(r, g, b)
    }

    /**
     * Загружает оригинальный векторный Drawable из Samsung One UI 8 SystemUI (API 36),
     * упакованный в res/drawable/oneui8_ic_*.xml нашего модуля.
     * [slotKey] изолирует mutable VectorDrawable по слоту отрисовки (без перерастеризации при разных tint/bounds).
     */
    fun getOneUi8Icon(resName: String, fallbackContext: Context, slotKey: String = resName): Drawable? {
        val cacheKey = "$resName|$slotKey"
        oneUiDrawableCache[cacheKey]?.let { return it }
        if (missingOneUiIcons.contains(resName)) return null
        val ctx = moduleContext ?: run {
            loadFromModule(fallbackContext)
            moduleContext
        } ?: return null

        val cachedState = oneUiStateCache[resName]
        if (cachedState != null) {
            return runCatching {
                val created = cachedState.newDrawable(ctx.resources, ctx.theme).mutate()
                oneUiDrawableCache.putIfAbsent(cacheKey, created) ?: created
            }.getOrNull()
        }

        return runCatching {
            val res = ctx.resources
            val id = res.getIdentifier(resName, "drawable", MODULE_PKG)
            if (id == 0) {
                missingOneUiIcons.add(resName)
                return null
            }
            val raw = res.getDrawable(id, ctx.theme) ?: return null
            // Сохраняем чистый constantState ДО mutate(), чтобы tint/alpha слота не утекали в другие слоты
            val state = raw.constantState
            val created = if (state != null) {
                oneUiStateCache.putIfAbsent(resName, state)
                state.newDrawable(res, ctx.theme).mutate()
            } else {
                raw.mutate()
            }
            oneUiDrawableCache.putIfAbsent(cacheKey, created) ?: created
        }.getOrNull()
    }
}

data class FluidConfig(
    val enabled: Boolean = true,
    val hideHeadsUp: Boolean = true,
    val hideStatusBarIcons: Boolean = true, // Скрывать значки статус-бара пока открыт Dynamic Island
    val alwaysShowIdlePill: Boolean = true, // Постоянная чёрная капсула Dynamic Island в покое (как на iPhone)
    val iosLongPressExpand: Boolean = true, // Жесты iPhone: удержание — раскрыть, короткий тап — открыть приложение
    val liquidGlass: Boolean = false,       // Всегда выключено: 100% чистый OLED #000000 как на iPhone
    val tapticHaptics: Boolean = true,      // Apple Taptic Engine через VibrationEffect.Composition
    val showPrivacyDots: Boolean = true,    // iOS-индикаторы камеры (зелёный) и микрофона (оранжевый)
    val showOnLockscreen: Boolean = true,   // Отображение Dynamic Island на экране блокировки
    val showUnlockAnim: Boolean = true,     // Apple lock@3x-d73 + FaceID-Trailing анимация при разблокировке
    val showLowBattery: Boolean = true,     // Apple lpm-asset-v1 уведомление о низком заряде (<=20%)
    val autoCutoutAlign: Boolean = true,    // Авто-калибровка выреза камеры Redmi Note 12 4G (tapas)
    val showMusicFireworks: Boolean = false,// Всегда выключено: без ColorOS/X-комет
    val alwaysShowOnAudio: Boolean = true,  // Показывать остров при воспроизведении аудио
    val showLiveUpdates: Boolean = true,    // Live Activities + точка доступа
    val showCalls: Boolean = true,
    val showTimers: Boolean = true,
    val showRecording: Boolean = true,
    val showLiveExtras: Boolean = true,     // Навигация и загрузки
    val showMedia: Boolean = true,
    val showNotif: Boolean = true,
    val showCharging: Boolean = true,
    val showRinger: Boolean = true,
    val showBluetooth: Boolean = true,
    val showTorch: Boolean = true,
    val showControlCenter: Boolean = true,  // Панель One UI 8 по свайпу справа сверху
    val centerYPx: Int = TapasDeviceProfile.TAPAS_DEFAULT_CENTER_Y_PX,
    val pillHeightPx: Int = TapasDeviceProfile.TAPAS_DEFAULT_PILL_HEIGHT_PX
) {
    companion object {
        const val KEY_ENABLED = "cos16_island_enabled"
        const val KEY_HIDE_HEADSUP = "cos16_island_hide_headsup"
        const val KEY_HIDE_SB_ICONS = "cos16_island_hide_sb_icons"
        const val KEY_IDLE_PILL = "ios_island_idle_pill"
        const val KEY_IOS_LONG_PRESS = "ios_island_long_press"
        const val KEY_LIQUID_GLASS = "ios_island_acrylic_tint"
        const val KEY_TAPTIC = "ios_island_taptic"
        const val KEY_PRIVACY_DOTS = "ios_island_privacy_dots"
        const val KEY_LOCKSCREEN = "ios_island_lockscreen"
        const val KEY_UNLOCK_ANIM = "ios_island_unlock_anim"
        const val KEY_LOW_BATTERY = "ios_island_low_battery"
        const val KEY_AUTO_CUTOUT = "ios_island_auto_cutout"
        const val KEY_MUSIC_FIREWORKS = "ios_island_comets_fx"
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
        const val KEY_CONTROL_CENTER = "ios_control_center_enabled"
        const val KEY_CENTER_Y = "cos16_island_center_y"
        const val KEY_PILL_H = "ios_island_pill_h_tapas"

        @Volatile var current = FluidConfig()

        fun reload(ctx: Context): FluidConfig {
            val cr = ctx.contentResolver
            val cfg = runCatching {
                FluidConfig(
                    enabled = Settings.Global.getInt(cr, KEY_ENABLED, 1) == 1,
                    hideHeadsUp = Settings.Global.getInt(cr, KEY_HIDE_HEADSUP, 1) == 1,
                    hideStatusBarIcons = Settings.Global.getInt(cr, KEY_HIDE_SB_ICONS, 1) == 1,
                    alwaysShowIdlePill = Settings.Global.getInt(cr, KEY_IDLE_PILL, 1) == 1,
                    iosLongPressExpand = Settings.Global.getInt(cr, KEY_IOS_LONG_PRESS, 1) == 1,
                    liquidGlass = false,
                    tapticHaptics = Settings.Global.getInt(cr, KEY_TAPTIC, 1) == 1,
                    showPrivacyDots = Settings.Global.getInt(cr, KEY_PRIVACY_DOTS, 1) == 1,
                    showOnLockscreen = Settings.Global.getInt(cr, KEY_LOCKSCREEN, 1) == 1,
                    showUnlockAnim = Settings.Global.getInt(cr, KEY_UNLOCK_ANIM, 1) == 1,
                    showLowBattery = Settings.Global.getInt(cr, KEY_LOW_BATTERY, 1) == 1,
                    autoCutoutAlign = Settings.Global.getInt(cr, KEY_AUTO_CUTOUT, 1) == 1,
                    showMusicFireworks = false,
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
                    showControlCenter = Settings.Global.getInt(cr, KEY_CONTROL_CENTER, 1) == 1,
                    centerYPx = Settings.Global.getInt(cr, KEY_CENTER_Y, TapasDeviceProfile.TAPAS_DEFAULT_CENTER_Y_PX).coerceIn(24, 120),
                    pillHeightPx = Settings.Global.getInt(cr, KEY_PILL_H, TapasDeviceProfile.TAPAS_DEFAULT_PILL_HEIGHT_PX).coerceIn(56, 116),
                )
            }.getOrDefault(FluidConfig())
            current = cfg
            return cfg
        }
    }
}
