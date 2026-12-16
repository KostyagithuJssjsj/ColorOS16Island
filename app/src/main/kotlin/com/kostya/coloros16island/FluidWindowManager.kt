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
    }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    val view = FluidCloudView(context)

    var onStartPendingIntentViaSystemUI: ((PendingIntent) -> Boolean)? = null
    var onCustomAction: ((actionId: String, event: FluidEvent) -> Unit)? = null

    private var params: WindowManager.LayoutParams? = null
    private var attached = false
    private var fullscreenHidden = false
    private var pendingFullscreenTask: Runnable? = null

    // Единый стек живых активностей (Звонок, Запись, Таймер/Секундомер, Навигация, Загрузка, Медиа, Фонарик)
    private val liveActivities = LinkedHashMap<String, FluidEvent>()
    private var pinnedLiveKey: String? = null
    private var transientEvent: FluidEvent? = null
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
        view.onOpenEvent = { ev ->
            val launched = launchEvent(ev)
            Log.i(TAG, "onOpenEvent key=${ev.key} type=${ev.type} pkg=${ev.packageName} launched=$launched")
            if (!ev.persistent) {
                dismissTransient()
            } else {
                view.setExpanded(false)
            }
        }
        view.onTriggerAction = { ev, action ->
            val ok = executeAction(ev, action)
            Log.i(TAG, "onTriggerAction key=${ev.key} label=${action.label} ok=$ok")
            if (!ev.persistent) {
                dismissTransient()
            } else if (action.style == 2 || action.customActionId != null) {
                view.setExpanded(false)
            }
        }
        view.onDismissEvent = { ev ->
            if (transientEvent?.key == ev.key) {
                dismissTransient()
            } else {
                liveActivities.remove(ev.key)
                if (pinnedLiveKey == ev.key) pinnedLiveKey = null
                renderTopEvent(allowExpandIncoming = false)
            }
        }
        view.onCycleLiveActivity = { delta ->
            cycleLiveActivity(delta)
        }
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
        // Входящий или активный звонок всегда имеет высший приоритет
        val top = list.first()
        if (top.type == FluidType.CALL) {
            pinnedLiveKey = top.key
            return top
        }
        val pinned = pinnedLiveKey?.let { liveActivities[it] }
        return pinned ?: top
    }

    private fun renderTopEvent(allowExpandIncoming: Boolean = false) {
        if (!FluidConfig.current.enabled) {
            view.setLiveActivityMeta(0, 0)
            view.bind(null)
            return
        }

        val list = orderedLiveList()
        val topLive = pickTopLive()
        val activeCall = topLive?.takeIf { it.type == FluidType.CALL }

        // В фуллскрине скрываем обычные активности, но входящий звонок показываем всегда
        if (fullscreenHidden && activeCall == null) {
            view.setLiveActivityMeta(0, 0)
            view.bind(null)
            return
        }

        val target: FluidEvent? = when {
            activeCall != null && activeCall.isIncomingCall -> activeCall
            transientEvent != null -> transientEvent
            else -> topLive
        }

        if (target == null) {
            view.setLiveActivityMeta(0, 0)
            view.bind(null)
            return
        }

        ensureAttached()
        val liveIdx = if (transientEvent == null && list.size > 1) {
            list.indexOfFirst { it.key == target.key }.coerceAtLeast(0)
        } else 0
        view.setLiveActivityMeta(if (transientEvent == null) list.size else 0, liveIdx)

        val cur = view.currentEvent()
        if (cur != null && cur.key == target.key && view.currentMode() != FluidMode.HIDDEN) {
            val wasIncoming = cur.type == FluidType.CALL && cur.isIncomingCall
            val nowAnswered = target.type == FluidType.CALL && !target.isIncomingCall
            view.updateInPlace(target)
            // Как только ответили на входящий звонок — автоматически сворачиваем в компактную капсулу
            if (wasIncoming && nowAnswered && view.currentMode() == FluidMode.EXPANDED) {
                view.setExpanded(false)
            }
        } else {
            val autoExpand = allowExpandIncoming && target.type == FluidType.CALL && target.isIncomingCall && target.actions.isNotEmpty()
            view.bind(target, expand = autoExpand)
        }
    }

    private fun cycleLiveActivity(delta: Int) {
        if (transientEvent != null) {
            dismissTransient()
            return
        }
        val list = orderedLiveList()
        if (list.size < 2) return
        val curKey = view.currentEvent()?.key
        val curIdx = list.indexOfFirst { it.key == curKey }.coerceAtLeast(0)
        val nextIdx = (curIdx + delta + list.size) % list.size
        pinnedLiveKey = list[nextIdx].key
        renderTopEvent(allowExpandIncoming = false)
    }

    fun applyConfig(cfg: FluidConfig) {
        main.post {
            if (!cfg.enabled) {
                clearAll()
            } else {
                // Удаляем отключённые в настройках живые активности
                liveActivities.entries.removeAll { (_, ev) -> !isTypeEnabled(ev.type, cfg) }
                if (pinnedLiveKey != null && !liveActivities.containsKey(pinnedLiveKey)) {
                    pinnedLiveKey = null
                }
                view.applyConfig(cfg)
                renderTopEvent(allowExpandIncoming = false)
            }
        }
    }

    private fun isTypeEnabled(type: FluidType, cfg: FluidConfig): Boolean = when (type) {
        FluidType.CALL -> cfg.showCalls
        FluidType.TIMER -> cfg.showTimers
        FluidType.RECORDING -> cfg.showRecording
        FluidType.NAVIGATION, FluidType.PROGRESS -> cfg.showLiveExtras
        FluidType.MEDIA -> cfg.showMedia
        FluidType.TORCH -> cfg.showTorch
        FluidType.NOTIFICATION -> cfg.showNotif
        FluidType.CHARGING -> cfg.showCharging
        FluidType.RINGER -> cfg.showRinger
        FluidType.BLUETOOTH -> cfg.showBluetooth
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
                    transientEvent = null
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
            // Не перебиваем входящий звонок обычным уведомлением
            val curTop = pickTopLive()
            if (curTop != null && curTop.type == FluidType.CALL && curTop.isIncomingCall) return@post

            ensureAttached()
            transientEvent = event
            view.setLiveActivityMeta(0, 0)
            val cur = view.currentEvent()
            if (cur != null && cur.key == event.key && view.currentMode() != FluidMode.HIDDEN) {
                view.updateInPlace(event)
            } else {
                view.bind(event, expand = false)
            }
            scheduleTtl(event.ttlMs)
        }
    }

    fun upsertLive(event: FluidEvent) {
        main.post {
            val cfg = FluidConfig.current
            if (!cfg.enabled || !isTypeEnabled(event.type, cfg)) return@post
            val isNew = !liveActivities.containsKey(event.key)
            val prev = liveActivities[event.key]
            liveActivities[event.key] = event.copy(persistent = true)

            // Новая высокоприоритетная активность (звонок, таймер, запись) автоматически выходит на передний план
            if (isNew) {
                val curPinned = pinnedLiveKey?.let { liveActivities[it] }
                if (curPinned == null || event.type.priority >= curPinned.type.priority) {
                    pinnedLiveKey = event.key
                }
            } else if (event.type == FluidType.CALL && event.isIncomingCall && prev?.isIncomingCall != true) {
                pinnedLiveKey = event.key
            }

            // Если пришёл звонок — сразу закрываем временный баннер
            if (event.type == FluidType.CALL) {
                cancelTtl()
                transientEvent = null
            }

            renderTopEvent(allowExpandIncoming = isNew || (event.type == FluidType.CALL && event.isIncomingCall && prev?.isIncomingCall != true))
        }
    }

    fun updateMedia(event: FluidEvent?) {
        if (event == null) {
            removeByKey("media_active")
        } else {
            upsertLive(event.copy(key = "media_active", persistent = true))
        }
    }

    fun removeByKey(key: String) {
        main.post {
            var changed = false
            if (transientEvent?.key == key) {
                cancelTtl()
                transientEvent = null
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
    }

    fun hasLiveKey(key: String): Boolean = liveActivities.containsKey(key)

    fun clearAll() {
        main.post {
            cancelTtl()
            transientEvent = null
            liveActivities.clear()
            pinnedLiveKey = null
            view.setLiveActivityMeta(0, 0)
            view.bind(null)
        }
    }

    private fun dismissTransient() {
        cancelTtl()
        transientEvent = null
        renderTopEvent(allowExpandIncoming = false)
    }

    private fun scheduleTtl(ttlMs: Long) {
        cancelTtl()
        val task = Runnable {
            if (view.currentMode() == FluidMode.EXPANDED) {
                scheduleTtl(8000L)
            } else {
                dismissTransient()
            }
        }
        ttlRunnable = task
        main.postDelayed(task, ttlMs.coerceAtLeast(1500L))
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
