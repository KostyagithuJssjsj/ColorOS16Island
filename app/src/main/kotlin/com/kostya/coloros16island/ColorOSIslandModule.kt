package com.kostya.coloros16island

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Application
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecordingConfiguration
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.telephony.TelephonyManager
import android.util.Log
import android.view.KeyEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.kostya.coloros16island.island.IslandHostContainer
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class ColorOSIslandModule : XposedModule() {

    companion object {
        private const val TAG = "FluidCloud16"
        private const val SYSTEMUI_PKG = "com.android.systemui"
        private const val HEADSUP_TTL_MS = 15_000L
        private const val MAX_MEDIA_ART_CACHE = 8
        private const val ACTION_INTERNAL_RINGER = "android.media.INTERNAL_RINGER_MODE_CHANGED_ACTION"
        private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val EXTRA_WIFI_AP_STATE = "wifi_state"
        private const val WIFI_AP_STATE_ENABLED = 13
        private const val CATEGORY_STOPWATCH_STR = "stopwatch"
        private const val EXTRA_CALL_PERSON_STR = "android.callPerson"
        private const val EXTRA_REQUEST_PROMOTED_STR = "android.requestPromotedOngoing"
        private const val EXTRA_SHORT_CRITICAL_STR = "android.shortCriticalText"
        private const val KEY_TORCH = "torch_active"
        private const val KEY_HOTSPOT = "hotspot_active"
        private const val KEY_CALL_FALLBACK = "call_telephony_fallback"
        private const val KEY_UNLOCK = "ios_unlock_anim"
        private val TIME_PATTERN = Regex("\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b")
        // Жёсткая гарантия единственного экземпляра острова на весь процесс com.android.systemui
        private val globalBooted = AtomicBoolean(false)
    }

    private val main = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private var sysCtx: Context? = null
    private var windowMgr: FluidWindowManager? = null
    private var controlCenterMgr: ControlCenterWindowManager? = null
    private var islandHostContainer: IslandHostContainer? = null
    private var islandHostRootRef: WeakReference<ViewGroup>? = null
    private var islandHostIsPrimaryShade: Boolean = false
    @Volatile private var systemUiMediaKey: String? = null
    @Volatile private var systemUiCallKey: String? = null
    @Volatile private var systemUiPrivacyActive: Boolean = false
    @Volatile private var flashlightControllerRef: WeakReference<Any>? = null
    @Volatile private var activityStarter: Any? = null

    private val takenNotifKeys = LinkedHashMap<String, Long>(256, 0.75f, true)
    private val recentNotifs = HashMap<String, Long>()
    private val notifMediaArtByPkg = LinkedHashMap<String, Bitmap>(16, 0.75f, true)
    private val appLabelCache = LinkedHashMap<String, String>(40, 0.75f, true)
    private val appIconBitmapCache = LinkedHashMap<String, Bitmap>(24, 0.75f, true)
    private val activeCallNotifKeys = HashSet<String>()
    private val activeRecordingKeysByPkg = HashMap<String, MutableSet<String>>()
    private val liveStartTimeByKey = HashMap<String, Long>()
    private val chargingRefreshTasks = ArrayList<Runnable>()

    private var activeMediaController: MediaController? = null
    private val watchedControllers = HashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()
    private var currentMediaEvent: FluidEvent? = null
    private var isAudioFallbackMedia = false
    private var audioFallbackClearTask: Runnable? = null
    private var mediaTicker: Runnable? = null
    private var lastArtUri: String? = null
    private var cachedUriArt: Bitmap? = null
    private var spectrumEngine: AudioSpectrumEngine? = null
    private var screenOn = true

    private var lastRingerMode = -1
    private var demoRingerSilent = false
    private var lastBatteryPlugged = -1
    private var lastLowBatteryAlertPct = 100
    private var lastBtToastMs = 0L
    private var lastBtAddr: String? = null
    private var torchCameraId: String? = null
    private var torchEnabledNow = false
    private val activeCameraIds = HashSet<String>()
    private var privacyMicActive = false
    private var demoPrivacyClearTask: Runnable? = null
    private var telephonyFallbackTask: Runnable? = null
    private var keyguardShowingNow = false
    private var unlockCompletedThisWake = false
    private var demoUnlockTask: Runnable? = null

    // Плавное скрытие ВСЕХ значков статус-бара пока активен остров (0 перекрытий)
    private val primaryStatusBarViews = WeakHashMap<View, ViewTreeObserver.OnPreDrawListener?>()
    private val fallbackStatusBarViews = WeakHashMap<View, ViewTreeObserver.OnPreDrawListener?>()
    private val guardedCutoutSpacers = WeakHashMap<View, View.OnLayoutChangeListener>()
    private var sbTargetHidden = false
    private var currentSbAlpha = 1f
    private var sbAnimator: ValueAnimator? = null

    private fun isSubprocess(): Boolean {
        val proc = runCatching { Application.getProcessName() }.getOrNull()
        return !proc.isNullOrEmpty() && proc.contains(':')
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (param.packageName != SYSTEMUI_PKG || !param.isFirstPackage) return
        // Критично: отсекаем только дочерние подпроцессы com.android.systemui:screenshot, :recents, :aod и т.д.
        if (isSubprocess()) {
            Log.i(TAG, "Skipping SystemUI subprocess: ${runCatching { Application.getProcessName() }.getOrNull()}")
            return
        }
        Log.i(TAG, "ColorOS16Island v5.0 loaded in $SYSTEMUI_PKG (proc=${runCatching { Application.getProcessName() }.getOrNull()})")

        val loader = param.defaultClassLoader
        val app = runCatching {
            val at = Class.forName("android.app.ActivityThread")
            at.getDeclaredMethod("currentApplication").invoke(null) as? Application
        }.getOrNull()

        if (app != null) {
            safeBoot(app, loader)
            return
        }

        val appCls = runCatching { loader.loadClass(Application::class.java.name) }.getOrNull()
        if (appCls != null) {
            runCatching {
                val attach = appCls.getDeclaredMethod("attach", Context::class.java)
                attach.isAccessible = true
                hook(attach).intercept { chain ->
                    val res = chain.proceed()
                    (chain.thisObject as? Application)?.let { a ->
                        main.post { safeBoot(a, loader) }
                    }
                    res
                }
            }.onFailure { Log.e(TAG, "Application#attach hook failed", it) }

            runCatching {
                val onCreate = appCls.getDeclaredMethod("onCreate")
                onCreate.isAccessible = true
                hook(onCreate).intercept { chain ->
                    val res = chain.proceed()
                    (chain.thisObject as? Application)?.let { safeBoot(it, loader) }
                    res
                }
            }.onFailure { Log.e(TAG, "Application#onCreate hook failed", it) }
        }

        for (sysAppName in arrayOf(
            "com.android.systemui.SystemUIApplication",
            "com.google.android.systemui.GoogleSystemUIApplication"
        )) {
            runCatching {
                val sysAppCls = loader.loadClass(sysAppName)
                val onCreate = sysAppCls.getDeclaredMethod("onCreate")
                onCreate.isAccessible = true
                hook(onCreate).intercept { chain ->
                    val res = chain.proceed()
                    (chain.thisObject as? Application)?.let { safeBoot(it, loader) }
                    res
                }
            }
        }
    }

    private fun safeBoot(app: Application, loader: ClassLoader) {
        if (isSubprocess()) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { safeBoot(app, loader) }
            return
        }
        try {
            bootOnce(app, loader)
        } catch (t: Throwable) {
            // Если окно ещё не создано — разрешаем повторную попытку в onCreate;
            // если уже создано — блокируем дубликат навсегда.
            if (windowMgr == null) globalBooted.set(false)
            Log.e(TAG, "bootOnce crashed safely caught", t)
        }
    }

    private fun bootOnce(app: Application, loader: ClassLoader) {
        if (isSubprocess()) return
        if (!globalBooted.compareAndSet(false, true)) return
        sysCtx = app

        runCatching { ColorOSAssets.loadFromModule(app) }
        FluidConfig.reload(app)

        val mgr = FluidWindowManager(app)
        windowMgr = mgr

        val ccMgr = runCatching { ControlCenterWindowManager(app) }.getOrNull()
        controlCenterMgr = ccMgr

        mgr.onStartPendingIntentViaSystemUI = { pi ->
            startPendingIntentViaActivityStarter(pi)
        }
        mgr.onCustomAction = { actionId, ev ->
            handleCustomAction(app, actionId, ev)
        }
        mgr.onIslandVisibilityChanged = { visible ->
            setStatusBarIconsHidden(visible)
        }

        spectrumEngine = runCatching {
            AudioSpectrumEngine(app) { bands, energy, beat, spark ->
                mgr.view.updateAudioSpectrum(bands, energy, beat, spark)
            }
        }.getOrNull()

        val playPauseAction: () -> Unit = {
            val ctrl = activeMediaController
            val playing = currentMediaEvent?.isPlaying == true
            if (ctrl != null) {
                runCatching {
                    if (playing) ctrl.transportControls.pause() else ctrl.transportControls.play()
                }
            } else if (isAudioFallbackMedia) {
                dispatchGlobalMediaKey(app, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            } else {
                currentMediaEvent?.let { ev ->
                    val toggled = ev.copy(isPlaying = !ev.isPlaying)
                    currentMediaEvent = toggled
                    mgr.updateMedia(toggled)
                    ccMgr?.notifyMediaUpdated()
                    syncAudioSpectrumState()
                }
            }
        }
        val prevAction: () -> Unit = {
            val ctrl = activeMediaController
            if (ctrl != null) runCatching { ctrl.transportControls.skipToPrevious() }
            else dispatchGlobalMediaKey(app, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        }
        val nextAction: () -> Unit = {
            val ctrl = activeMediaController
            if (ctrl != null) runCatching { ctrl.transportControls.skipToNext() }
            else dispatchGlobalMediaKey(app, KeyEvent.KEYCODE_MEDIA_NEXT)
        }

        mgr.view.onMediaPlayPause = playPauseAction
        mgr.view.onMediaPrev = prevAction
        mgr.view.onMediaNext = nextAction
        mgr.view.onMediaSeek = { posMs ->
            runCatching { activeMediaController?.transportControls?.seekTo(posMs) }
            currentMediaEvent?.let { ev ->
                val updated = ev.copy(positionMs = posMs)
                currentMediaEvent = updated
                mgr.updateMedia(updated)
                ccMgr?.notifyMediaUpdated()
            }
        }

        if (ccMgr != null) {
            ccMgr.onMediaPlayPause = playPauseAction
            ccMgr.onMediaPrev = prevAction
            ccMgr.onMediaNext = nextAction
            ccMgr.onRequestMediaSnapshot = { currentMediaEvent }
            ccMgr.onPanelVisibilityChanged = { open -> mgr.setControlCenterOpen(open) }
            ccMgr.onOpenMediaApp = {
                currentMediaEvent?.let { ev ->
                    mgr.launchEventExternal(ev)
                }
            }
            ccMgr.attachEdgeHandle()
        }

        runCatching { installActivityStarterHook(loader) }
            .onFailure { Log.w(TAG, "installActivityStarterHook failed: ${it.message}") }
        runCatching { installStatusBarHiderHooks(loader) }
            .onFailure { Log.w(TAG, "installStatusBarHiderHooks failed: ${it.message}") }
        runCatching { installShadeExpansionHooks(loader) }
            .onFailure { Log.w(TAG, "installShadeExpansionHooks failed: ${it.message}") }
        mgr.scheduleFallbackAttach(2000L)
        runCatching { installSystemUiMediaDataManagerHook(loader) }
            .onFailure { Log.w(TAG, "installSystemUiMediaDataManagerHook failed: ${it.message}") }
        runCatching { installOngoingCallControllerHook(loader) }
            .onFailure { Log.w(TAG, "installOngoingCallControllerHook failed: ${it.message}") }
        runCatching { installPrivacyItemControllerHook(loader) }
            .onFailure { Log.w(TAG, "installPrivacyItemControllerHook failed: ${it.message}") }
        runCatching { installFlashlightControllerHook(loader) }
            .onFailure { Log.w(TAG, "installFlashlightControllerHook failed: ${it.message}") }
        runCatching { installKeyguardUnlockHooks(loader) }
            .onFailure { Log.w(TAG, "installKeyguardUnlockHooks failed: ${it.message}") }
        runCatching { installNotificationHooks(loader) }
            .onFailure { Log.e(TAG, "installNotificationHooks failed", it) }
        runCatching { installHeadsUpSuppressor(loader) }
            .onFailure { Log.e(TAG, "installHeadsUpSuppressor failed", it) }
        runCatching { installNativeMediaSessionWatcher(app) }
            .onFailure { Log.e(TAG, "installNativeMediaSessionWatcher failed", it) }
        runCatching { installAudioPlaybackWatcher(app) }
            .onFailure { Log.w(TAG, "installAudioPlaybackWatcher failed: ${it.message}") }
        runCatching { installFullscreenHook(loader) }
            .onFailure { Log.e(TAG, "installFullscreenHook failed", it) }
        runCatching { installTorchWatcher(app) }
            .onFailure { Log.w(TAG, "installTorchWatcher failed: ${it.message}") }
        runCatching { installPrivacyWatcher(app) }
            .onFailure { Log.w(TAG, "installPrivacyWatcher failed: ${it.message}") }
        runCatching { registerReceivers(app) }
            .onFailure { Log.e(TAG, "registerReceivers failed", it) }
        runCatching { syncKeyguardState(app) }
            .onFailure { Log.w(TAG, "syncKeyguardState failed: ${it.message}") }

        Log.i(TAG, "iOS 18 Island + Control Center booted OK (centerY=${FluidConfig.current.centerYPx}, pillH=${FluidConfig.current.pillHeightPx}, cc=${FluidConfig.current.showControlCenter})")
    }

    private fun dispatchGlobalMediaKey(ctx: Context, keyCode: Int) {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    private fun syncAudioSpectrumState() {
        val cfg = FluidConfig.current
        val hasCallOrRec = activeCallNotifKeys.isNotEmpty() ||
            activeRecordingKeysByPkg.values.any { it.isNotEmpty() }
        val cur = currentMediaEvent
        val want = screenOn &&
            cfg.enabled &&
            cfg.showMedia &&
            cur?.isPlaying == true &&
            !hasCallOrRec
        val isDemo = cur?.packageName == ColorOSAssets.MODULE_PKG
        spectrumEngine?.setActive(want, demoMode = isDemo)
    }

    private fun handleCustomAction(ctx: Context, actionId: String, ev: FluidEvent) {
        when (actionId) {
            "torch_off" -> {
                val toggledNative = runCatching {
                    val ctrl = flashlightControllerRef?.get() ?: return@runCatching false
                    val m = ctrl.javaClass.methods.firstOrNull {
                        it.name == "setFlashlight" && it.parameterTypes.size == 1 &&
                            (it.parameterTypes[0] == Boolean::class.javaPrimitiveType || it.parameterTypes[0] == Boolean::class.java)
                    } ?: return@runCatching false
                    m.isAccessible = true
                    m.invoke(ctrl, false)
                    true
                }.getOrDefault(false)
                if (!toggledNative) {
                    val camId = torchCameraId
                    val cm = ctx.getSystemService(CameraManager::class.java)
                    if (cm != null && camId != null) {
                        runCatching { cm.setTorchMode(camId, false) }
                            .onFailure { Log.w(TAG, "setTorchMode(false) failed: ${it.message}") }
                    }
                }
                windowMgr?.removeByKey(KEY_TORCH)
            }
            "demo_dismiss" -> {
                windowMgr?.removeByKey(ev.key)
            }
            "demo_toggle_pause" -> {
                val now = System.currentTimeMillis()
                val nextPaused = !ev.isPaused
                val nextBase = if (nextPaused) {
                    ev.chronometerBaseEpochMs
                } else {
                    if (ev.chronometerCountDown) now + 185_000L else now - 42_000L
                }
                windowMgr?.upsertLive(
                    ev.copy(
                        isPaused = nextPaused,
                        chronometerEnabled = !nextPaused,
                        chronometerBaseEpochMs = nextBase,
                        badge = if (nextPaused) "Пауза" else ""
                    )
                )
            }
        }
    }

    // ── 0. Мост к системному ActivityStarterImpl (запуск поверх локскрина) ───
    private fun installActivityStarterHook(loader: ClassLoader) {
        val cls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.phone.ActivityStarterImpl")
        }.getOrNull() ?: return

        var hooked = 0
        for (ctor in cls.declaredConstructors) {
            runCatching {
                ctor.isAccessible = true
                hook(ctor).intercept { chain ->
                    val res = chain.proceed()
                    chain.thisObject?.let { activityStarter = it }
                    res
                }
                hooked++
            }
        }
        Log.i(TAG, "ActivityStarterImpl hooks attached: $hooked")
    }

    private fun startPendingIntentViaActivityStarter(pi: PendingIntent): Boolean {
        val starter = activityStarter ?: return false
        return runCatching {
            val m = starter.javaClass.getMethod(
                "startPendingIntentDismissingKeyguard",
                PendingIntent::class.java
            )
            m.invoke(starter, pi)
            Log.i(TAG, "Launched PendingIntent via SystemUI ActivityStarter")
            true
        }.onFailure {
            Log.w(TAG, "ActivityStarter launch failed, falling back to BAL send: ${it.message}")
        }.getOrDefault(false)
    }

    // ── 1. Уведомления + Живые активности (Звонки, Таймеры, Секундомер, Запись, Навигация, Загрузки) ──
    private fun installNotificationHooks(loader: ClassLoader) {
        val primaryCls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.notification.collection.NotifCollection")
        }.getOrNull()
        val fallbackCls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.notification.collection.NotifCollection\$1")
        }.getOrNull()

        var postCount = 0
        var remCount = 0

        fun hookTarget(c: Class<*>) {
            for (m in c.declaredMethods) {
                if (!m.parameterTypes.any { it == StatusBarNotification::class.java }) continue
                when (m.name) {
                    "onNotificationPosted" -> {
                        runCatching {
                            m.isAccessible = true
                            hook(m).intercept { chain ->
                                val sbn = chain.args.firstOrNull { it is StatusBarNotification } as? StatusBarNotification
                                if (sbn != null) {
                                    runCatching {
                                        if (shouldMarkTakenSync(sbn)) {
                                            sbn.key?.let { markNotifTaken(it) }
                                        }
                                    }
                                }
                                val res = chain.proceed()
                                if (sbn != null) main.post {
                                    runCatching { handleNotificationPosted(sbn) }
                                        .onFailure { Log.w(TAG, "handleNotificationPosted caught: ${it.message}") }
                                }
                                res
                            }
                            postCount++
                        }
                    }
                    "onNotificationRemoved" -> {
                        runCatching {
                            m.isAccessible = true
                            hook(m).intercept { chain ->
                                val res = chain.proceed()
                                val sbn = chain.args.firstOrNull { it is StatusBarNotification } as? StatusBarNotification
                                if (sbn != null) main.post {
                                    runCatching { handleNotificationRemoved(sbn) }
                                        .onFailure { Log.w(TAG, "handleNotificationRemoved caught: ${it.message}") }
                                }
                                res
                            }
                            remCount++
                        }
                    }
                }
            }
        }

        if (primaryCls != null) hookTarget(primaryCls)
        if (postCount == 0 && fallbackCls != null) hookTarget(fallbackCls)
        Log.i(TAG, "Notif hooks attached: post=$postCount, remove=$remCount")
    }

    private fun shouldMarkTakenSync(sbn: StatusBarNotification): Boolean {
        val cfg = FluidConfig.current
        if (!cfg.enabled) return false
        val n = sbn.notification ?: return false
        if (isCallNotification(sbn, n)) {
            return cfg.showCalls && extractActions(n).isNotEmpty()
        }
        if (isFinishedRecordingNotification(sbn, n)) return false
        if (isAndroid17LiveUpdate(n)) return cfg.showLiveUpdates
        if (isTimerOrStopwatchNotification(sbn, n)) return cfg.showTimers
        if (!isEligibleTransientNotif(sbn)) return false
        val extras = runCatching { n.extras }.getOrNull()
        val hasText = runCatching {
            !extras?.getCharSequence(Notification.EXTRA_TITLE).isNullOrBlank() ||
                !extras?.getCharSequence(Notification.EXTRA_TEXT).isNullOrBlank() ||
                !extras?.getCharSequence(Notification.EXTRA_BIG_TEXT).isNullOrBlank()
        }.getOrDefault(false)
        return hasText
    }

    private fun isOngoingNotif(n: Notification): Boolean =
        (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0

    private fun isCallNotification(sbn: StatusBarNotification, n: Notification): Boolean {
        val extras = runCatching { n.extras }.getOrNull()
        val txt = runCatching {
            "${extras?.getCharSequence(Notification.EXTRA_TITLE) ?: ""} ${extras?.getCharSequence(Notification.EXTRA_TEXT) ?: ""}"
                .lowercase(Locale.ROOT)
        }.getOrDefault("")
        if (txt.contains("пропущен") || txt.contains("missed") || txt.contains("голосовая почта") || txt.contains("voicemail")) {
            return false
        }
        val ongoingOrFullScreen = isOngoingNotif(n) || n.fullScreenIntent != null
        val template = runCatching { extras?.getString(Notification.EXTRA_TEMPLATE) }.getOrNull() ?: ""
        if (ongoingOrFullScreen) {
            if (n.category == Notification.CATEGORY_CALL) return true
            if (template.contains("CallStyle", ignoreCase = true)) return true
            if (extras != null && runCatching { extras.containsKey(EXTRA_CALL_PERSON_STR) }.getOrDefault(false)) return true
        }

        val pkg = (sbn.packageName ?: "").lowercase(Locale.ROOT)
        val isDialerPkg = pkg.contains("dialer") || pkg.contains("incallui") ||
            pkg.contains("server.telecom") || pkg == "com.android.phone"
        return isDialerPkg && isOngoingNotif(n)
    }

    private fun isFinishedRecordingText(combinedLower: String): Boolean =
        combinedLower.contains("сохранен") ||
            combinedLower.contains("сохранён") ||
            combinedLower.contains("saved") ||
            combinedLower.contains("завершен") ||
            combinedLower.contains("завершён") ||
            combinedLower.contains("finished") ||
            combinedLower.contains("completed") ||
            combinedLower.contains("поделиться") ||
            combinedLower.contains("share") ||
            combinedLower.contains("ошибка") ||
            combinedLower.contains("error")

    private fun isFinishedRecordingNotification(sbn: StatusBarNotification, n: Notification): Boolean {
        if (isOngoingNotif(n)) return false
        val extras = n.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val body = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val combined = "$title $body ${sbn.tag ?: ""} ${n.channelId ?: ""}".lowercase(Locale.ROOT)
        val isRecContext = combined.contains("screenrecord") ||
            combined.contains("screen_record") ||
            combined.contains("screen_recording") ||
            combined.contains("видео с экрана") ||
            combined.contains("запись экрана") ||
            combined.contains("screen record") ||
            sbn.packageName.lowercase(Locale.ROOT).contains("recorder")
        return isRecContext && (isFinishedRecordingText(combined) || sbn.packageName == SYSTEMUI_PKG)
    }

    private fun isRecordingNotification(sbn: StatusBarNotification, n: Notification): Boolean {
        // Живая запись ВСЕГДА ongoing — завершённые уведомления «Видео сохранено» строго отсекаем!
        if (!isOngoingNotif(n)) return false
        val extras = n.extras
        val pkg = sbn.packageName.lowercase(Locale.ROOT)
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val body = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val combined = "$title $body ${sbn.tag ?: ""} ${n.channelId ?: ""}".lowercase(Locale.ROOT)
        if (isFinishedRecordingText(combined)) return false

        if (sbn.packageName == SYSTEMUI_PKG) {
            return combined.contains("screenrecord") ||
                combined.contains("screen_record") ||
                combined.contains("запись экрана") ||
                combined.contains("screen record") ||
                combined.contains("screen_recording") ||
                combined.contains("идёт запись") ||
                combined.contains("идет запись")
        }
        val isRecPkg = pkg.contains("soundrecorder") || pkg.contains("voicerecorder") ||
            pkg.contains("screenrecorder") || pkg.endsWith(".recorder") || pkg.contains("audiorecorder")
        if (isRecPkg) return true

        return combined.contains("запись экрана") ||
            combined.contains("screen recording") ||
            combined.contains("voice recording") ||
            combined.contains("запись голоса") ||
            combined.contains("запись аудио")
    }

    private fun isTimerOrStopwatchNotification(sbn: StatusBarNotification, n: Notification): Boolean {
        val extras = n.extras ?: return false
        val pkg = sbn.packageName.lowercase(Locale.ROOT)
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString() ?: ""
        val combined = "$title $body $sub ${sbn.tag ?: ""} ${n.channelId ?: ""}".lowercase(Locale.ROOT)

        val showChrono = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val countDown = extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
        val isClockPkg = pkg.contains("deskclock") || pkg.contains(".clock") ||
            pkg.endsWith("clock") || pkg.contains("timer") || pkg.contains("stopwatch") || pkg.contains("chronometer")

        // Отсеиваем обычные напоминания о будущем будильнике (например «Будильник в 07:00»)
        val mentionsTimerOrSw = combined.contains("таймер") || combined.contains("timer") ||
            combined.contains("секундомер") || combined.contains("stopwatch")
        val isUpcomingAlarm = (combined.contains("будильник") || combined.contains("alarm")) &&
            !mentionsTimerOrSw && !showChrono && !countDown
        if (isUpcomingAlarm) return false

        if (n.category == CATEGORY_STOPWATCH_STR) return true
        if (countDown && (isClockPkg || mentionsTimerOrSw)) return true
        if (isClockPkg && (showChrono || isOngoingNotif(n) || mentionsTimerOrSw || TIME_PATTERN.containsMatchIn("$title $body"))) {
            return true
        }
        if (showChrono && isOngoingNotif(n) && mentionsTimerOrSw) return true
        return false
    }

    private fun isNavigationNotification(sbn: StatusBarNotification, n: Notification): Boolean {
        if (!isOngoingNotif(n)) return false
        if (n.category == Notification.CATEGORY_NAVIGATION) return true
        val pkg = sbn.packageName.lowercase(Locale.ROOT)
        return pkg == "com.google.android.apps.maps" ||
            pkg.contains("yandexnavi") ||
            pkg.contains("yandexmaps") ||
            pkg.contains("dgismobile") ||
            pkg.contains("waze") ||
            pkg.contains("osmand")
    }

    private fun isProgressNotification(sbn: StatusBarNotification, n: Notification): Boolean {
        if (!isOngoingNotif(n)) return false
        if (sbn.packageName == "android" || sbn.packageName == SYSTEMUI_PKG) return false
        val extras = n.extras ?: return false
        val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val indet = extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        return max > 0 && !indet
    }

    private fun isEligibleTransientNotif(sbn: StatusBarNotification): Boolean {
        val cfg = FluidConfig.current
        if (!cfg.enabled || !cfg.showNotif) return false
        val n = sbn.notification ?: return false
        val hasMediaToken = runCatching {
            n.extras?.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java) != null
        }.getOrDefault(false)
        if (hasMediaToken) return false
        if (isOngoingNotif(n)) return false
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return false
        val pkg = sbn.packageName ?: return false
        if (pkg == "android" || pkg == SYSTEMUI_PKG) return false
        val cat = n.category
        if (cat == Notification.CATEGORY_TRANSPORT || cat == Notification.CATEGORY_SERVICE ||
            cat == Notification.CATEGORY_PROGRESS || cat == Notification.CATEGORY_STATUS ||
            cat == Notification.CATEGORY_SYSTEM
        ) return false
        return true
    }

    private fun extractActions(n: Notification, maxCount: Int = 3): List<FluidAction> {
        val raw = n.actions ?: return emptyList()
        val out = ArrayList<FluidAction>(maxCount)
        for (a in raw) {
            if (out.size >= maxCount) break
            val pi = a.actionIntent ?: continue
            // Пропускаем кнопки, требующие клавиатурного RemoteInput
            if (a.remoteInputs?.isNotEmpty() == true) continue
            val label = a.title?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            out.add(FluidAction(label = label, intent = pi, style = classifyActionStyle(label)))
        }
        return out
    }

    private fun classifyActionStyle(label: String): Int {
        val l = label.lowercase(Locale.ROOT)
        return when {
            l.contains("ответ") || l.contains("принят") || l.contains("answer") || l.contains("accept") ||
                l.contains("старт") || l.contains("продолж") || l.contains("возобнов") ||
                l == "start" || l.contains("resume") -> 1
            l.contains("сброс") || l.contains("отклон") || l.contains("заверш") || l.contains("полож") ||
                l.contains("стоп") || l.contains("останов") || l.contains("отмен") || l.contains("выкл") ||
                l.contains("decline") || l.contains("reject") || l.contains("hang") ||
                l.contains("end") || l.contains("stop") || l.contains("cancel") || l.contains("dismiss") -> 2
            l.contains("пауз") || l.contains("pause") -> 3
            else -> 0
        }
    }

    private fun putMediaArtCache(pkg: String, bmp: Bitmap) {
        notifMediaArtByPkg[pkg] = bmp
        while (notifMediaArtByPkg.size > MAX_MEDIA_ART_CACHE) {
            val eldest = notifMediaArtByPkg.keys.firstOrNull() ?: break
            notifMediaArtByPkg.remove(eldest)
        }
    }

    private fun loadNotifIcon(ctx: Context, sbn: StatusBarNotification, n: Notification): Drawable? = runCatching {
        val personIcon = n.extras?.getParcelable(EXTRA_CALL_PERSON_STR, Person::class.java)
            ?.icon?.loadDrawable(ctx)
        personIcon
            ?: n.getLargeIcon()?.loadDrawable(ctx)
            ?: ctx.packageManager.getApplicationIcon(sbn.packageName)
    }.getOrNull()

    private fun handleNotificationPosted(sbn: StatusBarNotification) {
        val cfg = FluidConfig.current
        if (!cfg.enabled) return
        val n = sbn.notification ?: return
        val ctx = sysCtx ?: return

        // 1. Медиа-сессия
        val mediaToken = runCatching {
            n.extras?.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        }.getOrNull()
        if (mediaToken != null) {
            runCatching {
                n.getLargeIcon()?.loadDrawable(ctx)?.let { d ->
                    drawableToBitmap(d)?.let { bmp -> putMediaArtCache(sbn.packageName, bmp) }
                }
            }
            if (cfg.showMedia) {
                runCatching {
                    val curCtrl = activeMediaController
                    if (curCtrl?.sessionToken == mediaToken) {
                        publishMediaFromController(curCtrl)
                    } else {
                        val ctrl = MediaController(ctx, mediaToken)
                        val curPlaying = curCtrl != null && isControllerPlaying(curCtrl)
                        if (!curPlaying || isControllerPlaying(ctrl)) {
                            attachMediaController(ctrl)
                        } else if (!watchedControllers.containsKey(mediaToken)) {
                            val cb = createControllerCallback(ctrl)
                            runCatching { ctrl.registerCallback(cb, main) }
                            watchedControllers[mediaToken] = Pair(ctrl, cb)
                        }
                    }
                }
            }
            return
        }

        // 2. Звонки (сотовые + Telegram/WhatsApp/Discord/Viber VoIP)
        if (isCallNotification(sbn, n)) {
            if (!cfg.showCalls) return
            publishCallNotification(ctx, sbn, n)
            return
        }

        // 3. Завершённая запись экрана («Видео с экрана сохранено») — немедленно гасим таймер записи
        if (isFinishedRecordingNotification(sbn, n)) {
            clearRecordingsForPackage(sbn.packageName, sbn.key)
            return
        }

        // 3b. Живая запись экрана (SystemUI) и Диктофон
        if (isRecordingNotification(sbn, n)) {
            if (!cfg.showRecording) return
            publishRecordingNotification(ctx, sbn, n)
            return
        }

        // 4. Android 16/17 Promoted Live Updates (проверяем ДО таймеров, чтобы хронометр доставки не перехватывался)
        if (isAndroid17LiveUpdate(n)) {
            if (!cfg.showLiveUpdates) return
            publishAndroid17LiveUpdate(ctx, sbn, n)
            return
        }

        // 4b. Навигация (Google Maps, Яндекс Навигатор/Карты, 2GIS)
        if (isNavigationNotification(sbn, n)) {
            if (!cfg.showLiveExtras) return
            publishNavigationNotification(ctx, sbn, n)
            return
        }

        // 5. Таймер и Секундомер (Google Clock / AOSP / MIUI / сторонние)
        if (isTimerOrStopwatchNotification(sbn, n)) {
            if (!cfg.showTimers) return
            publishTimerNotification(ctx, sbn, n)
            return
        }

        // 6. Загрузки и прогресс
        if (isProgressNotification(sbn, n)) {
            if (!cfg.showLiveExtras) return
            publishProgressNotification(ctx, sbn, n)
            return
        }

        // 7. Обычные уведомления
        if (!isEligibleTransientNotif(sbn)) return

        val now = SystemClock.elapsedRealtime()
        val prev = recentNotifs[sbn.key]
        recentNotifs[sbn.key] = now
        if (recentNotifs.size > 128) {
            val it = recentNotifs.entries.iterator()
            while (it.hasNext()) {
                if (now - it.next().value > 5000L) it.remove()
            }
        }
        if (prev != null && now - prev < 450L) return

        val extras = n.extras
        val body = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.takeIf { it.isNotBlank() }
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
            ?: ""
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() }
            ?: if (body.isNotBlank()) appLabel(ctx, sbn.packageName) else return

        val iconDrawable = loadNotifIcon(ctx, sbn, n)
        val actions = extractActions(n, maxCount = 2)

        markNotifTaken(sbn.key)
        windowMgr?.showTransient(
            FluidEvent(
                key = sbn.key,
                type = FluidType.NOTIFICATION,
                title = title,
                subtitle = body,
                packageName = sbn.packageName,
                icon = iconDrawable,
                openIntent = n.contentIntent,
                ttlMs = 4800L,
                actions = actions
            )
        )
    }

    private fun publishCallNotification(ctx: Context, sbn: StatusBarNotification, n: Notification) {
        activeCallNotifKeys.add(sbn.key)
        cancelTelephonyFallback()
        windowMgr?.removeByKey(KEY_CALL_FALLBACK)

        val extras = n.extras
        val personName = extras?.getParcelable(EXTRA_CALL_PERSON_STR, Person::class.java)
            ?.name?.toString()?.takeIf { it.isNotBlank() }
        val title = personName
            ?: extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() }
            ?: appLabel(ctx, sbn.packageName)
        val body = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val actions = extractActions(n, maxCount = 3)
        val showChrono = extras?.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) == true

        val lowerBody = body.lowercase(Locale.ROOT)
        val hasAnswerBtn = actions.any { it.style == 1 }
        val isIncoming = hasAnswerBtn ||
            (n.fullScreenIntent != null && !showChrono) ||
            (!showChrono && (lowerBody.contains("входящ") || lowerBody.contains("incoming")))

        val baseMs = when {
            isIncoming -> 0L
            n.`when` > 0L -> n.`when`
            else -> System.currentTimeMillis()
        }

        if (actions.isNotEmpty()) markNotifTaken(sbn.key)

        windowMgr?.upsertLive(
            FluidEvent(
                key = sbn.key,
                type = FluidType.CALL,
                title = title,
                subtitle = body.ifBlank { if (isIncoming) "Входящий вызов" else "Активный вызов" },
                packageName = sbn.packageName,
                accentColor = ColorOSAssets.COLOR_CALL_GREEN,
                icon = loadNotifIcon(ctx, sbn, n),
                openIntent = n.contentIntent ?: n.fullScreenIntent,
                persistent = true,
                chronometerEnabled = !isIncoming,
                chronometerCountDown = false,
                chronometerBaseEpochMs = baseMs,
                isIncomingCall = isIncoming,
                actions = actions
            )
        )
        syncAudioSpectrumState()
    }

    private fun clearRecordingsForPackage(pkg: String, extraKey: String? = null) {
        if (extraKey != null) {
            liveStartTimeByKey.remove(extraKey)
            windowMgr?.removeByKey(extraKey)
        }
        val keys = activeRecordingKeysByPkg.remove(pkg)
        if (keys != null) {
            for (k in keys) {
                liveStartTimeByKey.remove(k)
                windowMgr?.removeByKey(k)
            }
        }
        syncAudioSpectrumState()
    }

    private fun publishRecordingNotification(ctx: Context, sbn: StatusBarNotification, n: Notification) {
        val extras = n.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() }
            ?: if (sbn.packageName == SYSTEMUI_PKG) "Запись экрана" else "Диктофон"
        val body = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val lower = "$title $body".lowercase(Locale.ROOT)
        val isPaused = lower.contains("пауз") || lower.contains("paused")
        val showChrono = extras?.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) == true
        val timeBadge = TIME_PATTERN.find("$title $body")?.value ?: ""
        val baseMs = if (n.`when` > 0L) {
            liveStartTimeByKey.getOrPut(sbn.key) { n.`when` }
        } else {
            liveStartTimeByKey.getOrPut(sbn.key) { System.currentTimeMillis() }
        }

        activeRecordingKeysByPkg.getOrPut(sbn.packageName) { HashSet() }.add(sbn.key)

        val isVoiceRec = sbn.packageName != SYSTEMUI_PKG && (
            lower.contains("диктофон") || lower.contains("аудио") || lower.contains("голос") ||
                lower.contains("voice") || lower.contains("audio") || lower.contains("recorder") ||
                sbn.packageName.contains("soundrecorder", true) || sbn.packageName.contains("voicerecorder", true)
            ) && !lower.contains("экран") && !lower.contains("screen")

        windowMgr?.upsertLive(
            FluidEvent(
                key = sbn.key,
                type = FluidType.RECORDING,
                title = title,
                subtitle = body.ifBlank { if (isPaused) "На паузе" else "Идёт запись" },
                badge = timeBadge,
                packageName = sbn.packageName,
                accentColor = if (isVoiceRec) ColorOSAssets.COLOR_TIMER_ORANGE else ColorOSAssets.COLOR_RECORD_RED,
                icon = if (sbn.packageName == SYSTEMUI_PKG) null else loadNotifIcon(ctx, sbn, n),
                openIntent = n.contentIntent,
                persistent = true,
                chronometerEnabled = !isPaused && (showChrono || timeBadge.isEmpty()),
                chronometerCountDown = false,
                chronometerBaseEpochMs = baseMs,
                isVoiceRecording = isVoiceRec,
                isPaused = isPaused,
                actions = extractActions(n, maxCount = 2)
            )
        )
        syncAudioSpectrumState()
    }

    private fun publishTimerNotification(ctx: Context, sbn: StatusBarNotification, n: Notification) {
        val extras = n.extras
        val rawTitle = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val rawBody = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val rawSub = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""
        val combined = "$rawTitle $rawBody $rawSub ${sbn.tag ?: ""} ${n.channelId ?: ""}".lowercase(Locale.ROOT)

        val showChrono = extras?.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) == true
        val countDown = extras?.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false) == true
        val isStopwatch = !countDown && (
            n.category == CATEGORY_STOPWATCH_STR ||
                combined.contains("секундомер") ||
                combined.contains("stopwatch") ||
                (!combined.contains("таймер") && !combined.contains("timer") && showChrono && n.`when` <= System.currentTimeMillis() + 1500L)
            )

        val isPaused = combined.contains("пауз") || combined.contains("paused") || (!showChrono && !countDown)
        val extractedTime = TIME_PATTERN.find("$rawTitle $rawBody")?.value ?: ""
        val label = when {
            rawTitle.isNotBlank() && !TIME_PATTERN.matches(rawTitle) -> rawTitle
            rawBody.isNotBlank() && !TIME_PATTERN.matches(rawBody) -> rawBody
            isStopwatch -> "Секундомер"
            else -> "Таймер"
        }

        val accent = if (isStopwatch) ColorOSAssets.COLOR_STOPWATCH_CYAN else ColorOSAssets.COLOR_TIMER_ORANGE
        val baseMs = n.`when`.takeIf { it > 0L } ?: System.currentTimeMillis()

        windowMgr?.upsertLive(
            FluidEvent(
                key = sbn.key,
                type = FluidType.TIMER,
                title = label,
                subtitle = if (isPaused) "На паузе" else if (isStopwatch) "Секундомер" else "Таймер",
                badge = extractedTime,
                packageName = sbn.packageName,
                accentColor = accent,
                icon = loadNotifIcon(ctx, sbn, n),
                openIntent = n.contentIntent,
                persistent = true,
                chronometerEnabled = (showChrono || countDown) && !isPaused,
                chronometerCountDown = countDown || (!isStopwatch && baseMs > System.currentTimeMillis() + 1000L),
                chronometerBaseEpochMs = baseMs,
                isStopwatch = isStopwatch,
                isPaused = isPaused,
                actions = extractActions(n, maxCount = 3)
            )
        )
    }

    private fun publishNavigationNotification(ctx: Context, sbn: StatusBarNotification, n: Notification) {
        val extras = n.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() }
            ?: appLabel(ctx, sbn.packageName)
        val body = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val sub = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""

        windowMgr?.upsertLive(
            FluidEvent(
                key = sbn.key,
                type = FluidType.NAVIGATION,
                title = title,
                subtitle = body.ifBlank { sub },
                badge = sub.ifBlank { title }.take(14),
                packageName = sbn.packageName,
                accentColor = ColorOSAssets.COLOR_NAVI_BLUE,
                icon = loadNotifIcon(ctx, sbn, n),
                openIntent = n.contentIntent,
                persistent = true,
                actions = extractActions(n, maxCount = 2)
            )
        )
    }

    private fun isAndroid17LiveUpdate(n: Notification): Boolean {
        val extras = n.extras ?: return false
        val template = extras.getString(Notification.EXTRA_TEMPLATE) ?: ""
        if (template.contains("ProgressStyle", ignoreCase = true) ||
            template.contains("MetricStyle", ignoreCase = true)
        ) {
            return true
        }
        val promotedFlag = runCatching {
            val f = Notification::class.java.getField("FLAG_PROMOTED_ONGOING").getInt(null)
            (n.flags and f) != 0
        }.getOrDefault(false)
        if (promotedFlag) return true

        val requestedPromoted = extras.getBoolean(EXTRA_REQUEST_PROMOTED_STR, false)
        val hasShortCrit = !readShortCriticalText(n).isNullOrBlank()
        if ((requestedPromoted || hasShortCrit) && isOngoingNotif(n)) return true

        val promotable = runCatching {
            (Notification::class.java.getMethod("hasPromotableCharacteristics").invoke(n) as? Boolean) == true
        }.getOrDefault(false)
        return promotable && isOngoingNotif(n)
    }

    private fun readShortCriticalText(n: Notification): String? {
        val viaApi = runCatching {
            Notification::class.java.getMethod("getShortCriticalText").invoke(n) as? CharSequence
        }.getOrNull()?.toString()?.takeIf { it.isNotBlank() }
        if (viaApi != null) return viaApi
        return n.extras?.getCharSequence(EXTRA_SHORT_CRITICAL_STR)?.toString()?.takeIf { it.isNotBlank() }
            ?: n.extras?.getString(EXTRA_SHORT_CRITICAL_STR)?.takeIf { it.isNotBlank() }
    }

    private fun parseAndroid17Segments(n: Notification): List<FluidSegment> {
        val extras = n.extras ?: return emptyList()
        val out = ArrayList<FluidSegment>()
        runCatching {
            val raw: List<Parcelable>? = extras.getParcelableArrayList("android.progressSegments", Parcelable::class.java)
                ?: extras.getParcelableArray("android.progressSegments", Parcelable::class.java)?.toList()
            if (raw != null) {
                for (item in raw) {
                    if (item is Bundle) {
                        val len = item.getInt("length", 0).coerceAtLeast(1)
                        val col = item.getInt("color", 0)
                        out.add(FluidSegment(len, if (col != 0) col else ColorOSAssets.COLOR_LIVE_MINT))
                    } else {
                        val len = runCatching { item.javaClass.getMethod("getLength").invoke(item) as? Int }.getOrNull() ?: 1
                        val col = runCatching { item.javaClass.getMethod("getColor").invoke(item) as? Int }.getOrNull() ?: 0
                        out.add(FluidSegment(len.coerceAtLeast(1), if (col != 0) col else ColorOSAssets.COLOR_LIVE_MINT))
                    }
                }
            }
        }
        return out
    }

    private fun parseAndroid17Points(n: Notification): List<Int> {
        val extras = n.extras ?: return emptyList()
        val out = ArrayList<Int>()
        runCatching {
            val raw: List<Parcelable>? = extras.getParcelableArrayList("android.progressPoints", Parcelable::class.java)
                ?: extras.getParcelableArray("android.progressPoints", Parcelable::class.java)?.toList()
            if (raw != null) {
                for (item in raw) {
                    if (item is Bundle) {
                        out.add(item.getInt("position", 0))
                    } else {
                        val pos = runCatching { item.javaClass.getMethod("getPosition").invoke(item) as? Int }.getOrNull()
                        if (pos != null) out.add(pos)
                    }
                }
            }
        }
        return out
    }

    private fun publishAndroid17LiveUpdate(ctx: Context, sbn: StatusBarNotification, n: Notification) {
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() }
            ?: appLabel(ctx, sbn.packageName)
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
            ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()
            ?: ""
        val shortCrit = readShortCriticalText(n) ?: ""
        val segments = parseAndroid17Segments(n)
        val points = parseAndroid17Points(n)

        val segTotal = segments.sumOf { it.length }
        val maxVal = when {
            segTotal > 0 -> segTotal
            else -> extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0).coerceAtLeast(100)
        }
        val curVal = extras.getInt(Notification.EXTRA_PROGRESS, 0).coerceIn(0, maxVal)
        val pct = ((curVal * 100f) / maxVal.coerceAtLeast(1)).toInt().coerceIn(0, 100)

        val accent = when {
            n.color != 0 -> n.color or (0xFF shl 24)
            segments.isNotEmpty() -> segments.first().color
            else -> ColorOSAssets.COLOR_LIVE_MINT
        }

        val showChrono = extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val countDown = extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false)
        val badgeText = shortCrit.ifBlank { if (curVal > 0) "$pct%" else "" }

        markNotifTaken(sbn.key)
        windowMgr?.upsertLive(
            FluidEvent(
                key = sbn.key,
                type = FluidType.LIVE_UPDATE,
                title = title,
                subtitle = body,
                badge = badgeText,
                shortCriticalText = shortCrit,
                packageName = sbn.packageName,
                accentColor = accent,
                icon = loadNotifIcon(ctx, sbn, n),
                openIntent = n.contentIntent,
                persistent = true,
                chronometerEnabled = showChrono && shortCrit.isBlank(),
                chronometerCountDown = countDown,
                chronometerBaseEpochMs = n.`when`.takeIf { it > 0L } ?: System.currentTimeMillis(),
                progress = curVal,
                progressMax = maxVal,
                progressSegments = segments,
                progressPoints = points,
                actions = extractActions(n, maxCount = 2)
            )
        )
    }

    private fun publishProgressNotification(ctx: Context, sbn: StatusBarNotification, n: Notification) {
        val extras = n.extras ?: return
        val max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0).coerceAtLeast(1)
        val cur = extras.getInt(Notification.EXTRA_PROGRESS, 0).coerceIn(0, max)
        val pct = ((cur * 100f) / max).toInt().coerceIn(0, 100)
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.takeIf { it.isNotBlank() }
            ?: appLabel(ctx, sbn.packageName)
        val body = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: "Загрузка $pct%"

        windowMgr?.upsertLive(
            FluidEvent(
                key = sbn.key,
                type = FluidType.PROGRESS,
                title = title,
                subtitle = body,
                badge = "$pct%",
                packageName = sbn.packageName,
                accentColor = ColorOSAssets.COLOR_RING_ACCENT,
                icon = loadNotifIcon(ctx, sbn, n),
                openIntent = n.contentIntent,
                persistent = true,
                progress = cur,
                progressMax = max,
                actions = extractActions(n, maxCount = 2)
            )
        )
    }

    private fun handleNotificationRemoved(sbn: StatusBarNotification) {
        val key = runCatching { sbn.key }.getOrNull() ?: return
        val pkg = runCatching { sbn.packageName }.getOrNull()
        synchronized(takenNotifKeys) { takenNotifKeys.remove(key) }
        recentNotifs.remove(key)
        activeCallNotifKeys.remove(key)
        liveStartTimeByKey.remove(key)
        if (pkg != null) activeRecordingKeysByPkg[pkg]?.remove(key)
        windowMgr?.removeByKey(key)
        val curMediaPkg = runCatching { activeMediaController?.packageName }.getOrNull()
        val wasMediaNotif = runCatching {
            sbn.notification?.extras?.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java) != null
        }.getOrDefault(false)
        if (wasMediaNotif && pkg != null && curMediaPkg == pkg) {
            val st = runCatching { activeMediaController?.playbackState?.state }.getOrNull()
            if (st != PlaybackState.STATE_PLAYING && st != PlaybackState.STATE_BUFFERING) {
                clearMedia()
            }
        }
        syncAudioSpectrumState()
    }

    private fun markNotifTaken(key: String) {
        synchronized(takenNotifKeys) {
            takenNotifKeys[key] = SystemClock.elapsedRealtime()
            if (takenNotifKeys.size > 256) {
                takenNotifKeys.keys.firstOrNull()?.let { takenNotifKeys.remove(it) }
            }
        }
    }

    private fun isNotifTaken(key: String?): Boolean {
        if (key == null) return false
        val now = SystemClock.elapsedRealtime()
        return synchronized(takenNotifKeys) {
            val ts = takenNotifKeys[key] ?: return false
            if (now - ts > HEADSUP_TTL_MS) {
                takenNotifKeys.remove(key)
                false
            } else {
                true
            }
        }
    }

    // ── 2. Подавление дублей Heads-Up (Android 13–16: HeadsUpManagerImpl / BaseHeadsUpManager / HeadsUpManager) ──
    private fun installHeadsUpSuppressor(loader: ClassLoader) {
        val candidates = listOf(
            "com.android.systemui.statusbar.notification.headsup.HeadsUpManagerImpl",
            "com.android.systemui.statusbar.policy.BaseHeadsUpManager",
            "com.android.systemui.statusbar.phone.HeadsUpManagerPhone",
            "com.android.systemui.statusbar.policy.HeadsUpManager"
        )
        var hooked = 0
        for (name in candidates) {
            val cls = runCatching { loader.loadClass(name) }.getOrNull() ?: continue
            for (m in cls.declaredMethods) {
                if (m.name != "shouldHeadsUpBecomePinned" || m.parameterTypes.size != 1) continue
                runCatching {
                    m.isAccessible = true
                    hook(m).intercept { chain ->
                        try {
                            if (FluidConfig.current.enabled && FluidConfig.current.hideHeadsUp) {
                                val key = extractEntryKey(chain.args.getOrNull(0))
                                if (isNotifTaken(key)) return@intercept false
                            }
                        } catch (_: Throwable) {}
                        return@intercept chain.proceed()
                    }
                    hooked++
                }
            }
            if (hooked > 0) break
        }
        Log.i(TAG, "HeadsUp suppressor attached: count=$hooked")
    }

    private fun extractEntryKey(entry: Any?): String? {
        if (entry == null) return null
        if (entry is String) return entry
        if (entry is StatusBarNotification) return entry.key
        runCatching {
            (entry.javaClass.getMethod("getKey").invoke(entry) as? String)?.let { return it }
        }
        var c: Class<*>? = entry.javaClass
        while (c != null) {
            for (fName in listOf("key", "mKey", "mSbn")) {
                val f = runCatching { c.getDeclaredField(fName) }.getOrNull() ?: continue
                runCatching {
                    f.isAccessible = true
                    when (val v = f.get(entry)) {
                        is String -> return v
                        is StatusBarNotification -> return v.key
                    }
                }
            }
            c = c.superclass
        }
        return null
    }

    // ── 3. Нативный MediaSessionManager (мульти-контроллеры) + детектор ЛЮБОГО звука ──
    private fun installNativeMediaSessionWatcher(ctx: Context) {
        val msm = ctx.getSystemService(MediaSessionManager::class.java) ?: return
        val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            main.post {
                runCatching { syncWatchedMediaControllers(controllers) }
                    .onFailure { Log.w(TAG, "syncWatchedMediaControllers caught: ${it.message}") }
            }
        }
        runCatching {
            msm.addOnActiveSessionsChangedListener(listener, null, main)
            val initial = msm.getActiveSessions(null)
            syncWatchedMediaControllers(initial)
            Log.i(TAG, "Native MediaSessionManager watcher attached (initial=${initial.size})")
        }.onFailure {
            Log.w(TAG, "MediaSessionManager listener fallback: ${it.message}")
        }
    }

    private fun refreshActiveMediaSessions() {
        val ctx = sysCtx ?: return
        val msm = ctx.getSystemService(MediaSessionManager::class.java) ?: return
        runCatching {
            val sessions = msm.getActiveSessions(null)
            syncWatchedMediaControllers(sessions)
        }
    }

    /** Подписываемся на ВСЕ активные MediaController-ы, чтобы мгновенно ловить старт видео в YouTube/браузере без сворачивания! */
    private fun syncWatchedMediaControllers(controllers: List<MediaController>?) {
        val list = controllers ?: emptyList()
        val liveTokens = HashSet<MediaSession.Token>(list.size)
        for (c in list) liveTokens.add(c.sessionToken)

        // Отписываемся от уничтоженных сессий
        val it = watchedControllers.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (!liveTokens.contains(entry.key)) {
                runCatching { entry.value.first.unregisterCallback(entry.value.second) }
                it.remove()
            }
        }

        // Регистрируем коллбэки на новые контроллеры
        for (c in list) {
            if (!watchedControllers.containsKey(c.sessionToken)) {
                val cb = createControllerCallback(c)
                runCatching { c.registerCallback(cb, main) }
                watchedControllers[c.sessionToken] = Pair(c, cb)
            }
        }

        pickBestMediaController(list)
    }

    private fun createControllerCallback(controller: MediaController): MediaController.Callback =
        object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                main.post {
                    runCatching {
                        val st = state?.state ?: PlaybackState.STATE_NONE
                        val isPlayingNow = (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING)
                        if (isPlayingNow) {
                            activeMediaController = controller
                            isAudioFallbackMedia = false
                            cancelAudioFallbackClear()
                            publishMediaFromController(controller)
                        } else if (activeMediaController?.sessionToken == controller.sessionToken) {
                            if (st == PlaybackState.STATE_STOPPED || st == PlaybackState.STATE_NONE) {
                                val anotherPlaying = watchedControllers.values.firstOrNull {
                                    it.first.sessionToken != controller.sessionToken && isControllerPlaying(it.first)
                                }?.first
                                if (anotherPlaying != null) {
                                    activeMediaController = anotherPlaying
                                    publishMediaFromController(anotherPlaying)
                                } else if (!isAudioFallbackMedia) {
                                    clearMedia()
                                }
                            } else {
                                publishMediaFromController(controller)
                            }
                        }
                    }.onFailure { Log.w(TAG, "onPlaybackStateChanged caught: ${it.message}") }
                }
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                main.post {
                    runCatching {
                        if (activeMediaController?.sessionToken == controller.sessionToken) {
                            publishMediaFromController(controller)
                        } else if (isControllerPlaying(controller)) {
                            activeMediaController = controller
                            isAudioFallbackMedia = false
                            publishMediaFromController(controller)
                        }
                    }.onFailure { Log.w(TAG, "onMetadataChanged caught: ${it.message}") }
                }
            }

            override fun onSessionDestroyed() {
                main.post {
                    runCatching {
                        watchedControllers.remove(controller.sessionToken)?.let { (c, cb) ->
                            runCatching { c.unregisterCallback(cb) }
                        }
                        if (activeMediaController?.sessionToken == controller.sessionToken) {
                            activeMediaController = null
                            val next = watchedControllers.values.firstOrNull { isControllerPlaying(it.first) }?.first
                            if (next != null) {
                                activeMediaController = next
                                publishMediaFromController(next)
                            } else if (!isAudioFallbackMedia) {
                                clearMedia()
                            }
                        }
                    }.onFailure { Log.w(TAG, "onSessionDestroyed caught: ${it.message}") }
                }
            }
        }

    private fun pickBestMediaController(controllers: List<MediaController>?) {
        if (!FluidConfig.current.enabled || !FluidConfig.current.showMedia) {
            clearMedia()
            return
        }
        if (controllers.isNullOrEmpty()) {
            if (!isAudioFallbackMedia) clearMedia()
            return
        }
        val chosen = controllers.firstOrNull { isControllerPlaying(it) }
            ?: controllers.firstOrNull { it.metadata != null }
            ?: controllers.firstOrNull()

        if (chosen == null) {
            if (!isAudioFallbackMedia) clearMedia()
            return
        }
        // Не перебиваем живой fallback-звук запаузенным старым контроллером
        if (isAudioFallbackMedia && !isControllerPlaying(chosen)) return

        attachMediaController(chosen)
    }

    private fun attachMediaController(controller: MediaController) {
        if (!watchedControllers.containsKey(controller.sessionToken)) {
            val cb = createControllerCallback(controller)
            runCatching { controller.registerCallback(cb, main) }
            watchedControllers[controller.sessionToken] = Pair(controller, cb)
        }
        activeMediaController = controller
        isAudioFallbackMedia = false
        cancelAudioFallbackClear()
        publishMediaFromController(controller)
    }

    private fun detachAllControllerCallbacks() {
        for ((c, cb) in watchedControllers.values) {
            runCatching { c.unregisterCallback(cb) }
        }
        watchedControllers.clear()
    }

    private fun isControllerPlaying(c: MediaController): Boolean {
        val st = runCatching { c.playbackState?.state }.getOrNull()
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
    }

    // ── 3b. Глобальный детектор ЛЮБОГО звука (YouTube без сворачивания, TikTok, Reels, игры, браузер) ──
    private fun installAudioPlaybackWatcher(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                main.post {
                    runCatching { handleAudioPlaybackConfigs(ctx, configs) }
                        .onFailure { Log.w(TAG, "handleAudioPlaybackConfigs caught: ${it.message}") }
                }
            }
        }
        am.registerAudioPlaybackCallback(cb, main)
        runCatching { handleAudioPlaybackConfigs(ctx, am.activePlaybackConfigurations) }
        Log.i(TAG, "AudioPlaybackCallback attached (always-on-audio engine)")
    }

    private fun isMediaAudioConfigActive(am: AudioManager?, cfg: AudioPlaybackConfiguration): Boolean {
        val usage = cfg.audioAttributes.usage
        val isMediaUsage = usage == AudioAttributes.USAGE_MEDIA ||
            usage == AudioAttributes.USAGE_GAME ||
            usage == AudioAttributes.USAGE_UNKNOWN ||
            usage == AudioAttributes.USAGE_ASSISTANT
        if (!isMediaUsage) return false
        val state = runCatching {
            AudioPlaybackConfiguration::class.java.getMethod("getPlayerState").invoke(cfg) as? Int
        }.getOrNull()
        // PLAYER_STATE_STARTED == 2 (если скрытый геттер недоступен — проверяем AudioManager.isMusicActive)
        return if (state != null) (state == 2) else (am?.isMusicActive == true)
    }

    private fun resolvePackageFromAudioConfig(ctx: Context, cfg: AudioPlaybackConfiguration): String? = runCatching {
        val uid = AudioPlaybackConfiguration::class.java.getMethod("getClientUid").invoke(cfg) as? Int ?: return@runCatching null
        if (uid <= 1000) return@runCatching null
        ctx.packageManager.getPackagesForUid(uid)?.firstOrNull()
    }.getOrNull()

    private fun cancelAudioFallbackClear() {
        audioFallbackClearTask?.let { main.removeCallbacks(it) }
        audioFallbackClearTask = null
    }

    private fun handleAudioPlaybackConfigs(ctx: Context, configs: List<AudioPlaybackConfiguration>?) {
        val cfg = FluidConfig.current
        if (!cfg.enabled || !cfg.showMedia || !cfg.alwaysShowOnAudio) return

        val am = ctx.getSystemService(AudioManager::class.java)
        val activeList = configs?.filter { isMediaAudioConfigActive(am, it) } ?: emptyList()
        if (activeList.isNotEmpty()) {
            cancelAudioFallbackClear()
            // Сначала проверяем MediaSessionManager — у YouTube/Spotify/браузера там есть название и обложка!
            refreshActiveMediaSessions()
            val curCtrl = activeMediaController
            if (curCtrl != null && isControllerPlaying(curCtrl)) {
                isAudioFallbackMedia = false
                syncAudioSpectrumState()
                return
            }

            // Если MediaSession нет (TikTok, Reels, игра, видео в Telegram/браузере) — создаём живую карточку по реальному потоку!
            val pkg = activeList.firstNotNullOfOrNull { resolvePackageFromAudioConfig(ctx, it) }
            val existing = currentMediaEvent
            if (isAudioFallbackMedia && existing != null && existing.packageName == pkg && existing.isPlaying) {
                syncAudioSpectrumState()
                return
            }

            val label = if (pkg != null) appLabel(ctx, pkg) else "Воспроизведение звука"
            val iconBmp = if (pkg != null) {
                notifMediaArtByPkg[pkg] ?: cachedAppIconBitmap(ctx, pkg)
            } else null
            val accent = ColorOSAssets.extractAccentColor(iconBmp)

            val ev = FluidEvent(
                key = "media_active",
                type = FluidType.MEDIA,
                title = label,
                subtitle = "Воспроизводится звук",
                packageName = pkg,
                accentColor = accent,
                artwork = iconBmp,
                isPlaying = true,
                positionMs = 0L,
                durationMs = 0L,
                persistent = true
            )
            isAudioFallbackMedia = true
            currentMediaEvent = ev
            windowMgr?.updateMedia(ev)
            controlCenterMgr?.notifyMediaUpdated()
            syncAudioSpectrumState()
        } else if (isAudioFallbackMedia) {
            // Плавная задержка 1.2с, чтобы остров не мигал при перелистывании Shorts/Reels/TikTok
            cancelAudioFallbackClear()
            val task = Runnable {
                audioFallbackClearTask = null
                val stillPlaying = runCatching {
                    am?.activePlaybackConfigurations?.any { isMediaAudioConfigActive(am, it) } == true
                }.getOrDefault(false)
                if (!stillPlaying && isAudioFallbackMedia) {
                    isAudioFallbackMedia = false
                    val ctrl = activeMediaController
                    if (ctrl != null && isControllerPlaying(ctrl)) {
                        publishMediaFromController(ctrl)
                    } else {
                        clearMedia()
                    }
                }
            }
            audioFallbackClearTask = task
            main.postDelayed(task, 1200L)
        }
    }

    private fun computeRealPosition(pb: PlaybackState?, durationMs: Long): Long {
        if (pb == null) return 0L
        val base = pb.position.coerceAtLeast(0L)
        val playing = pb.state == PlaybackState.STATE_PLAYING
        val extra = if (playing && pb.lastPositionUpdateTime > 0L) {
            ((SystemClock.elapsedRealtime() - pb.lastPositionUpdateTime) * pb.playbackSpeed).toLong().coerceAtLeast(0L)
        } else 0L
        val total = base + extra
        return if (durationMs > 0L) total.coerceIn(0L, durationMs) else total
    }

    private fun decodeSampledArtwork(ctx: Context, uri: Uri, maxDim: Int = 256): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxDim && bounds.outHeight / (sample * 2) >= maxDim) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }.getOrNull()

    private fun publishMediaFromController(controller: MediaController) {
        runCatching { publishMediaFromControllerInternal(controller) }
            .onFailure { Log.w(TAG, "publishMediaFromController caught: ${it.message}") }
    }

    private fun publishMediaFromControllerInternal(controller: MediaController) {
        if (!FluidConfig.current.enabled || !FluidConfig.current.showMedia) return
        val pb = runCatching { controller.playbackState }.getOrNull()
        val state = pb?.state ?: PlaybackState.STATE_NONE
        if (state == PlaybackState.STATE_STOPPED || state == PlaybackState.STATE_NONE) {
            if (!isAudioFallbackMedia) clearMedia()
            return
        }

        val ctx = sysCtx
        val ctrlPkg = runCatching { controller.packageName }.getOrNull()
        val meta = runCatching { controller.metadata }.getOrNull()
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() }
            ?: (if (ctx != null && !ctrlPkg.isNullOrBlank()) appLabel(ctx, ctrlPkg) else null)
            ?: return

        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)?.takeIf { it.isNotBlank() }
            ?: ""

        var artBmp = runCatching {
            meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        }.getOrNull()

        if (artBmp == null && ctx != null && meta != null) {
            val uriStr = meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?: meta.getString(MediaMetadata.METADATA_KEY_ART_URI)
                ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
            if (!uriStr.isNullOrBlank()) {
                if (uriStr == lastArtUri && cachedUriArt != null) {
                    artBmp = cachedUriArt
                } else {
                    lastArtUri = uriStr
                    cachedUriArt = null
                    bgExecutor.execute {
                        val loaded = decodeSampledArtwork(ctx, Uri.parse(uriStr), 256)
                        if (loaded != null) {
                            main.post {
                                if (lastArtUri != uriStr) return@post
                                cachedUriArt = loaded
                                if (activeMediaController?.sessionToken == controller.sessionToken) {
                                    currentMediaEvent?.let { cur ->
                                        val updated = cur.copy(
                                            artwork = loaded,
                                            accentColor = ColorOSAssets.extractAccentColor(loaded)
                                        )
                                        currentMediaEvent = updated
                                        windowMgr?.updateMedia(updated)
                                        controlCenterMgr?.notifyMediaUpdated()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (artBmp == null && !ctrlPkg.isNullOrBlank()) {
            artBmp = notifMediaArtByPkg[ctrlPkg]
                ?: ctx?.let { cachedAppIconBitmap(it, ctrlPkg) }
        }

        val accent = ColorOSAssets.extractAccentColor(artBmp)
        val playing = (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING)
        val duration = (meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L).coerceAtLeast(0L)
        val pos = computeRealPosition(pb, duration)

        val ev = FluidEvent(
            key = "media_active",
            type = FluidType.MEDIA,
            title = title,
            subtitle = artist,
            packageName = ctrlPkg,
            accentColor = accent,
            artwork = artBmp,
            isPlaying = playing,
            positionMs = pos,
            durationMs = duration,
            openIntent = runCatching { controller.sessionActivity }.getOrNull(),
            persistent = true
        )
        currentMediaEvent = ev
        windowMgr?.updateMedia(ev)
        controlCenterMgr?.notifyMediaUpdated()
        if (playing && screenOn) startMediaTicker() else stopMediaTicker()
        syncAudioSpectrumState()
    }

    private fun clearMedia() {
        stopMediaTicker()
        cancelAudioFallbackClear()
        activeMediaController = null
        isAudioFallbackMedia = false
        currentMediaEvent = null
        lastArtUri = null
        cachedUriArt = null
        windowMgr?.updateMedia(null)
        controlCenterMgr?.notifyMediaUpdated()
        syncAudioSpectrumState()
    }

    private fun startMediaTicker() {
        stopMediaTicker()
        if (!screenOn) return
        val task = object : Runnable {
            override fun run() {
                if (!screenOn) return
                runCatching {
                    val ctrl = activeMediaController ?: return@runCatching
                    val ev = currentMediaEvent ?: return@runCatching
                    val st = ctrl.playbackState
                    val stCode = st?.state
                    val playing = stCode == PlaybackState.STATE_PLAYING || stCode == PlaybackState.STATE_BUFFERING
                    val pos = computeRealPosition(st, ev.durationMs)
                    val playingChanged = (ev.isPlaying != playing)
                    val updated = ev.copy(isPlaying = playing, positionMs = pos)
                    currentMediaEvent = updated
                    windowMgr?.updateMediaProgress(updated, playingChanged)
                    if (playingChanged) syncAudioSpectrumState()
                    if (playing && screenOn) main.postDelayed(this, 1000L)
                }.onFailure { Log.w(TAG, "mediaTicker caught: ${it.message}") }
            }
        }
        mediaTicker = task
        main.postDelayed(task, 1000L)
    }

    private fun stopMediaTicker() {
        mediaTicker?.let { main.removeCallbacks(it) }
        mediaTicker = null
    }

    private fun appLabel(ctx: Context, pkg: String): String {
        appLabelCache[pkg]?.let { return it }
        val resolved = runCatching {
            val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
            ctx.packageManager.getApplicationLabel(ai).toString()
        }.getOrDefault(pkg)
        if (appLabelCache.size >= 40) {
            appLabelCache.keys.firstOrNull()?.let { appLabelCache.remove(it) }
        }
        appLabelCache[pkg] = resolved
        return resolved
    }

    private fun cachedAppIconBitmap(ctx: Context, pkg: String): Bitmap? {
        appIconBitmapCache[pkg]?.let { cached ->
            if (!cached.isRecycled) return cached
            appIconBitmapCache.remove(pkg)
        }
        val bmp = drawableToBitmap(runCatching { ctx.packageManager.getApplicationIcon(pkg) }.getOrNull()) ?: return null
        if (appIconBitmapCache.size >= 24) {
            appIconBitmapCache.keys.firstOrNull()?.let { appIconBitmapCache.remove(it) }
        }
        appIconBitmapCache[pkg] = bmp
        return bmp
    }

    private fun drawableToBitmap(d: Drawable?): Bitmap? {
        if (d == null) return null
        if (d is BitmapDrawable) {
            val b = d.bitmap
            if (b != null && !b.isRecycled) return b
            return null
        }
        return runCatching {
            val w = d.intrinsicWidth.coerceIn(64, 192)
            val h = d.intrinsicHeight.coerceIn(64, 192)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, w, h)
            d.draw(canvas)
            bmp
        }.getOrNull()
    }

    // ── 4. Полноэкранное видео (CommandQueue#setTopAppHidesStatusBar) ─────────
    private fun installFullscreenHook(loader: ClassLoader) {
        val cls = runCatching { loader.loadClass("com.android.systemui.statusbar.CommandQueue") }.getOrNull() ?: return
        val m = cls.declaredMethods.firstOrNull {
            it.name == "setTopAppHidesStatusBar" && it.parameterTypes.size == 1
        } ?: return
        runCatching {
            m.isAccessible = true
            hook(m).intercept { chain ->
                val hidden = chain.args.getOrNull(0) as? Boolean ?: false
                windowMgr?.setFullscreenHidden(hidden)
                controlCenterMgr?.setFullscreenHidden(hidden)
                chain.proceed()
            }
            Log.i(TAG, "Fullscreen hook attached")
        }
    }

    // ── 4b. Полное скрытие ВСЕХ значков статус-бара пока виден остров ────────
    private fun installStatusBarHiderHooks(loader: ClassLoader) {
        var hooked = 0
        val primaryClasses = listOf(
            "com.android.systemui.statusbar.phone.PhoneStatusBarView",
            "com.android.systemui.statusbar.phone.KeyguardStatusBarView"
        )
        for (name in primaryClasses) {
            hooked += hookStatusBarViewClass(loader, name, isFallback = false)
        }

        // Захват шапки шторки уведомлений Android 14–17 (ShadeHeaderController / LargeScreenShadeHeaderController)
        val shadeHeaderControllers = listOf(
            "com.android.systemui.shade.ShadeHeaderController",
            "com.android.systemui.shade.LargeScreenShadeHeaderController",
            "com.android.systemui.statusbar.phone.ShadeHeaderController"
        )
        for (ctrlName in shadeHeaderControllers) {
            hooked += hookViewControllerField(loader, ctrlName)
        }

        // Резервный поиск шапки прямо внутри дерева NotificationShadeWindowView по ID (split_shade_status_bar и др.)
        val shadeWinCls = runCatching {
            loader.loadClass("com.android.systemui.shade.NotificationShadeWindowView")
        }.getOrNull() ?: runCatching {
            loader.loadClass("com.android.systemui.statusbar.phone.NotificationShadeWindowView")
        }.getOrNull()
        if (shadeWinCls != null) {
            for (m in shadeWinCls.declaredMethods) {
                if (m.parameterTypes.isEmpty() && (m.name == "onFinishInflate" || m.name == "onAttachedToWindow")) {
                    runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val res = chain.proceed()
                            val root = chain.thisObject as? View
                            if (root != null) main.post {
                                scanAndRegisterShadeHeaders(root)
                                attachIslandHostToRoot(root, isPrimaryShade = true)
                            }
                            res
                        }
                        hooked++
                    }
                }
            }
        }

        // Резервный контейнер для новых Android 16/17 Compose статус-баров
        hooked += hookStatusBarViewClass(
            loader,
            "com.android.systemui.statusbar.window.StatusBarWindowView",
            isFallback = true
        )
        runCatching {
            val sbWinCls = loader.loadClass("com.android.systemui.statusbar.window.StatusBarWindowView")
            for (m in sbWinCls.declaredMethods) {
                if (m.parameterTypes.isEmpty() && (m.name == "onFinishInflate" || m.name == "onAttachedToWindow")) {
                    runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val res = chain.proceed()
                            val root = chain.thisObject as? View
                            if (root != null) main.post { attachIslandHostToRoot(root, isPrimaryShade = false) }
                            res
                        }
                        hooked++
                    }
                }
            }
        }

        // Дополнительный захват PhoneStatusBarView через CollapsedStatusBarFragment#onViewCreated
        val fragCls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.phone.fragment.CollapsedStatusBarFragment")
        }.getOrNull()
        if (fragCls != null) {
            for (m in fragCls.declaredMethods) {
                if (m.name == "onViewCreated" && m.parameterTypes.isNotEmpty() &&
                    View::class.java.isAssignableFrom(m.parameterTypes[0])
                ) {
                    runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val res = chain.proceed()
                            val v = chain.args.getOrNull(0) as? View
                            if (v != null) main.post { registerStatusBarView(v, isFallback = false) }
                            res
                        }
                        hooked++
                    }
                }
            }
        }
        Log.i(TAG, "StatusBar & ShadeHeader hider hooks attached: $hooked")
    }

    /**
     * Встраивает [IslandHostContainer] прямо в дерево SystemUI (NotificationShadeWindowView
     * или StatusBarWindowView) с Z выше PhoneStatusBarView, но ниже QS / Volume / Power Menu.
     */
    private fun attachIslandHostToRoot(rootView: View, isPrimaryShade: Boolean) {
        runCatching {
            val root = rootView as? ViewGroup ?: return
            val mgr = windowMgr ?: return
            if (!isPrimaryShade && islandHostIsPrimaryShade && islandHostRootRef?.get()?.isAttachedToWindow == true) {
                return
            }
            if (islandHostRootRef?.get() === root && islandHostContainer?.parent === root) {
                return
            }

            val ctx = sysCtx ?: root.context
            val host = islandHostContainer ?: IslandHostContainer(ctx).also { islandHostContainer = it }
            (host.parent as? ViewGroup)?.removeView(host)

            root.clipChildren = false
            root.clipToPadding = false

            val lp: ViewGroup.LayoutParams = if (root is FrameLayout) {
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP
                )
            } else {
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            // Подбираем индекс вставки: выше статус-бара, но ниже шторки/QS-оверлеев
            var insertIdx = -1
            var statusBarIdx = -1
            var shadeOverlayIdx = -1
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i) ?: continue
                val clsName = child.javaClass.name
                val idName = runCatching {
                    if (child.id != View.NO_ID) root.resources.getResourceEntryName(child.id) else ""
                }.getOrDefault("")
                if (clsName.contains("StatusBar") || idName.contains("status_bar")) {
                    statusBarIdx = i
                }
                if (shadeOverlayIdx < 0 && (
                        clsName.contains("QuickSettings") ||
                        clsName.contains("NotificationPanel") ||
                        clsName.contains("Shade") && !clsName.contains("StatusBar") ||
                        idName.contains("notification_panel") ||
                        idName.contains("qs_frame")
                    )
                ) {
                    shadeOverlayIdx = i
                }
            }
            if (statusBarIdx >= 0) {
                insertIdx = (statusBarIdx + 1).coerceAtMost(root.childCount)
                if (shadeOverlayIdx in (statusBarIdx + 1) until insertIdx) {
                    insertIdx = shadeOverlayIdx
                }
            }

            val density = ctx.resources.displayMetrics.density.coerceAtLeast(1f)
            host.translationZ = 4f * density

            if (insertIdx in 0..root.childCount) {
                root.addView(host, insertIdx, lp)
            } else {
                root.addView(host, lp)
            }

            islandHostRootRef = WeakReference(root)
            if (isPrimaryShade) islandHostIsPrimaryShade = true
            mgr.attachToHostContainer(host)
            Log.i(TAG, "IslandHostContainer embedded into ${root.javaClass.simpleName} (primary=$isPrimaryShade, idx=$insertIdx)")
        }.onFailure { err ->
            Log.w(TAG, "attachIslandHostToRoot failed: ${err.message}")
        }
    }

    /**
     * Синхронизация видимости острова со шторкой уведомлений / Quick Settings
     * через ShadeExpansionStateManager и NotificationPanelViewController.
     */
    private fun installShadeExpansionHooks(loader: ClassLoader) {
        var hooked = 0
        val mgrClasses = listOf(
            "com.android.systemui.shade.ShadeExpansionStateManager",
            "com.android.systemui.statusbar.phone.panelstate.PanelExpansionStateManager"
        )
        for (clsName in mgrClasses) {
            val cls = runCatching { loader.loadClass(clsName) }.getOrNull() ?: continue
            for (m in cls.declaredMethods) {
                if (m.name != "onPanelExpansionChanged" && m.name != "updateState") continue
                val pTypes = m.parameterTypes
                val floatIdx = pTypes.indexOfFirst { it == Float::class.javaPrimitiveType || it == Float::class.java }
                if (floatIdx < 0) continue
                runCatching {
                    m.isAccessible = true
                    hook(m).intercept { chain ->
                        val res = chain.proceed()
                        val frac = (chain.args.getOrNull(floatIdx) as? Number)?.toFloat()
                        if (frac != null && frac.isFinite()) {
                            windowMgr?.setShadeExpansion(frac)
                        }
                        res
                    }
                    hooked++
                }
            }
        }

        val npvcClasses = listOf(
            "com.android.systemui.shade.NotificationPanelViewController",
            "com.android.systemui.statusbar.phone.NotificationPanelViewController"
        )
        for (clsName in npvcClasses) {
            val cls = runCatching { loader.loadClass(clsName) }.getOrNull() ?: continue
            for (m in cls.declaredMethods) {
                if (m.name != "setQsExpansion" && m.name != "onPanelExpansionChanged" && m.name != "setExpandedFraction") continue
                val pTypes = m.parameterTypes
                val floatIdx = pTypes.indexOfFirst { it == Float::class.javaPrimitiveType || it == Float::class.java }
                if (floatIdx < 0) continue
                runCatching {
                    m.isAccessible = true
                    hook(m).intercept { chain ->
                        val res = chain.proceed()
                        val raw = (chain.args.getOrNull(floatIdx) as? Number)?.toFloat()
                        if (raw != null && raw.isFinite()) {
                            val frac = if (m.name == "setQsExpansion" && raw > 1f) {
                                // setQsExpansion может передавать высоту в пикселях — нормализуем безопасно
                                (raw / 600f).coerceIn(0f, 1f)
                            } else {
                                raw.coerceIn(0f, 1f)
                            }
                            windowMgr?.setShadeExpansion(frac)
                        }
                        res
                    }
                    hooked++
                }
            }
        }
        Log.i(TAG, "Shade expansion sync hooks attached: $hooked")
    }

    private fun extractControllerView(controller: Any): View? {
        var c: Class<*>? = controller.javaClass
        while (c != null) {
            for (fname in listOf("mView", "header", "mHeader")) {
                val f = runCatching { c.getDeclaredField(fname) }.getOrNull() ?: continue
                val v = runCatching {
                    f.isAccessible = true
                    f.get(controller) as? View
                }.getOrNull()
                if (v != null) return v
            }
            c = c.superclass
        }
        return null
    }

    private fun hookViewControllerField(loader: ClassLoader, className: String): Int {
        val cls = runCatching { loader.loadClass(className) }.getOrNull() ?: return 0
        var count = 0
        for (ctor in cls.declaredConstructors) {
            runCatching {
                ctor.isAccessible = true
                hook(ctor).intercept { chain ->
                    val res = chain.proceed()
                    val obj = chain.thisObject
                    if (obj != null) {
                        main.post {
                            extractControllerView(obj)?.let { registerStatusBarView(it, isFallback = false) }
                        }
                    }
                    res
                }
                count++
            }
        }
        for (m in cls.declaredMethods) {
            if (m.parameterTypes.isEmpty() && (m.name == "onViewAttached" || m.name == "onInit" || m.name == "updateVisibility")) {
                runCatching {
                    m.isAccessible = true
                    hook(m).intercept { chain ->
                        val res = chain.proceed()
                        val obj = chain.thisObject
                        if (obj != null) {
                            main.post {
                                extractControllerView(obj)?.let { registerStatusBarView(it, isFallback = false) }
                            }
                        }
                        res
                    }
                    count++
                }
            }
        }
        return count
    }

    private fun scanAndRegisterShadeHeaders(root: View) {
        val res = root.resources ?: return
        val pkg = root.context?.packageName ?: SYSTEMUI_PKG
        val candidateIds = listOf(
            "split_shade_status_bar",
            "combined_qs_header",
            "quick_qs_status_icons",
            "shade_header_system_icons",
            "header"
        )
        for (idName in candidateIds) {
            val id = runCatching { res.getIdentifier(idName, "id", pkg) }.getOrDefault(0)
            if (id != 0) {
                val found = runCatching { root.findViewById<View>(id) }.getOrNull()
                if (found != null && found !== root) {
                    // Защита от случайного захвата контейнера с тайлами — берём только узкую шапку (<= 320px или известные ID статус-бара)
                    val isKnownSb = idName != "header" || found.javaClass.simpleName.contains("Header", ignoreCase = true)
                    if (isKnownSb) {
                        registerStatusBarView(found, isFallback = false)
                    }
                }
            }
        }
        applyCutoutSpacerPadding(root)
    }

    private fun hookStatusBarViewClass(loader: ClassLoader, className: String, isFallback: Boolean): Int {
        val cls = runCatching { loader.loadClass(className) }.getOrNull() ?: return 0
        var count = 0
        for (ctor in cls.declaredConstructors) {
            runCatching {
                ctor.isAccessible = true
                hook(ctor).intercept { chain ->
                    val res = chain.proceed()
                    val v = chain.thisObject as? View
                    if (v != null) main.post { registerStatusBarView(v, isFallback) }
                    res
                }
                count++
            }
        }
        for (m in cls.declaredMethods) {
            if (m.parameterTypes.isEmpty() && (m.name == "onFinishInflate" || m.name == "onAttachedToWindow")) {
                runCatching {
                    m.isAccessible = true
                    hook(m).intercept { chain ->
                        val res = chain.proceed()
                        val v = chain.thisObject as? View
                        if (v != null) main.post { registerStatusBarView(v, isFallback) }
                        res
                    }
                    count++
                }
            }
        }
        return count
    }

    private fun registerStatusBarView(view: View, isFallback: Boolean) {
        val map = if (isFallback) fallbackStatusBarViews else primaryStatusBarViews
        if (!map.containsKey(view)) {
            map[view] = null
        }
        // Если появились основные PhoneStatusBarView — отпускаем fallback-окно
        if (!isFallback && fallbackStatusBarViews.isNotEmpty()) {
            detachPreDrawListeners(fallbackStatusBarViews)
            for (fb in fallbackStatusBarViews.keys.toList()) {
                runCatching { fb.alpha = 1f }
            }
        }
        if (!isFallback) {
            applyCutoutSpacerPadding(view)
        }
        // Не скрываем fallback-окно, если уже есть primary statusbar views (иначе StatusBarWindowView залипнет на alpha=0)
        if (isFallback && primaryStatusBarViews.isNotEmpty()) return
        if (sbTargetHidden || sbAnimator?.isRunning == true) {
            ensurePreDrawGuard(view, map)
            runCatching { view.alpha = currentSbAlpha }
        }
    }

    private val originalSpacerWidths = WeakHashMap<View, Int>()

    private fun desiredCutoutSpacerWidthPx(view: View): Int {
        val cfg = FluidConfig.current
        if (!cfg.enabled || !cfg.alwaysShowIdlePill) return 0
        val dm = runCatching { view.resources.displayMetrics }.getOrNull() ?: return 0
        if (dm.widthPixels > dm.heightPixels) return 0
        return TapasDeviceProfile.ptToPx(64f, dm.widthPixels).toInt()
    }

    private fun enforceCutoutSpacerWidth(spacer: View, targetW: Int) {
        runCatching {
            if (targetW <= 0) {
                var changed = false
                if (spacer.minimumWidth != 0) {
                    spacer.minimumWidth = 0
                    changed = true
                }
                val origW = originalSpacerWidths.remove(spacer)
                val lp = spacer.layoutParams
                if (origW != null && lp != null && lp.width != origW) {
                    lp.width = origW
                    spacer.layoutParams = lp
                    changed = true
                }
                if (changed) spacer.requestLayout()
                return
            }
            var changed = false
            if (spacer.minimumWidth != targetW) {
                spacer.minimumWidth = targetW
                changed = true
            }
            val lp = spacer.layoutParams
            if (lp != null && lp.width >= 0 && lp.width < targetW) {
                if (!originalSpacerWidths.containsKey(spacer)) {
                    originalSpacerWidths[spacer] = lp.width
                }
                lp.width = targetW
                spacer.layoutParams = lp
                changed = true
            }
            if (changed) {
                spacer.requestLayout()
            }
        }
    }

    private fun applyCutoutSpacerPadding(root: View) {
        val res = root.resources ?: return
        val pkg = root.context?.packageName ?: SYSTEMUI_PKG
        val targetW = desiredCutoutSpacerWidthPx(root)
        val spacerIds = listOf(
            "cutout_space_view",
            "status_bar_cutout_space",
            "center_space",
            "shade_header_cutout_space",
            "cutout_space"
        )
        for (idName in spacerIds) {
            val id = runCatching { res.getIdentifier(idName, "id", pkg) }.getOrDefault(0)
            if (id == 0) continue
            val sp = runCatching { root.findViewById<View>(id) }.getOrNull() ?: continue
            if (sp === root) continue
            enforceCutoutSpacerWidth(sp, targetW)
            if (!guardedCutoutSpacers.containsKey(sp)) {
                val listener = View.OnLayoutChangeListener { v, left, _, right, _, _, _, _, _ ->
                    val want = desiredCutoutSpacerWidthPx(v)
                    if (want > 0 && (right - left) in 1 until want) {
                        v.post { enforceCutoutSpacerWidth(v, desiredCutoutSpacerWidthPx(v)) }
                    }
                }
                sp.addOnLayoutChangeListener(listener)
                guardedCutoutSpacers[sp] = listener
            }
        }
    }

    private fun refreshAllCutoutSpacers() {
        for (v in primaryStatusBarViews.keys.toList()) {
            applyCutoutSpacerPadding(v)
        }
        for (sp in guardedCutoutSpacers.keys.toList()) {
            enforceCutoutSpacerWidth(sp, desiredCutoutSpacerWidthPx(sp))
        }
    }

    private fun activeStatusBarMap(): WeakHashMap<View, ViewTreeObserver.OnPreDrawListener?> =
        if (primaryStatusBarViews.isNotEmpty()) primaryStatusBarViews else fallbackStatusBarViews

    private fun ensurePreDrawGuard(view: View, map: WeakHashMap<View, ViewTreeObserver.OnPreDrawListener?>) {
        if (map[view] != null || !view.isAttachedToWindow) return
        val vto = view.viewTreeObserver
        if (!vto.isAlive) return
        val ref = WeakReference(view)
        val listener = ViewTreeObserver.OnPreDrawListener {
            val v = ref.get() ?: return@OnPreDrawListener true
            if (sbTargetHidden || sbAnimator?.isRunning == true) {
                if (abs(v.alpha - currentSbAlpha) > 0.005f) {
                    v.alpha = currentSbAlpha
                }
            }
            true
        }
        runCatching {
            vto.addOnPreDrawListener(listener)
            map[view] = listener
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    runCatching {
                        if (v.viewTreeObserver.isAlive) v.viewTreeObserver.removeOnPreDrawListener(listener)
                    }
                    if (map[v] === listener) map[v] = null
                }
            })
        }
    }

    private fun detachPreDrawListeners(map: WeakHashMap<View, ViewTreeObserver.OnPreDrawListener?>) {
        for ((v, l) in map.entries.toList()) {
            if (l != null) {
                runCatching {
                    if (v.viewTreeObserver.isAlive) v.viewTreeObserver.removeOnPreDrawListener(l)
                }
                map[v] = null
            }
        }
    }

    private fun applyStatusBarAlpha(alpha: Float) {
        val map = activeStatusBarMap()
        for (v in map.keys.toList()) {
            runCatching {
                if (abs(v.alpha - alpha) > 0.003f) {
                    v.alpha = alpha
                }
            }
        }
    }

    private fun setStatusBarIconsHidden(islandVisible: Boolean) {
        val hide = islandVisible && FluidConfig.current.enabled && FluidConfig.current.hideStatusBarIcons
        main.post {
            val map = activeStatusBarMap()
            if (hide == sbTargetHidden && sbAnimator?.isRunning != true) {
                if (hide) {
                    for (v in map.keys.toList()) ensurePreDrawGuard(v, map)
                    applyStatusBarAlpha(0f)
                }
                return@post
            }
            sbTargetHidden = hide
            sbAnimator?.cancel()

            val target = if (hide) 0f else 1f
            if (hide) {
                for (v in map.keys.toList()) ensurePreDrawGuard(v, map)
            }

            if (abs(currentSbAlpha - target) <= 0.005f) {
                currentSbAlpha = target
                applyStatusBarAlpha(target)
                if (!hide) detachPreDrawListeners(map)
                return@post
            }

            val anim = ValueAnimator.ofFloat(currentSbAlpha, target).apply {
                duration = if (hide) 135L else 210L
                interpolator = DecelerateInterpolator(1.6f)
                addUpdateListener { va ->
                    currentSbAlpha = va.animatedValue as Float
                    applyStatusBarAlpha(currentSbAlpha)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (sbAnimator === animation) sbAnimator = null
                        if (!sbTargetHidden && currentSbAlpha >= 0.99f) {
                            currentSbAlpha = 1f
                            applyStatusBarAlpha(1f)
                            for (fb in fallbackStatusBarViews.keys.toList()) {
                                runCatching { fb.alpha = 1f }
                            }
                            detachPreDrawListeners(primaryStatusBarViews)
                            detachPreDrawListeners(fallbackStatusBarViews)
                        }
                    }
                })
            }
            sbAnimator = anim
            anim.start()
        }
    }

    // ── 5. Нативный Фонарик (CameraManager.TorchCallback) ────────────────────
    private fun installTorchWatcher(ctx: Context) {
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return
        cm.registerTorchCallback(object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                runCatching {
                    if (enabled) {
                        torchCameraId = cameraId
                        torchEnabledNow = true
                        controlCenterMgr?.updateTorchState(cameraId, true)
                        publishPrivacyState()
                        if (!FluidConfig.current.enabled || !FluidConfig.current.showTorch) return@runCatching
                        windowMgr?.upsertLive(
                            FluidEvent(
                                key = KEY_TORCH,
                                type = FluidType.TORCH,
                                title = "Фонарик",
                                subtitle = "Включён · нажмите чтобы выключить",
                                badge = "Вкл",
                                accentColor = ColorOSAssets.COLOR_TORCH_AMBER,
                                persistent = true,
                                actions = listOf(
                                    FluidAction(
                                        label = "Выключить фонарик",
                                        style = 3,
                                        customActionId = "torch_off"
                                    )
                                )
                            )
                        )
                    } else {
                        if (torchCameraId == cameraId || torchCameraId == null) {
                            torchEnabledNow = false
                            controlCenterMgr?.updateTorchState(cameraId, false)
                            publishPrivacyState()
                            windowMgr?.removeByKey(KEY_TORCH)
                        }
                    }
                }.onFailure { Log.w(TAG, "onTorchModeChanged caught: ${it.message}") }
            }

            override fun onTorchModeUnavailable(cameraId: String) {
                runCatching {
                    if (torchCameraId == cameraId || torchCameraId == null) {
                        torchEnabledNow = false
                        controlCenterMgr?.updateTorchState(cameraId, false)
                        windowMgr?.removeByKey(KEY_TORCH)
                        publishPrivacyState()
                    }
                }.onFailure { Log.w(TAG, "onTorchModeUnavailable caught: ${it.message}") }
            }
        }, main)
        Log.i(TAG, "TorchCallback attached")
    }

    // ── 5б. iOS Dynamic Island индикаторы приватности (Камера + Микрофон) ────
    private fun installPrivacyWatcher(ctx: Context) {
        val cm = ctx.getSystemService(CameraManager::class.java)
        if (cm != null) {
            cm.registerAvailabilityCallback(object : CameraManager.AvailabilityCallback() {
                override fun onCameraUnavailable(cameraId: String) {
                    runCatching {
                        if (activeCameraIds.add(cameraId)) {
                            publishPrivacyState()
                        }
                    }
                }
                override fun onCameraAvailable(cameraId: String) {
                    runCatching {
                        if (activeCameraIds.remove(cameraId)) {
                            publishPrivacyState()
                        }
                    }
                }
            }, main)
        }

        val am = ctx.getSystemService(AudioManager::class.java)
        if (am != null) {
            runCatching {
                privacyMicActive = am.activeRecordingConfigurations.any { !it.isClientSilenced }
                publishPrivacyState()
            }
            am.registerAudioRecordingCallback(object : AudioManager.AudioRecordingCallback() {
                override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                    runCatching {
                        val activeNow = configs?.any { !it.isClientSilenced } == true
                        if (privacyMicActive != activeNow) {
                            privacyMicActive = activeNow
                            publishPrivacyState()
                        }
                    }
                }
            }, main)
        }
        Log.i(TAG, "iOS PrivacyWatcher (Camera + Mic) attached")
    }

    private fun publishPrivacyState() {
        if (systemUiPrivacyActive) return
        val camActive = activeCameraIds.any { id -> !(torchEnabledNow && id == torchCameraId) }
        windowMgr?.setPrivacyIndicators(camActive, privacyMicActive)
    }

    // ── 5в. Нативные контроллеры SystemUI (Этап 4: MediaDataManager, OngoingCall, PrivacyItem, Flashlight) ──

    private fun readReflectField(obj: Any, vararg names: String): Any? {
        for (name in names) {
            var c: Class<*>? = obj.javaClass
            while (c != null) {
                val f = runCatching { c.getDeclaredField(name) }.getOrNull()
                if (f != null) {
                    val v = runCatching {
                        f.isAccessible = true
                        f.get(obj)
                    }.getOrNull()
                    if (v != null) return v
                    break
                }
                c = c.superclass
            }
        }
        return null
    }

    private fun invokeZeroArgMethod(obj: Any, vararg names: String): Any? {
        for (name in names) {
            val m = runCatching { obj.javaClass.getMethod(name) }.getOrNull() ?: continue
            val v = runCatching { m.invoke(obj) }.getOrNull()
            if (v != null) return v
        }
        return null
    }

    private fun installSystemUiMediaDataManagerHook(loader: ClassLoader) {
        var hooked = 0
        val classes = listOf(
            "com.android.systemui.media.controls.domain.pipeline.MediaDataManager",
            "com.android.systemui.media.controls.pipeline.MediaDataManager",
            "com.android.systemui.media.MediaDataManager"
        )
        for (clsName in classes) {
            val cls = runCatching { loader.loadClass(clsName) }.getOrNull() ?: continue
            for (m in cls.declaredMethods) {
                if (m.name == "onMediaDataLoaded" || m.name == "notifyMediaDataLoaded") {
                    runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val res = chain.proceed()
                            runCatching { handleNativeMediaDataLoaded(chain.args) }
                            res
                        }
                        hooked++
                    }
                } else if (m.name == "onMediaDataRemoved" || m.name == "notifyMediaDataRemoved") {
                    runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val res = chain.proceed()
                            val removedKey = chain.args.firstOrNull { it is String } as? String
                            if (removedKey != null && removedKey == systemUiMediaKey) {
                                systemUiMediaKey = null
                                main.post {
                                    if (activeMediaController == null) {
                                        currentMediaEvent = null
                                        windowMgr?.updateMedia(null)
                                        controlCenterMgr?.notifyMediaUpdated()
                                        syncAudioSpectrumState()
                                    }
                                }
                            }
                            res
                        }
                        hooked++
                    }
                }
            }
        }
        Log.i(TAG, "SystemUI MediaDataManager hooks attached: $hooked")
    }

    private fun handleNativeMediaDataLoaded(args: List<Any?>) {
        val cfg = FluidConfig.current
        if (!cfg.enabled || !cfg.showMedia) return
        val key = args.firstOrNull { it is String } as? String
        val dataObj = args.firstOrNull { arg ->
            arg != null && arg.javaClass.name.contains("MediaData")
        } ?: return

        val active = (readReflectField(dataObj, "active") as? Boolean) ?: true
        if (!active) return

        val song = (readReflectField(dataObj, "song") as? CharSequence)?.toString()?.trim().orEmpty()
        val artist = (readReflectField(dataObj, "artist") as? CharSequence)?.toString()?.trim().orEmpty()
        val pkg = (readReflectField(dataObj, "packageName") as? String)?.trim()
        val playing = (readReflectField(dataObj, "isPlaying") as? Boolean)
            ?: (currentMediaEvent?.isPlaying == true)
        val clickIntent = readReflectField(dataObj, "clickIntent") as? PendingIntent
        val token = readReflectField(dataObj, "token") as? MediaSession.Token

        val ctx = sysCtx
        var artworkBmp: Bitmap? = null
        val artObj = readReflectField(dataObj, "artwork")
        if (artObj is Bitmap && !artObj.isRecycled) {
            artworkBmp = artObj
        } else if (artObj is android.graphics.drawable.Icon && ctx != null) {
            artworkBmp = runCatching {
                val d = artObj.loadDrawable(ctx)
                if (d is BitmapDrawable && d.bitmap != null && !d.bitmap.isRecycled) d.bitmap else null
            }.getOrNull()
        }

        if (song.isBlank() && artist.isBlank() && artworkBmp == null) return
        if (key != null) systemUiMediaKey = key

        main.post {
            val prev = currentMediaEvent
            if (token != null && ctx != null && activeMediaController?.sessionToken != token) {
                runCatching { activeMediaController = MediaController(ctx, token) }
            }
            val merged = FluidEvent(
                key = "media_active",
                type = FluidType.MEDIA,
                title = song.ifBlank { prev?.title ?: "Музыка" },
                subtitle = artist.ifBlank { prev?.subtitle ?: "" },
                packageName = pkg ?: prev?.packageName,
                accentColor = prev?.accentColor ?: ColorOSAssets.COLOR_RING_ACCENT,
                artwork = artworkBmp ?: prev?.artwork,
                icon = prev?.icon,
                isPlaying = playing,
                positionMs = prev?.positionMs ?: 0L,
                durationMs = prev?.durationMs ?: 0L,
                openIntent = clickIntent ?: prev?.openIntent,
                persistent = true
            )
            currentMediaEvent = merged
            isAudioFallbackMedia = false
            windowMgr?.updateMedia(merged)
            controlCenterMgr?.notifyMediaUpdated()
            syncAudioSpectrumState()
        }
    }

    private fun installOngoingCallControllerHook(loader: ClassLoader) {
        var hooked = 0
        val classes = listOf(
            "com.android.systemui.statusbar.phone.ongoingcall.OngoingCallController",
            "com.android.systemui.statusbar.phone.OngoingCallController"
        )
        for (clsName in classes) {
            val cls = runCatching { loader.loadClass(clsName) }.getOrNull() ?: continue
            for (m in cls.declaredMethods) {
                if (m.name == "updateChip" || m.name == "setCallNotificationInfo") {
                    runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val res = chain.proceed()
                            val ctrl = chain.thisObject
                            if (ctrl != null) {
                                runCatching { handleNativeOngoingCallUpdate(ctrl) }
                            }
                            res
                        }
                        hooked++
                    }
                } else if (m.name == "removeChip" || m.name == "tearDownChipView") {
                    runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val res = chain.proceed()
                            val key = systemUiCallKey
                            if (key != null) {
                                systemUiCallKey = null
                                main.post { windowMgr?.removeByKey(key) }
                            }
                            res
                        }
                        hooked++
                    }
                }
            }
        }
        Log.i(TAG, "SystemUI OngoingCallController hooks attached: $hooked")
    }

    private fun handleNativeOngoingCallUpdate(controller: Any) {
        val cfg = FluidConfig.current
        if (!cfg.enabled || !cfg.showCalls) return
        val info = readReflectField(controller, "callNotificationInfo", "mCallNotificationInfo") ?: return
        val isOngoing = (readReflectField(info, "isOngoing") as? Boolean) ?: true
        val key = (readReflectField(info, "key") as? String)?.takeIf { it.isNotBlank() } ?: "sysui_ongoing_call"
        val callStartTime = (readReflectField(info, "callStartTime") as? Number)?.toLong() ?: System.currentTimeMillis()
        val intent = readReflectField(info, "intent") as? PendingIntent

        if (!isOngoing) {
            if (systemUiCallKey == key) {
                systemUiCallKey = null
                main.post { windowMgr?.removeByKey(key) }
            }
            return
        }

        // Если notification hook уже опубликовал этот звонок с богатыми кнопками — не затираем его
        if (windowMgr?.hasLiveKey(key) == true) return
        systemUiCallKey = key
        main.post {
            windowMgr?.upsertLive(
                FluidEvent(
                    key = key,
                    type = FluidType.CALL,
                    title = "Активный вызов",
                    subtitle = "Нажмите чтобы вернуться",
                    accentColor = ColorOSAssets.COLOR_CALL_GREEN,
                    openIntent = intent,
                    persistent = true,
                    chronometerEnabled = callStartTime > 0L,
                    chronometerBaseEpochMs = callStartTime,
                    isIncomingCall = false
                )
            )
        }
    }

    private fun installPrivacyItemControllerHook(loader: ClassLoader) {
        var hooked = 0
        val cls = runCatching {
            loader.loadClass("com.android.systemui.privacy.PrivacyItemController")
        }.getOrNull() ?: return
        for (m in cls.declaredMethods) {
            if (m.name != "updateListAndNotifyChanges" && m.name != "notifyChanges") continue
            runCatching {
                m.isAccessible = true
                hook(m).intercept { chain ->
                    val res = chain.proceed()
                    val ctrl = chain.thisObject
                    if (ctrl != null) {
                        runCatching { handleNativePrivacyItems(ctrl) }
                    }
                    res
                }
                hooked++
            }
        }
        Log.i(TAG, "SystemUI PrivacyItemController hooks attached: $hooked")
    }

    private fun handleNativePrivacyItems(controller: Any) {
        val list = (invokeZeroArgMethod(controller, "getPrivacyList") as? List<*>)
            ?: (readReflectField(controller, "privacyList", "mPrivacyList") as? List<*>)
            ?: return
        var camActive = false
        var micActive = false
        for (item in list) {
            if (item == null) continue
            val pType = readReflectField(item, "privacyType")
                ?: invokeZeroArgMethod(item, "getPrivacyType")
                ?: continue
            val typeName = pType.toString()
            if (typeName.contains("CAMERA", ignoreCase = true)) camActive = true
            if (typeName.contains("MICROPHONE", ignoreCase = true)) micActive = true
        }
        systemUiPrivacyActive = true
        main.post {
            windowMgr?.setPrivacyIndicators(camActive, micActive)
        }
    }

    private fun installFlashlightControllerHook(loader: ClassLoader) {
        var hooked = 0
        val cls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.policy.FlashlightControllerImpl")
        }.getOrNull() ?: return
        for (m in cls.declaredMethods) {
            if (m.name != "dispatchModeChanged" && m.name != "setFlashlight") continue
            val pTypes = m.parameterTypes
            val boolIdx = pTypes.indexOfFirst { it == Boolean::class.javaPrimitiveType || it == Boolean::class.java }
            if (boolIdx < 0) continue
            runCatching {
                m.isAccessible = true
                hook(m).intercept { chain ->
                    val ctrl = chain.thisObject
                    if (ctrl != null) flashlightControllerRef = WeakReference(ctrl)
                    val res = chain.proceed()
                    if (m.name == "dispatchModeChanged") {
                        val enabled = chain.args.getOrNull(boolIdx) as? Boolean
                        if (enabled != null) {
                            main.post { handleNativeFlashlightState(enabled) }
                        }
                    }
                    res
                }
                hooked++
            }
        }
        Log.i(TAG, "SystemUI FlashlightControllerImpl hooks attached: $hooked")
    }

    private fun handleNativeFlashlightState(enabled: Boolean) {
        if (torchEnabledNow == enabled && (enabled == (windowMgr?.hasLiveKey(KEY_TORCH) == true))) return
        torchEnabledNow = enabled
        controlCenterMgr?.updateTorchState(torchCameraId ?: "0", enabled)
        publishPrivacyState()
        if (enabled) {
            if (!FluidConfig.current.enabled || !FluidConfig.current.showTorch) return
            windowMgr?.upsertLive(
                FluidEvent(
                    key = KEY_TORCH,
                    type = FluidType.TORCH,
                    title = "Фонарик",
                    subtitle = "Включён · нажмите чтобы выключить",
                    badge = "Вкл",
                    accentColor = ColorOSAssets.COLOR_TORCH_AMBER,
                    persistent = true,
                    actions = listOf(
                        FluidAction(
                            label = "Выключить фонарик",
                            style = 3,
                            customActionId = "torch_off"
                        )
                    )
                )
            )
        } else {
            windowMgr?.removeByKey(KEY_TORCH)
        }
    }

    // ── 5.5. Ранние хуки экрана блокировки (замок ДО разблокировки + открытие в момент анлока) ──
    private fun installKeyguardUnlockHooks(loader: ClassLoader) {
        var hooked = 0

        // 1) BiometricUnlockController: отпечаток / Face ID срабатывают ДО скрытия экрана блокировки
        val bioCls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.phone.BiometricUnlockController")
        }.getOrNull()
        if (bioCls != null) {
            for (m in bioCls.declaredMethods) {
                if (m.name == "startWakeAndUnlock" && m.parameterTypes.firstOrNull() == Int::class.javaPrimitiveType) {
                    runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val arg0 = chain.args.getOrNull(0) as? Int
                            val isUnlockMode = arg0 == 1 || arg0 == 2 || arg0 == 5 || arg0 == 6 || arg0 == 7 || arg0 == 8
                            if (isUnlockMode) {
                                main.post { triggerUnlockSuccess() }
                            }
                            chain.proceed()
                        }
                        hooked++
                    }
                }
            }
        }

        // 3) KeyguardViewMediator: PIN / графический ключ / свайп (вызывается ДО выхода с локскрина)
        val mediatorCls = runCatching {
            loader.loadClass("com.android.systemui.keyguard.KeyguardViewMediator")
        }.getOrNull()
        if (mediatorCls != null) {
            for (m in mediatorCls.declaredMethods) {
                when (m.name) {
                    "keyguardDone", "tryKeyguardDone" -> runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val arg0 = chain.args.getOrNull(0)
                            if (arg0 !is Boolean || arg0) {
                                main.post { triggerUnlockSuccess() }
                            }
                            chain.proceed()
                        }
                        hooked++
                    }
                    "startKeyguardExitAnimation", "handleStartKeyguardExitAnimation" -> runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            main.post { triggerUnlockSuccess() }
                            chain.proceed()
                        }
                        hooked++
                    }
                }
            }
        }

        // 4) KeyguardStateControllerImpl: точное отслеживание показа/скрытия экрана блокировки
        val kscCls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.policy.KeyguardStateControllerImpl")
        }.getOrNull()
        if (kscCls != null) {
            for (m in kscCls.declaredMethods) {
                when (m.name) {
                    "notifyKeyguardGoingAway" -> runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val goingAway = chain.args.getOrNull(0) as? Boolean ?: true
                            if (goingAway) {
                                main.post { triggerUnlockSuccess() }
                            }
                            chain.proceed()
                        }
                        hooked++
                    }
                    "notifyKeyguardState" -> {
                        if (m.parameterTypes.size >= 2 &&
                            m.parameterTypes[0] == Boolean::class.javaPrimitiveType &&
                            m.parameterTypes[1] == Boolean::class.javaPrimitiveType
                        ) {
                            runCatching {
                                m.isAccessible = true
                                hook(m).intercept { chain ->
                                    val showing = chain.args.getOrNull(0) as? Boolean ?: false
                                    val occluded = chain.args.getOrNull(1) as? Boolean ?: false
                                    val res = chain.proceed()
                                    main.post { handleKeyguardStateChanged(showing, occluded) }
                                    res
                                }
                                hooked++
                            }
                        }
                    }
                }
            }
        }

        // 5) StatusBarKeyguardViewManager: show / pre-hide / hide
        val sbkvmCls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager")
        }.getOrNull()
        if (sbkvmCls != null) {
            for (m in sbkvmCls.declaredMethods) {
                when (m.name) {
                    "show" -> runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            val res = chain.proceed()
                            main.post { handleKeyguardStateChanged(showing = true, occluded = false) }
                            res
                        }
                        hooked++
                    }
                    "hide", "startPreHideAnimation", "onKeyguardFadingAway" -> runCatching {
                        m.isAccessible = true
                        hook(m).intercept { chain ->
                            main.post { triggerUnlockSuccess() }
                            chain.proceed()
                        }
                        hooked++
                    }
                }
            }
        }

        Log.i(TAG, "Keyguard pre-unlock hooks attached: $hooked")
    }

    private fun handleKeyguardStateChanged(showing: Boolean, occluded: Boolean) {
        val wasShowing = keyguardShowingNow
        keyguardShowingNow = showing
        windowMgr?.setKeyguardLocked(showing)
        controlCenterMgr?.setKeyguardLocked(showing)
        if (showing && !occluded) {
            unlockCompletedThisWake = false
            if (screenOn) {
                showLockscreenLockedCapsule()
            }
        } else if (showing && occluded) {
            windowMgr?.removeByKey(KEY_UNLOCK)
        } else if (!showing) {
            if (wasShowing && !unlockCompletedThisWake) {
                triggerUnlockSuccess()
            }
        }
    }

    private fun showLockscreenLockedCapsule() {
        val cfg = FluidConfig.current
        if (!cfg.enabled || !cfg.showUnlockAnim || !cfg.showOnLockscreen) return
        if (!screenOn || unlockCompletedThisWake) return
        windowMgr?.upsertLive(
            FluidEvent(
                key = KEY_UNLOCK,
                type = FluidType.UNLOCK,
                title = "Заблокировано",
                accentColor = ColorOSAssets.COLOR_SUPERVOOC,
                persistent = true,
                isUnlocked = false
            )
        )
    }

    private fun triggerUnlockSuccess(ttlMs: Long = 680L) {
        if (!keyguardShowingNow && windowMgr?.hasLiveKey(KEY_UNLOCK) != true) return
        val cfg = FluidConfig.current
        if (!cfg.enabled || !cfg.showUnlockAnim) {
            windowMgr?.removeByKey(KEY_UNLOCK)
            return
        }
        if (unlockCompletedThisWake) return
        unlockCompletedThisWake = true
        keyguardShowingNow = false
        windowMgr?.setKeyguardLocked(false)
        controlCenterMgr?.setKeyguardLocked(false)
        windowMgr?.transitionUnlockToUnlocked(
            FluidEvent(
                key = KEY_UNLOCK,
                type = FluidType.UNLOCK,
                title = "Разблокировано",
                accentColor = ColorOSAssets.COLOR_SUPERVOOC,
                persistent = false,
                isUnlocked = true,
                ttlMs = ttlMs
            )
        )
    }

    private fun syncKeyguardState(ctx: Context) {
        val locked = runCatching {
            ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        }.getOrDefault(false)
        keyguardShowingNow = locked
        windowMgr?.setKeyguardLocked(locked)
        controlCenterMgr?.setKeyguardLocked(locked)
        if (locked && screenOn && !unlockCompletedThisWake) {
            showLockscreenLockedCapsule()
        } else if (!locked && windowMgr?.hasLiveKey(KEY_UNLOCK) == true) {
            windowMgr?.removeByKey(KEY_UNLOCK)
        }
    }

    // ── 6. Зарядка SuperVOOC, Звук, Bluetooth, Резервный детектор звонков ────
    @SuppressLint("MissingPermission")
    private fun registerReceivers(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java)
        lastRingerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                runCatching {
                    when (intent?.action) {
                        Intent.ACTION_BATTERY_CHANGED -> {
                            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                            val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
                            val prev = lastBatteryPlugged
                            lastBatteryPlugged = plugged
                            if (prev == 0 && plugged != 0) {
                                lastLowBatteryAlertPct = 100
                                windowMgr?.removeByKey("low_battery")
                                triggerChargingFlow(ctx, intent)
                            } else if (prev > 0 && plugged == 0) {
                                cancelChargingRefreshes()
                                windowMgr?.removeByKey("charging")
                            } else if (plugged != 0) {
                                refreshChargingWattsIfVisible(ctx, intent)
                            } else if (pct in 1..20 && FluidConfig.current.showLowBattery) {
                                val crossed20 = pct <= 20 && lastLowBatteryAlertPct > 20
                                val crossed10 = pct <= 10 && lastLowBatteryAlertPct > 10
                                if (crossed20 || crossed10) {
                                    lastLowBatteryAlertPct = pct
                                    showLowBatteryCapsule(ctx, pct)
                                }
                            } else if (pct > 25) {
                                lastLowBatteryAlertPct = 100
                            }
                        }
                        Intent.ACTION_POWER_CONNECTED -> {
                            val wasUnplugged = lastBatteryPlugged <= 0
                            lastBatteryPlugged = 1
                            lastLowBatteryAlertPct = 100
                            windowMgr?.removeByKey("low_battery")
                            if (wasUnplugged) {
                                triggerChargingFlow(ctx, null)
                            }
                        }
                        Intent.ACTION_POWER_DISCONNECTED -> {
                            lastBatteryPlugged = 0
                            cancelChargingRefreshes()
                            windowMgr?.removeByKey("charging")
                        }
                        AudioManager.RINGER_MODE_CHANGED_ACTION, ACTION_INTERNAL_RINGER -> {
                            if (!FluidConfig.current.enabled || !FluidConfig.current.showRinger) return@runCatching
                            val mode = intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, lastRingerMode)
                            if (mode == lastRingerMode) return@runCatching
                            lastRingerMode = mode
                            showRingerCapsule(mode)
                        }
                        BluetoothDevice.ACTION_ACL_CONNECTED -> {
                            val dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                            if (dev != null) showBluetoothCapsule(dev)
                        }
                        BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                        BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                            val st = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                            if (st == BluetoothProfile.STATE_CONNECTED) {
                                val dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                                if (dev != null) showBluetoothCapsule(dev)
                            }
                        }
                        ACTION_WIFI_AP_STATE_CHANGED -> {
                            if (!FluidConfig.current.enabled || !FluidConfig.current.showLiveUpdates) return@runCatching
                            val apState = intent.getIntExtra(EXTRA_WIFI_AP_STATE, -1)
                            if (apState == WIFI_AP_STATE_ENABLED) {
                                windowMgr?.upsertLive(
                                    FluidEvent(
                                        key = KEY_HOTSPOT,
                                        type = FluidType.HOTSPOT,
                                        title = "Точка доступа",
                                        subtitle = "Раздача Wi-Fi активна",
                                        badge = "Wi-Fi",
                                        accentColor = ColorOSAssets.COLOR_HOTSPOT_TEAL,
                                        persistent = true
                                    )
                                )
                            } else if (apState == 10 || apState == 11) {
                                windowMgr?.removeByKey(KEY_HOTSPOT)
                            }
                        }
                        Intent.ACTION_SCREEN_OFF -> {
                            screenOn = false
                            unlockCompletedThisWake = false
                            stopMediaTicker()
                            windowMgr?.setScreenInteractive(false)
                            windowMgr?.removeByKey(KEY_UNLOCK)
                            controlCenterMgr?.closePanelImmediate()
                            syncKeyguardState(ctx)
                            syncAudioSpectrumState()
                        }
                        Intent.ACTION_SCREEN_ON -> {
                            screenOn = true
                            windowMgr?.setScreenInteractive(true)
                            syncKeyguardState(ctx)
                            if (currentMediaEvent?.isPlaying == true && activeMediaController != null) {
                                startMediaTicker()
                            }
                            syncAudioSpectrumState()
                        }
                        Intent.ACTION_USER_PRESENT -> {
                            screenOn = true
                            windowMgr?.setScreenInteractive(true)
                            keyguardShowingNow = false
                            windowMgr?.setKeyguardLocked(false)
                            controlCenterMgr?.setKeyguardLocked(false)
                            syncAudioSpectrumState()
                            if (!unlockCompletedThisWake && windowMgr?.hasLiveKey(KEY_UNLOCK) == true) {
                                triggerUnlockSuccess(ttlMs = 520L)
                            } else {
                                windowMgr?.removeByKey(KEY_UNLOCK)
                            }
                        }
                        TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                            handleTelephonyStateChange(intent)
                        }
                        ColorOSAssets.ACTION_RELOAD -> {
                            val cfg = FluidConfig.reload(ctx)
                            windowMgr?.applyConfig(cfg)
                            controlCenterMgr?.applyConfig(cfg)
                            refreshAllCutoutSpacers()
                            syncKeyguardState(ctx)
                            publishPrivacyState()
                            if (!cfg.enabled || !cfg.showMedia || (!cfg.alwaysShowOnAudio && isAudioFallbackMedia)) {
                                clearMedia()
                            } else {
                                if (currentMediaEvent == null) refreshActiveMediaSessions()
                                syncAudioSpectrumState()
                            }
                        }
                        ColorOSAssets.ACTION_TEST -> {
                            val kind = intent.getStringExtra("kind") ?: "notif"
                            handleTestBroadcast(ctx, kind)
                        }
                    }
                }.onFailure { Log.w(TAG, "BroadcastReceiver onReceive caught: ${it.message}") }
            }
        }

        val filter = IntentFilter().apply {
            addAction(ACTION_WIFI_AP_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(ACTION_INTERNAL_RINGER)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            addAction(ColorOSAssets.ACTION_RELOAD)
            addAction(ColorOSAssets.ACTION_TEST)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, filter)
        }
    }

    private fun cancelTelephonyFallback() {
        telephonyFallbackTask?.let { main.removeCallbacks(it) }
        telephonyFallbackTask = null
    }

    @Suppress("DEPRECATION")
    private fun handleTelephonyStateChange(intent: Intent) {
        if (!FluidConfig.current.enabled || !FluidConfig.current.showCalls) return
        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        when (state) {
            TelephonyManager.EXTRA_STATE_IDLE -> {
                cancelTelephonyFallback()
                windowMgr?.removeByKey(KEY_CALL_FALLBACK)
                syncAudioSpectrumState()
            }
            TelephonyManager.EXTRA_STATE_RINGING, TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                val incoming = (state == TelephonyManager.EXTRA_STATE_RINGING)
                val num = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.takeIf { it.isNotBlank() }
                cancelTelephonyFallback()
                val task = Runnable {
                    // Запускаем резервную карточку звонка только если звонилка сама не прислала Call-уведомление
                    if (activeCallNotifKeys.isEmpty()) {
                        windowMgr?.upsertLive(
                            FluidEvent(
                                key = KEY_CALL_FALLBACK,
                                type = FluidType.CALL,
                                title = num ?: if (incoming) "Входящий звонок" else "Телефонный звонок",
                                subtitle = if (incoming) "Входящий вызов" else "Активный вызов",
                                packageName = "com.google.android.dialer",
                                accentColor = ColorOSAssets.COLOR_CALL_GREEN,
                                persistent = true,
                                chronometerEnabled = !incoming,
                                chronometerBaseEpochMs = if (incoming) 0L else System.currentTimeMillis(),
                                isIncomingCall = incoming
                            )
                        )
                        syncAudioSpectrumState()
                    }
                }
                telephonyFallbackTask = task
                main.postDelayed(task, 350L)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun showBluetoothCapsule(device: BluetoothDevice) {
        if (!FluidConfig.current.enabled || !FluidConfig.current.showBluetooth) return
        val now = SystemClock.elapsedRealtime()
        val addr = runCatching { device.address }.getOrNull()
        if (addr != null && addr == lastBtAddr && now - lastBtToastMs < 4000L) return
        lastBtAddr = addr
        lastBtToastMs = now

        val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Bluetooth"
        val batPct = runCatching {
            val m = BluetoothDevice::class.java.getMethod("getBatteryLevel")
            (m.invoke(device) as? Int)?.takeIf { it in 0..100 } ?: -1
        }.getOrDefault(-1)

        windowMgr?.showTransient(
            FluidEvent(
                key = "bluetooth_connect",
                type = FluidType.BLUETOOTH,
                title = name,
                subtitle = if (batPct >= 0) "Подключено · Заряд $batPct%" else "Устройство подключено",
                badge = if (batPct >= 0) "$batPct%" else "BT",
                accentColor = ColorOSAssets.COLOR_BT_BLUE,
                batteryPct = batPct.coerceAtLeast(0),
                ttlMs = 4200L
            )
        )
    }

    private fun triggerChargingFlow(ctx: Context, batteryIntent: Intent?) {
        cancelChargingRefreshes()
        showChargingCapsule(ctx, batteryIntent)
        for (delay in listOf(900L, 2000L, 3200L)) {
            val r = Runnable { refreshChargingWattsIfVisible(ctx, null) }
            chargingRefreshTasks.add(r)
            main.postDelayed(r, delay)
        }
    }

    private fun cancelChargingRefreshes() {
        chargingRefreshTasks.forEach { main.removeCallbacks(it) }
        chargingRefreshTasks.clear()
    }

    private fun buildChargingEvent(ctx: Context, batteryIntent: Intent?): FluidEvent {
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val sticky = batteryIntent ?: ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pctFromSticky = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
        val pct = (if (pctFromSticky in 1..100) pctFromSticky else bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 50)
            .coerceIn(1, 100)

        val rawLong = bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0L
        val rawCur = if (rawLong == Long.MIN_VALUE) 0.0 else abs(rawLong.toDouble())
        val voltMv = (sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 4000) ?: 4000).toDouble()

        // Автоопределение мкА vs мА без 1000x завышения trickle-токов (SM6225/tapas отдаёт uA)
        val curA = when {
            rawCur >= 100_000.0 -> rawCur / 1_000_000.0
            rawCur in 100.0..12_000.0 -> rawCur / 1_000.0
            else -> 0.0
        }
        val voltV = if (voltMv > 100.0) voltMv / 1000.0 else voltMv
        val watts = curA * voltV
        val wattsLabel = if (watts in 1.0..160.0) String.format(Locale.US, "%.1fW", watts) else "VOOC"

        val isPowerSave = runCatching {
            ctx.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true
        }.getOrDefault(false)

        return FluidEvent(
            key = "charging",
            type = FluidType.CHARGING,
            title = "Зарядка",
            batteryPct = pct,
            wattsLabel = wattsLabel,
            isLowPowerMode = isPowerSave,
            accentColor = if (isPowerSave) ColorOSAssets.COLOR_TORCH_AMBER else ColorOSAssets.COLOR_SUPERVOOC,
            ttlMs = 4200L
        )
    }

    private fun showChargingCapsule(ctx: Context, batteryIntent: Intent? = null) {
        if (!FluidConfig.current.enabled || !FluidConfig.current.showCharging) return
        windowMgr?.showTransient(buildChargingEvent(ctx, batteryIntent))
    }

    private fun showLowBatteryCapsule(ctx: Context, pct: Int) {
        if (!FluidConfig.current.enabled || !FluidConfig.current.showLowBattery) return
        val isLpm = runCatching {
            ctx.getSystemService(android.os.PowerManager::class.java)?.isPowerSaveMode == true
        }.getOrDefault(false)
        windowMgr?.showTransient(
            FluidEvent(
                key = "low_battery",
                type = FluidType.LOW_BATTERY,
                title = if (isLpm) "Энергосбережение" else "Заряд $pct%",
                subtitle = if (isLpm) "Режим энергосбережения активен" else "Осталось $pct% заряда аккумулятора",
                batteryPct = pct.coerceIn(1, 100),
                isLowPowerMode = isLpm,
                accentColor = if (isLpm) ColorOSAssets.COLOR_TORCH_AMBER else ColorOSAssets.COLOR_CALL_RED,
                ttlMs = 4600L
            )
        )
    }

    private fun showUnlockDemoSequence() {
        demoUnlockTask?.let { main.removeCallbacks(it) }
        windowMgr?.upsertLive(
            FluidEvent(
                key = KEY_UNLOCK,
                type = FluidType.UNLOCK,
                title = "Заблокировано",
                accentColor = ColorOSAssets.COLOR_SUPERVOOC,
                persistent = true,
                isUnlocked = false
            )
        )
        val task = Runnable {
            demoUnlockTask = null
            windowMgr?.transitionUnlockToUnlocked(
                FluidEvent(
                    key = KEY_UNLOCK,
                    type = FluidType.UNLOCK,
                    title = "Разблокировано",
                    accentColor = ColorOSAssets.COLOR_SUPERVOOC,
                    persistent = false,
                    isUnlocked = true,
                    ttlMs = 720L
                )
            )
        }
        demoUnlockTask = task
        main.postDelayed(task, 650L)
    }

    private fun refreshChargingWattsIfVisible(ctx: Context, batteryIntent: Intent?) {
        val cur = windowMgr?.view?.currentEvent() ?: return
        if (cur.key == "charging" && windowMgr?.view?.currentMode() != FluidMode.HIDDEN) {
            windowMgr?.updateTransientInPlace(buildChargingEvent(ctx, batteryIntent))
        }
    }

    private fun showRingerCapsule(mode: Int) {
        val (title, color) = when (mode) {
            AudioManager.RINGER_MODE_SILENT -> "Без звука" to Color.parseColor("#FF453A")
            AudioManager.RINGER_MODE_VIBRATE -> "Вибрация" to Color.parseColor("#FF9F0A")
            else -> "Звонок" to Color.parseColor("#2CE574")
        }
        windowMgr?.showTransient(
            FluidEvent(
                key = "ringer",
                type = FluidType.RINGER,
                title = title,
                accentColor = color,
                ringerMode = mode,
                ttlMs = 2400L
            )
        )
    }

    private fun handleTestBroadcast(ctx: Context, kind: String) {
        val now = System.currentTimeMillis()
        when (kind) {
            "media" -> {
                stopMediaTicker()
                activeMediaController = null
                isAudioFallbackMedia = false
                val ev = FluidEvent(
                    key = "media_active",
                    type = FluidType.MEDIA,
                    title = "Midnight City",
                    subtitle = "M83",
                    packageName = ColorOSAssets.MODULE_PKG,
                    accentColor = Color.parseColor("#38BDF8"),
                    isPlaying = true,
                    positionMs = 82_000L,
                    durationMs = 243_000L,
                    persistent = true
                )
                currentMediaEvent = ev
                windowMgr?.updateMedia(ev)
                controlCenterMgr?.notifyMediaUpdated()
                syncAudioSpectrumState()
            }
            "call" -> {
                windowMgr?.upsertLive(
                    FluidEvent(
                        key = "demo_call",
                        type = FluidType.CALL,
                        title = "Алексей",
                        subtitle = "Активный вызов · 4G HD",
                        packageName = ColorOSAssets.MODULE_PKG,
                        accentColor = ColorOSAssets.COLOR_CALL_GREEN,
                        persistent = true,
                        chronometerEnabled = true,
                        chronometerBaseEpochMs = now - 37_000L,
                        isIncomingCall = false,
                        actions = listOf(
                            FluidAction("Микрофон", style = 0, customActionId = "demo_toggle_pause"),
                            FluidAction("Завершить", style = 2, customActionId = "demo_dismiss")
                        )
                    )
                )
            }
            "timer" -> {
                windowMgr?.upsertLive(
                    FluidEvent(
                        key = "demo_timer",
                        type = FluidType.TIMER,
                        title = "Таймер",
                        subtitle = "Обратный отсчёт",
                        packageName = ColorOSAssets.MODULE_PKG,
                        accentColor = ColorOSAssets.COLOR_TIMER_ORANGE,
                        persistent = true,
                        chronometerEnabled = true,
                        chronometerCountDown = true,
                        chronometerBaseEpochMs = now + 185_000L,
                        isStopwatch = false,
                        actions = listOf(
                            FluidAction("Пауза", style = 3, customActionId = "demo_toggle_pause"),
                            FluidAction("Стоп", style = 2, customActionId = "demo_dismiss")
                        )
                    )
                )
            }
            "stopwatch" -> {
                windowMgr?.upsertLive(
                    FluidEvent(
                        key = "demo_stopwatch",
                        type = FluidType.TIMER,
                        title = "Секундомер",
                        subtitle = "Идёт отсчёт",
                        packageName = ColorOSAssets.MODULE_PKG,
                        accentColor = ColorOSAssets.COLOR_STOPWATCH_CYAN,
                        persistent = true,
                        chronometerEnabled = true,
                        chronometerCountDown = false,
                        chronometerBaseEpochMs = now - 42_000L,
                        isStopwatch = true,
                        actions = listOf(
                            FluidAction("Пауза", style = 3, customActionId = "demo_toggle_pause"),
                            FluidAction("Сброс", style = 2, customActionId = "demo_dismiss")
                        )
                    )
                )
            }
            "record" -> {
                windowMgr?.upsertLive(
                    FluidEvent(
                        key = "demo_record",
                        type = FluidType.RECORDING,
                        title = "Запись экрана",
                        subtitle = "1080p · 60 FPS",
                        packageName = ColorOSAssets.MODULE_PKG,
                        accentColor = ColorOSAssets.COLOR_RECORD_RED,
                        persistent = true,
                        chronometerEnabled = true,
                        chronometerBaseEpochMs = now - 14_000L,
                        actions = listOf(
                            FluidAction("Остановить запись", style = 2, customActionId = "demo_dismiss")
                        )
                    )
                )
            }
            "bt" -> {
                windowMgr?.showTransient(
                    FluidEvent(
                        key = "bluetooth_connect",
                        type = FluidType.BLUETOOTH,
                        title = "Buds Pro 2",
                        subtitle = "Подключено · Заряд 86%",
                        badge = "86%",
                        accentColor = ColorOSAssets.COLOR_BT_BLUE,
                        batteryPct = 86,
                        ttlMs = 4200L
                    )
                )
            }
            "charge" -> showChargingCapsule(ctx)
            "low_battery" -> showLowBatteryCapsule(ctx, 18)
            "unlock" -> showUnlockDemoSequence()
            "ringer" -> {
                val nextMode = if (demoRingerSilent) {
                    AudioManager.RINGER_MODE_NORMAL
                } else {
                    AudioManager.RINGER_MODE_SILENT
                }
                demoRingerSilent = !demoRingerSilent
                showRingerCapsule(nextMode)
            }
            "stack" -> {
                stopMediaTicker()
                activeMediaController = null
                isAudioFallbackMedia = false
                val mediaEv = FluidEvent(
                    key = "media_active",
                    type = FluidType.MEDIA,
                    title = "Midnight City",
                    subtitle = "M83",
                    packageName = ColorOSAssets.MODULE_PKG,
                    accentColor = Color.parseColor("#38BDF8"),
                    isPlaying = true,
                    positionMs = 82_000L,
                    durationMs = 243_000L,
                    persistent = true
                )
                currentMediaEvent = mediaEv
                windowMgr?.updateMedia(mediaEv)
                controlCenterMgr?.notifyMediaUpdated()
                syncAudioSpectrumState()
                windowMgr?.upsertLive(
                    FluidEvent(
                        key = "demo_timer",
                        type = FluidType.TIMER,
                        title = "Таймер",
                        subtitle = "Тапни по капле справа чтобы сменить",
                        packageName = ColorOSAssets.MODULE_PKG,
                        accentColor = ColorOSAssets.COLOR_TIMER_ORANGE,
                        persistent = true,
                        chronometerEnabled = true,
                        chronometerCountDown = true,
                        chronometerBaseEpochMs = now + 185_000L,
                        isStopwatch = false,
                        actions = listOf(
                            FluidAction("Пауза", style = 3, customActionId = "demo_toggle_pause"),
                            FluidAction("Стоп", style = 2, customActionId = "demo_dismiss")
                        )
                    )
                )
            }
            "live_update" -> {
                windowMgr?.upsertLive(
                    FluidEvent(
                        key = "demo_live_update",
                        type = FluidType.LIVE_UPDATE,
                        title = "Яндекс Такси · В пути",
                        subtitle = "Kia K5 · A777AA · Прибудет через 3 мин",
                        badge = "3 мин",
                        shortCriticalText = "3 мин",
                        packageName = ColorOSAssets.MODULE_PKG,
                        accentColor = ColorOSAssets.COLOR_LIVE_MINT,
                        persistent = true,
                        progress = 68,
                        progressMax = 100,
                        progressSegments = listOf(
                            FluidSegment(35, ColorOSAssets.COLOR_LIVE_MINT),
                            FluidSegment(40, ColorOSAssets.COLOR_RING_ACCENT),
                            FluidSegment(25, ColorOSAssets.COLOR_TIMER_ORANGE)
                        ),
                        progressPoints = listOf(35, 75),
                        actions = listOf(
                            FluidAction("Позвонить", style = 1, customActionId = "demo_toggle_pause"),
                            FluidAction("Скрыть", style = 0, customActionId = "demo_dismiss")
                        )
                    )
                )
            }
            "hotspot" -> {
                windowMgr?.upsertLive(
                    FluidEvent(
                        key = KEY_HOTSPOT,
                        type = FluidType.HOTSPOT,
                        title = "Точка доступа",
                        subtitle = "5 ГГц · 2 устройства подключено",
                        badge = "2 устр.",
                        connectedDevices = 2,
                        packageName = ColorOSAssets.MODULE_PKG,
                        accentColor = ColorOSAssets.COLOR_HOTSPOT_TEAL,
                        persistent = true,
                        actions = listOf(
                            FluidAction("Отключить", style = 2, customActionId = "demo_dismiss")
                        )
                    )
                )
            }
            "privacy" -> {
                demoPrivacyClearTask?.let { main.removeCallbacks(it) }
                windowMgr?.setPrivacyIndicators(cameraActive = true, micActive = true)
                val task = Runnable {
                    demoPrivacyClearTask = null
                    publishPrivacyState()
                }
                demoPrivacyClearTask = task
                main.postDelayed(task, 5000L)
            }
            "torch" -> {
                windowMgr?.upsertLive(
                    FluidEvent(
                        key = KEY_TORCH,
                        type = FluidType.TORCH,
                        title = "Фонарик",
                        subtitle = "Включён · нажмите чтобы выключить",
                        badge = "Вкл",
                        accentColor = ColorOSAssets.COLOR_TORCH_AMBER,
                        persistent = true,
                        actions = listOf(
                            FluidAction("Выключить фонарик", style = 3, customActionId = "demo_dismiss")
                        )
                    )
                )
            }
            "control_center" -> {
                controlCenterMgr?.openPanel()
            }
            "clear" -> {
                demoPrivacyClearTask?.let { main.removeCallbacks(it) }
                demoPrivacyClearTask = null
                demoUnlockTask?.let { main.removeCallbacks(it) }
                demoUnlockTask = null
                windowMgr?.setPrivacyIndicators(cameraActive = false, micActive = false)
                controlCenterMgr?.closePanel()
                clearMedia()
                windowMgr?.clearAll()
            }
            else -> {
                val ic = runCatching { ctx.packageManager.getApplicationIcon(ColorOSAssets.MODULE_PKG) }.getOrNull()
                windowMgr?.showTransient(
                    FluidEvent(
                        key = "test_notif_${System.currentTimeMillis()}",
                        type = FluidType.NOTIFICATION,
                        title = "Fluid Cloud 17",
                        subtitle = "ColorOS 17 Liquid Acrylic, Android 17 Live Updates и 120 Гц салют без лагов!",
                        packageName = ColorOSAssets.MODULE_PKG,
                        icon = ic,
                        ttlMs = 5000L
                    )
                )
            }
        }
    }
}
