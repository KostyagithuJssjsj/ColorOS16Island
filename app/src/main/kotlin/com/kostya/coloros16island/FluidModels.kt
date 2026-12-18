package com.kostya.coloros16island

import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.widget.RemoteViews

enum class FluidType(val priority: Int) {
    CALL(100),
    UNLOCK(95),
    RECORDING(80),
    TIMER(70),
    LIVE_UPDATE(65),
    NAVIGATION(60),
    PROGRESS(50),
    MEDIA(40),
    HOTSPOT(25),
    TORCH(20),
    LOW_BATTERY(15),
    NOTIFICATION(10),
    CHARGING(10),
    RINGER(10),
    BLUETOOTH(10),
    PRIVACY(5)
}

enum class FluidMode {
    HIDDEN,
    COMPACT,
    EXPANDED
}

data class FluidAction(
    val label: String,
    val intent: PendingIntent? = null,
    /** 0 = neutral glass, 1 = positive green, 2 = destructive red, 3 = warm amber */
    val style: Int = 0,
    val customActionId: String? = null
)

data class FluidSegment(
    val length: Int,
    val color: Int
)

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
    val persistent: Boolean = false,
    // Живые таймеры / секундомеры / звонки / запись
    val chronometerEnabled: Boolean = false,
    val chronometerCountDown: Boolean = false,
    val chronometerBaseEpochMs: Long = 0L,
    val isIncomingCall: Boolean = false,
    val isVideoCall: Boolean = false,
    val isVoiceRecording: Boolean = false,
    val isLowPowerMode: Boolean = false,
    val isUnlocked: Boolean = false,
    val isStopwatch: Boolean = false,
    val isPaused: Boolean = false,
    // Прогресс (загрузки / Bluetooth батарея / Android 17 Live Updates)
    val progress: Int = 0,
    val progressMax: Int = 0,
    val shortCriticalText: String = "",
    val progressSegments: List<FluidSegment> = emptyList(),
    val progressPoints: List<Int> = emptyList(),
    val connectedDevices: Int = 0,
    // Реальные интерактивные кнопки действий в раскрытой карточке
    val actions: List<FluidAction> = emptyList(),
    // Опциональный RemoteViews из уведомления (Live Updates / медиа / кастомные карточки)
    val customContentView: RemoteViews? = null
) {
    override fun toString(): String =
        "FluidEvent(key=$key, type=$type, pkg=$packageName, persistent=$persistent, playing=$isPlaying)"
}
