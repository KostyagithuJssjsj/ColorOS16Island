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

    private var params: WindowManager.LayoutParams? = null
    private var attached = false
    private var fullscreenHidden = false
    private var pendingFullscreenTask: Runnable? = null

    private var persistentMedia: FluidEvent? = null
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
            if (ev.type != FluidType.MEDIA) {
                dismissTransient()
            } else {
                view.setExpanded(false)
            }
        }
        view.onDismissEvent = { ev ->
            if (ev.type == FluidType.MEDIA) {
                persistentMedia = null
                if (transientEvent == null) view.bind(null)
            } else {
                dismissTransient()
            }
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

    fun applyConfig(cfg: FluidConfig) {
        main.post {
            if (!cfg.enabled) {
                clearAll()
            } else {
                view.applyConfig(cfg)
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
                    transientEvent = null
                    view.bind(null)
                } else if (FluidConfig.current.enabled && persistentMedia != null) {
                    ensureAttached()
                    view.bind(persistentMedia, expand = false)
                }
            }
            pendingFullscreenTask = task
            // Небольшой дебаунс гасит ложные скачки setTopAppHidesStatusBar при свайпе выхода из приложений
            main.postDelayed(task, FULLSCREEN_DEBOUNCE_MS)
        }
    }

    fun showTransient(event: FluidEvent) {
        main.post {
            if (!FluidConfig.current.enabled || fullscreenHidden) return@post
            ensureAttached()
            transientEvent = event
            view.bind(event, expand = false)
            scheduleTtl(event.ttlMs)
        }
    }

    fun updateMedia(event: FluidEvent?) {
        main.post {
            persistentMedia = event
            if (!FluidConfig.current.enabled || fullscreenHidden) return@post
            if (event == null) {
                if (transientEvent == null) view.bind(null)
                return@post
            }
            ensureAttached()
            if (transientEvent == null) {
                val cur = view.currentEvent()
                if (cur != null && cur.type == FluidType.MEDIA && view.currentMode() != FluidMode.HIDDEN) {
                    view.updateInPlace(event)
                } else {
                    view.bind(event, expand = false)
                }
            }
        }
    }

    fun removeByKey(key: String) {
        main.post {
            if (transientEvent?.key == key) {
                dismissTransient()
            }
        }
    }

    fun clearAll() {
        main.post {
            cancelTtl()
            transientEvent = null
            persistentMedia = null
            view.bind(null)
        }
    }

    private fun dismissTransient() {
        cancelTtl()
        transientEvent = null
        val media = persistentMedia
        if (media != null && FluidConfig.current.enabled && !fullscreenHidden) {
            view.bind(media, expand = false)
        } else {
            view.bind(null)
        }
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

        // Когда активен OnComputeInternalInsetsListener (штатный режим SystemUI),
        // держим окно постоянной ширины MATCH_PARENT и постоянной высоты —
        // SurfaceFlinger никогда не пересоздаёт буфер и остров НИКОГДА не дёргается влево!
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
