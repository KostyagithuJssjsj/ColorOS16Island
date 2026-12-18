package com.kostya.coloros16island.island

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.kostya.coloros16island.FluidAction
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidMode
import com.kostya.coloros16island.FluidType
import com.kostya.coloros16island.TapasDeviceProfile
import kotlin.math.min

/**
 * Контроллер слотов и пула карточек Dynamic Island.
 *
 * Управляет жизненным циклом [BaseIslandCardView], точными пропорциями под Redmi Note 12 4G (`tapas`),
 * правилом скрытия статус-бара (idle-пилюля НИКОГДА не прячет часы и значки!),
 * запретом раскрытия для `RINGER`/`UNLOCK`, и 1Hz-тикером живых хронометров.
 */
class IslandSlotController(private val context: Context) {

    val host = IslandHostContainer(context)

    // Callbacks в FluidWindowManager / ColorOSIslandModule
    var onRequestWindowBounds: ((w: Int, h: Int, watchOutside: Boolean, touchable: Boolean) -> Unit)? = null
    var onVisibilityActiveChanged: ((active: Boolean) -> Unit)? = null
    var onOpenEvent: ((FluidEvent) -> Unit)? = null
    var onTriggerAction: ((FluidEvent, FluidAction) -> Unit)? = null
    var onDismissEvent: ((FluidEvent) -> Unit)? = null
    var onCycleLiveActivity: ((delta: Int) -> Unit)? = null
    var onSwapSecondary: (() -> Unit)? = null
    var onSelectStacked: ((key: String) -> Unit)? = null
    var onMediaControl: ((cmd: String) -> Unit)? = null
    var onMediaSeek: ((targetMs: Long) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    private val density: Float
        get() = context.resources.displayMetrics.density.coerceAtLeast(1f)

    private fun dp(v: Float): Float = v * density

    private val cfg: FluidConfig
        get() = FluidConfig.current

    // Пул переиспользуемых карточек (создаются лениво 1 раз, ноль повторного инфлейта)
    private var mediaCard: MediaIslandCard? = null
    private var callCard: CallIslandCard? = null
    private var timerCard: TimerIslandCard? = null
    private var camlCard: CamlEventCard? = null
    private var notifCard: LiveNotificationCard? = null

    // Состояние контроллера
    private var mode: FluidMode = FluidMode.HIDDEN
    private var activeEvent: FluidEvent? = null
    private var secondaryEvent: FluidEvent? = null
    private var stackedOthers: List<FluidEvent> = emptyList()
    private var liveCount: Int = 0
    private var idlePillAllowed: Boolean = false
    private var screenOn: Boolean = true
    private var visibilityReported: Boolean = false
    private var clockRunning: Boolean = false

    private val showIdlePillNow: Boolean
        get() = idlePillAllowed && cfg.alwaysShowIdlePill && cfg.enabled

    private val clockTickTask = object : Runnable {
        override fun run() {
            if (!clockRunning) return
            val ev = activeEvent
            if (ev == null || mode == FluidMode.HIDDEN || !screenOn || !ev.chronometerEnabled || ev.isPaused) {
                clockRunning = false
                return
            }
            host.getActiveCard()?.onClockTick()
            main.postDelayed(this, 1000L)
        }
    }

    init {
        host.onRequestWindowBounds = { w, h, watchOutside, touchable ->
            onRequestWindowBounds?.invoke(w, h, watchOutside, touchable)
        }
        host.onRequestExpand = {
            setExpanded(true)
        }
        host.onRequestCollapse = {
            setExpanded(false)
        }
        host.onCompactTap = {
            val ev = activeEvent
            if (ev != null) {
                val hasTargetApp = ev.openIntent != null || !ev.packageName.isNullOrBlank() || ev.type == FluidType.HOTSPOT
                if (hasTargetApp) {
                    onOpenEvent?.invoke(ev)
                } else if (canExpand(ev)) {
                    setExpanded(true)
                } else {
                    host.playJindoBounce()
                }
            }
        }
        host.onExpandedBodyTap = {
            val ev = activeEvent
            if (ev != null) {
                val hasTargetApp = ev.openIntent != null || !ev.packageName.isNullOrBlank() || ev.type == FluidType.HOTSPOT
                if (hasTargetApp) {
                    onOpenEvent?.invoke(ev)
                } else {
                    setExpanded(false)
                }
            } else {
                setExpanded(false)
            }
        }
        host.onHorizontalSwipe = { dir ->
            val ev = activeEvent
            if (liveCount > 1) {
                onCycleLiveActivity?.invoke(dir)
            } else if (ev != null && !ev.persistent) {
                onDismissEvent?.invoke(ev)
            } else if (secondaryEvent != null) {
                onSwapSecondary?.invoke()
            }
        }
        host.onTapDroplet = {
            if (secondaryEvent != null) {
                onSwapSecondary?.invoke()
            }
        }
        host.onSettledHidden = {
            if (mode == FluidMode.HIDDEN) {
                host.getActiveCard()?.unbind()
                host.setActiveCard(null)
            }
        }
    }

    fun currentMode(): FluidMode = mode
    fun currentEvent(): FluidEvent? = activeEvent
    fun recommendedWindowHeight(): Int = host.recommendedWindowHeight()
    fun isTouchableRegionSupported(): Boolean = host.isTouchableRegionSupported()

    private fun canExpand(ev: FluidEvent?): Boolean {
        if (ev == null) return false
        return ev.type != FluidType.RINGER && ev.type != FluidType.UNLOCK
    }

    private fun obtainCardFor(type: FluidType): BaseIslandCardView {
        val card = when (type) {
            FluidType.MEDIA -> mediaCard ?: MediaIslandCard(context).also { mediaCard = it }
            FluidType.CALL -> callCard ?: CallIslandCard(context).also { callCard = it }
            FluidType.TIMER, FluidType.RECORDING -> timerCard ?: TimerIslandCard(context).also { timerCard = it }
            FluidType.CHARGING,
            FluidType.LOW_BATTERY,
            FluidType.RINGER,
            FluidType.TORCH,
            FluidType.UNLOCK,
            FluidType.HOTSPOT,
            FluidType.PRIVACY,
            FluidType.BLUETOOTH -> camlCard ?: CamlEventCard(context).also { camlCard = it }
            FluidType.NOTIFICATION,
            FluidType.NAVIGATION,
            FluidType.LIVE_UPDATE,
            FluidType.PROGRESS -> notifCard ?: LiveNotificationCard(context).also { notifCard = it }
        }
        wireCardCallbacks(card)
        return card
    }

    private fun wireCardCallbacks(card: BaseIslandCardView) {
        card.onTriggerAction = { ev, action -> onTriggerAction?.invoke(ev, action) }
        card.onOpenEvent = { ev -> onOpenEvent?.invoke(ev) }
        card.onMediaControl = { cmd -> onMediaControl?.invoke(cmd) }
        card.onMediaSeek = { targetMs -> onMediaSeek?.invoke(targetMs) }
        card.onHapticTick = { host.playTapHaptic() }
    }

    private fun notifyVisibility(activeNow: Boolean) {
        if (visibilityReported == activeNow) return
        visibilityReported = activeNow
        onVisibilityActiveChanged?.invoke(activeNow)
    }

    fun bind(event: FluidEvent?, expandImmediately: Boolean = false) {
        val prevMode = mode
        val prevKey = activeEvent?.key

        if (event == null) {
            activeEvent = null
            mode = FluidMode.HIDDEN
            stopClockTicker()
            // КРИТИЧНО: при отсутствии события статус-бар НИКОГДА не скрывается (даже если включена idle-пилюля!)
            notifyVisibility(false)
            if (showIdlePillNow) {
                host.getActiveCard()?.unbind()
                host.setActiveCard(null)
            }
            applyCurrentTargets(previousMode = prevMode, impulseBounce = false)
            return
        }

        val isSameKey = (prevKey == event.key)
        activeEvent = event

        val card = obtainCardFor(event.type)
        val prevCard = host.getActiveCard()
        if (prevCard != null && prevCard !== card) {
            prevCard.unbind()
        }
        host.setActiveCard(card)
        card.bind(event, isUpdateInPlace = isSameKey)

        val wantExpanded = (expandImmediately || (isSameKey && prevMode == FluidMode.EXPANDED)) && canExpand(event)
        mode = if (wantExpanded) FluidMode.EXPANDED else FluidMode.COMPACT

        notifyVisibility(true)
        syncClockTicker()
        applyCurrentTargets(
            previousMode = prevMode,
            impulseBounce = (!isSameKey && mode == FluidMode.COMPACT)
        )
    }

    fun updateInPlace(event: FluidEvent) {
        if (mode == FluidMode.HIDDEN) return
        if (activeEvent?.key != event.key) return
        activeEvent = event
        host.getActiveCard()?.bind(event, isUpdateInPlace = true)
        syncClockTicker()
    }

    fun setExpanded(expand: Boolean) {
        val ev = activeEvent
        if (ev == null || mode == FluidMode.HIDDEN) return
        if (expand && !canExpand(ev)) return

        val nextMode = if (expand) FluidMode.EXPANDED else FluidMode.COMPACT
        if (mode == nextMode) return

        val prevMode = mode
        mode = nextMode
        syncClockTicker()
        applyCurrentTargets(previousMode = prevMode, impulseBounce = false)
    }

    fun setStackState(sec: FluidEvent?, others: List<FluidEvent>, count: Int, index: Int) {
        val hadDrop = (secondaryEvent != null)
        secondaryEvent = sec
        stackedOthers = others
        liveCount = count
        val extraCount = (others.size - 1).coerceAtLeast(0)
        host.dropletView.bind(sec, extraCount)

        if (mode == FluidMode.COMPACT && hadDrop != (sec != null)) {
            applyCurrentTargets(previousMode = mode, impulseBounce = false)
        }
    }

    fun setIdlePillAllowed(allowed: Boolean) {
        if (idlePillAllowed == allowed) return
        idlePillAllowed = allowed
        if (mode == FluidMode.HIDDEN) {
            // Idle-пилюля никогда не скрывает статус-бар
            notifyVisibility(false)
            applyCurrentTargets(previousMode = FluidMode.HIDDEN, impulseBounce = false)
        }
    }

    fun applyConfigChanged() {
        applyCurrentTargets(previousMode = mode, impulseBounce = false)
    }

    fun setScreenOn(on: Boolean) {
        screenOn = on
        host.setScreenOn(on)
        if (!on) {
            stopClockTicker()
        } else {
            syncClockTicker()
        }
    }

    fun setShadeExpansion(fraction: Float) {
        host.setShadeExpansion(fraction)
    }

    fun setSpectrumLevels(levels: FloatArray) {
        host.getActiveCard()?.setSpectrumLevels(levels)
    }

    fun destroy() {
        stopClockTicker()
        host.getActiveCard()?.unbind()
        host.setActiveCard(null)
        notifyVisibility(false)
    }

    private fun syncClockTicker() {
        val ev = activeEvent
        val need = (ev != null && mode != FluidMode.HIDDEN && screenOn && ev.chronometerEnabled && !ev.isPaused)
        if (need && !clockRunning) {
            clockRunning = true
            main.removeCallbacks(clockTickTask)
            main.postDelayed(clockTickTask, 1000L)
        } else if (!need && clockRunning) {
            stopClockTicker()
        }
    }

    private fun stopClockTicker() {
        clockRunning = false
        main.removeCallbacks(clockTickTask)
    }

    // ── Точные пропорции Redmi Note 12 4G (tapas) из проверенного dd7df18 ──

    private fun compactWidthFor(ev: FluidEvent?): Float {
        val hideSb = cfg.hideStatusBarIcons
        val hasDrop = (secondaryEvent != null)
        val refW = host.portraitRefWidthPx
        val screenW = host.screenWidthPx
        val pillH = cfg.pillHeightPx.coerceIn(48, 160)

        val raw = if (hideSb) {
            when (ev?.type) {
                FluidType.PRIVACY -> TapasDeviceProfile.ptToPx(74f, refW)
                FluidType.UNLOCK -> TapasDeviceProfile.ptToPx(112f, refW)
                FluidType.TORCH -> TapasDeviceProfile.ptToPx(146f, refW)
                FluidType.MEDIA -> TapasDeviceProfile.ptToPx(160f, refW)
                FluidType.TIMER -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.RECORDING -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.HOTSPOT -> TapasDeviceProfile.ptToPx(160f, refW)
                FluidType.PROGRESS -> TapasDeviceProfile.ptToPx(160f, refW)
                FluidType.BLUETOOTH -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.RINGER -> TapasDeviceProfile.ptToPx(170f, refW)
                FluidType.LOW_BATTERY -> TapasDeviceProfile.ptToPx(178f, refW)
                FluidType.CHARGING -> TapasDeviceProfile.ptToPx(178f, refW)
                FluidType.CALL -> TapasDeviceProfile.ptToPx(180f, refW)
                FluidType.NAVIGATION -> TapasDeviceProfile.ptToPx(176f, refW)
                FluidType.LIVE_UPDATE -> TapasDeviceProfile.ptToPx(176f, refW)
                FluidType.NOTIFICATION -> if (hasDrop) TapasDeviceProfile.ptToPx(182f, refW) else TapasDeviceProfile.ptToPx(206f, refW)
                null -> host.idlePillWidthPx()
            }
        } else {
            when (ev?.type) {
                FluidType.PRIVACY -> TapasDeviceProfile.ptToPx(70f, refW)
                FluidType.UNLOCK -> TapasDeviceProfile.ptToPx(102f, refW)
                FluidType.TORCH -> TapasDeviceProfile.ptToPx(138f, refW)
                FluidType.MEDIA -> TapasDeviceProfile.ptToPx(148f, refW)
                FluidType.TIMER -> TapasDeviceProfile.ptToPx(150f, refW)
                FluidType.RECORDING -> TapasDeviceProfile.ptToPx(150f, refW)
                FluidType.HOTSPOT -> TapasDeviceProfile.ptToPx(150f, refW)
                FluidType.PROGRESS -> TapasDeviceProfile.ptToPx(150f, refW)
                FluidType.BLUETOOTH -> TapasDeviceProfile.ptToPx(152f, refW)
                FluidType.RINGER -> TapasDeviceProfile.ptToPx(158f, refW)
                FluidType.LOW_BATTERY -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.CHARGING -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.CALL -> TapasDeviceProfile.ptToPx(164f, refW)
                FluidType.NAVIGATION -> TapasDeviceProfile.ptToPx(162f, refW)
                FluidType.LIVE_UPDATE -> TapasDeviceProfile.ptToPx(162f, refW)
                FluidType.NOTIFICATION -> TapasDeviceProfile.ptToPx(180f, refW)
                null -> host.idlePillWidthPx()
            }
        }
        val cap = when {
            hideSb && hasDrop -> (screenW - pillH - dp(44f)).coerceAtMost(dp(194f))
            hideSb -> (screenW - dp(44f)).coerceAtMost(dp(228f))
            ev?.type == FluidType.NOTIFICATION -> (screenW - dp(76f)).coerceIn(dp(160f), dp(218f))
            else -> (screenW * 0.44f).coerceAtMost(dp(174f))
        }
        return raw.coerceAtMost(cap)
    }

    private fun expandedHeightFor(ev: FluidEvent?): Float = when (ev?.type) {
        FluidType.MEDIA -> dp(172f)
        FluidType.NOTIFICATION -> if (ev.customContentView != null) dp(156f) else dp(140f)
        FluidType.NAVIGATION -> dp(138f)
        FluidType.LIVE_UPDATE -> if (ev.customContentView != null) dp(160f) else dp(150f)
        FluidType.PROGRESS -> dp(146f)
        FluidType.HOTSPOT -> dp(86f)
        FluidType.CALL -> dp(86f)
        FluidType.TIMER -> dp(86f)
        FluidType.RECORDING -> dp(86f)
        FluidType.BLUETOOTH -> dp(84f)
        FluidType.TORCH -> dp(86f)
        FluidType.LOW_BATTERY -> dp(82f)
        FluidType.UNLOCK -> dp(80f)
        FluidType.PRIVACY -> dp(80f)
        FluidType.CHARGING -> dp(74f)
        else -> dp(86f)
    }

    private fun expandedRadiusFor(ev: FluidEvent?, expH: Float): Float {
        val refW = host.portraitRefWidthPx
        return when (ev?.type) {
            FluidType.CALL,
            FluidType.TIMER,
            FluidType.RECORDING,
            FluidType.BLUETOOTH,
            FluidType.TORCH,
            FluidType.HOTSPOT,
            FluidType.LOW_BATTERY,
            FluidType.UNLOCK,
            FluidType.PRIVACY,
            FluidType.CHARGING -> min(expH * 0.5f, TapasDeviceProfile.ptToPx(44f, refW))
            else -> TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_EXPANDED_CORNER_RADIUS_PT, refW)
        }
    }

    private fun applyCurrentTargets(previousMode: FluidMode, impulseBounce: Boolean) {
        val compactH = cfg.pillHeightPx.coerceIn(48, 160).toFloat()
        val ev = activeEvent
        val hasDrop = (mode == FluidMode.COMPACT && secondaryEvent != null)

        val targetW: Float
        val targetH: Float
        val targetR: Float
        when (mode) {
            FluidMode.HIDDEN -> {
                targetW = host.idlePillWidthPx()
                targetH = compactH
                targetR = compactH * 0.5f
            }
            FluidMode.COMPACT -> {
                targetW = compactWidthFor(ev)
                targetH = compactH
                targetR = compactH * 0.5f
            }
            FluidMode.EXPANDED -> {
                targetW = host.computeExpandedWidthPx()
                targetH = expandedHeightFor(ev)
                targetR = expandedRadiusFor(ev, targetH)
            }
        }

        host.animateToTarget(
            mode = mode,
            previousMode = previousMode,
            targetW = targetW,
            targetH = targetH,
            targetRadius = targetR,
            showIdlePill = showIdlePillNow,
            hasDroplet = hasDrop,
            canExpand = canExpand(ev),
            impulseBounce = impulseBounce
        )
    }
}
