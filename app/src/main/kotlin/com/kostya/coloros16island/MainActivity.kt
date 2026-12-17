package com.kostya.coloros16island

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val bgCol = Color.parseColor("#000000")
    private val cardCol = Color.parseColor("#1C1C1E")
    private val chipCol = Color.parseColor("#2C2C2E")
    private val textMain = Color.WHITE
    private val textSub = Color.parseColor("#8E8E93")

    private lateinit var fontMed: Typeface
    private lateinit var fontBold: Typeface

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun pill(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dpf(radiusDp)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = bgCol
        @Suppress("DEPRECATION")
        window.navigationBarColor = bgCol

        fontMed = Typeface.create(Typeface.SANS_SERIF, 500, false)
        fontBold = Typeface.create(Typeface.SANS_SERIF, 700, false)

        val cfg = FluidConfig.reload(this)

        val scroll = ScrollView(this).apply { setBackgroundColor(bgCol) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(48), dp(20), dp(36))
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "Dynamic Island"
            textSize = 30f
            setTextColor(textMain)
            typeface = fontBold
        })
        root.addView(TextView(this).apply {
            text = "iOS Dynamic Island Port · Redmi Note 12 4G (tapas) · Apple CAML"
            textSize = 13.5f
            setTextColor(textSub)
            typeface = fontMed
            setPadding(0, dp(4), 0, dp(20))
        })

        val swCard = makeCard()
        addSwitch(swCard, "Включить Dynamic Island", cfg.enabled) { putGlobal(FluidConfig.KEY_ENABLED, if (it) 1 else 0) }
        addSwitch(swCard, "Авто-посадка по вырезу камеры (tapas)", cfg.autoCutoutAlign) { putGlobal(FluidConfig.KEY_AUTO_CUTOUT, if (it) 1 else 0) }
        addSwitch(swCard, "Анимация замка и FaceID при разблокировке", cfg.showUnlockAnim) { putGlobal(FluidConfig.KEY_UNLOCK_ANIM, if (it) 1 else 0) }
        addSwitch(swCard, "Оповещение о низком заряде (iOS LPM)", cfg.showLowBattery) { putGlobal(FluidConfig.KEY_LOW_BATTERY, if (it) 1 else 0) }
        addSwitch(swCard, "Пункт управления iOS 18 (свайп справа сверху)", cfg.showControlCenter) { putGlobal(FluidConfig.KEY_CONTROL_CENTER, if (it) 1 else 0) }
        addSwitch(swCard, "Taptic Engine (отклик iPhone)", cfg.tapticHaptics) { putGlobal(FluidConfig.KEY_TAPTIC, if (it) 1 else 0) }
        addSwitch(swCard, "Индикаторы камеры и микрофона (iOS)", cfg.showPrivacyDots) { putGlobal(FluidConfig.KEY_PRIVACY_DOTS, if (it) 1 else 0) }
        addSwitch(swCard, "Работа на экране блокировки", cfg.showOnLockscreen) { putGlobal(FluidConfig.KEY_LOCKSCREEN, if (it) 1 else 0) }
        addSwitch(swCard, "Live Activities и точка доступа", cfg.showLiveUpdates) { putGlobal(FluidConfig.KEY_LIVE_UPDATES, if (it) 1 else 0) }
        addSwitch(swCard, "Скрывать значки статус-бара при активности", cfg.hideStatusBarIcons) { putGlobal(FluidConfig.KEY_HIDE_SB_ICONS, if (it) 1 else 0) }
        addSwitch(swCard, "Всегда при любом звуке (YouTube и др.)", cfg.alwaysShowOnAudio) { putGlobal(FluidConfig.KEY_ALWAYS_AUDIO, if (it) 1 else 0) }
        addSwitch(swCard, "Скрывать системные баннеры", cfg.hideHeadsUp) { putGlobal(FluidConfig.KEY_HIDE_HEADSUP, if (it) 1 else 0) }
        addSwitch(swCard, "Звонки (Сотовые и VoIP)", cfg.showCalls) { putGlobal(FluidConfig.KEY_CALLS, if (it) 1 else 0) }
        addSwitch(swCard, "Таймер и секундомер", cfg.showTimers) { putGlobal(FluidConfig.KEY_TIMERS, if (it) 1 else 0) }
        addSwitch(swCard, "Запись экрана и диктофон", cfg.showRecording) { putGlobal(FluidConfig.KEY_RECORDING, if (it) 1 else 0) }
        addSwitch(swCard, "Навигация и загрузки", cfg.showLiveExtras) { putGlobal(FluidConfig.KEY_LIVE_EXTRAS, if (it) 1 else 0) }
        addSwitch(swCard, "Медиаплеер iOS", cfg.showMedia) { putGlobal(FluidConfig.KEY_MEDIA, if (it) 1 else 0) }
        addSwitch(swCard, "Уведомления", cfg.showNotif) { putGlobal(FluidConfig.KEY_NOTIF, if (it) 1 else 0) }
        addSwitch(swCard, "Зарядка (Apple Battery CAML)", cfg.showCharging) { putGlobal(FluidConfig.KEY_CHARGING, if (it) 1 else 0) }
        addSwitch(swCard, "Переключатель без звука (Ringer CAML)", cfg.showRinger) { putGlobal(FluidConfig.KEY_RINGER, if (it) 1 else 0) }
        addSwitch(swCard, "AirPods / Bluetooth", cfg.showBluetooth) { putGlobal(FluidConfig.KEY_BLUETOOTH, if (it) 1 else 0) }
        addSwitch(swCard, "Фонарик (Apple Torch CAML)", cfg.showTorch) { putGlobal(FluidConfig.KEY_TORCH, if (it) 1 else 0) }
        addSwitch(swCard, "Цветная тонировка обложкой (опция, не iOS)", cfg.liquidGlass) { putGlobal(FluidConfig.KEY_LIQUID_GLASS, if (it) 1 else 0) }
        addSwitch(swCard, "Кометы под музыку (опция, не iOS)", cfg.showMusicFireworks) { putGlobal(FluidConfig.KEY_MUSIC_FIREWORKS, if (it) 1 else 0) }
        root.addView(swCard)

        root.addView(makeSection("ПРОВЕРКА DYNAMIC ISLAND"))
        val testCard = makeCard()

        testCard.addView(makeRow(
            makeChip("🎛 Пункт управления") { sendTest("control_center") },
            makeChip("🟢 Камера / Мик") { sendTest("privacy") }
        ))
        testCard.addView(makeRow(
            makeChip("🚀 Live Activity") { sendTest("live_update") },
            makeChip("📡 Точка доступа") { sendTest("hotspot") },
            topPad = true
        ))
        testCard.addView(makeRow(
            makeChip("🫧 2 активности") { sendTest("stack") },
            makeChip("📞 Звонок") { sendTest("call") },
            topPad = true
        ))
        testCard.addView(makeRow(
            makeChip("⏱ Таймер") { sendTest("timer") },
            makeChip("⏲ Секундомер") { sendTest("stopwatch") },
            topPad = true
        ))
        testCard.addView(makeRow(
            makeChip("⏺ Запись") { sendTest("record") },
            makeChip("♪ Плеер iOS") { sendTest("media") },
            topPad = true
        ))
        testCard.addView(makeRow(
            makeChip("💬 Уведомление") { sendTest("notif") },
            makeChip("⚡ Зарядка") { sendTest("charge") },
            topPad = true
        ))
        testCard.addView(makeRow(
            makeChip("🎧 AirPods") { sendTest("bt") },
            makeChip("🔔 Без звука") { sendTest("ringer") },
            topPad = true
        ))
        testCard.addView(makeRow(
            makeChip("🔓 FaceID / Замок") { sendTest("unlock") },
            makeChip("🪫 Низкий заряд") { sendTest("low_battery") },
            topPad = true
        ))
        testCard.addView(makeRow(
            makeChip("🔦 Фонарик") { sendTest("torch") },
            makeChip("Скрыть Остров") { sendTest("clear") },
            topPad = true
        ))
        testCard.addView(makeRow(
            makeChip("↻ SystemUI (Root)") { restartSystemUiRoot() },
            topPad = true
        ))
        root.addView(testCard)

        root.addView(makeSection("ПОСАДКА ВОКРУГ КАМЕРЫ"))
        val calCard = makeCard()

        val yLabel = TextView(this).apply {
            text = "Центр Y: ${cfg.centerYPx}px"
            textSize = 14f
            setTextColor(textMain)
            typeface = fontMed
        }
        calCard.addView(yLabel)
        calCard.addView(SeekBar(this).apply {
            max = 92
            progress = (cfg.centerYPx - 28).coerceIn(0, 92)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p + 28
                    yLabel.text = "Центр Y: ${v}px"
                    if (fromUser) putGlobal(FluidConfig.KEY_CENTER_Y, v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })

        val hLabel = TextView(this).apply {
            text = "Высота капсулы: ${cfg.pillHeightPx}px"
            textSize = 14f
            setTextColor(textMain)
            typeface = fontMed
            setPadding(0, dp(12), 0, 0)
        }
        calCard.addView(hLabel)
        calCard.addView(SeekBar(this).apply {
            max = 52
            progress = (cfg.pillHeightPx - 72).coerceIn(0, 52)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p + 72
                    hLabel.text = "Высота капсулы: ${v}px"
                    if (fromUser) putGlobal(FluidConfig.KEY_PILL_H, v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        })
        root.addView(calCard)

        setContentView(scroll)
    }

    private fun makeRow(vararg views: TextView, topPad: Boolean = false) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        if (topPad) setPadding(0, dp(8), 0, 0)
        for (v in views) addView(v)
    }

    private fun makeCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = pill(cardCol, 20f)
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

    private fun makeSection(label: String) = TextView(this).apply {
        text = label
        textSize = 12f
        letterSpacing = 0.06f
        setTextColor(textSub)
        typeface = fontBold
        setPadding(dp(4), dp(20), dp(4), dp(8))
    }

    private fun addSwitch(parent: LinearLayout, title: String, checked: Boolean, onChanged: (Boolean) -> Unit) {
        parent.addView(Switch(this).apply {
            text = title
            textSize = 15.5f
            setTextColor(textMain)
            typeface = fontMed
            isChecked = checked
            setPadding(0, dp(9), 0, dp(9))
            setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
        })
    }

    private fun makeChip(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 13.5f
        setTextColor(textMain)
        typeface = fontMed
        gravity = Gravity.CENTER
        background = pill(chipCol, 14f)
        setPadding(dp(10), dp(13), dp(10), dp(13))
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(4)
        }
        setOnClickListener { onClick() }
    }

    private fun putGlobal(key: String, value: Int) {
        val ok = runCatching { Settings.Global.putInt(contentResolver, key, value) }
        if (ok.isSuccess) {
            sendBroadcast(Intent(ColorOSAssets.ACTION_RELOAD).setPackage("com.android.systemui"))
            return
        }
        Thread {
            val granted = runCatching {
                Runtime.getRuntime().exec(
                    arrayOf("su", "-c", "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS")
                ).waitFor() == 0
            }.getOrDefault(false)
            runOnUiThread {
                if (granted && runCatching { Settings.Global.putInt(contentResolver, key, value) }.isSuccess) {
                    sendBroadcast(Intent(ColorOSAssets.ACTION_RELOAD).setPackage("com.android.systemui"))
                } else {
                    Toast.makeText(this, "Выдай Root или WRITE_SECURE_SETTINGS", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun restartSystemUiRoot() {
        Thread {
            val ok = runCatching {
                Runtime.getRuntime().exec(
                    arrayOf("su", "-c", "kill \$(pidof com.android.systemui)")
                ).waitFor() == 0
            }.getOrDefault(false)
            if (!ok) {
                runOnUiThread { Toast.makeText(this, "Нет доступа Root", Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    private fun sendTest(kind: String) {
        sendBroadcast(Intent(ColorOSAssets.ACTION_TEST).setPackage("com.android.systemui").putExtra("kind", kind))
    }
}
