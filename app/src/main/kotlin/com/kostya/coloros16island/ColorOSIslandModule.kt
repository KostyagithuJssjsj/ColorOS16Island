package com.kostya.coloros16island

import android.app.Application
import android.app.Notification
import android.app.PendingIntent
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
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

class ColorOSIslandModule : XposedModule() {

    companion object {
        private const val TAG = "FluidCloud16"
        private const val SYSTEMUI_PKG = "com.android.systemui"
        private const val HEADSUP_TTL_MS = 15_000L
        private const val MAX_MEDIA_ART_CACHE = 8
    }

    private val main = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private var initialized = false
    private var sysCtx: Context? = null
    private var windowMgr: FluidWindowManager? = null
    @Volatile private var activityStarter: Any? = null

    private val takenNotifKeys = LinkedHashMap<String, Long>(256, 0.75f, true)
    private val recentNotifs = HashMap<String, Long>()
    private val notifMediaArtByPkg = LinkedHashMap<String, Bitmap>(16, 0.75f, true)
    private val chargingRefreshTasks = ArrayList<Runnable>()

    private var activeMediaController: MediaController? = null
    private var activeMediaCallback: MediaController.Callback? = null
    private var currentMediaEvent: FluidEvent? = null
    private var mediaTicker: Runnable? = null
    private var lastArtUri: String? = null
    private var cachedUriArt: Bitmap? = null
    private var lastRingerMode = -1

    override fun onPackageLoaded(param: PackageLoadedParam) {
        if (param.packageName != SYSTEMUI_PKG || !param.isFirstPackage) return
        Log.i(TAG, "ColorOS16Island loaded in $SYSTEMUI_PKG")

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
                    (chain.thisObject as? Application)?.let { safeBoot(it, loader) }
                    res
                }
                Log.i(TAG, "Armed on Application#attach")
            }.onFailure { Log.e(TAG, "Application#attach hook failed", it) }

            runCatching {
                val onCreate = appCls.getDeclaredMethod("onCreate")
                onCreate.isAccessible = true
                hook(onCreate).intercept { chain ->
                    val res = chain.proceed()
                    (chain.thisObject as? Application)?.let { safeBoot(it, loader) }
                    res
                }
                Log.i(TAG, "Armed on Application#onCreate")
            }.onFailure { Log.e(TAG, "Application#onCreate hook failed", it) }
        }

        runCatching {
            val sysAppCls = loader.loadClass("com.android.systemui.SystemUIApplication")
            val onCreate = sysAppCls.getDeclaredMethod("onCreate")
            onCreate.isAccessible = true
            hook(onCreate).intercept { chain ->
                val res = chain.proceed()
                (chain.thisObject as? Application)?.let { safeBoot(it, loader) }
                res
            }
            Log.i(TAG, "Armed on SystemUIApplication#onCreate")
        }
    }

    private fun safeBoot(app: Application, loader: ClassLoader) {
        try {
            bootOnce(app, loader)
        } catch (t: Throwable) {
            Log.e(TAG, "bootOnce crashed", t)
        }
    }

    private fun bootOnce(app: Application, loader: ClassLoader) {
        if (initialized) return
        initialized = true
        sysCtx = app

        ColorOSAssets.loadFromModule(app)
        FluidConfig.reload(app)

        val mgr = FluidWindowManager(app)
        windowMgr = mgr

        mgr.onStartPendingIntentViaSystemUI = { pi ->
            startPendingIntentViaActivityStarter(pi)
        }
        mgr.view.onMediaPlayPause = {
            val ctrl = activeMediaController
            val playing = currentMediaEvent?.isPlaying == true
            if (ctrl != null) {
                if (playing) ctrl.transportControls.pause() else ctrl.transportControls.play()
            } else {
                currentMediaEvent?.let { ev ->
                    val toggled = ev.copy(isPlaying = !ev.isPlaying)
                    currentMediaEvent = toggled
                    mgr.updateMedia(toggled)
                }
            }
        }
        mgr.view.onMediaPrev = { activeMediaController?.transportControls?.skipToPrevious() }
        mgr.view.onMediaNext = { activeMediaController?.transportControls?.skipToNext() }
        mgr.view.onMediaSeek = { posMs ->
            activeMediaController?.transportControls?.seekTo(posMs)
            currentMediaEvent?.let { ev ->
                val updated = ev.copy(positionMs = posMs)
                currentMediaEvent = updated
                mgr.updateMedia(updated)
            }
        }

        runCatching { installActivityStarterHook(loader) }
            .onFailure { Log.w(TAG, "installActivityStarterHook failed: ${it.message}") }
        runCatching { installNotificationHooks(loader) }
            .onFailure { Log.e(TAG, "installNotificationHooks failed", it) }
        runCatching { installHeadsUpSuppressor(loader) }
            .onFailure { Log.e(TAG, "installHeadsUpSuppressor failed", it) }
        runCatching { installNativeMediaSessionWatcher(app) }
            .onFailure { Log.e(TAG, "installNativeMediaSessionWatcher failed", it) }
        runCatching { installFullscreenHook(loader) }
            .onFailure { Log.e(TAG, "installFullscreenHook failed", it) }
        runCatching { registerReceivers(app) }
            .onFailure { Log.e(TAG, "registerReceivers failed", it) }

        Log.i(TAG, "FluidCloud16 v2.1 booted OK (centerY=${FluidConfig.current.centerYPx}, pillH=${FluidConfig.current.pillHeightPx})")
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

    // ── 1. Уведомления + синхронная пометка для HeadsUpSuppressor ────────────
    private fun installNotificationHooks(loader: ClassLoader) {
        val classes = listOf(
            "com.android.systemui.statusbar.notification.collection.NotifCollection",
            "com.android.systemui.statusbar.notification.collection.NotifCollection\$1",
        ).mapNotNull { runCatching { loader.loadClass(it) }.getOrNull() }

        var postCount = 0
        var remCount = 0
        for (c in classes) {
            for (m in c.declaredMethods) {
                if (!m.parameterTypes.any { it == StatusBarNotification::class.java }) continue
                when (m.name) {
                    "onNotificationPosted", "postNotification" -> {
                        runCatching {
                            m.isAccessible = true
                            hook(m).intercept { chain ->
                                val sbn = chain.args.firstOrNull { it is StatusBarNotification } as? StatusBarNotification
                                if (sbn != null && isEligibleIslandNotif(sbn)) {
                                    markNotifTaken(sbn.key)
                                }
                                val res = chain.proceed()
                                if (sbn != null) main.post { handleNotificationPosted(sbn) }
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
                                if (sbn != null) main.post { handleNotificationRemoved(sbn) }
                                res
                            }
                            remCount++
                        }
                    }
                }
            }
        }
        Log.i(TAG, "Notif hooks attached: post=$postCount, remove=$remCount")
    }

    private fun isEligibleIslandNotif(sbn: StatusBarNotification): Boolean {
        val cfg = FluidConfig.current
        if (!cfg.enabled || !cfg.showNotif) return false
        val n = sbn.notification ?: return false
        if (n.extras?.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java) != null) return false
        if ((n.flags and Notification.FLAG_ONGOING_EVENT) != 0) return false
        if ((n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0) return false
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return false
        if (sbn.packageName == "android" || sbn.packageName == SYSTEMUI_PKG) return false
        val cat = n.category
        if (cat == Notification.CATEGORY_TRANSPORT || cat == Notification.CATEGORY_SERVICE ||
            cat == Notification.CATEGORY_PROGRESS || cat == Notification.CATEGORY_STATUS ||
            cat == Notification.CATEGORY_SYSTEM
        ) return false
        return true
    }

    private fun putMediaArtCache(pkg: String, bmp: Bitmap) {
        notifMediaArtByPkg[pkg] = bmp
        while (notifMediaArtByPkg.size > MAX_MEDIA_ART_CACHE) {
            val eldest = notifMediaArtByPkg.keys.firstOrNull() ?: break
            notifMediaArtByPkg.remove(eldest)
        }
    }

    private fun handleNotificationPosted(sbn: StatusBarNotification) {
        val cfg = FluidConfig.current
        if (!cfg.enabled) return
        val n = sbn.notification ?: return
        val ctx = sysCtx ?: return

        val mediaToken = n.extras?.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
        if (mediaToken != null) {
            runCatching {
                n.getLargeIcon()?.loadDrawable(ctx)?.let { d ->
                    drawableToBitmap(d)?.let { bmp -> putMediaArtCache(sbn.packageName, bmp) }
                }
            }
            if (cfg.showMedia) {
                runCatching {
                    val ctrl = MediaController(ctx, mediaToken)
                    if (activeMediaController?.sessionToken != mediaToken) {
                        attachMediaController(ctrl)
                    } else {
                        publishMediaFromController(ctrl)
                    }
                }
            }
            return
        }

        if (!isEligibleIslandNotif(sbn)) return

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

        val iconDrawable = runCatching {
            n.getLargeIcon()?.loadDrawable(ctx)
                ?: ctx.packageManager.getApplicationIcon(sbn.packageName)
        }.getOrNull()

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
                ttlMs = 4800L
            )
        )
    }

    private fun handleNotificationRemoved(sbn: StatusBarNotification) {
        synchronized(takenNotifKeys) { takenNotifKeys.remove(sbn.key) }
        recentNotifs.remove(sbn.key)
        windowMgr?.removeByKey(sbn.key)
        if (activeMediaController?.packageName == sbn.packageName) {
            val st = activeMediaController?.playbackState?.state
            if (st != PlaybackState.STATE_PLAYING && st != PlaybackState.STATE_BUFFERING) {
                clearMedia()
            }
        }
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

    // ── 2. Подавление дублей Heads-Up (HeadsUpManagerImpl) ───────────────────
    private fun installHeadsUpSuppressor(loader: ClassLoader) {
        val cls = runCatching {
            loader.loadClass("com.android.systemui.statusbar.notification.headsup.HeadsUpManagerImpl")
        }.getOrNull() ?: return

        val m = cls.declaredMethods.firstOrNull {
            it.name == "shouldHeadsUpBecomePinned" && it.parameterTypes.size == 1
        } ?: return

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
            Log.i(TAG, "HeadsUp suppressor attached")
        }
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

    // ── 3. Нативный MediaSessionManager + интерполяция времени + URI-обложки ─
    private fun installNativeMediaSessionWatcher(ctx: Context) {
        val msm = ctx.getSystemService(MediaSessionManager::class.java) ?: return
        val listener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            main.post { pickBestMediaController(controllers) }
        }
        runCatching {
            msm.addOnActiveSessionsChangedListener(listener, null, main)
            val initial = msm.getActiveSessions(null)
            pickBestMediaController(initial)
            Log.i(TAG, "Native MediaSessionManager watcher attached (initial=${initial.size})")
        }.onFailure {
            Log.w(TAG, "MediaSessionManager listener fallback: ${it.message}")
        }
    }

    private fun pickBestMediaController(controllers: List<MediaController>?) {
        if (!FluidConfig.current.enabled || !FluidConfig.current.showMedia) {
            clearMedia()
            return
        }
        if (controllers.isNullOrEmpty()) {
            clearMedia()
            return
        }
        val chosen = controllers.firstOrNull { isControllerPlaying(it) }
            ?: controllers.firstOrNull { it.metadata != null }
            ?: controllers.firstOrNull()

        if (chosen == null) {
            clearMedia()
            return
        }
        if (activeMediaController?.sessionToken != chosen.sessionToken) {
            attachMediaController(chosen)
        } else {
            publishMediaFromController(chosen)
        }
    }

    private fun attachMediaController(controller: MediaController) {
        detachCurrentControllerCallback()
        activeMediaController = controller

        val cb = object : MediaController.Callback() {
            override fun onPlaybackStateChanged(state: PlaybackState?) {
                main.post {
                    val st = state?.state ?: PlaybackState.STATE_NONE
                    if (st == PlaybackState.STATE_STOPPED || st == PlaybackState.STATE_NONE) {
                        clearMedia()
                    } else {
                        publishMediaFromController(controller)
                    }
                }
            }

            override fun onMetadataChanged(metadata: MediaMetadata?) {
                main.post { publishMediaFromController(controller) }
            }

            override fun onSessionDestroyed() {
                main.post {
                    if (activeMediaController?.sessionToken == controller.sessionToken) {
                        clearMedia()
                    }
                }
            }
        }
        activeMediaCallback = cb
        runCatching { controller.registerCallback(cb, main) }
        Log.i(TAG, "MediaSession attached: pkg=${controller.packageName}")
        publishMediaFromController(controller)
    }

    private fun detachCurrentControllerCallback() {
        val prev = activeMediaController
        val cb = activeMediaCallback
        if (prev != null && cb != null) {
            runCatching { prev.unregisterCallback(cb) }
        }
        activeMediaCallback = null
    }

    private fun isControllerPlaying(c: MediaController): Boolean {
        val st = c.playbackState?.state
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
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
        if (!FluidConfig.current.enabled || !FluidConfig.current.showMedia) return
        val pb = controller.playbackState
        val state = pb?.state ?: PlaybackState.STATE_NONE
        if (state == PlaybackState.STATE_STOPPED || state == PlaybackState.STATE_NONE) {
            clearMedia()
            return
        }

        val ctx = sysCtx
        val meta = controller.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() }
            ?: ctx?.let { appLabel(it, controller.packageName) }
            ?: return

        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)?.takeIf { it.isNotBlank() }
            ?: ""

        var artBmp = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)

        if (artBmp == null && ctx != null && meta != null) {
            val uriStr = meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?: meta.getString(MediaMetadata.METADATA_KEY_ART_URI)
                ?: meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
            if (!uriStr.isNullOrBlank()) {
                if (uriStr == lastArtUri && cachedUriArt != null) {
                    artBmp = cachedUriArt
                } else {
                    lastArtUri = uriStr
                    bgExecutor.execute {
                        val loaded = decodeSampledArtwork(ctx, Uri.parse(uriStr), 256)
                        if (loaded != null) {
                            main.post {
                                cachedUriArt = loaded
                                if (activeMediaController?.sessionToken == controller.sessionToken) {
                                    currentMediaEvent?.let { cur ->
                                        val updated = cur.copy(
                                            artwork = loaded,
                                            accentColor = ColorOSAssets.extractAccentColor(loaded)
                                        )
                                        currentMediaEvent = updated
                                        windowMgr?.updateMedia(updated)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (artBmp == null) {
            artBmp = notifMediaArtByPkg[controller.packageName]
                ?: ctx?.let { drawableToBitmap(runCatching { it.packageManager.getApplicationIcon(controller.packageName) }.getOrNull()) }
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
            packageName = controller.packageName,
            accentColor = accent,
            artwork = artBmp,
            isPlaying = playing,
            positionMs = pos,
            durationMs = duration,
            openIntent = controller.sessionActivity,
            persistent = true
        )
        currentMediaEvent = ev
        windowMgr?.updateMedia(ev)
        if (playing) startMediaTicker() else stopMediaTicker()
    }

    private fun clearMedia() {
        stopMediaTicker()
        detachCurrentControllerCallback()
        activeMediaController = null
        currentMediaEvent = null
        lastArtUri = null
        cachedUriArt = null
        windowMgr?.updateMedia(null)
    }

    private fun startMediaTicker() {
        stopMediaTicker()
        val task = object : Runnable {
            override fun run() {
                val ctrl = activeMediaController ?: return
                val ev = currentMediaEvent ?: return
                val st = ctrl.playbackState
                val playing = st?.state == PlaybackState.STATE_PLAYING
                val pos = computeRealPosition(st, ev.durationMs)
                val updated = ev.copy(isPlaying = playing, positionMs = pos)
                currentMediaEvent = updated
                windowMgr?.updateMedia(updated)
                if (playing) main.postDelayed(this, 1000L)
            }
        }
        mediaTicker = task
        main.postDelayed(task, 1000L)
    }

    private fun stopMediaTicker() {
        mediaTicker?.let { main.removeCallbacks(it) }
        mediaTicker = null
    }

    private fun appLabel(ctx: Context, pkg: String): String = runCatching {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        ctx.packageManager.getApplicationLabel(ai).toString()
    }.getOrDefault(pkg)

    private fun drawableToBitmap(d: Drawable?): Bitmap? {
        if (d == null) return null
        if (d is BitmapDrawable && d.bitmap != null) return d.bitmap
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
                chain.proceed()
            }
            Log.i(TAG, "Fullscreen hook attached")
        }
    }

    // ── 5. Зарядка SuperVOOC (точный ток в мкА + отмена таймеров) и звук ─────
    private fun registerReceivers(ctx: Context) {
        val am = ctx.getSystemService(AudioManager::class.java)
        lastRingerMode = am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_POWER_CONNECTED -> {
                        cancelChargingRefreshes()
                        showChargingCapsule(ctx)
                        for (delay in listOf(900L, 2000L, 3200L)) {
                            val r = Runnable { refreshChargingWattsIfVisible(ctx) }
                            chargingRefreshTasks.add(r)
                            main.postDelayed(r, delay)
                        }
                    }
                    Intent.ACTION_POWER_DISCONNECTED -> {
                        cancelChargingRefreshes()
                        windowMgr?.removeByKey("charging")
                    }
                    AudioManager.RINGER_MODE_CHANGED_ACTION -> {
                        if (!FluidConfig.current.enabled || !FluidConfig.current.showRinger) return
                        val mode = intent.getIntExtra(AudioManager.EXTRA_RINGER_MODE, lastRingerMode)
                        if (mode == lastRingerMode) return
                        lastRingerMode = mode
                        showRingerCapsule(mode)
                    }
                    ColorOSAssets.ACTION_RELOAD -> {
                        val cfg = FluidConfig.reload(ctx)
                        windowMgr?.applyConfig(cfg)
                    }
                    ColorOSAssets.ACTION_TEST -> {
                        val kind = intent.getStringExtra("kind") ?: "notif"
                        handleTestBroadcast(ctx, kind)
                    }
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(ColorOSAssets.ACTION_RELOAD)
            addAction(ColorOSAssets.ACTION_TEST)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, filter)
        }
    }

    private fun cancelChargingRefreshes() {
        chargingRefreshTasks.forEach { main.removeCallbacks(it) }
        chargingRefreshTasks.clear()
    }

    private fun buildChargingEvent(ctx: Context): FluidEvent {
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.coerceIn(1, 100) ?: 50
        val curUa = abs(bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0L).toDouble()
        val sticky = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val voltMv = (sticky?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 4000) ?: 4000).toDouble()

        // На Android HAL (и tapas SM6225) CURRENT_NOW всегда в микроамперах (uA)
        val curA = curUa / 1_000_000.0
        val voltV = if (voltMv > 100.0) voltMv / 1000.0 else voltMv
        val watts = curA * voltV
        val wattsLabel = if (watts in 0.8..250.0) String.format(Locale.US, "%.1fW", watts) else "VOOC"

        return FluidEvent(
            key = "charging",
            type = FluidType.CHARGING,
            title = "Charging",
            batteryPct = pct,
            wattsLabel = wattsLabel,
            accentColor = ColorOSAssets.COLOR_SUPERVOOC,
            ttlMs = 4200L
        )
    }

    private fun showChargingCapsule(ctx: Context) {
        if (!FluidConfig.current.enabled || !FluidConfig.current.showCharging) return
        windowMgr?.showTransient(buildChargingEvent(ctx))
    }

    private fun refreshChargingWattsIfVisible(ctx: Context) {
        val cur = windowMgr?.view?.currentEvent() ?: return
        if (cur.key == "charging" && windowMgr?.view?.currentMode() != FluidMode.HIDDEN) {
            windowMgr?.view?.updateInPlace(buildChargingEvent(ctx))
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
        when (kind) {
            "media" -> {
                val ev = FluidEvent(
                    key = "media_demo",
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
            }
            "charge" -> showChargingCapsule(ctx)
            "ringer" -> showRingerCapsule(AudioManager.RINGER_MODE_VIBRATE)
            "clear" -> {
                clearMedia()
                windowMgr?.clearAll()
            }
            else -> {
                val ic = runCatching { ctx.packageManager.getApplicationIcon(ColorOSAssets.MODULE_PKG) }.getOrNull()
                windowMgr?.showTransient(
                    FluidEvent(
                        key = "test_notif_${System.currentTimeMillis()}",
                        type = FluidType.NOTIFICATION,
                        title = "Telegram",
                        subtitle = "Тест v2.1: тап раскрывает карточку и открывает приложение!",
                        packageName = ColorOSAssets.MODULE_PKG,
                        icon = ic,
                        ttlMs = 5000L
                    )
                )
            }
        }
    }
}
