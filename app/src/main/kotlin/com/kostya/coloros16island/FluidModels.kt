package com.kostya.coloros16island

import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.drawable.Drawable

enum class FluidType {
    MEDIA,
    NOTIFICATION,
    CHARGING,
    RINGER
}

enum class FluidMode {
    HIDDEN,
    COMPACT,
    EXPANDED
}

data class FluidEvent(
    val key: String,
    val type: FluidType,
    val title: String,
    val subtitle: String = "",
    val badge: String = "",
    val packageName: String? = null,
    val accentColor: Int = ColorOSAssets.COLOR_RING_ACCENT,
    val artwork: Bitmap? = null,
    val icon: Drawable? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val batteryPct: Int = 0,
    val wattsLabel: String = "",
    val ringerMode: Int = 2,
    val openIntent: PendingIntent? = null,
    val ttlMs: Long = 4500L,
    val persistent: Boolean = false
)
