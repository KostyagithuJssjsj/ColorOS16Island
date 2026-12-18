package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import com.kostya.coloros16island.FluidAction
import com.kostya.coloros16island.FluidConfig
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidMode
import com.kostya.coloros16island.FluidType
import com.kostya.coloros16island.TapasDeviceProfile
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Контроллер слотов Dynamic Island (заменяет 4200-строчный монолит FluidCloudView).
 *
 * Управляет:
 *  - Привязкой модульных карточек ([MediaIslandCard], [CallIslandCard], [TimerIslandCard],
 *    [CamlEventCard], [LiveNotificationCard]) внутрь [IslandHostContainer.contentLayer].
 *  - Вторичной каплей [SecondaryDropletView] внутри [IslandHostContainer.dropletLayer].
 *  - Переходами HIDDEN <-> COMPACT <-> EXPANDED с расчётом габаритов через
 *    [TapasDeviceProfile.ptToPx] (без хардкода px и без раздувания в landscape).
 *  - Пробросом аудио-спектра, приватных индикаторов, состояния экрана и всех
 *    пользовательских коллбэков в [FluidWindowManager] / [ColorOSIslandModule].
 */
class IslandSlotController(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
    private fun dp(v: Float): Float = v * density

    private var host: IslandHostContainer? = null
    private var cfg: FluidConfig = FluidConfig.current
    private var mode: FluidMode = FluidMode.HIDDEN
    private var currentEv: FluidEvent? = null
    private var secondaryEv: FluidEvent? = null
    private var idlePillAllowed = false
    private var screenInteractive = true
    private var privacyCamActive = false
    private var privacyMicActive = false
    private var activeCard: BaseIslandCardView? = null
    private var lastReportedActive = false

    // Пул переиспользуемых модульных карточек (создаются лениво)
    private var mediaCard: MediaIslandCard? = null
    private var callCard: CallIslandCard? = null
    private var timerCard: TimerIslandCard? = null
    private var camlCard: CamlEventCard? = null
    private var liveCard: LiveNotificationCard? = null
    private val secondaryDroplet = SecondaryDropletView(context)

    // Коллбэки для FluidWindowManager и ColorOSIslandModule
    var onVisibilityActiveChanged: ((Boolean) -> Unit)? = null
    var onOpenEvent: ((FluidEvent) -> Unit)? = null
    var onTriggerAction: ((FluidEvent, FluidAction) -> Unit)? = null
    var onDismissEvent: ((FluidEvent) -> Unit)? = null
    var onCycleLiveActivity: ((Int) -> Unit)? = null
    var onSwapSecondary: (() -> Unit)? = null
    var onSelectStacked: ((String) -> Unit)? = null

    var onMediaPlayPause: (() -> Unit)? = null
        set(value) {
            field = value
            mediaCard?.onPlayPause = value
        }
    var onMediaPrev: (() -> Unit)? = null
        set(value) {
            field = value
            mediaCard?.onPrev = value
        }
    var onMediaNext: (() -> Unit)? = null
        set(value) {
            field = value
            mediaCard?.onNext = value
        }
    var onMediaSeek: ((Long) -> Unit)? = null
        set(value) {
            field = value
            mediaCard?.onSeek = value
        }

    private val autoCollapseTask = Runnable {
        if (mode == FluidMode.EXPANDED && currentEv?.isIncomingCall != true) {
            setExpanded(false)
        }
    }

    fun attachHost(newHost: IslandHostContainer) {
        if (host === newHost) return
        detachHost()
        host = newHost
        newHost.applyConfig(cfg)
        newHost.setScreenInteractive(screenInteractive)

        newHost.onExpandRequest = { setExpanded(true) }
        newHost.onCollapseRequest = { setExpanded(false) }
        newHost.onCycleStack = { delta -> onCycleLiveActivity?.invoke(delta) }
        newHost.onDismissRequest = { currentEv?.let { onDismissEvent?.invoke(it) } }
        newHost.onBodyTap = { handleBodyTap() }
        newHost.onBodyLongPress = { handleBodyLongPress() }
        newHost.onDropletTap = { onSwapSecondary?.invoke() }
        newHost.onDropletLongPress = {
            onSwapSecondary?.invoke()
            setExpanded(true)
        }
        newHost.onGeometryChanged = { body, drop, expP, dropP ->
            syncChildLayouts(body, drop, expP, dropP)
        }

        newHost.dropletLayer.removeAllViews()
        newHost.dropletLayer.addView(
            secondaryDroplet,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )

        mountCardIntoHost(activeCard)
        pushTargetGeometry()
    }

    fun detachHost() {
        val old = host ?: return
        host = null
        old.onExpandRequest = null
        old.onCollapseRequest = null
        old.onCycleStack = null
        old.onDismissRequest = null
        old.onBodyTap = null
        old.onBodyLongPress = null
        old.onDropletTap = null
        old.onDropletLongPress = null
        old.onGeometryChanged = null
        old.contentLayer.removeAllViews()
        old.dropletLayer.removeAllViews()
    }

    fun currentEvent(): FluidEvent? = currentEv
    fun currentMode(): FluidMode = mode

    fun recommendedWindowHeight(): Int {
        val portraitRefW = portraitWidthPx()
        val topMargin = TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_TOP_INSET_PT, portraitRefW)
        return (topMargin + dp(260f)).roundToInt().coerceAtLeast(dp(240f).roundToInt())
    }

    fun applyConfig(newCfg: FluidConfig) {
        cfg = newCfg
        host?.applyConfig(newCfg)
        pushTargetGeometry()
    }

    fun setIdlePillAllowed(allowed: Boolean) {
        if (idlePillAllowed == allowed) return
        idlePillAllowed = allowed
        if (currentEv == null) {
            pushTargetGeometry()
        }
    }

    fun setStackState(
        secondary: FluidEvent?,
        @Suppress("UNUSED_PARAMETER") others: List<FluidEvent>,
        @Suppress("UNUSED_PARAMETER") totalCount: Int,
        @Suppress("UNUSED_PARAMETER") activeLiveIndex: Int
    ) {
        secondaryEv = secondary
        secondaryDroplet.bind(secondary)
        pushTargetGeometry()
    }

    fun bind(event: FluidEvent?, expand: Boolean = false) {
        mainHandler.removeCallbacks(autoCollapseTask)
        currentEv = event
        if (event == null) {
            mode = FluidMode.HIDDEN
            mountCardIntoHost(null)
            pushTargetGeometry()
            reportActive(idlePillAllowed)
            return
        }

        val card = obtainCardFor(event.type)
        card.bind(event)
        mountCardIntoHost(card)

        mode = if (expand) FluidMode.EXPANDED else FluidMode.COMPACT
        if (mode == FluidMode.EXPANDED) {
            scheduleAutoCollapseIfNeeded()
        }
        pushTargetGeometry()
        reportActive(true)
    }

    fun updateInPlace(event: FluidEvent) {
        currentEv = event
        val card = activeCard
        if (card == null) {
            bind(event, expand = (mode == FluidMode.EXPANDED))
            return
        }
        card.updateInPlace(event)
        pushTargetGeometry()
    }

    fun setExpanded(expanded: Boolean) {
        if (currentEv == null) {
            mode = FluidMode.HIDDEN
            pushTargetGeometry()
            return
        }
        val next = if (expanded) FluidMode.EXPANDED else FluidMode.COMPACT
        if (mode == next) return
        mode = next
        mainHandler.removeCallbacks(autoCollapseTask)
        if (next == FluidMode.EXPANDED) {
            scheduleAutoCollapseIfNeeded()
        }
        pushTargetGeometry()
    }

    fun setScreenInteractive(interactive: Boolean) {
        screenInteractive = interactive
        if (!interactive) {
            mainHandler.removeCallbacks(autoCollapseTask)
        }
        host?.setScreenInteractive(interactive)
        activeCard?.onScreenInteractive(interactive)
        secondaryDroplet.setScreenInteractive(interactive)
    }

    fun setPrivacyIndicators(cameraActive: Boolean, micActive: Boolean) {
        privacyCamActive = cameraActive
        privacyMicActive = micActive
        camlCard?.setPrivacyIndicators(cameraActive, micActive)
    }

    fun updateAudioSpectrum(bands: FloatArray, energy: Float, beat: Float, spark: Float) {
        if (!screenInteractive || mode == FluidMode.HIDDEN) return
        activeCard?.updateAudioSpectrum(bands, energy, beat, spark)
        secondaryDroplet.updateAudioSpectrum(bands)
    }

    fun destroy() {
        mainHandler.removeCallbacks(autoCollapseTask)
        detachHost()
        currentEv = null
        secondaryEv = null
        activeCard = null
        mode = FluidMode.HIDDEN
    }

    private fun handleBodyTap() {
        val ev = currentEv ?: return
        if (mode == FluidMode.COMPACT) {
            onOpenEvent?.invoke(ev)
        } else if (mode == FluidMode.EXPANDED) {
            onOpenEvent?.invoke(ev)
        }
    }

    private fun handleBodyLongPress() {
        if (currentEv == null) return
        setExpanded(mode != FluidMode.EXPANDED)
    }

    private fun scheduleAutoCollapseIfNeeded() {
        mainHandler.removeCallbacks(autoCollapseTask)
        val ev = currentEv ?: return
        if (ev.type == FluidType.CALL && ev.isIncomingCall) return
        val timeoutMs = 6500L
        mainHandler.postDelayed(autoCollapseTask, timeoutMs)
    }

    private fun reportActive(active: Boolean) {
        if (lastReportedActive == active) return
        lastReportedActive = active
        onVisibilityActiveChanged?.invoke(active)
    }

    private fun obtainCardFor(type: FluidType): BaseIslandCardView {
        val card: BaseIslandCardView = when (type) {
            FluidType.MEDIA -> mediaCard ?: MediaIslandCard(context).also {
                it.onPlayPause = onMediaPlayPause
                it.onPrev = onMediaPrev
                it.onNext = onMediaNext
                it.onSeek = onMediaSeek
                mediaCard = it
            }
            FluidType.CALL -> callCard ?: CallIslandCard(context).also { callCard = it }
            FluidType.TIMER, FluidType.RECORDING -> timerCard ?: TimerIslandCard(context).also { timerCard = it }
            FluidType.CHARGING, FluidType.LOW_BATTERY, FluidType.UNLOCK,
            FluidType.RINGER, FluidType.BLUETOOTH, FluidType.TORCH,
            FluidType.PRIVACY, FluidType.HOTSPOT -> camlCard ?: CamlEventCard(context).also {
                it.setPrivacyIndicators(privacyCamActive, privacyMicActive)
                camlCard = it
            }
            FluidType.NOTIFICATION, FluidType.LIVE_UPDATE,
            FluidType.NAVIGATION, FluidType.PROGRESS -> liveCard ?: LiveNotificationCard(context).also { liveCard = it }
        }
        card.onActionClicked = { ev, action -> onTriggerAction?.invoke(ev, action) }
        card.onOpenClicked = { ev -> onOpenEvent?.invoke(ev) }
        card.onScreenInteractive(screenInteractive)
        return card
    }

    private fun mountCardIntoHost(card: BaseIslandCardView?) {
        activeCard = card
        val h = host ?: return
        if (card == null) {
            h.contentLayer.removeAllViews()
            return
        }
        if (card.parent === h.contentLayer && h.contentLayer.childCount == 1) return
        h.contentLayer.removeAllViews()
        (card.parent as? FrameLayout)?.removeView(card)
        h.contentLayer.addView(
            card,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.TOP or Gravity.START
            )
        )
    }

    private fun portraitWidthPx(): Int =
        min(context.resources.displayMetrics.widthPixels, context.resources.displayMetrics.heightPixels).coerceAtLeast(1)

    private fun pushTargetGeometry() {
        val h = host ?: return
        val portraitRefW = portraitWidthPx()
        val pillH = cfg.pillHeightPx.toFloat().coerceAtLeast(
            TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_COMPACT_HEIGHT_PT, portraitRefW)
        )

        if (currentEv == null) {
            if (idlePillAllowed) {
                val idleW = TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_IDLE_PILL_WIDTH_PT, portraitRefW)
                h.setTargetState(
                    newMode = FluidMode.COMPACT,
                    targetWidthPx = idleW,
                    targetHeightPx = pillH,
                    targetRadiusPx = pillH * 0.5f,
                    showDroplet = false
                )
            } else {
                val camDia = dp(24f)
                h.setTargetState(
                    newMode = FluidMode.HIDDEN,
                    targetWidthPx = camDia,
                    targetHeightPx = camDia,
                    targetRadiusPx = camDia * 0.5f,
                    showDroplet = false
                )
            }
            return
        }

        val card = activeCard
        if (mode == FluidMode.EXPANDED) {
            val expW = TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_EXPANDED_WIDTH_PT, portraitRefW)
            val expH = card?.targetExpandedHeightPx(portraitRefW, cfg) ?: dp(132f)
            val expRad = TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_EXPANDED_CORNER_RADIUS_PT, portraitRefW)
            h.setTargetState(
                newMode = FluidMode.EXPANDED,
                targetWidthPx = expW,
                targetHeightPx = expH,
                targetRadiusPx = expRad,
                showDroplet = false
            )
        } else {
            val compW = card?.targetCompactWidthPx(portraitRefW, cfg)
                ?: TapasDeviceProfile.ptToPx(TapasDeviceProfile.IOS_COMPACT_WIDTH_PT, portraitRefW)
            h.setTargetState(
                newMode = FluidMode.COMPACT,
                targetWidthPx = compW,
                targetHeightPx = pillH,
                targetRadiusPx = pillH * 0.5f,
                showDroplet = secondaryEv != null
            )
        }
    }

    private fun syncChildLayouts(body: RectF, drop: RectF, expandProgress: Float, dropProgress: Float) {
        val card = activeCard
        if (card != null && !body.isEmpty) {
            val bw = body.width().roundToInt().coerceAtLeast(1)
            val bh = body.height().roundToInt().coerceAtLeast(1)
            val lp = card.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && (lp.width != bw || lp.height != bh)) {
                lp.width = bw
                lp.height = bh
                card.layoutParams = lp
            }
            card.translationX = body.left
            card.translationY = body.top
            card.onContainerGeometryChanged(body.width(), body.height(), expandProgress)
        }
        secondaryDroplet.syncGeometry(drop, dropProgress)
    }
}
