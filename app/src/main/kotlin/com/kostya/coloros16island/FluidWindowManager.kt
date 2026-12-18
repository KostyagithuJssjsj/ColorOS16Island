package com.kostya.coloros16island

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.kostya.coloros16island.island.IslandHostContainer
import com.kostya.coloros16island.island.IslandSlotController
import java.util.concurrent.ConcurrentHashMap

class FluidWindowManager(private val context: Context) {

    companion object {
        private const val TAG = "FluidCloud16"
        private const val TYPE_NAVIGATION_BAR_PANEL = 2024
        private const val TYPE_STATUS_BAR_SUB_PANEL = 2017
        private const val TYPE_STATUS_BAR_ADDITIONAL = 2041
        private const val PRIVATE_FLAG_NO_MOVE_ANIMATION = 0x00000040
        private const val PRIVATE_FLAG_TRUSTED_OVERLAY = 0x20000000
        private const val BAL_ALLOW_ALWAYS_API36 = 3
        private const val FULLSCREEN_DEBOUNCE_MS = 90L
        private const val MAX_TRANSIENT_STACK = 3
        @Volatile private var activeViewRef: java.lang.ref.WeakReference<View>? = null
    }

    private data class TimedTransient(
        var event: FluidEvent,
        var expiresAtMs: Long
    )

    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    val controller = IslandSlotController(context)
    val hostView: IslandHostContainer
        get() = controller.host

    var onStartPendingIntentViaSystemUI: ((PendingIntent) -> Boolean)? = null
    var onCustomAction: ((actionId: String, event: FluidEvent) -> Unit)? = null
    var onIslandVisibilityChanged: ((visible: Boolean) -> Unit)? = null
    var onMediaPlayPause: (() -> Unit)? = null
    var onMediaPrev: (() -> Unit)? = null
    var onMediaNext: (() -> Unit)? = null
    var onMediaSeek: ((Long) -> Unit)? = null

    private var params: WindowManager.LayoutParams? = null
    private var attached = false
    private var fullscreenHidden = false
    private var keyguardLocked = false
    private var controlCenterOpen = false
    private var shadeExpansion = 0f
    private var privacyCamActive = false
    private var privacyMicActive = false
    private var pendingFullscreenTask: Runnable? = null
    private var pendingBoundsTask: Runnable? = null
    private var lastReportedVisible = false

    // Единый стек живых активностей + потокобезопасный индекс ключей для hasLiveKey()
    private val liveActivities = LinkedHashMap<String, FluidEvent>()
    private val liveKeyIndex = ConcurrentHashMap.newKeySet<String>()
    private var pinnedLiveKey: String? = null

    // Стек временных уведомлений / зарядки / BT
    private val transientStack = ArrayList<TimedTransient>()
    private var ttlRunnable: Runnable? = null
    private val initRenderTask = Runnable { renderTopEvent(allowExpandIncoming = false) }

    init {
        hostView.visibility = View.INVISIBLE
        hostView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                attached = true
            }
            override fun onViewDetachedFromWindow(v: View) {
                attached = false
            }
        })
        controller.onRequestWindowBounds = { w, h, watchOutside, touchable ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                pendingBoundsTask?.let { main.removeCallbacks(it) }
                pendingBoundsTask = null
                updateWindowBounds(w, h, watchOutside, touchable)
            } else {
                val task = Runnable {
                    pendingBoundsTask = null
                    updateWindowBounds(w, h, watchOutside, touchable)
                }
                pendingBoundsTask?.let { main.removeCallbacks(it) }
                pendingBoundsTask = task
                main.post(task)
            }
        }
        controller.onVisibilityActiveChanged = { active ->
            reportVisibility(active)
        }
        controller.onOpenEvent = { ev ->
            val launched = launchEvent(ev)
            Log.i(TAG, "onOpenEvent key=${ev.key} type=${ev.type} pkg=${ev.packageName} launched=$launched")
            if (!ev.persistent) {
                dismissTransientByKey(ev.key)
            } else {
                controller.setExpanded(false)
            }
        }
        controller.onTriggerAction = { ev, action ->
            val ok = executeAction(ev, action)
            Log.i(TAG, "onTriggerAction key=${ev.key} label=${action.label} ok=$ok")
            if (!ev.persistent) {
                dismissTransientByKey(ev.key)
            } else if (action.style == 2 || action.customActionId != null) {
                controller.setExpanded(false)
            }
        }
        controller.onDismissEvent = { ev ->
            dismissByKeyInternal(ev.key)
        }
        controller.onCycleLiveActivity = { delta ->
            cycleStack(delta)
        }
        controller.onSwapSecondary = {
            swapWithSecondary()
        }
        controller.onSelectStacked = { key ->
            selectStackedByKey(key)
        }
        controller.onMediaControl = { cmd ->
            when (cmd) {
                "prev" -> onMediaPrev?.invoke()
                "next" -> onMediaNext?.invoke()
                "toggle" -> onMediaPlayPause?.invoke()
            }
        }
        controller.onMediaSeek = { posMs ->
            onMediaSeek?.invoke(posMs)
        }
        main.postDelayed(initRenderTask, 350L)
    }

    fun currentEvent(): FluidEvent? = controller.currentEvent()
    fun currentMode(): FluidMode = controller.currentMode()

    fun updateAudioSpectrum(bands: FloatArray, energy: Float, beat: Float, spark: Float) {
        controller.setSpectrumLevels(bands)
    }

    fun setShadeExpansion(fraction: Float) {
        main.post {
            shadeExpansion = fraction.coerceIn(0f, 1f)
            controller.setShadeExpansion(if (keyguardLocked) 0f else shadeExpansion)
        }
    }

    private fun reportVisibility(visible: Boolean) {
        if (lastReportedVisible == visible) return
        lastReportedVisible = visible
        onIslandVisibilityChanged?.invoke(visible)
    }

    @SuppressLint("WrongConstant")
    @Suppress("DEPRECATION")
    private fun buildBalOptionsBundle(): Bundle {
        val opts = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val mode = if (Build.VERSION.SDK_INT >= 36) {
                BAL_ALLOW_ALWAYS_API36
            } else {
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            }
            runCatching {
                opts.setPendingIntentBackgroundActivityStartMode(mode)
            }.onFailure {
                runCatching {
                    opts.setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                }
            }
        }
        return opts.toBundle()
    }

    private fun executeAction(ev: FluidEvent, action: FluidAction): Boolean {
        val customId = action.customActionId
        if (customId != null) {
            onCustomAction?.invoke(customId, ev)
            return true
        }
        val pi = action.intent ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                pi.send(context, 0, null, null, null, null, buildBalOptionsBundle())
            } else {
                pi.send()
            }
            true
        }.onFailure {
            Log.w(TAG, "Action PendingIntent.send failed (${action.label}): ${it.message}")
        }.getOrDefault(false)
    }

    fun launchEventExternal(ev: FluidEvent): Boolean = launchEvent(ev)

    private fun launchEvent(ev: FluidEvent): Boolean {
        val pi = ev.openIntent
        if (pi != null) {
            if (onStartPendingIntentViaSystemUI?.invoke(pi) == true) {
                return true
            }
            val sent = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    pi.send(context, 0, null, null, null, null, buildBalOptionsBundle())
                } else {
                    pi.send()
                }
                true
            }.onFailure {
                Log.w(TAG, "PendingIntent.send failed for ${ev.key}:${it.message}")
            }.getOrDefault(false)
            if (sent) return true
        }

        if (ev.type == FluidType.HOTSPOT) {
            return runCatching {
                val tether = Intent("android.settings.TETHER_SETTINGS").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(tether, buildBalOptionsBundle())
                true
            }.getOrDefault(false)
        }

        val pkg = ev.packageName ?: return false
        return runCatching {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            context.startActivity(launch, buildBalOptionsBundle())
            true
        }.onFailure {
            Log.w(TAG, "Fallback launch failed for pkg=$pkg:${it.message}")
        }.getOrDefault(false)
    }

    private fun orderedLiveList(): List<FluidEvent> =
        liveActivities.values.sortedByDescending { it.type.priority }

    private fun visibleLiveList(): List<FluidEvent> {
        val live = orderedLiveList()
        val hasNonPrivacy = live.any { it.type != FluidType.PRIVACY }
        return if (hasNonPrivacy) live.filter { it.type != FluidType.PRIVACY } else live
    }

    private fun pickTopLive(): FluidEvent? {
        val list = visibleLiveList()
        if (list.isEmpty()) return null
        val incomingCall = list.firstOrNull { it.type == FluidType.CALL && it.isIncomingCall }
        if (incomingCall != null) {
            pinnedLiveKey = incomingCall.key
            return incomingCall
        }
        val pinned = pinnedLiveKey?.let { key -> list.firstOrNull { it.key == key } }
        return pinned ?: list.first()
    }

    private fun pruneExpiredTransients() {
        if (transientStack.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val expandedKey = if (controller.currentMode() == FluidMode.EXPANDED) controller.currentEvent()?.key else null
        val it = transientStack.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.expiresAtMs <= now) {
                if (item.event.key == expandedKey) {
                    item.expiresAtMs = now + 6000L
                } else {
                    it.remove()
                }
            }
        }
    }

    private fun rescheduleTransientTicker() {
        cancelTtl()
        if (transientStack.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val nextExpiry = transientStack.minOf { it.expiresAtMs }
        val delay = (nextExpiry - now).coerceAtLeast(150L)
        val task = Runnable {
            ttlRunnable = null
            pruneExpiredTransients()
            renderTopEvent(allowExpandIncoming = false)
            rescheduleTransientTicker()
        }
        ttlRunnable = task
        main.postDelayed(task, delay)
    }

    /** Собирает полный упорядоченный стек активных событий (primary + капля + остальные для свитчера). */
    private fun buildDisplayStack(): List<FluidEvent> {
        pruneExpiredTransients()
        val live = visibleLiveList()
        val topLive = pickTopLive()
        val incomingCall = live.firstOrNull { it.type == FluidType.CALL && it.isIncomingCall }

        val out = ArrayList<FluidEvent>(live.size + transientStack.size)
        val seen = HashSet<String>()

        fun addUnique(ev: FluidEvent?) {
            if (ev != null && seen.add(ev.key)) out.add(ev)
        }

        if (incomingCall != null) {
            addUnique(incomingCall)
            for (ev in live) addUnique(ev)
            for (t in transientStack) addUnique(t.event)
        } else {
            for (t in transientStack) addUnique(t.event)
            addUnique(topLive)
            for (ev in live) addUnique(ev)
        }
        return out
    }

    private fun renderTopEvent(allowExpandIncoming: Boolean = false, keepExpanded: Boolean = false) {
        try {
            renderTopEventInternal(allowExpandIncoming, keepExpanded)
        } catch (t: Throwable) {
            Log.e(TAG, "renderTopEvent crashed safely caught", t)
        }
    }

    private fun renderTopEventInternal(allowExpandIncoming: Boolean, keepExpanded: Boolean) {
        val cfg = FluidConfig.current
        if (!cfg.enabled || controlCenterOpen) {
            controller.setIdlePillAllowed(false)
            controller.setStackState(null, emptyList(), 0, 0)
            controller.bind(null)
            return
        }

        val stack = buildDisplayStack()
        val incomingCall = stack.firstOrNull { it.type == FluidType.CALL && it.isIncomingCall }
        val playingAudio = stack.firstOrNull { it.type == FluidType.MEDIA && it.isPlaying }

        if (keyguardLocked && !cfg.showOnLockscreen) {
            controller.setIdlePillAllowed(false)
            controller.setStackState(null, emptyList(), 0, 0)
            controller.bind(null)
            return
        }

        val keepInFullscreen = incomingCall != null ||
            (cfg.alwaysShowOnAudio && playingAudio != null)
        if (fullscreenHidden && !keepInFullscreen) {
            controller.setIdlePillAllowed(false)
            controller.setStackState(null, emptyList(), 0, 0)
            controller.bind(null)
            return
        }

        if (stack.isEmpty()) {
            if (cfg.alwaysShowIdlePill) {
                ensureAttached()
                controller.setIdlePillAllowed(true)
            } else {
                controller.setIdlePillAllowed(false)
            }
            controller.setStackState(null, emptyList(), 0, 0)
            controller.bind(null)
            return
        }

        val target = stack[0]
        val others = if (stack.size > 1) stack.subList(1, stack.size) else emptyList()
        val secondary = others.firstOrNull()

        ensureAttached()
        controller.setIdlePillAllowed(cfg.alwaysShowIdlePill)
        val liveList = visibleLiveList()
        val liveIdx = if (transientStack.isEmpty() && liveList.size > 1) {
            liveList.indexOfFirst { it.key == target.key }.coerceAtLeast(0)
        } else 0
        controller.setStackState(secondary, others, stack.size, liveIdx)

        val cur = controller.currentEvent()
        val curMode = controller.currentMode()
        if (cur != null && cur.key == target.key && curMode != FluidMode.HIDDEN) {
            val wasIncoming = cur.type == FluidType.CALL && cur.isIncomingCall
            val nowAnswered = target.type == FluidType.CALL && !target.isIncomingCall
            controller.updateInPlace(target)
            if (wasIncoming && nowAnswered && curMode == FluidMode.EXPANDED) {
                controller.setExpanded(false)
            }
        } else {
            val autoExpand = keepExpanded ||
                (allowExpandIncoming && target.type == FluidType.CALL && target.isIncomingCall && target.actions.isNotEmpty())
            controller.bind(target, expandImmediately = autoExpand)
        }
    }

    private fun swapWithSecondary() {
        val stack = buildDisplayStack()
        if (stack.size < 2) return
        val sec = stack[1]
        selectStackedByKey(sec.key, keepExpanded = (controller.currentMode() == FluidMode.EXPANDED))
    }

    private fun selectStackedByKey(key: String, keepExpanded: Boolean = (controller.currentMode() == FluidMode.EXPANDED)) {
        val now = SystemClock.elapsedRealtime()
        val tIdx = transientStack.indexOfFirst { it.event.key == key }
        if (tIdx >= 0) {
            val item = transientStack.removeAt(tIdx)
            item.expiresAtMs = now + item.event.ttlMs.coerceAtLeast(4500L)
            transientStack.add(0, item)
            rescheduleTransientTicker()
            renderTopEvent(allowExpandIncoming = false, keepExpanded = keepExpanded)
            return
        }

        if (liveActivities.containsKey(key)) {
            if (transientStack.isNotEmpty()) {
                transientStack.clear()
                cancelTtl()
            }
            pinnedLiveKey = key
            renderTopEvent(allowExpandIncoming = false, keepExpanded = keepExpanded)
        }
    }

    private fun cycleStack(delta: Int) {
        val keepExp = (controller.currentMode() == FluidMode.EXPANDED)
        pruneExpiredTransients()
        val liveList = visibleLiveList()
        if (transientStack.isEmpty()) {
            if (liveList.size < 2) return
            val curKey = controller.currentEvent()?.key ?: pinnedLiveKey
            val curIdx = liveList.indexOfFirst { it.key == curKey }.coerceAtLeast(0)
            val nextIdx = ((curIdx + delta) % liveList.size + liveList.size) % liveList.size
            pinnedLiveKey = liveList[nextIdx].key
            renderTopEvent(allowExpandIncoming = false, keepExpanded = keepExp)
            return
        }

        val stack = buildDisplayStack()
        if (stack.size < 2) {
            transientStack.firstOrNull()?.let { dismissTransientByKey(it.event.key) }
            return
        }
        val curKey = controller.currentEvent()?.key
        val curIdx = stack.indexOfFirst { it.key == curKey }.coerceAtLeast(0)
        val nextIdx = ((curIdx + delta) % stack.size + stack.size) % stack.size
        selectStackedByKey(stack[nextIdx].key, keepExpanded = keepExp)
    }

    private fun dismissTransientByKey(key: String) {
        if (transientStack.removeAll { it.event.key == key }) {
            rescheduleTransientTicker()
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    private fun dismissByKeyInternal(key: String) {
        var changed = false
        if (transientStack.removeAll { it.event.key == key }) {
            rescheduleTransientTicker()
            changed = true
        }
        if (liveActivities.remove(key) != null) {
            liveKeyIndex.remove(key)
            if (pinnedLiveKey == key) pinnedLiveKey = null
            changed = true
        }
        if (changed) {
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    private fun syncPrivacyEventInternal(cfg: FluidConfig) {
        if (cfg.enabled && cfg.showPrivacyDots && (privacyCamActive || privacyMicActive)) {
            val title = when {
                privacyCamActive && privacyMicActive -> "Камера и микрофон"
                privacyCamActive -> "Камера активна"
                else -> "Микрофон активен"
            }
            val accent = if (privacyCamActive) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
            val badge = when {
                privacyCamActive && privacyMicActive -> "CAM+MIC"
                privacyCamActive -> "CAM"
                else -> "MIC"
            }
            val ev = FluidEvent(
                key = "ios_privacy_indicator",
                type = FluidType.PRIVACY,
                title = title,
                subtitle = "Используется в реальном времени",
                badge = badge,
                accentColor = accent,
                persistent = true
            )
            liveActivities[ev.key] = ev
            liveKeyIndex.add(ev.key)
        } else if (liveActivities.remove("ios_privacy_indicator") != null) {
            liveKeyIndex.remove("ios_privacy_indicator")
            if (pinnedLiveKey == "ios_privacy_indicator") pinnedLiveKey = null
        }
    }

    fun applyConfig(cfg: FluidConfig) {
        main.post {
            if (!cfg.enabled) {
                clearAllInternal()
                detachWindowInternal()
            } else {
                liveActivities.entries.removeAll { (k, ev) ->
                    val drop = !isTypeEnabled(ev.type, cfg)
                    if (drop) liveKeyIndex.remove(k)
                    drop
                }
                transientStack.removeAll { !isTypeEnabled(it.event.type, cfg) }
                if (pinnedLiveKey != null && !liveActivities.containsKey(pinnedLiveKey)) {
                    pinnedLiveKey = null
                }
                syncPrivacyEventInternal(cfg)
                controller.applyConfigChanged()
                rescheduleTransientTicker()
                renderTopEvent(allowExpandIncoming = false)
                onIslandVisibilityChanged?.invoke(lastReportedVisible)
            }
        }
    }

    private fun isTypeEnabled(type: FluidType, cfg: FluidConfig): Boolean = when (type) {
        FluidType.CALL -> cfg.showCalls
        FluidType.TIMER -> cfg.showTimers
        FluidType.RECORDING -> cfg.showRecording
        FluidType.LIVE_UPDATE, FluidType.HOTSPOT -> cfg.showLiveUpdates
        FluidType.NAVIGATION, FluidType.PROGRESS -> cfg.showLiveExtras
        FluidType.MEDIA -> cfg.showMedia
        FluidType.TORCH -> cfg.showTorch
        FluidType.LOW_BATTERY -> cfg.showLowBattery
        FluidType.UNLOCK -> cfg.showUnlockAnim
        FluidType.NOTIFICATION -> cfg.showNotif
        FluidType.CHARGING -> cfg.showCharging
        FluidType.RINGER -> cfg.showRinger
        FluidType.BLUETOOTH -> cfg.showBluetooth
        FluidType.PRIVACY -> cfg.showPrivacyDots
    }

    fun setKeyguardLocked(locked: Boolean) {
        main.post {
            if (keyguardLocked == locked) return@post
            keyguardLocked = locked
            controller.setShadeExpansion(if (locked) 0f else shadeExpansion)
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    fun setControlCenterOpen(open: Boolean) {
        main.post {
            if (controlCenterOpen == open) return@post
            controlCenterOpen = open
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        main.post {
            controller.setScreenOn(interactive)
        }
    }

    fun setPrivacyIndicators(cameraActive: Boolean, micActive: Boolean) {
        main.post {
            privacyCamActive = cameraActive
            privacyMicActive = micActive
            syncPrivacyEventInternal(FluidConfig.current)
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    fun setFullscreenHidden(hidden: Boolean) {
        main.post {
            pendingFullscreenTask?.let { main.removeCallbacks(it) }
            val task = Runnable {
                pendingFullscreenTask = null
                if (fullscreenHidden == hidden) return@Runnable
                fullscreenHidden = hidden
                if (hidden) {
                    cancelTtl()
                    transientStack.clear()
                }
                renderTopEvent(allowExpandIncoming = false)
            }
            pendingFullscreenTask = task
            main.postDelayed(task, FULLSCREEN_DEBOUNCE_MS)
        }
    }

    fun showTransient(event: FluidEvent) {
        main.post {
            val cfg = FluidConfig.current
            if (!cfg.enabled || !isTypeEnabled(event.type, cfg) || fullscreenHidden) return@post
            if (keyguardLocked && !cfg.showOnLockscreen) return@post
            val curTop = pickTopLive()
            if (curTop != null && curTop.type == FluidType.CALL && curTop.isIncomingCall) return@post

            val now = SystemClock.elapsedRealtime()
            val minTtl = if (event.type == FluidType.UNLOCK) 450L else 1800L
            val exp = now + event.ttlMs.coerceAtLeast(minTtl)
            transientStack.removeAll { it.event.key == event.key }
            transientStack.add(0, TimedTransient(event.copy(persistent = false), exp))
            while (transientStack.size > MAX_TRANSIENT_STACK) {
                transientStack.removeAt(transientStack.lastIndex)
            }
            rescheduleTransientTicker()
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    /** Обновляет данные активного временного события в стеке (например, реальные Вт зарядки) без сброса TTL. */
    fun updateTransientInPlace(event: FluidEvent) {
        main.post {
            val item = transientStack.firstOrNull { it.event.key == event.key } ?: return@post
            item.event = event.copy(persistent = false)
            val cur = controller.currentEvent()
            if (cur != null && cur.key == event.key && controller.currentMode() != FluidMode.HIDDEN) {
                controller.updateInPlace(item.event)
            }
        }
    }

    /** Атомарный переход замка из живого состояния на экране блокировки в короткую анимацию открытия без мерцания. */
    fun transitionUnlockToUnlocked(event: FluidEvent) {
        main.post {
            val cfg = FluidConfig.current
            if (liveActivities.remove(event.key) != null) liveKeyIndex.remove(event.key)
            if (pinnedLiveKey == event.key) pinnedLiveKey = null
            if (!cfg.enabled || !cfg.showUnlockAnim || fullscreenHidden) {
                renderTopEvent(allowExpandIncoming = false)
                return@post
            }
            val curTop = pickTopLive()
            if (curTop != null && curTop.type == FluidType.CALL && curTop.isIncomingCall) {
                renderTopEvent(allowExpandIncoming = false)
                return@post
            }
            val now = SystemClock.elapsedRealtime()
            val exp = now + event.ttlMs.coerceAtLeast(450L)
            transientStack.removeAll { it.event.key == event.key }
            transientStack.add(0, TimedTransient(event.copy(persistent = false, isUnlocked = true), exp))
            while (transientStack.size > MAX_TRANSIENT_STACK) {
                transientStack.removeAt(transientStack.lastIndex)
            }
            rescheduleTransientTicker()
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    fun upsertLive(event: FluidEvent) {
        main.post { upsertLiveInternal(event) }
    }

    private fun upsertLiveInternal(event: FluidEvent) {
        val cfg = FluidConfig.current
        if (!cfg.enabled || !isTypeEnabled(event.type, cfg)) return
        val isNew = !liveActivities.containsKey(event.key)
        val prev = liveActivities[event.key]
        liveActivities[event.key] = event.copy(persistent = true)
        liveKeyIndex.add(event.key)

        if (transientStack.removeAll { it.event.key == event.key }) {
            rescheduleTransientTicker()
        }

        if (isNew) {
            val curPinned = pinnedLiveKey?.let { liveActivities[it] }
            if (curPinned == null || event.type.priority >= curPinned.type.priority) {
                pinnedLiveKey = event.key
            }
        } else if (event.type == FluidType.CALL && event.isIncomingCall && prev?.isIncomingCall != true) {
            pinnedLiveKey = event.key
        }

        if (event.type == FluidType.CALL) {
            cancelTtl()
            transientStack.clear()
        }

        renderTopEvent(
            allowExpandIncoming = isNew || (event.type == FluidType.CALL && event.isIncomingCall && prev?.isIncomingCall != true)
        )
    }

    fun updateMedia(event: FluidEvent?) {
        if (event == null) {
            removeByKey("media_active")
        } else {
            upsertLive(event.copy(key = "media_active", persistent = true))
        }
    }

    /** Быстрый путь обновления позиции трека раз в секунду без пересборки стека и touchableRegion. */
    fun updateMediaProgress(event: FluidEvent, playingChanged: Boolean) {
        main.post {
            val cfg = FluidConfig.current
            if (!cfg.enabled || !cfg.showMedia) return@post
            val normalized = event.copy(key = "media_active", persistent = true)
            if (!liveActivities.containsKey("media_active") || playingChanged) {
                upsertLiveInternal(normalized)
                return@post
            }
            liveActivities["media_active"] = normalized
            val cur = controller.currentEvent()
            if (cur != null && cur.key == "media_active" && controller.currentMode() != FluidMode.HIDDEN) {
                controller.updateInPlace(normalized)
            }
        }
    }

    fun removeByKey(key: String) {
        main.post {
            dismissByKeyInternal(key)
        }
    }

    fun hasLiveKey(key: String): Boolean = liveKeyIndex.contains(key)

    fun clearAll() {
        main.post { clearAllInternal() }
    }

    private fun clearAllInternal() {
        cancelTtl()
        transientStack.clear()
        liveActivities.clear()
        liveKeyIndex.clear()
        pinnedLiveKey = null
        renderTopEvent(allowExpandIncoming = false)
    }

    fun destroy() {
        main.post {
            main.removeCallbacks(initRenderTask)
            pendingFullscreenTask?.let { main.removeCallbacks(it) }
            pendingFullscreenTask = null
            pendingBoundsTask?.let { main.removeCallbacks(it) }
            pendingBoundsTask = null
            clearAllInternal()
            controller.destroy()
            detachWindowInternal()
        }
    }

    private fun detachWindowInternal() {
        if (!attached && !hostView.isAttachedToWindow) return
        runCatching { wm?.removeViewImmediate(hostView) }
            .onFailure { runCatching { wm?.removeView(hostView) } }
        attached = false
        params = null
    }

    private fun cancelTtl() {
        ttlRunnable?.let { main.removeCallbacks(it) }
        ttlRunnable = null
    }

    private fun applyWindowPrivateFlags(lp: WindowManager.LayoutParams) {
        runCatching {
            val field = WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags")
            field.isAccessible = true
            var mask = PRIVATE_FLAG_NO_MOVE_ANIMATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                mask = mask or PRIVATE_FLAG_TRUSTED_OVERLAY
            }
            field.setInt(lp, field.getInt(lp) or mask)
        }.onFailure {
            Log.w(TAG, "privateFlags reflection failed: ${it.message}")
        }
    }

    private fun ensureAttached() {
        if (attached && hostView.isAttachedToWindow) return
        attached = false
        val wmSvc = wm ?: return
        activeViewRef?.get()?.let { oldView ->
            if (oldView !== hostView && oldView.isAttachedToWindow) {
                runCatching { wmSvc.removeViewImmediate(oldView) }
                    .onFailure { runCatching { wmSvc.removeView(oldView) } }
                Log.w(TAG, "Removed stale duplicate IslandHostContainer window before attaching new one")
            }
        }
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            controller.recommendedWindowHeight(),
            TYPE_STATUS_BAR_SUB_PANEL,
            baseFlags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            windowAnimations = 0
            title = "ColorOS16FluidCloud"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        applyWindowPrivateFlags(lp)

        for (candidateType in intArrayOf(
            TYPE_STATUS_BAR_SUB_PANEL,
            TYPE_STATUS_BAR_ADDITIONAL,
            TYPE_NAVIGATION_BAR_PANEL
        )) {
            if (hostView.parent != null) {
                runCatching { wmSvc.removeViewImmediate(hostView) }
            }
            lp.type = candidateType
            val ok = runCatching {
                wmSvc.addView(hostView, lp)
                params = lp
                attached = true
                activeViewRef = java.lang.ref.WeakReference(hostView)
                Log.i(TAG, "IslandHostContainer window attached (type=$candidateType, hwAccel=true)")
            }
            if (ok.isSuccess) return
            Log.w(TAG, "Attach failed for type=$candidateType:${ok.exceptionOrNull()?.message}")
        }
        Log.e(TAG, "Failed to attach IslandHostContainer window on all candidate types")
    }

    private fun updateWindowBounds(w: Int, h: Int, watchOutside: Boolean, touchable: Boolean) {
        if (!attached || !hostView.isAttachedToWindow) {
            if (!touchable || !FluidConfig.current.enabled) return
            ensureAttached()
        }
        val lp = params ?: return
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (watchOutside) flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        val targetW: Int
        val targetH: Int
        val targetGravity: Int
        if (controller.isTouchableRegionSupported()) {
            targetW = WindowManager.LayoutParams.MATCH_PARENT
            targetH = controller.recommendedWindowHeight().coerceAtLeast(1)
            targetGravity = Gravity.TOP or Gravity.START
        } else {
            targetW = w.coerceAtLeast(1)
            targetH = h.coerceAtLeast(1)
            targetGravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }

        if (lp.width != targetW || lp.height != targetH || lp.flags != flags || lp.gravity != targetGravity) {
            val prevW = lp.width
            val prevH = lp.height
            val prevFlags = lp.flags
            val prevGravity = lp.gravity
            lp.width = targetW
            lp.height = targetH
            lp.flags = flags
            lp.gravity = targetGravity
            lp.windowAnimations = 0
            val res = runCatching { wm?.updateViewLayout(hostView, lp) }
            if (res.isFailure) {
                lp.width = prevW
                lp.height = prevH
                lp.flags = prevFlags
                lp.gravity = prevGravity
                if (!hostView.isAttachedToWindow) {
                    attached = false
                    params = null
                }
                Log.w(TAG, "updateViewLayout failed: ${res.exceptionOrNull()?.message}")
            }
        }
    }
}
