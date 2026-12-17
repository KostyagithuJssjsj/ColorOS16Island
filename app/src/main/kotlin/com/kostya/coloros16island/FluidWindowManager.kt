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
        val event: FluidEvent,
        var expiresAtMs: Long
    )

    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    val view = FluidCloudView(context)

    var onStartPendingIntentViaSystemUI: ((PendingIntent) -> Boolean)? = null
    var onCustomAction: ((actionId: String, event: FluidEvent) -> Unit)? = null
    var onIslandVisibilityChanged: ((visible: Boolean) -> Unit)? = null

    private var params: WindowManager.LayoutParams? = null
    private var attached = false
    private var fullscreenHidden = false
    private var keyguardLocked = false
    private var privacyCamActive = false
    private var privacyMicActive = false
    private var pendingFullscreenTask: Runnable? = null
    private var lastReportedVisible = false

    // Единый стек живых активностей (Звонок, Запись, Таймер/Секундомер, Навигация, Загрузка, Медиа, Фонарик)
    private val liveActivities = LinkedHashMap<String, FluidEvent>()
    private var pinnedLiveKey: String? = null

    // Стек временных уведомлений / зарядки / BT (позволяет даже 2 уведомлениям стакаться в каплю!)
    private val transientStack = ArrayList<TimedTransient>()
    private var ttlRunnable: Runnable? = null

    init {
        view.visibility = View.INVISIBLE
        view.onRequestWindowBounds = { w, h, watchOutside, touchable ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                updateWindowBounds(w, h, watchOutside, touchable)
            } else {
                main.post { updateWindowBounds(w, h, watchOutside, touchable) }
            }
        }
        view.onVisibilityActiveChanged = { active ->
            reportVisibility(active)
        }
        view.onOpenEvent = { ev ->
            val launched = launchEvent(ev)
            Log.i(TAG, "onOpenEvent key=${ev.key} type=${ev.type} pkg=${ev.packageName} launched=$launched")
            if (!ev.persistent) {
                dismissTransientByKey(ev.key)
            } else {
                view.setExpanded(false)
            }
        }
        view.onTriggerAction = { ev, action ->
            val ok = executeAction(ev, action)
            Log.i(TAG, "onTriggerAction key=${ev.key} label=${action.label} ok=$ok")
            if (!ev.persistent) {
                dismissTransientByKey(ev.key)
            } else if (action.style == 2 || action.customActionId != null) {
                view.setExpanded(false)
            }
        }
        view.onDismissEvent = { ev ->
            dismissByKeyInternal(ev.key)
        }
        view.onCycleLiveActivity = { delta ->
            cycleStack(delta)
        }
        view.onSwapSecondary = {
            swapWithSecondary()
        }
        view.onSelectStacked = { key ->
            selectStackedByKey(key)
        }
        // Показываем постоянную чёрную капсулу iOS сразу после старта SystemUI, если опция включена
        main.postDelayed({ renderTopEvent(allowExpandIncoming = false) }, 350L)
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

    private fun pickTopLive(): FluidEvent? {
        val list = orderedLiveList()
        if (list.isEmpty()) return null
        // Только ВХОДЯЩИЙ (звенящий) звонок принудительно перехватывает главный слот;
        // во время уже принятого разговора пользователь может свободно переключаться на каплю!
        val incomingCall = list.firstOrNull { it.type == FluidType.CALL && it.isIncomingCall }
        if (incomingCall != null) {
            pinnedLiveKey = incomingCall.key
            return incomingCall
        }
        val pinned = pinnedLiveKey?.let { liveActivities[it] }
        return pinned ?: list.first()
    }

    private fun pruneExpiredTransients() {
        if (transientStack.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val expandedKey = if (view.currentMode() == FluidMode.EXPANDED) view.currentEvent()?.key else null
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
        val live = orderedLiveList()
        val topLive = pickTopLive()
        val incomingCall = live.firstOrNull { it.type == FluidType.CALL && it.isIncomingCall }

        val out = ArrayList<FluidEvent>(live.size + transientStack.size)
        val seen = HashSet<String>()

        fun addUnique(ev: FluidEvent?) {
            if (ev != null && seen.add(ev.key)) out.add(ev)
        }

        if (incomingCall != null) {
            addUnique(incomingCall)
            for (ev in live) {
                if (ev.type != FluidType.PRIVACY) addUnique(ev)
            }
            for (t in transientStack) addUnique(t.event)
        } else {
            val hasNonPrivacyLive = live.any { it.type != FluidType.PRIVACY }
            // Актуальные временные события идут первыми, а живая активность уходит в каплю!
            for (t in transientStack) addUnique(t.event)
            if (topLive != null && !(hasNonPrivacyLive && topLive.type == FluidType.PRIVACY)) {
                addUnique(topLive)
            }
            for (ev in live) {
                // Как на настоящем iPhone: если уже есть активный звонок/музыка/запись/таймер,
                // точка камеры/микрофона рисуется ВНУТРИ капсулы — отдельная капля PRIVACY не дублируется!
                if (hasNonPrivacyLive && ev.type == FluidType.PRIVACY) continue
                addUnique(ev)
            }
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
        if (!cfg.enabled) {
            view.setIdlePillAllowed(false)
            view.setStackState(null, emptyList(), 0, 0)
            view.bind(null)
            return
        }

        val stack = buildDisplayStack()
        val incomingCall = stack.firstOrNull { it.type == FluidType.CALL && it.isIncomingCall }
        val playingAudio = stack.firstOrNull { it.type == FluidType.MEDIA && it.isPlaying }

        if (keyguardLocked && !cfg.showOnLockscreen) {
            view.setIdlePillAllowed(false)
            view.setStackState(null, emptyList(), 0, 0)
            view.bind(null)
            return
        }

        // Если включено «Всегда при любом звуке» — не прячем остров даже в полноэкранном YouTube/видео!
        val keepInFullscreen = incomingCall != null ||
            (cfg.alwaysShowOnAudio && playingAudio != null)
        if (fullscreenHidden && !keepInFullscreen) {
            view.setIdlePillAllowed(false)
            view.setStackState(null, emptyList(), 0, 0)
            view.bind(null)
            return
        }

        if (stack.isEmpty()) {
            if (cfg.alwaysShowIdlePill) {
                ensureAttached()
                view.setIdlePillAllowed(true)
            } else {
                view.setIdlePillAllowed(false)
            }
            view.setStackState(null, emptyList(), 0, 0)
            view.bind(null)
            return
        }

        val target = stack[0]
        val others = if (stack.size > 1) stack.subList(1, stack.size) else emptyList()
        val secondary = others.firstOrNull()

        ensureAttached()
        view.setIdlePillAllowed(cfg.alwaysShowIdlePill)
        val liveList = orderedLiveList()
        val liveIdx = if (transientStack.isEmpty() && liveList.size > 1) {
            liveList.indexOfFirst { it.key == target.key }.coerceAtLeast(0)
        } else 0
        view.setStackState(secondary, others, stack.size, liveIdx)

        val cur = view.currentEvent()
        val curMode = view.currentMode()
        if (cur != null && cur.key == target.key && curMode != FluidMode.HIDDEN) {
            val wasIncoming = cur.type == FluidType.CALL && cur.isIncomingCall
            val nowAnswered = target.type == FluidType.CALL && !target.isIncomingCall
            view.updateInPlace(target)
            if (wasIncoming && nowAnswered && curMode == FluidMode.EXPANDED) {
                view.setExpanded(false)
            }
        } else {
            val autoExpand = keepExpanded ||
                (allowExpandIncoming && target.type == FluidType.CALL && target.isIncomingCall && target.actions.isNotEmpty())
            view.bind(target, expand = autoExpand)
        }
    }

    private fun swapWithSecondary() {
        val stack = buildDisplayStack()
        if (stack.size < 2) return
        val sec = stack[1]
        selectStackedByKey(sec.key, keepExpanded = (view.currentMode() == FluidMode.EXPANDED))
    }

    private fun selectStackedByKey(key: String, keepExpanded: Boolean = (view.currentMode() == FluidMode.EXPANDED)) {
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
            // Если пользователь тапнул по капле живой активности пока висело временное уведомление —
            // мягко переносим живую активность на главный экран, а временное уведомление убираем из топа
            if (transientStack.isNotEmpty()) {
                transientStack.clear()
                cancelTtl()
            }
            pinnedLiveKey = key
            renderTopEvent(allowExpandIncoming = false, keepExpanded = keepExpanded)
        }
    }

    private fun cycleStack(delta: Int) {
        val keepExp = (view.currentMode() == FluidMode.EXPANDED)
        val liveList = orderedLiveList()
        if (transientStack.isEmpty()) {
            if (liveList.size < 2) return
            val curKey = view.currentEvent()?.key ?: pinnedLiveKey
            val curIdx = liveList.indexOfFirst { it.key == curKey }.coerceAtLeast(0)
            val nextIdx = ((curIdx + delta) % liveList.size + liveList.size) % liveList.size
            pinnedLiveKey = liveList[nextIdx].key
            renderTopEvent(allowExpandIncoming = false, keepExpanded = keepExp)
            return
        }

        val stack = buildDisplayStack()
        if (stack.size < 2) {
            dismissTransientByKey(transientStack[0].event.key)
            return
        }
        val curKey = view.currentEvent()?.key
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
            if (pinnedLiveKey == key) pinnedLiveKey = null
            changed = true
        }
        if (changed) {
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    fun applyConfig(cfg: FluidConfig) {
        main.post {
            if (!cfg.enabled) {
                clearAll()
            } else {
                liveActivities.entries.removeAll { (_, ev) -> !isTypeEnabled(ev.type, cfg) }
                transientStack.removeAll { !isTypeEnabled(it.event.type, cfg) }
                if (pinnedLiveKey != null && !liveActivities.containsKey(pinnedLiveKey)) {
                    pinnedLiveKey = null
                }
                view.applyConfig(cfg)
                rescheduleTransientTicker()
                renderTopEvent(allowExpandIncoming = false)
                // Сразу обновляем состояние статус-бара если пользователь переключил тумблер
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
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    fun setPrivacyIndicators(cameraActive: Boolean, micActive: Boolean) {
        main.post {
            privacyCamActive = cameraActive
            privacyMicActive = micActive
            view.setPrivacyIndicators(cameraActive, micActive)
            val cfg = FluidConfig.current
            if (cfg.enabled && cfg.showPrivacyDots && (cameraActive || micActive)) {
                val title = when {
                    cameraActive && micActive -> "Камера и микрофон"
                    cameraActive -> "Камера активна"
                    else -> "Микрофон активен"
                }
                val accent = if (cameraActive) ColorOSAssets.COLOR_PRIVACY_CAMERA else ColorOSAssets.COLOR_PRIVACY_MIC
                val badge = when {
                    cameraActive && micActive -> "CAM+MIC"
                    cameraActive -> "CAM"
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
                renderTopEvent(allowExpandIncoming = false)
            } else {
                if (liveActivities.remove("ios_privacy_indicator") != null) {
                    if (pinnedLiveKey == "ios_privacy_indicator") pinnedLiveKey = null
                    renderTopEvent(allowExpandIncoming = false)
                }
            }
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

    /** Атомарный переход замка из живого состояния на экране блокировки в короткую анимацию открытия без мерцания. */
    fun transitionUnlockToUnlocked(event: FluidEvent) {
        main.post {
            val cfg = FluidConfig.current
            liveActivities.remove(event.key)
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
        main.post {
            val cfg = FluidConfig.current
            if (!cfg.enabled || !isTypeEnabled(event.type, cfg)) return@post
            val isNew = !liveActivities.containsKey(event.key)
            val prev = liveActivities[event.key]
            liveActivities[event.key] = event.copy(persistent = true)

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
                upsertLive(normalized)
                return@post
            }
            liveActivities["media_active"] = normalized
            val cur = view.currentEvent()
            if (cur != null && cur.key == "media_active" && view.currentMode() != FluidMode.HIDDEN) {
                view.updateInPlace(normalized)
            }
        }
    }

    fun removeByKey(key: String) {
        main.post {
            dismissByKeyInternal(key)
        }
    }

    fun hasLiveKey(key: String): Boolean = liveActivities.containsKey(key)

    fun clearAll() {
        main.post {
            cancelTtl()
            transientStack.clear()
            liveActivities.clear()
            pinnedLiveKey = null
            renderTopEvent(allowExpandIncoming = false)
        }
    }

    private fun cancelTtl() {
        ttlRunnable?.let { main.removeCallbacks(it) }
        ttlRunnable = null
    }

    private fun applyWindowPrivateFlags(lp: WindowManager.LayoutParams) {
        runCatching {
            val field = WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags")
            field.isAccessible = true
            val cur = field.getInt(lp)
            field.setInt(lp, cur or PRIVATE_FLAG_TRUSTED_OVERLAY or PRIVATE_FLAG_NO_MOVE_ANIMATION)
        }.onFailure {
            Log.w(TAG, "privateFlags reflection failed: ${it.message}")
        }
    }

    private fun ensureAttached() {
        if (attached) return
        // Гарантия 1 окна: если остался старый экземпляр FluidCloudView, немедленно снимаем его
        activeViewRef?.get()?.let { oldView ->
            if (oldView !== view && oldView.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(oldView) }
                    .onFailure { runCatching { wm.removeView(oldView) } }
                Log.w(TAG, "Removed stale duplicate FluidCloudView window before attaching new one")
            }
        }
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            view.recommendedWindowHeight(),
            TYPE_NAVIGATION_BAR_PANEL,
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
            }
        }
        applyWindowPrivateFlags(lp)

        for (candidateType in intArrayOf(
            TYPE_NAVIGATION_BAR_PANEL,
            TYPE_STATUS_BAR_SUB_PANEL,
            TYPE_STATUS_BAR_ADDITIONAL,
            2021
        )) {
            lp.type = candidateType
            val ok = runCatching {
                wm.addView(view, lp)
                params = lp
                attached = true
                activeViewRef = java.lang.ref.WeakReference(view)
                Log.i(TAG, "FluidCloud window attached (type=$candidateType, hwAccel=true)")
            }
            if (ok.isSuccess) return
            Log.w(TAG, "Attach failed for type=$candidateType:${ok.exceptionOrNull()?.message}")
        }
        Log.e(TAG, "Failed to attach FluidCloud window on all candidate types")
    }

    private fun updateWindowBounds(w: Int, h: Int, watchOutside: Boolean, touchable: Boolean) {
        if (!attached) ensureAttached()
        val lp = params ?: return
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_SPLIT_TOUCH or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (watchOutside) flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        val targetW: Int
        val targetH: Int
        val targetGravity: Int
        if (view.isTouchableRegionSupported()) {
            targetW = WindowManager.LayoutParams.MATCH_PARENT
            targetH = view.recommendedWindowHeight()
            targetGravity = Gravity.TOP or Gravity.START
        } else {
            targetW = w
            targetH = h
            targetGravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        }

        if (lp.width != targetW || lp.height != targetH || lp.flags != flags || lp.gravity != targetGravity) {
            lp.width = targetW
            lp.height = targetH
            lp.flags = flags
            lp.gravity = targetGravity
            lp.windowAnimations = 0
            runCatching { wm.updateViewLayout(view, lp) }
                .onFailure { Log.w(TAG, "updateViewLayout failed: ${it.message}") }
        }
    }
}
