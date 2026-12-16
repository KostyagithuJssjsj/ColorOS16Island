package com.kostya.coloros16island

import android.app.ActivityOptions
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.WindowManager

class FluidWindowManager(private val context: Context) {

    companion object {
        private const val TAG = "FluidCloud16"
    }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    val view = FluidCloudView(context)

    private var params: WindowManager.LayoutParams? = null
    private var attached = false
    private var fullscreenHidden = false

    private var persistentMedia: FluidEvent? = null
    private var transientEvent: FluidEvent? = null
    private var ttlRunnable: Runnable? = null

    init {
        view.onRequestWindowBounds = { w, h, watchOutside, touchable ->
            main.post { updateWindowBounds(w, h, watchOutside, touchable) }
        }
        view.onOpenEvent = { ev ->
            runCatching {
                val pi = ev.openIntent
                if (pi != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        val opts = ActivityOptions.makeBasic()
                            .setPendingIntentBackgroundActivityStartMode(
                                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                            )
                        pi.send(context, 0, null, null, null, null, opts.toBundle())
                    } else {
                        pi.send()
                    }
                }
            }.onFailure { Log.w(TAG, "openIntent failed: ${it.message}") }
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
            if (fullscreenHidden == hidden) return@post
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
            // Если пользователь раскрыл карточку — даём ещё время дочитать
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

    private fun ensureAttached() {
        if (attached) return
        val lp = WindowManager.LayoutParams(
            2,
            2,
            2021, // TYPE_STATUS_BAR_ADDITIONAL / TYPE_SECURE_SYSTEM_OVERLAY (проверено на Android 17)
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
            title = "ColorOS16FluidCloud"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        val ok = runCatching {
            wm.addView(view, lp)
            params = lp
            attached = true
            Log.i(TAG, "FluidCloud window attached (type=${lp.type})")
        }
        if (ok.isFailure) {
            // Фоллбек на TYPE_NAVIGATION_BAR_PANEL (2024)
            lp.type = 2024
            runCatching {
                wm.addView(view, lp)
                params = lp
                attached = true
                Log.i(TAG, "FluidCloud window attached fallback (type=2024)")
            }.onFailure {
                Log.e(TAG, "Failed to attach FluidCloud window", it)
            }
        }
    }

    private fun updateWindowBounds(w: Int, h: Int, watchOutside: Boolean, touchable: Boolean) {
        if (!attached) ensureAttached()
        val lp = params ?: return
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (watchOutside) flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        if (lp.width != w || lp.height != h || lp.flags != flags) {
            lp.width = w
            lp.height = h
            lp.flags = flags
            runCatching { wm.updateViewLayout(view, lp) }
        }
    }
}
