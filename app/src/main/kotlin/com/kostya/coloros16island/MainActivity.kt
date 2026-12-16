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

    private val bgCol = Color.parseColor("#08090C")
    private val cardCol = Color.parseColor("#14171D")
    private val chipCol = Color.parseColor("#1E232C")
    private val textMain = Color.WHITE
    private val textSub = Color.parseColor("#8C95A6")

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

        val baseFont = runCatching { Typeface.createFromAsset(assets, "fonts/OPlusSans3_NoGX.ttf") }
            .getOrDefault(Typeface.SANS_SERIF)
        fontMed = Typeface.create(baseFont, 500, false)
        fontBold = Typeface.create(baseFont, 700, false)

        val cfg = FluidConfig.reload(this)

        val scroll = ScrollView(this).apply { setBackgroundColor(bgCol) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(48), dp(20), dp(36))
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "Fluid Cloud 16"
            textSize = 30f
            setTextColor(textMain)
            typeface = fontBold
        })
        root.addView(TextView(this).apply {
            text = "ColorOS 16 Port v2 · Android 17 (tapas)"
            textSize = 13.5f
            setTextColor(textSub)
            typeface = fontMed
            setPadding(0, dp(4), 0, dp(20))
        })

        val swCard = makeCard()
        addSwitch(swCard, "Включить Fluid Cloud", cfg.enabled) { putGlobal(FluidConfig.KEY_ENABLED, if (it) 1 else 0) }
        addSwitch(swCard, "Скрывать системные баннеры", cfg.hideHeadsUp) { putGlobal(FluidConfig.KEY_HIDE_HEADSUP, if (it) 1 else 0) }
        addSwitch(swCard, "Уведомления", cfg.showNotif) { putGlobal(FluidConfig.KEY_NOTIF, if (it) 1 else 0) }
        addSwitch(swCard, "Медиаплеер", cfg.showMedia) { putGlobal(FluidConfig.KEY_MEDIA, if (it) 1 else 0) }
        addSwitch(swCard, "Зарядка SuperVOOC", cfg.showCharging) { putGlobal(FluidConfig.KEY_CHARGING, if (it) 1 else 0) }
        addSwitch(swCard, "Режимы звука", cfg.showRinger) { putGlobal(FluidConfig.KEY_RINGER, if (it) 1 else 0) }
        root.addView(swCard)

        root.addView(makeSection("БЫСТРАЯ ПРОВЕРКА"))
        val testCard = makeCard()
        val r1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        r1.addView(makeChip("💬 Уведомление") { sendTest("notif") })
        r1.addView(makeChip("♪ Плеер") { sendTest("media") })
        testCard.addView(r1)

        val r2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        r2.addView(makeChip("⚡ Зарядка") { sendTest("charge") })
        r2.addView(makeChip("🔔 Звук") { sendTest("ringer") })
        testCard.addView(r2)

        val r3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        r3.addView(makeChip("Скрыть Остров") { sendTest("clear") })
        r3.addView(makeChip("↻ SystemUI (Root)") { restartSystemUiRoot() })
        testCard.addView(r3)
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
            max = 72
            progress = (cfg.centerYPx - 28).coerceIn(0, 72)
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
            max = 36
            progress = (cfg.pillHeightPx - 60).coerceIn(0, 36)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p + 60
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
            setPadding(0, dp(10), 0, dp(10))
            setOnCheckedChangeListener { _, isChecked -> onChanged(isChecked) }
        })
    }

    private fun makeChip(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 14f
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
            sendBroadcast(Intent(ColorOSAssets.ACTION_RELOAD))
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
                    sendBroadcast(Intent(ColorOSAssets.ACTION_RELOAD))
                } else {
                    Toast.makeText(this, "Выдай Root или WRITE_SECURE_SETTINGS", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    private fun restartSystemUiRoot() {
        Thread {
            val ok = runCatching {
                Runtime.getRuntime().exec(arrayOf("su", "-c", "pkill -f com.android.systemui")).waitFor() == 0
            }.getOrDefault(false)
            if (!ok) {
                runOnUiThread { Toast.makeText(this, "Нет доступа Root", Toast.LENGTH_SHORT).show() }
            }
        }.start()
    }

    private fun sendTest(kind: String) {
        sendBroadcast(Intent(ColorOSAssets.ACTION_TEST).putExtra("kind", kind))
    }
}
