package com.kostya.coloros16island

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.UiModeManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.telephony.TelephonyManager
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Управляет Samsung One UI 8 Quick Panel внутри SystemUI:
 * 1) Невидимая зона перехвата свайпа от правого верхнего края (правые 36% статус-бара).
 * 2) Полноэкранное окно ControlCenterView с нативным размытием фона Android 12+ (blurBehindRadius).
 */
class ControlCenterWindowManager(private val context: Context) {

    companion object {
        private const val TAG = "FluidCloud16"
        private const val TYPE_NAVIGATION_BAR_PANEL = 2024
        private const val TYPE_STATUS_BAR_SUB_PANEL = 2017
        private const val TYPE_STATUS_BAR_ADDITIONAL = 2041
        private const val PRIVATE_FLAG_TRUSTED_OVERLAY = 0x20000000
        private const val PRIVATE_FLAG_NO_MOVE_ANIMATION = 0x00000040
        private const val BAL_ALLOW_ALWAYS_API36 = 3
        private const val MAX_BLUR_RADIUS_PX = 72
        private const val BLUR_STEP_PX = 8
        private const val BLUR_THROTTLE_MS = 32L
        private const val BRIGHTNESS_THROTTLE_MS = 40L
        @Volatile private var activePanelViewRef: java.lang.ref.WeakReference<View>? = null
        @Volatile private var activeEdgeViewRef: java.lang.ref.WeakReference<View>? = null
    }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    val view = ControlCenterView(context)

    var onMediaPrev: (() -> Unit)? = null
    var onMediaPlayPause: (() -> Unit)? = null
    var onMediaNext: (() -> Unit)? = null
    var onOpenMediaApp: (() -> Unit)? = null
    var onRequestMediaSnapshot: (() -> FluidEvent?)? = null
    var onPanelVisibilityChanged: ((open: Boolean) -> Unit)? = null

    private var panelParams: WindowManager.LayoutParams? = null
    private var panelAttached = false
    private var edgeView: EdgeTriggerView? = null
    private var edgeParams: WindowManager.LayoutParams? = null
    private var edgeAttached = false

    private var enabled = true
    private var fullscreenHidden = false
    private var keyguardLocked = false
    private var torchCameraId: String? = null
    private var torchEnabledNow = false
    private var lastAppliedBlur = -1
    private var lastBlurUpdateMs = 0L
    private var lastBrightnessWriteMs = 0L
    private var pendingBrightnessFrac = -1f
    private val brightnessWriteTask = Runnable {
        val frac = pendingBrightnessFrac
        if (frac >= 0f) {
            pendingBrightnessFrac = -1f
            writeSystemBrightnessNow(frac)
        }
    }

    private val density: Float get() = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    init {
        view.visibility = View.GONE
        view.onBlurProgressChanged = { p -> applyBlurProgress(p) }
        view.onClosing = {
            edgeView?.clearPullFlagOnly()
            setPanelTouchable(false)
            updateEdgeTriggerVisibility()
            onPanelVisibilityChanged?.invoke(false)
        }
        view.onDismissed = {
            setPanelTouchable(false)
            updateEdgeTriggerVisibility()
            onPanelVisibilityChanged?.invoke(false)
        }
        view.onToggleAirplane = { toggleAirplaneMode() }
        view.onToggleMobileData = { toggleMobileData() }
        view.onToggleWifi = { toggleWifi() }
        view.onToggleBluetooth = { toggleBluetooth() }
        view.onOpenHotspotSettings = { launchHotspotSettings() }
        view.onToggleRotationLock = { toggleRotationLock() }
        view.onToggleDarkMode = { toggleDarkMode() }
        view.onToggleDnd = { toggleDnd() }
        view.onToggleRinger = { cycleRingerMode() }
        view.onToggleTorch = { toggleTorch() }
        view.onToggleLowPower = { toggleLowPowerMode() }
        view.onOpenSoundSettings = { launchSoundSettings() }
        view.onOpenModesSettings = { launchModesSettings() }
        view.onOpenCastSettings = { launchCastSettings() }
        view.onOpenTimer = { launchTimer() }
        view.onOpenCalculator = { launchCalculator() }
        view.onOpenCamera = { launchCamera() }
        view.onOpenSettings = { launchSettings() }
        view.onOpenPowerMenu = { triggerScreenSleepOrSettings() }
        view.onOpenMediaApp = { onOpenMediaApp?.invoke() }
        view.onMediaPrev = {
            onMediaPrev?.invoke()
            scheduleRefreshIfOpen(180L)
        }
        view.onMediaPlayPause = {
            onMediaPlayPause?.invoke()
            scheduleRefreshIfOpen(180L)
        }
        view.onMediaNext = {
            onMediaNext?.invoke()
            scheduleRefreshIfOpen(180L)
        }
        view.onBrightnessChanged = { frac -> setSystemBrightness(frac) }
        view.onVolumeChanged = { frac -> setSystemVolume(frac) }
    }

    private fun scheduleRefreshIfOpen(delayMs: Long) {
        main.postDelayed({
            if (view.isOpenOrOpening()) refreshSystemState()
        }, delayMs)
    }

    private fun isDeviceLockedNow(): Boolean {
        if (keyguardLocked) return true
        return runCatching {
            val km = context.getSystemService(KeyguardManager::class.java)
            km?.isKeyguardLocked == true || km?.isDeviceLocked == true
        }.getOrDefault(false)
    }

    fun attachEdgeHandle() {
        main.post {
            enabled = FluidConfig.current.enabled && FluidConfig.current.showControlCenter
            if (enabled && !edgeAttached) {
                installEdgeHandleInternal()
            }
            updateEdgeTriggerVisibility()
        }
    }

    fun applyConfig(cfg: FluidConfig) {
        main.post {
            enabled = cfg.enabled && cfg.showControlCenter
            if (!enabled) {
                edgeView?.cancelActivePull()
                if (view.isOpenOrOpening()) view.close()
            } else if (!edgeAttached) {
                installEdgeHandleInternal()
            }
            updateEdgeTriggerVisibility()
        }
    }

    fun setFullscreenHidden(hidden: Boolean) {
        main.post {
            fullscreenHidden = hidden
            if (hidden) {
                edgeView?.cancelActivePull()
                if (view.isOpenOrOpening()) view.close()
            }
            updateEdgeTriggerVisibility()
        }
    }

    fun setKeyguardLocked(locked: Boolean) {
        main.post {
            keyguardLocked = locked
            if (locked) {
                edgeView?.cancelActivePull()
                if (view.isOpenOrOpening()) view.closeImmediate()
            }
            updateEdgeTriggerVisibility()
        }
    }

    private fun resolveRearFlashCameraId(cm: CameraManager): String? {
        val ids = runCatching { cm.cameraIdList }.getOrNull() ?: return null
        var fallbackFlash: String? = null
        for (id in ids) {
            val chars = runCatching { cm.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) continue
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) return id
            if (fallbackFlash == null) fallbackFlash = id
        }
        return fallbackFlash
    }

    fun updateTorchState(cameraId: String?, on: Boolean) {
        main.post {
            if (cameraId != null) {
                val tracked = torchCameraId ?: run {
                    val cm = context.getSystemService(CameraManager::class.java)
                    if (cm != null) resolveRearFlashCameraId(cm) else null
                }
                if (tracked != null) {
                    torchCameraId = tracked
                    // Ignore OFF reports from secondary/front cameras when rear torch is tracked
                    if (!on && cameraId != tracked) return@post
                }
                if (on) torchCameraId = cameraId
            }
            torchEnabledNow = on
            if (view.isOpenOrOpening()) {
                refreshSystemState()
            }
        }
    }

    fun notifyMediaUpdated() {
        main.post {
            if (view.isOpenOrOpening()) {
                refreshSystemState()
            }
        }
    }

    fun openPanel() {
        main.post {
            if (!enabled || isDeviceLockedNow()) return@post
            ensurePanelAttached()
            if (!panelAttached) return@post
            refreshSystemState()
            setPanelTouchable(true)
            onPanelVisibilityChanged?.invoke(true)
            view.open()
            updateEdgeTriggerVisibility()
        }
    }

    fun closePanel() {
        main.post {
            edgeView?.cancelActivePull()
            if (view.isOpenOrOpening()) {
                view.close()
            }
        }
    }

    fun closePanelImmediate() {
        main.post {
            edgeView?.cancelActivePull()
            if (view.isOpenOrOpening() || view.visibility == View.VISIBLE) {
                view.closeImmediate()
            }
        }
    }

    private fun computeEdgeDimensions(): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val isLandscape = dm.widthPixels > dm.heightPixels
        val handleW = (dm.widthPixels * 0.36f).toInt().coerceAtLeast(dp(110f).toInt())
        val rawStatusBarH = runCatching {
            val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (id > 0) context.resources.getDimensionPixelSize(id) else dp(32f).toInt()
        }.getOrDefault(dp(32f).toInt())
        val handleH = if (isLandscape) {
            rawStatusBarH.coerceIn(dp(16f).toInt(), dp(24f).toInt())
        } else {
            rawStatusBarH.coerceIn(dp(26f).toInt(), dp(48f).toInt())
        }
        return handleW to handleH
    }

    private inner class EdgeTriggerView(ctx: Context) : View(ctx) {
        private var startX = 0f
        private var startY = 0f
        private var pulling = false

        fun clearPullFlagOnly() {
            pulling = false
        }

        fun cancelActivePull() {
            if (pulling) {
                pulling = false
                setPanelTouchable(false)
                view.finishInteractivePull(false)
                updateEdgeTriggerVisibility()
            }
        }

        override fun onConfigurationChanged(newConfig: Configuration?) {
            super.onConfigurationChanged(newConfig)
            val lp = edgeParams ?: return
            val (w, h) = computeEdgeDimensions()
            if (lp.width != w || lp.height != h) {
                lp.width = w
                lp.height = h
                runCatching { wm?.updateViewLayout(this, lp) }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!enabled || fullscreenHidden || isDeviceLockedNow()) {
                cancelActivePull()
                return false
            }
            val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(18f)
            return try {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = event.rawX
                        startY = event.rawY
                        pulling = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - startX
                        val dy = event.rawY - startY
                        if (!pulling && dy > touchSlop && dy > abs(dx) * 1.1f) {
                            ensurePanelAttached()
                            if (!panelAttached) return true
                            pulling = true
                            refreshSystemState()
                            onPanelVisibilityChanged?.invoke(true)
                        }
                        if (pulling) {
                            val prog = (dy / dp(210f)).coerceIn(0.05f, 1.06f)
                            view.startInteractivePull(prog)
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (pulling) {
                            val dy = event.rawY - startY
                            pulling = false
                            val open = dy > dp(52f)
                            setPanelTouchable(open)
                            view.finishInteractivePull(open)
                            updateEdgeTriggerVisibility()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        cancelActivePull()
                        true
                    }
                    else -> false
                }
            } catch (t: Throwable) {
                Log.e(TAG, "EdgeHandle touch caught", t)
                cancelActivePull()
                false
            }
        }
    }

    private fun installEdgeHandleInternal() {
        if (edgeAttached || wm == null) return
        activeEdgeViewRef?.get()?.let { oldEdge ->
            if (oldEdge !== edgeView && oldEdge.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(oldEdge) }
                    .onFailure { runCatching { wm.removeView(oldEdge) } }
                Log.w(TAG, "Removed stale duplicate IOSControlCenterEdge before attaching new one")
            }
        }
        val (handleW, handleH) = computeEdgeDimensions()
        val handle = EdgeTriggerView(context)

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        val lp = WindowManager.LayoutParams(
            handleW,
            handleH,
            TYPE_NAVIGATION_BAR_PANEL,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = 0
            windowAnimations = 0
            title = "IOSControlCenterEdge"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        applyPrivateFlags(lp)

        for (type in intArrayOf(TYPE_NAVIGATION_BAR_PANEL, TYPE_STATUS_BAR_SUB_PANEL, TYPE_STATUS_BAR_ADDITIONAL)) {
            if (handle.parent != null) runCatching { wm.removeViewImmediate(handle) }
            lp.type = type
            val ok = runCatching {
                wm.addView(handle, lp)
                edgeView = handle
                edgeParams = lp
                edgeAttached = true
                activeEdgeViewRef = java.lang.ref.WeakReference(handle)
                Log.i(TAG, "OneUI8 QuickPanel top-right edge trigger attached (w=$handleW, h=$handleH, type=$type)")
            }
            if (ok.isSuccess) return
        }
        Log.w(TAG, "Failed to attach Control Center edge trigger")
    }

    private fun updateEdgeTriggerVisibility() {
        val ev = edgeView ?: return
        val lp = edgeParams ?: return
        val wantActive = enabled && !fullscreenHidden && !keyguardLocked && !view.isOpenOrOpening()
        ev.visibility = if (wantActive) View.VISIBLE else View.GONE
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val nextFlags = if (wantActive) baseFlags else (baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        if (lp.flags != nextFlags) {
            lp.flags = nextFlags
            runCatching { wm?.updateViewLayout(ev, lp) }
        }
    }

    private fun ensurePanelAttached() {
        if ((panelAttached && view.isAttachedToWindow) || wm == null) return
        panelAttached = false
        activePanelViewRef?.get()?.let { oldPanel ->
            if (oldPanel !== view && oldPanel.isAttachedToWindow) {
                runCatching { wm.removeViewImmediate(oldPanel) }
                    .onFailure { runCatching { wm.removeView(oldPanel) } }
                Log.w(TAG, "Removed stale duplicate IOSControlCenterPanel before attaching new one")
            }
        }
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            TYPE_NAVIGATION_BAR_PANEL,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            windowAnimations = 0
            title = "IOSControlCenterPanel"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { blurBehindRadius = 0 }
            }
        }
        applyPrivateFlags(lp)

        for (type in intArrayOf(TYPE_NAVIGATION_BAR_PANEL, TYPE_STATUS_BAR_SUB_PANEL, TYPE_STATUS_BAR_ADDITIONAL)) {
            if (view.parent != null) runCatching { wm.removeViewImmediate(view) }
            lp.type = type
            val ok = runCatching {
                wm.addView(view, lp)
                panelParams = lp
                panelAttached = true
                lastAppliedBlur = 0
                activePanelViewRef = java.lang.ref.WeakReference(view)
                Log.i(TAG, "OneUI8 QuickPanel attached (type=$type, Android 12+ blurBehind ready)")
            }
            if (ok.isSuccess) return
        }
        Log.e(TAG, "Failed to attach OneUI8 QuickPanel on all candidate types")
    }

    private fun setPanelTouchable(touchable: Boolean) {
        val lp = panelParams ?: return
        var flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (lastAppliedBlur > 0) {
            flags = flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        }
        if (touchable) {
            // Focusable so Back key & system Back gesture dismiss the panel
            flags = flags or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        } else {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (lp.flags != flags) {
            val prev = lp.flags
            lp.flags = flags
            val res = runCatching { wm?.updateViewLayout(view, lp) }
            if (res.isFailure) {
                lp.flags = prev
            } else if (touchable) {
                view.requestFocus()
            }
        }
    }

    private fun applyBlurProgress(progress: Float) {
        if (!panelAttached || !progress.isFinite() || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val lp = panelParams ?: return
        val rawRadius = (progress.coerceIn(0f, 1f) * MAX_BLUR_RADIUS_PX).roundToInt()
        val radius = when {
            rawRadius <= 0 -> 0
            rawRadius >= MAX_BLUR_RADIUS_PX -> MAX_BLUR_RADIUS_PX
            else -> ((rawRadius + BLUR_STEP_PX / 2) / BLUR_STEP_PX) * BLUR_STEP_PX
        }
        if (radius == lastAppliedBlur) return
        val now = SystemClock.elapsedRealtime()
        if (radius != 0 && radius != MAX_BLUR_RADIUS_PX && now - lastBlurUpdateMs < BLUR_THROTTLE_MS) {
            return
        }
        val prevFlags = lp.flags
        val prevRadius = lp.blurBehindRadius
        lp.blurBehindRadius = radius
        if (radius > 0) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        } else {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
        }
        val ok = runCatching { wm?.updateViewLayout(view, lp) }.isSuccess
        if (ok) {
            lastAppliedBlur = radius
            lastBlurUpdateMs = now
        } else {
            lp.flags = prevFlags
            lp.blurBehindRadius = prevRadius
        }
    }

    private fun applyPrivateFlags(lp: WindowManager.LayoutParams) {
        runCatching {
            val f = WindowManager.LayoutParams::class.java.getDeclaredField("privateFlags")
            f.isAccessible = true
            var mask = PRIVATE_FLAG_NO_MOVE_ANIMATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                mask = mask or PRIVATE_FLAG_TRUSTED_OVERLAY
            }
            f.setInt(lp, f.getInt(lp) or mask)
        }
    }

    // ── Чтение и переключение реального состояния Android SystemUI ───────────

    private fun readSystemBrightnessFraction(): Float {
        val dm = context.getSystemService(DisplayManager::class.java)
        val dmVal = runCatching {
            if (dm != null) {
                val m = DisplayManager::class.java.getMethod("getBrightness", Int::class.javaPrimitiveType)
                (m.invoke(dm, Display.DEFAULT_DISPLAY) as? Float)?.takeIf { it.isFinite() && it >= 0f }
            } else null
        }.getOrNull()
        if (dmVal != null) return dmVal.coerceIn(0f, 1f)

        val cr = context.contentResolver
        val floatSetting = runCatching {
            Settings.System.getFloat(cr, "screen_brightness_float")
        }.getOrNull()?.takeIf { it.isFinite() && it >= 0f }
        if (floatSetting != null) return floatSetting.coerceIn(0f, 1f)

        val maxInt = runCatching {
            val pm = context.getSystemService(PowerManager::class.java)
            if (pm != null) {
                val m = PowerManager::class.java.getMethod("getMaximumScreenBrightnessSetting")
                (m.invoke(pm) as? Int)?.takeIf { it > 0 }
            } else null
        }.getOrNull() ?: runCatching {
            val id = context.resources.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
            if (id > 0) context.resources.getInteger(id).takeIf { it > 0 } else null
        }.getOrNull() ?: 255

        return runCatching {
            Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, maxInt / 2).toFloat() / maxInt.toFloat()
        }.getOrDefault(0.5f).coerceIn(0f, 1f)
    }

    @SuppressLint("MissingPermission")
    fun refreshSystemState() {
        val cr = context.contentResolver
        val wifiOn = runCatching {
            context.getSystemService(WifiManager::class.java)?.isWifiEnabled == true
        }.getOrDefault(false)

        val btOn = runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
        }.getOrDefault(false)

        val mobileOn = runCatching {
            val tm = context.getSystemService(TelephonyManager::class.java)
            tm?.isDataEnabled == true
        }.getOrDefault(false)

        val airplaneOn = runCatching {
            Settings.Global.getInt(cr, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
        }.getOrDefault(false)

        val rotLocked = runCatching {
            Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1) == 0
        }.getOrDefault(false)

        val dndOn = runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            val filter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
            filter != NotificationManager.INTERRUPTION_FILTER_ALL && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        }.getOrDefault(false)

        val am = context.getSystemService(AudioManager::class.java)
        val ringerMode = runCatching { am?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL }.getOrDefault(2)

        val bright = readSystemBrightnessFraction()

        val vol = runCatching {
            val maxV = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
            val curV = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: 7
            curV.toFloat() / maxV.toFloat()
        }.getOrDefault(0.5f).coerceIn(0f, 1f)

        val sticky = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batPct = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(1, 100) else 85
        val charging = (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

        val hotspotOn = runCatching {
            val wmSvc = context.getSystemService(WifiManager::class.java)
            if (wmSvc != null) {
                val m = WifiManager::class.java.getMethod("isWifiApEnabled")
                (m.invoke(wmSvc) as? Boolean) == true
            } else false
        }.getOrDefault(false)

        val darkModeOn = runCatching {
            val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            uiMode == Configuration.UI_MODE_NIGHT_YES
        }.getOrDefault(true)

        val lowPowerOn = runCatching {
            context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        }.getOrDefault(false)

        val media = onRequestMediaSnapshot?.invoke()

        view.updateState(
            ControlCenterState(
                wifiOn = wifiOn,
                bluetoothOn = btOn,
                mobileDataOn = mobileOn,
                airplaneOn = airplaneOn,
                hotspotOn = hotspotOn,
                rotationLocked = rotLocked,
                darkModeOn = darkModeOn,
                dndOn = dndOn,
                torchOn = torchEnabledNow,
                lowPowerOn = lowPowerOn,
                ringerMode = ringerMode,
                brightness = bright,
                volume = vol,
                batteryPct = batPct,
                charging = charging,
                mediaTitle = media?.title ?: "",
                mediaArtist = media?.subtitle ?: "",
                mediaPlaying = media?.isPlaying == true,
                mediaArtwork = media?.artwork
            )
        )
    }

    @Suppress("DEPRECATION")
    private fun toggleWifi() {
        val wmSvc = context.getSystemService(WifiManager::class.java)
        val cur = runCatching { wmSvc?.isWifiEnabled == true }.getOrDefault(false)
        val ok = runCatching { wmSvc?.setWifiEnabled(!cur) == true }.getOrDefault(false)
        if (!ok) {
            launchActivitySafe(Intent(Settings.ACTION_WIFI_SETTINGS))
            closePanel()
            return
        }
        scheduleRefreshIfOpen(350L)
        scheduleRefreshIfOpen(1100L)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun toggleBluetooth() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val cur = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
        val ok = runCatching {
            if (cur) adapter?.disable() == true else adapter?.enable() == true
        }.getOrDefault(false)
        if (!ok) {
            launchActivitySafe(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            closePanel()
            return
        }
        scheduleRefreshIfOpen(450L)
        scheduleRefreshIfOpen(1300L)
    }

    @SuppressLint("MissingPermission")
    private fun toggleMobileData() {
        val tm = context.getSystemService(TelephonyManager::class.java)
        val cur = runCatching { tm?.isDataEnabled == true }.getOrDefault(false)
        val ok = runCatching {
            if (tm != null) {
                val m = TelephonyManager::class.java.getMethod("setDataEnabled", Boolean::class.javaPrimitiveType)
                m.invoke(tm, !cur)
                true
            } else false
        }.getOrDefault(false)
        if (!ok) {
            launchActivitySafe(Intent(Settings.ACTION_DATA_ROAMING_SETTINGS))
            closePanel()
            return
        }
        scheduleRefreshIfOpen(280L)
    }

    private fun toggleAirplaneMode() {
        val cr = context.contentResolver
        val cur = runCatching { Settings.Global.getInt(cr, Settings.Global.AIRPLANE_MODE_ON, 0) == 1 }.getOrDefault(false)
        val next = !cur
        val ok = runCatching {
            val cm = context.getSystemService(android.net.ConnectivityManager::class.java)
            if (cm != null) {
                val m = android.net.ConnectivityManager::class.java.getMethod("setAirplaneMode", Boolean::class.javaPrimitiveType)
                m.invoke(cm, next)
                true
            } else false
        }.getOrDefault(false) || runCatching {
            Settings.Global.putInt(cr, Settings.Global.AIRPLANE_MODE_ON, if (next) 1 else 0)
            context.sendBroadcast(Intent(Intent.ACTION_AIRPLANE_MODE_CHANGED).putExtra("state", next))
            true
        }.getOrDefault(false)
        if (!ok) {
            launchActivitySafe(Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS))
            closePanel()
            return
        }
        scheduleRefreshIfOpen(300L)
    }

    private fun toggleRotationLock() {
        val cr = context.contentResolver
        val curAuto = runCatching { Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1) == 1 }.getOrDefault(true)
        val lockedViaPolicy = runCatching {
            val cls = Class.forName("com.android.internal.view.RotationPolicy")
            val m = cls.getMethod("setRotationLock", Context::class.java, Boolean::class.javaPrimitiveType)
            m.invoke(null, context, curAuto)
            true
        }.getOrDefault(false)
        if (!lockedViaPolicy) {
            runCatching {
                if (curAuto) {
                    val curRot = runCatching {
                        context.getSystemService(DisplayManager::class.java)
                            ?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
                    }.getOrDefault(Surface.ROTATION_0)
                    Settings.System.putInt(cr, Settings.System.USER_ROTATION, curRot)
                }
                Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, if (curAuto) 0 else 1)
            }
        }
        refreshSystemState()
    }

    private fun toggleDnd() {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val ok = runCatching {
            val cur = nm.currentInterruptionFilter
            val next = if (cur == NotificationManager.INTERRUPTION_FILTER_ALL || cur == NotificationManager.INTERRUPTION_FILTER_UNKNOWN) {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
            } else {
                NotificationManager.INTERRUPTION_FILTER_ALL
            }
            nm.setInterruptionFilter(next)
            true
        }.getOrDefault(false)
        if (!ok) {
            launchModesSettings()
            closePanel()
            return
        }
        scheduleRefreshIfOpen(140L)
    }

    private fun cycleRingerMode() {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val next = when (runCatching { am.ringerMode }.getOrDefault(AudioManager.RINGER_MODE_NORMAL)) {
            AudioManager.RINGER_MODE_NORMAL -> AudioManager.RINGER_MODE_SILENT
            AudioManager.RINGER_MODE_SILENT -> AudioManager.RINGER_MODE_VIBRATE
            else -> AudioManager.RINGER_MODE_NORMAL
        }
        val ok = runCatching {
            val m = AudioManager::class.java.getMethod("setRingerModeInternal", Int::class.javaPrimitiveType)
            m.invoke(am, next)
            true
        }.getOrDefault(false) || runCatching {
            am.ringerMode = next
            true
        }.getOrDefault(false)
        if (!ok) {
            launchSoundSettings()
            closePanel()
            return
        }
        scheduleRefreshIfOpen(120L)
    }

    private fun toggleTorch() {
        val cm = context.getSystemService(CameraManager::class.java) ?: return
        runCatching {
            val camId = torchCameraId ?: resolveRearFlashCameraId(cm)
            if (camId != null) {
                torchCameraId = camId
                val next = !torchEnabledNow
                cm.setTorchMode(camId, next)
                torchEnabledNow = next
            }
        }
        refreshSystemState()
    }

    private fun setSystemBrightness(frac: Float) {
        if (!frac.isFinite()) return
        val clamped = frac.coerceIn(0f, 1f)
        val now = SystemClock.elapsedRealtime()
        if (now - lastBrightnessWriteMs >= BRIGHTNESS_THROTTLE_MS) {
            main.removeCallbacks(brightnessWriteTask)
            pendingBrightnessFrac = -1f
            writeSystemBrightnessNow(clamped)
        } else {
            pendingBrightnessFrac = clamped
            main.removeCallbacks(brightnessWriteTask)
            main.postDelayed(brightnessWriteTask, BRIGHTNESS_THROTTLE_MS)
        }
    }

    private fun writeSystemBrightnessNow(frac: Float) {
        lastBrightnessWriteMs = SystemClock.elapsedRealtime()
        val safe = frac.coerceIn(0.01f, 1f)
        // Prefer DisplayManager.setBrightness(displayId, float) — works on 0..4095/0..16383 panels & preserves Adaptive Brightness
        val dm = context.getSystemService(DisplayManager::class.java)
        val okDm = runCatching {
            if (dm != null) {
                val m = DisplayManager::class.java.getMethod(
                    "setBrightness",
                    Int::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType
                )
                m.invoke(dm, Display.DEFAULT_DISPLAY, safe)
                true
            } else false
        }.getOrDefault(false)
        if (okDm) return

        val cr = context.contentResolver
        runCatching {
            val maxInt = runCatching {
                val pm = context.getSystemService(PowerManager::class.java)
                if (pm != null) {
                    val m = PowerManager::class.java.getMethod("getMaximumScreenBrightnessSetting")
                    (m.invoke(pm) as? Int)?.takeIf { it > 0 }
                } else null
            }.getOrNull() ?: 255
            val minInt = (maxInt * 0.02f).roundToInt().coerceAtLeast(1)
            val v = (safe * maxInt).roundToInt().coerceIn(minInt, maxInt)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v)
        }
    }

    private fun setSystemVolume(frac: Float) {
        if (!frac.isFinite()) return
        val am = context.getSystemService(AudioManager::class.java) ?: return
        runCatching {
            val maxV = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val target = (frac.coerceIn(0f, 1f) * maxV).roundToInt().coerceIn(0, maxV)
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != target) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
        }
    }

    @SuppressLint("WrongConstant")
    @Suppress("DEPRECATION")
    private fun buildBalBundle(): Bundle {
        val opts = ActivityOptions.makeBasic()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val mode = if (Build.VERSION.SDK_INT >= 36) BAL_ALLOW_ALWAYS_API36 else ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
            runCatching { opts.setPendingIntentBackgroundActivityStartMode(mode) }
        }
        return opts.toBundle()
    }

    private fun launchActivitySafe(intent: Intent): Boolean {
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            context.startActivity(intent, buildBalBundle())
            true
        }.onFailure {
            Log.w(TAG, "ControlCenter launch failed: ${it.message}")
        }.getOrDefault(false)
    }

    private fun launchTimer() {
        val timers = Intent(AlarmClock.ACTION_SHOW_TIMERS)
        if (timers.resolveActivity(context.packageManager) != null && launchActivitySafe(timers)) return
        val alarms = Intent(AlarmClock.ACTION_SHOW_ALARMS)
        if (alarms.resolveActivity(context.packageManager) != null && launchActivitySafe(alarms)) return
        for (pkg in arrayOf("com.google.android.deskclock", "com.android.deskclock", "com.sec.android.app.clockpackage", "com.android.clock")) {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null && launchActivitySafe(launch)) return
        }
    }

    private fun launchCalculator() {
        val i = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALCULATOR)
        if (i.resolveActivity(context.packageManager) != null) {
            launchActivitySafe(i)
        } else {
            launchSettings()
        }
    }

    private fun launchCamera() {
        launchActivitySafe(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
    }

    private fun toggleDarkMode() {
        val uiMgr = context.getSystemService(UiModeManager::class.java)
        val curDark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val nextDark = !curDark
        val pm = context.getSystemService(PowerManager::class.java)
        val ok = if (uiMgr != null && pm?.isPowerSaveMode != true) {
            runCatching {
                val m = UiModeManager::class.java.getMethod("setNightModeActivated", Boolean::class.javaPrimitiveType)
                (m.invoke(uiMgr, nextDark) as? Boolean) == true
            }.getOrDefault(false)
        } else false
        if (!ok) {
            launchActivitySafe(Intent(Settings.ACTION_DISPLAY_SETTINGS))
            closePanel()
            return
        }
        scheduleRefreshIfOpen(280L)
    }

    private fun toggleLowPowerMode() {
        val pm = context.getSystemService(PowerManager::class.java)
        val cur = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val ok = runCatching {
            if (pm != null) {
                val m = PowerManager::class.java.getMethod("setPowerSaveModeEnabled", Boolean::class.javaPrimitiveType)
                (m.invoke(pm, !cur) as? Boolean) == true
            } else false
        }.getOrDefault(false)
        if (!ok) {
            launchActivitySafe(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
            closePanel()
            return
        }
        scheduleRefreshIfOpen(240L)
    }

    private fun launchHotspotSettings() {
        val tether = Intent("android.settings.TETHER_SETTINGS")
        if (tether.resolveActivity(context.packageManager) != null && launchActivitySafe(tether)) return
        val clsIntent = Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings")
        if (clsIntent.resolveActivity(context.packageManager) != null && launchActivitySafe(clsIntent)) return
        launchActivitySafe(Intent(Settings.ACTION_WIRELESS_SETTINGS))
    }

    private fun launchModesSettings() {
        val zen = Intent("android.settings.ZEN_MODE_SETTINGS")
        if (zen.resolveActivity(context.packageManager) != null && launchActivitySafe(zen)) return
        val zenPrio = Intent(Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS)
        if (zenPrio.resolveActivity(context.packageManager) != null && launchActivitySafe(zenPrio)) return
        launchSoundSettings()
    }

    private fun launchSoundSettings() {
        launchActivitySafe(Intent(Settings.ACTION_SOUND_SETTINGS))
    }

    private fun launchCastSettings() {
        val i = Intent(Settings.ACTION_CAST_SETTINGS)
        if (i.resolveActivity(context.packageManager) != null) {
            launchActivitySafe(i)
        } else {
            launchActivitySafe(Intent(Settings.ACTION_DISPLAY_SETTINGS))
        }
    }

    private fun triggerScreenSleepOrSettings() {
        val pm = context.getSystemService(PowerManager::class.java)
        val slept = runCatching {
            if (pm != null) {
                val m = PowerManager::class.java.getMethod("goToSleep", Long::class.javaPrimitiveType)
                m.invoke(pm, SystemClock.uptimeMillis())
                true
            } else false
        }.getOrDefault(false)
        if (!slept) {
            launchSettings()
        }
    }

    private fun launchSettings() {
        launchActivitySafe(Intent(Settings.ACTION_SETTINGS))
    }
}
