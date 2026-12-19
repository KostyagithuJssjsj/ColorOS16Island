package com.kostya.coloros16island

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.min

class MainActivity : Activity() {

    companion object {
        private val suExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "cos16-su").apply { isDaemon = true }
        }
    }

    private val bgCol = Color.parseColor("#000000")
    private val cardCol = Color.parseColor("#1C1C1E")
    private val pressedCol = Color.parseColor("#2C2C2E")
    private val dividerCol = Color.parseColor("#38383A")
    private val textMain = Color.WHITE
    private val textSub = Color.parseColor("#8E8E93")
    private val iosBlue = Color.parseColor("#0A84FF")
    private val iosGreen = Color.parseColor("#34C759")
    private val iosOrange = Color.parseColor("#FF9F0A")
    private val iosRed = Color.parseColor("#FF453A")
    private val iosIndigo = Color.parseColor("#5E5CE6")
    private val iosPurple = Color.parseColor("#BF5AF2")
    private val iosTeal = Color.parseColor("#64D2FF")
    private val iosPink = Color.parseColor("#FF375F")
    private val iosYellow = Color.parseColor("#FFD60A")
    private val iosGray = Color.parseColor("#636366")

    private lateinit var fontReg: Typeface
    private lateinit var fontMed: Typeface
    private lateinit var fontSemi: Typeface
    private lateinit var fontBold: Typeface
    private lateinit var taptic: TapticEngine
    private lateinit var previewView: IosIslandPreviewView

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dpf(v: Float): Float = v * resources.displayMetrics.density

    private fun roundedBg(color: Int, radiusDp: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dpf(radiusDp)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = bgCol
        @Suppress("DEPRECATION")
        window.navigationBarColor = bgCol
        window.decorView.post {
            runCatching {
                window.insetsController?.setSystemBarsAppearance(
                    0,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                        WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                )
            }
        }

        fontReg = Typeface.create(Typeface.SANS_SERIF, 400, false)
        fontMed = Typeface.create(Typeface.SANS_SERIF, 500, false)
        fontSemi = Typeface.create(Typeface.SANS_SERIF, 600, false)
        fontBold = Typeface.create(Typeface.SANS_SERIF, 700, false)
        taptic = TapticEngine(this)

        val cfg = FluidConfig.reload(this)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgCol)
            isVerticalScrollBarEnabled = false
        }
        val basePadH = dp(16)
        val basePadTop = dp(14)
        val basePadBot = dp(28)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(basePadH, dp(46), basePadH, dp(40))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                v.setPadding(
                    basePadH + bars.left,
                    basePadTop + bars.top,
                    basePadH + bars.right,
                    basePadBot + bars.bottom
                )
                insets
            }
        }
        scroll.addView(root)

        // ── iOS 18 Large Navigation Title ──
        root.addView(TextView(this).apply {
            text = "Dynamic Island"
            textSize = 33f
            letterSpacing = -0.02f
            setTextColor(textMain)
            typeface = fontBold
            setPadding(dp(4), 0, dp(4), dp(2))
        })
        root.addView(TextView(this).apply {
            text = "iOS 18 SystemAperture · Apple CAML · Redmi Note 12 4G"
            textSize = 13f
            setTextColor(textSub)
            typeface = fontReg
            setPadding(dp(4), 0, dp(4), dp(16))
        })

        // ── Interactive Live iPhone Dynamic Island Preview Header ──
        previewView = IosIslandPreviewView(this, cfg.pillHeightPx, cfg.centerYPx, cfg.alwaysShowIdlePill).apply {
            setOnClickListener {
                taptic.tap()
                cycleDemoMode()
            }
        }
        root.addView(previewView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(116)
        ).apply { bottomMargin = dp(6) })

        root.addView(makeFooter("Нажми на превью, чтобы переключить режим. Размеры обновляются в реальном времени."))

        // ── Section 1: Основные (iOS Grouped Inset Card) ──
        root.addView(makeSectionHeader("ОСНОВНЫЕ"))
        val mainCard = makeGroupedCard()
        addIosToggleRow(mainCard, IconKind.ISLAND, iosBlue, "Dynamic Island", null, cfg.enabled) {
            putGlobal(FluidConfig.KEY_ENABLED, if (it) 1 else 0)
        }
        addIosToggleRow(mainCard, IconKind.CAPSULE, Color.parseColor("#2C2C2E"), "Постоянная капсула в покое", "Как на iPhone 15 Pro / 16 Pro", cfg.alwaysShowIdlePill) {
            previewView.setIdleEnabled(it)
            putGlobal(FluidConfig.KEY_IDLE_PILL, if (it) 1 else 0)
        }
        addIosToggleRow(mainCard, IconKind.GESTURE, iosIndigo, "Жесты как на iPhone", "Удержание — раскрыть, тап — открыть", cfg.iosLongPressExpand) {
            putGlobal(FluidConfig.KEY_IOS_LONG_PRESS, if (it) 1 else 0)
        }
        addIosToggleRow(mainCard, IconKind.CUTOUT, iosTeal, "Авто-посадка по камере", "Калибровка выреза tapas", cfg.autoCutoutAlign) {
            putGlobal(FluidConfig.KEY_AUTO_CUTOUT, if (it) 1 else 0)
        }
        addIosToggleRow(mainCard, IconKind.CONTROL_CENTER, iosGray, "Панель One UI 8", "Свайп справа сверху", cfg.showControlCenter) {
            putGlobal(FluidConfig.KEY_CONTROL_CENTER, if (it) 1 else 0)
        }
        addIosToggleRow(mainCard, IconKind.TAPTIC, iosPurple, "Taptic Engine", "Тактильный отклик iPhone", cfg.tapticHaptics, last = true) {
            putGlobal(FluidConfig.KEY_TAPTIC, if (it) 1 else 0)
        }
        root.addView(mainCard)

        // ── Section 2: Посадка и размер ──
        root.addView(makeSectionHeader("ПОСАДКА И РАЗМЕР"))
        val calCard = makeGroupedCard()
        addIosSliderRow(
            calCard,
            title = "Высота острова",
            minVal = 56,
            maxVal = 116,
            initial = cfg.pillHeightPx,
            unit = "px",
            onLiveChange = { v -> previewView.setPillHeight(v) },
            onCommit = { v -> putGlobal(FluidConfig.KEY_PILL_H, v) }
        )
        addIosSliderRow(
            calCard,
            title = "Центр по вертикали (Y)",
            minVal = 24,
            maxVal = 120,
            initial = cfg.centerYPx,
            unit = "px",
            last = true,
            onLiveChange = { v -> previewView.setCenterY(v) },
            onCommit = { v -> putGlobal(FluidConfig.KEY_CENTER_Y, v) }
        )
        root.addView(calCard)
        root.addView(makeFooter("Рекомендуемо для Redmi Note 12 4G: высота 72–80 px, центр Y 46–52 px."))

        // ── Section 3: Анимации Apple CAML и активности ──
        root.addView(makeSectionHeader("АНИМАЦИИ APPLE И АКТИВНОСТИ"))
        val actCard = makeGroupedCard()
        addIosToggleRow(actCard, IconKind.FACE_ID, iosGreen, "Замок и Face ID", "Apple lock + FaceID-Trailing.ca", cfg.showUnlockAnim) {
            putGlobal(FluidConfig.KEY_UNLOCK_ANIM, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.BATTERY, iosGreen, "Зарядка (Battery CAML)", null, cfg.showCharging) {
            putGlobal(FluidConfig.KEY_CHARGING, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.LOW_BATTERY, iosRed, "Низкий заряд (iOS LPM)", "Оповещение при ≤ 20%", cfg.showLowBattery) {
            putGlobal(FluidConfig.KEY_LOW_BATTERY, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.BELL, iosRed, "Тумблер без звука", "Apple Ringer-Leading-D83.ca", cfg.showRinger) {
            putGlobal(FluidConfig.KEY_RINGER, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.FLASHLIGHT, iosYellow, "Фонарик (Torch CAML)", null, cfg.showTorch) {
            putGlobal(FluidConfig.KEY_TORCH, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.MUSIC, iosPink, "Медиаплеер iOS", null, cfg.showMedia) {
            putGlobal(FluidConfig.KEY_MEDIA, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.PHONE, iosGreen, "Звонки и VoIP", null, cfg.showCalls) {
            putGlobal(FluidConfig.KEY_CALLS, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.TIMER, iosOrange, "Таймер и секундомер", null, cfg.showTimers) {
            putGlobal(FluidConfig.KEY_TIMERS, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.MIC, iosRed, "Запись экрана и диктофон", null, cfg.showRecording) {
            putGlobal(FluidConfig.KEY_RECORDING, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.LIVE, iosBlue, "Live Activities и модем", null, cfg.showLiveUpdates) {
            putGlobal(FluidConfig.KEY_LIVE_UPDATES, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.NAV, iosBlue, "Навигация и загрузки", null, cfg.showLiveExtras) {
            putGlobal(FluidConfig.KEY_LIVE_EXTRAS, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.NOTIF, iosRed, "Уведомления", null, cfg.showNotif) {
            putGlobal(FluidConfig.KEY_NOTIF, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.AIRPODS, iosBlue, "AirPods и Bluetooth", null, cfg.showBluetooth) {
            putGlobal(FluidConfig.KEY_BLUETOOTH, if (it) 1 else 0)
        }
        addIosToggleRow(actCard, IconKind.PRIVACY, iosOrange, "Индикаторы камеры и микрофона", null, cfg.showPrivacyDots, last = true) {
            putGlobal(FluidConfig.KEY_PRIVACY_DOTS, if (it) 1 else 0)
        }
        root.addView(actCard)

        // ── Section 4: Поведение системы ──
        root.addView(makeSectionHeader("ПОВЕДЕНИЕ В SYSTEMUI"))
        val sysBehaviorCard = makeGroupedCard()
        addIosToggleRow(sysBehaviorCard, IconKind.LOCK, iosGray, "Экран блокировки", null, cfg.showOnLockscreen) {
            putGlobal(FluidConfig.KEY_LOCKSCREEN, if (it) 1 else 0)
        }
        addIosToggleRow(sysBehaviorCard, IconKind.STATUSBAR, iosIndigo, "Скрывать иконки статус-бара", "Когда активна карточка острова", cfg.hideStatusBarIcons) {
            putGlobal(FluidConfig.KEY_HIDE_SB_ICONS, if (it) 1 else 0)
        }
        addIosToggleRow(sysBehaviorCard, IconKind.BANNER, iosOrange, "Скрывать системные баннеры", null, cfg.hideHeadsUp) {
            putGlobal(FluidConfig.KEY_HIDE_HEADSUP, if (it) 1 else 0)
        }
        addIosToggleRow(sysBehaviorCard, IconKind.MUSIC, iosPink, "Показывать при любом звуке", "YouTube, видео и фоновое аудио", cfg.alwaysShowOnAudio, last = true) {
            putGlobal(FluidConfig.KEY_ALWAYS_AUDIO, if (it) 1 else 0)
        }
        root.addView(sysBehaviorCard)

        // ── Section 5: Проверка анимаций Apple CAML ──
        root.addView(makeSectionHeader("ПРОВЕРКА АНИМАЦИЙ APPLE CAML"))
        val testCard = makeGroupedCard()
        addIosActionRow(testCard, IconKind.FACE_ID, iosGreen, "Разблокировка (Lock + Face ID)") { sendTest("unlock") }
        addIosActionRow(testCard, IconKind.MUSIC, iosPink, "Медиаплеер iOS") { sendTest("media") }
        addIosActionRow(testCard, IconKind.BATTERY, iosGreen, "Зарядка (Battery-D73.ca)") { sendTest("charge") }
        addIosActionRow(testCard, IconKind.LOW_BATTERY, iosRed, "Низкий заряд (LPM CAML)") { sendTest("low_battery") }
        addIosActionRow(testCard, IconKind.BELL, iosRed, "Без звука (Ringer-D83.ca)") { sendTest("ringer") }
        addIosActionRow(testCard, IconKind.FLASHLIGHT, iosYellow, "Фонарик (Flashlight-D83.ca)") { sendTest("torch") }
        addIosActionRow(testCard, IconKind.PHONE, iosGreen, "Входящий звонок (InCall-D73.ca)") { sendTest("call") }
        addIosActionRow(testCard, IconKind.TIMER, iosOrange, "Таймер") { sendTest("timer") }
        addIosActionRow(testCard, IconKind.MIC, iosRed, "Диктофон (AudioRecording.ca)") { sendTest("record") }
        addIosActionRow(testCard, IconKind.LIVE, iosBlue, "Две активности (Капля)") { sendTest("stack") }
        addIosActionRow(testCard, IconKind.NOTIF, iosRed, "Уведомление") { sendTest("notif") }
        addIosActionRow(testCard, IconKind.AIRPODS, iosBlue, "AirPods / Bluetooth") { sendTest("bt") }
        addIosActionRow(testCard, IconKind.PRIVACY, iosOrange, "Индикатор камеры / микрофона") { sendTest("privacy") }
        addIosActionRow(testCard, IconKind.CONTROL_CENTER, iosGray, "Панель One UI 8") { sendTest("control_center") }
        addIosActionRow(testCard, IconKind.CAPSULE, iosGray, "Свернуть активные события", last = true) { sendTest("clear") }
        root.addView(testCard)

        // ── Section 6: Система ──
        root.addView(makeSectionHeader("СИСТЕМА"))
        val restartCard = makeGroupedCard()
        addIosCenteredActionRow(restartCard, "Перезапустить SystemUI (Root)", iosBlue) {
            restartSystemUiRoot()
        }
        root.addView(restartCard)

        root.addView(makeFooter(
            "После обновления модуля перезапусти SystemUI.\n16 оригинальных Apple .ca/main.caml пакетов активны.",
            center = true
        ))

        setContentView(scroll)
    }

    private fun makeSectionHeader(title: String): TextView = TextView(this).apply {
        text = title
        textSize = 12.5f
        letterSpacing = 0.03f
        setTextColor(textSub)
        typeface = fontReg
        setPadding(dp(16), dp(22), dp(16), dp(7))
    }

    private fun makeFooter(textStr: String, center: Boolean = false): TextView = TextView(this).apply {
        text = textStr
        textSize = 12.5f
        setLineSpacing(dpf(2f), 1f)
        setTextColor(textSub)
        typeface = fontReg
        gravity = if (center) Gravity.CENTER_HORIZONTAL else Gravity.START
        setPadding(dp(16), dp(8), dp(16), dp(4))
    }

    private fun makeGroupedCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = roundedBg(cardCol, 13f)
        clipToOutline = true
    }

    private fun addInsetDivider(parent: LinearLayout, leftInsetDp: Int = 56) {
        parent.addView(View(this).apply {
            setBackgroundColor(dividerCol)
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            1.coerceAtLeast((0.5f * resources.displayMetrics.density).toInt())
        ).apply {
            leftMargin = dp(leftInsetDp)
        })
    }

    private fun addIosToggleRow(
        parent: LinearLayout,
        icon: IconKind,
        badgeColor: Int,
        title: String,
        subtitle: String?,
        initial: Boolean,
        last: Boolean = false,
        onChange: (Boolean) -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minimumHeight = dp(48)
        }

        row.addView(IosIconBadge(this, icon, badgeColor), LinearLayout.LayoutParams(dp(29), dp(29)).apply {
            rightMargin = dp(13)
        })

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        textCol.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(textMain)
            typeface = fontReg
        })
        if (!subtitle.isNullOrBlank()) {
            textCol.addView(TextView(this).apply {
                text = subtitle
                textSize = 12.5f
                setTextColor(textSub)
                typeface = fontReg
                setPadding(0, dp(1), 0, 0)
            })
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(10)
        })

        val sw = IosSwitch(this, initial).apply {
            onCheckedChanged = { checked ->
                taptic.tap()
                onChange(checked)
            }
        }
        row.addView(sw, LinearLayout.LayoutParams(dp(51), dp(31)))
        row.setOnClickListener { sw.toggleAnimated() }

        parent.addView(row)
        if (!last) addInsetDivider(parent, 56)
    }

    private fun addIosSliderRow(
        parent: LinearLayout,
        title: String,
        minVal: Int,
        maxVal: Int,
        initial: Int,
        unit: String,
        last: Boolean = false,
        onLiveChange: (Int) -> Unit,
        onCommit: (Int) -> Unit
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            setTextColor(textMain)
            typeface = fontReg
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val valLabel = TextView(this).apply {
            text = "$initial $unit"
            textSize = 15f
            setTextColor(textSub)
            typeface = fontMed
            fontFeatureSettings = "tnum"
        }
        header.addView(valLabel)
        box.addView(header)

        val slider = IosSlider(this, minVal, maxVal, initial).apply {
            onValueChanged = { v, fromUser ->
                valLabel.text = "$v $unit"
                if (fromUser) onLiveChange(v)
            }
            onValueCommitted = { v ->
                taptic.tap()
                onCommit(v)
            }
        }
        box.addView(slider, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(34)
        ).apply { topMargin = dp(6) })

        parent.addView(box)
        if (!last) addInsetDivider(parent, 16)
    }

    private fun addIosActionRow(
        parent: LinearLayout,
        icon: IconKind,
        badgeColor: Int,
        title: String,
        last: Boolean = false,
        onClick: () -> Unit
    ) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            minimumHeight = dp(46)
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.setBackgroundColor(pressedCol)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.setBackgroundColor(Color.TRANSPARENT)
                }
                false
            }
            setOnClickListener {
                taptic.tap()
                onClick()
            }
        }

        row.addView(IosIconBadge(this, icon, badgeColor), LinearLayout.LayoutParams(dp(29), dp(29)).apply {
            rightMargin = dp(13)
        })
        row.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(textMain)
            typeface = fontReg
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(IosChevronView(this), LinearLayout.LayoutParams(dp(12), dp(14)))

        parent.addView(row)
        if (!last) addInsetDivider(parent, 56)
    }

    private fun addIosCenteredActionRow(
        parent: LinearLayout,
        title: String,
        color: Int,
        onClick: () -> Unit
    ) {
        val tv = TextView(this).apply {
            text = title
            textSize = 16.5f
            setTextColor(color)
            typeface = fontMed
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.setBackgroundColor(pressedCol)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.setBackgroundColor(Color.TRANSPARENT)
                }
                false
            }
            setOnClickListener {
                taptic.impact()
                onClick()
            }
        }
        parent.addView(tv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun runSuCommand(cmd: String): Boolean {
        var proc: Process? = null
        return runCatching {
            val devNull = java.io.File("/dev/null")
            val p = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .redirectOutput(devNull)
                .start()
            proc = p
            runCatching { p.outputStream.close() }
            val finished = p.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                p.destroyForcibly()
                false
            } else {
                p.exitValue() == 0
            }
        }.onFailure {
            runCatching { proc?.destroyForcibly() }
        }.getOrDefault(false)
    }

    private fun putGlobal(key: String, value: Int) {
        val appCtx = applicationContext
        val ok = runCatching { Settings.Global.putInt(appCtx.contentResolver, key, value) }.getOrDefault(false)
        if (ok) {
            FluidConfig.reload(appCtx)
            appCtx.sendBroadcast(Intent(ColorOSAssets.ACTION_RELOAD).setPackage("com.android.systemui"))
            return
        }
        val safeKey = key.replace(Regex("[^a-zA-Z0-9_.-]"), "")
        suExecutor.execute {
            val suOk = runSuCommand("settings put global $safeKey $value")
            FluidConfig.reload(appCtx)
            if (suOk) {
                appCtx.sendBroadcast(Intent(ColorOSAssets.ACTION_RELOAD).setPackage("com.android.systemui"))
            } else {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    Toast.makeText(
                        appCtx,
                        "Не удалось сохранить настройку: нужен root или WRITE_SECURE_SETTINGS",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun sendTest(kind: String) {
        applicationContext.sendBroadcast(
            Intent(ColorOSAssets.ACTION_TEST)
                .setPackage("com.android.systemui")
                .putExtra("kind", kind)
        )
    }

    private fun restartSystemUiRoot() {
        val appCtx = applicationContext
        suExecutor.execute {
            val ok = runSuCommand("pkill -xf com.android.systemui || killall com.android.systemui")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(
                    appCtx,
                    if (ok) "SystemUI перезапускается..." else "Выдайте root-доступ или перезагрузите телефон",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    //  Authentic iOS 18 UI Widgets (Switch, Slider, SF Icon Badge, Live Preview)
    // ═════════════════════════════════════════════════════════════════════════

    private class IosSwitch(context: Context, initial: Boolean) : View(context) {
        var isChecked: Boolean = initial
            private set
        var onCheckedChanged: ((Boolean) -> Unit)? = null

        private var progress = if (initial) 1f else 0f
        private var anim: ValueAnimator? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val trackRect = RectF()
        private val density = resources.displayMetrics.density

        init {
            setOnClickListener { toggleAnimated() }
        }

        fun toggleAnimated() {
            isChecked = !isChecked
            val target = if (isChecked) 1f else 0f
            anim?.cancel()
            anim = ValueAnimator.ofFloat(progress, target).apply {
                duration = 190L
                interpolator = DecelerateInterpolator(1.8f)
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
            onCheckedChanged?.invoke(isChecked)
        }

        override fun onDetachedFromWindow() {
            anim?.cancel()
            anim = null
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val r = h * 0.5f

            val offR = 57; val offG = 57; val offB = 61
            val onR = 52; val onG = 199; val onB = 89
            val cr = (offR + (onR - offR) * progress).toInt()
            val cg = (offG + (onG - offG) * progress).toInt()
            val cb = (offB + (onB - offB) * progress).toInt()

            paint.color = Color.rgb(cr, cg, cb)
            trackRect.set(0f, 0f, w, h)
            canvas.drawRoundRect(trackRect, r, r, paint)

            val pad = 2f * density
            val thumbR = r - pad
            val minCx = pad + thumbR
            val maxCx = w - pad - thumbR
            val cx = minCx + (maxCx - minCx) * progress
            val cy = h * 0.5f

            shadowPaint.color = Color.argb(48, 0, 0, 0)
            canvas.drawCircle(cx, cy + 1.2f * density, thumbR + 0.4f * density, shadowPaint)

            paint.color = Color.WHITE
            canvas.drawCircle(cx, cy, thumbR, paint)
        }
    }

    private class IosSlider(
        context: Context,
        private val minVal: Int,
        private val maxVal: Int,
        initial: Int
    ) : View(context) {
        var value: Int = initial.coerceIn(minVal, maxVal)
            private set
        var onValueChanged: ((Int, Boolean) -> Unit)? = null
        var onValueCommitted: ((Int) -> Unit)? = null

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val density = resources.displayMetrics.density
        private var dragging = false

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val pad = 14f * density
            val usable = (width - pad * 2f).coerceAtLeast(1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    dragging = true
                    updateFromX(event.x, pad, usable)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return false
                    updateFromX(event.x, pad, usable)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                        invalidate()
                        onValueCommitted?.invoke(value)
                    }
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun updateFromX(x: Float, pad: Float, usable: Float) {
            val frac = ((x - pad) / usable).coerceIn(0f, 1f)
            val next = (minVal + (maxVal - minVal) * frac + 0.5f).toInt().coerceIn(minVal, maxVal)
            if (next != value) {
                value = next
                invalidate()
                onValueChanged?.invoke(value, true)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val pad = 14f * density
            val cy = h * 0.5f
            val trackH = 4f * density
            val trackR = trackH * 0.5f
            val frac = (value - minVal).toFloat() / (maxVal - minVal).coerceAtLeast(1).toFloat()
            val thumbX = pad + (w - pad * 2f) * frac

            paint.color = Color.parseColor("#38383A")
            rect.set(pad, cy - trackR, w - pad, cy + trackR)
            canvas.drawRoundRect(rect, trackR, trackR, paint)

            paint.color = Color.parseColor("#0A84FF")
            rect.set(pad, cy - trackR, thumbX, cy + trackR)
            canvas.drawRoundRect(rect, trackR, trackR, paint)

            val thumbR = (if (dragging) 13.5f else 12.5f) * density
            paint.color = Color.argb(65, 0, 0, 0)
            canvas.drawCircle(thumbX, cy + 1.5f * density, thumbR + 0.6f * density, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(thumbX, cy, thumbR, paint)
        }
    }

    private class IosChevronView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.8f * density
            color = Color.parseColor("#545458")
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val s = min(width, height) * 0.28f
            path.reset()
            path.moveTo(cx - s * 0.5f, cy - s)
            path.lineTo(cx + s * 0.6f, cy)
            path.lineTo(cx - s * 0.5f, cy + s)
            canvas.drawPath(path, paint)
        }
    }

    private enum class IconKind {
        ISLAND, CAPSULE, GESTURE, CUTOUT, CONTROL_CENTER, TAPTIC,
        FACE_ID, BATTERY, LOW_BATTERY, BELL, FLASHLIGHT, MUSIC,
        PHONE, TIMER, MIC, LIVE, NAV, NOTIF, AIRPODS, PRIVACY,
        LOCK, STATUSBAR, BANNER
    }

    private class IosIconBadge(
        context: Context,
        private val kind: IconKind,
        private val bgColor: Int
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val rect = RectF()
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val rad = w * 0.23f
            fillPaint.color = bgColor
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, rad, rad, fillPaint)

            val cx = w * 0.5f
            val cy = h * 0.5f
            val u = w * 0.28f
            val fg = if (bgColor == Color.parseColor("#FFD60A")) Color.BLACK else Color.WHITE
            fillPaint.color = fg
            strokePaint.color = fg
            strokePaint.strokeWidth = 1.7f * density

            when (kind) {
                IconKind.ISLAND, IconKind.CAPSULE -> {
                    rect.set(cx - u * 1.15f, cy - u * 0.44f, cx + u * 1.15f, cy + u * 0.44f)
                    canvas.drawRoundRect(rect, u * 0.44f, u * 0.44f, fillPaint)
                    fillPaint.color = if (kind == IconKind.ISLAND) Color.parseColor("#0A84FF") else Color.parseColor("#30D158")
                    canvas.drawCircle(cx + u * 0.62f, cy, u * 0.19f, fillPaint)
                }
                IconKind.GESTURE -> {
                    canvas.drawCircle(cx, cy, u * 0.42f, fillPaint)
                    canvas.drawCircle(cx, cy, u * 0.88f, strokePaint)
                }
                IconKind.CUTOUT -> {
                    canvas.drawCircle(cx, cy, u * 0.72f, strokePaint)
                    canvas.drawCircle(cx, cy, u * 0.28f, fillPaint)
                }
                IconKind.CONTROL_CENTER -> {
                    rect.set(cx - u * 0.95f, cy - u * 0.55f, cx + u * 0.95f, cy - u * 0.08f)
                    canvas.drawRoundRect(rect, u * 0.24f, u * 0.24f, strokePaint)
                    canvas.drawCircle(cx + u * 0.52f, cy - u * 0.31f, u * 0.22f, fillPaint)
                    rect.set(cx - u * 0.95f, cy + u * 0.12f, cx + u * 0.95f, cy + u * 0.59f)
                    canvas.drawRoundRect(rect, u * 0.24f, u * 0.24f, strokePaint)
                    canvas.drawCircle(cx - u * 0.52f, cy + u * 0.35f, u * 0.22f, fillPaint)
                }
                IconKind.TAPTIC -> {
                    for (dx in floatArrayOf(-u * 0.85f, -u * 0.42f, 0f, u * 0.42f, u * 0.85f)) {
                        val hh = when {
                            abs(dx) < 1f -> u * 0.85f
                            abs(dx) < u * 0.6f -> u * 0.55f
                            else -> u * 0.28f
                        }
                        canvas.drawLine(cx + dx, cy - hh, cx + dx, cy + hh, strokePaint)
                    }
                }
                IconKind.FACE_ID -> {
                    val b = u * 0.85f
                    val c = u * 0.36f
                    // Four corner brackets
                    canvas.drawLine(cx - b, cy - b + c, cx - b, cy - b, strokePaint)
                    canvas.drawLine(cx - b, cy - b, cx - b + c, cy - b, strokePaint)
                    canvas.drawLine(cx + b - c, cy - b, cx + b, cy - b, strokePaint)
                    canvas.drawLine(cx + b, cy - b, cx + b, cy - b + c, strokePaint)
                    canvas.drawLine(cx - b, cy + b - c, cx - b, cy + b, strokePaint)
                    canvas.drawLine(cx - b, cy + b, cx - b + c, cy + b, strokePaint)
                    canvas.drawLine(cx + b - c, cy + b, cx + b, cy + b, strokePaint)
                    canvas.drawLine(cx + b, cy + b, cx + b, cy + b - c, strokePaint)
                    // Smile arc
                    rect.set(cx - u * 0.42f, cy - u * 0.25f, cx + u * 0.42f, cy + u * 0.48f)
                    canvas.drawArc(rect, 22f, 136f, false, strokePaint)
                }
                IconKind.BATTERY, IconKind.LOW_BATTERY -> {
                    rect.set(cx - u * 0.95f, cy - u * 0.48f, cx + u * 0.72f, cy + u * 0.48f)
                    canvas.drawRoundRect(rect, u * 0.22f, u * 0.22f, strokePaint)
                    val fillW = if (kind == IconKind.LOW_BATTERY) u * 0.38f else u * 1.12f
                    rect.set(cx - u * 0.78f, cy - u * 0.30f, cx - u * 0.78f + fillW, cy + u * 0.30f)
                    canvas.drawRoundRect(rect, u * 0.12f, u * 0.12f, fillPaint)
                    rect.set(cx + u * 0.84f, cy - u * 0.20f, cx + u * 1.05f, cy + u * 0.20f)
                    canvas.drawRoundRect(rect, u * 0.1f, u * 0.1f, fillPaint)
                }
                IconKind.BELL -> {
                    path.reset()
                    path.moveTo(cx - u * 0.72f, cy + u * 0.48f)
                    path.lineTo(cx + u * 0.72f, cy + u * 0.48f)
                    path.lineTo(cx + u * 0.52f, cy - u * 0.10f)
                    path.quadTo(cx + u * 0.45f, cy - u * 0.75f, cx, cy - u * 0.75f)
                    path.quadTo(cx - u * 0.45f, cy - u * 0.75f, cx - u * 0.52f, cy - u * 0.10f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                    canvas.drawCircle(cx, cy + u * 0.68f, u * 0.20f, fillPaint)
                }
                IconKind.FLASHLIGHT -> {
                    rect.set(cx - u * 0.32f, cy - u * 0.08f, cx + u * 0.32f, cy + u * 0.86f)
                    canvas.drawRoundRect(rect, u * 0.16f, u * 0.16f, fillPaint)
                    path.reset()
                    path.moveTo(cx - u * 0.56f, cy - u * 0.78f)
                    path.lineTo(cx + u * 0.56f, cy - u * 0.78f)
                    path.lineTo(cx + u * 0.34f, cy - u * 0.16f)
                    path.lineTo(cx - u * 0.34f, cy - u * 0.16f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                IconKind.MUSIC -> {
                    canvas.drawCircle(cx - u * 0.40f, cy + u * 0.52f, u * 0.28f, fillPaint)
                    canvas.drawCircle(cx + u * 0.45f, cy + u * 0.34f, u * 0.28f, fillPaint)
                    canvas.drawLine(cx - u * 0.16f, cy + u * 0.48f, cx - u * 0.16f, cy - u * 0.58f, strokePaint)
                    canvas.drawLine(cx + u * 0.69f, cy + u * 0.30f, cx + u * 0.69f, cy - u * 0.76f, strokePaint)
                    canvas.drawLine(cx - u * 0.16f, cy - u * 0.58f, cx + u * 0.69f, cy - u * 0.76f, strokePaint)
                }
                IconKind.PHONE -> {
                    rect.set(cx - u * 0.55f, cy - u * 0.75f, cx + u * 0.55f, cy + u * 0.75f)
                    canvas.drawArc(rect, 115f, 130f, false, strokePaint.apply { strokeWidth = 2.6f * density })
                }
                IconKind.TIMER -> {
                    canvas.drawCircle(cx, cy + u * 0.10f, u * 0.74f, strokePaint)
                    canvas.drawLine(cx, cy + u * 0.10f, cx, cy - u * 0.34f, strokePaint)
                    canvas.drawLine(cx, cy + u * 0.10f, cx + u * 0.34f, cy + u * 0.26f, strokePaint)
                    canvas.drawLine(cx - u * 0.26f, cy - u * 0.86f, cx + u * 0.26f, cy - u * 0.86f, strokePaint)
                }
                IconKind.MIC -> {
                    rect.set(cx - u * 0.30f, cy - u * 0.78f, cx + u * 0.30f, cy + u * 0.18f)
                    canvas.drawRoundRect(rect, u * 0.30f, u * 0.30f, fillPaint)
                    rect.set(cx - u * 0.60f, cy - u * 0.20f, cx + u * 0.60f, cy + u * 0.48f)
                    canvas.drawArc(rect, 0f, 180f, false, strokePaint)
                    canvas.drawLine(cx, cy + u * 0.48f, cx, cy + u * 0.84f, strokePaint)
                }
                IconKind.LIVE -> {
                    canvas.drawCircle(cx, cy, u * 0.28f, fillPaint)
                    canvas.drawCircle(cx, cy, u * 0.62f, strokePaint)
                    canvas.drawCircle(cx, cy, u * 0.96f, strokePaint.apply { alpha = 140 })
                }
                IconKind.NAV -> {
                    path.reset()
                    path.moveTo(cx + u * 0.78f, cy - u * 0.74f)
                    path.lineTo(cx - u * 0.80f, cy - u * 0.05f)
                    path.lineTo(cx - u * 0.08f, cy + u * 0.10f)
                    path.lineTo(cx + u * 0.08f, cy + u * 0.82f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                IconKind.NOTIF -> {
                    rect.set(cx - u * 0.80f, cy - u * 0.62f, cx + u * 0.80f, cy + u * 0.56f)
                    canvas.drawRoundRect(rect, u * 0.34f, u * 0.34f, fillPaint)
                }
                IconKind.AIRPODS -> {
                    canvas.drawCircle(cx - u * 0.38f, cy - u * 0.26f, u * 0.30f, fillPaint)
                    canvas.drawLine(cx - u * 0.30f, cy - u * 0.05f, cx - u * 0.30f, cy + u * 0.70f, strokePaint)
                    canvas.drawCircle(cx + u * 0.38f, cy - u * 0.26f, u * 0.30f, fillPaint)
                    canvas.drawLine(cx + u * 0.30f, cy - u * 0.05f, cx + u * 0.30f, cy + u * 0.70f, strokePaint)
                }
                IconKind.PRIVACY -> {
                    canvas.drawCircle(cx - u * 0.42f, cy, u * 0.36f, fillPaint)
                    fillPaint.color = Color.parseColor("#30D158")
                    canvas.drawCircle(cx + u * 0.42f, cy, u * 0.36f, fillPaint)
                }
                IconKind.LOCK -> {
                    rect.set(cx - u * 0.58f, cy - u * 0.08f, cx + u * 0.58f, cy + u * 0.76f)
                    canvas.drawRoundRect(rect, u * 0.22f, u * 0.22f, fillPaint)
                    rect.set(cx - u * 0.38f, cy - u * 0.76f, cx + u * 0.38f, cy + u * 0.10f)
                    canvas.drawArc(rect, 180f, 180f, false, strokePaint)
                }
                IconKind.STATUSBAR -> {
                    for (i in 0..3) {
                        val bh = u * (0.35f + i * 0.22f)
                        val bx = cx - u * 0.72f + i * u * 0.48f
                        canvas.drawLine(bx, cy + u * 0.55f, bx, cy + u * 0.55f - bh, strokePaint)
                    }
                }
                IconKind.BANNER -> {
                    rect.set(cx - u * 0.88f, cy - u * 0.55f, cx + u * 0.88f, cy + u * 0.05f)
                    canvas.drawRoundRect(rect, u * 0.24f, u * 0.24f, fillPaint)
                    canvas.drawLine(cx - u * 0.65f, cy + u * 0.45f, cx + u * 0.65f, cy + u * 0.45f, strokePaint)
                }
            }
        }
    }

    /**
     * Live interactive iPhone 16 Pro / Redmi Note 12 4G top-bezel preview card showing
     * real-time Dynamic Island sizing, idle pill, media waveform, Face ID & battery previews.
     */
    private class IosIslandPreviewView(
        context: Context,
        initialPillH: Int,
        initialCenterY: Int,
        initialIdle: Boolean
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private var pillH = initialPillH
        private var centerY = initialCenterY
        private var idleOn = initialIdle
        private var demoMode = 1 // 0=idle, 1=media, 2=faceId, 3=charging
        private var animFrac = 1f
        private var animator: ValueAnimator? = null

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.1f * density
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 13.5f * density
            typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
            fontFeatureSettings = "tnum"
        }
        private val rect = RectF()
        private val pillPath = Path()
        private var bgGradient: LinearGradient? = null
        private var artGradient: LinearGradient? = null
        private var artGradKey = 0f
        private val mediaBarHeights = floatArrayOf(0.45f, 0.85f, 1.0f, 0.70f, 0.92f, 0.40f)
        private val colBgStops = intArrayOf(
            Color.parseColor("#1B2130"),
            Color.parseColor("#13151B"),
            Color.parseColor("#1B1926")
        )
        private val colBgPos = floatArrayOf(0f, 0.55f, 1f)
        private val colCamGlint = Color.parseColor("#171C29")
        private val colArtStart = Color.parseColor("#FF375F")
        private val colArtEnd = Color.parseColor("#5E5CE6")
        private val colBars = Color.parseColor("#FF6482")
        private val colFaceRing = Color.parseColor("#64D2FF")
        private val colChargeGreen = Color.parseColor("#30D158")
        private val colCaption = Color.parseColor("#8E8E93")

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                bgGradient = LinearGradient(
                    0f, 0f, w.toFloat(), h.toFloat(),
                    colBgStops, colBgPos, Shader.TileMode.CLAMP
                )
            }
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }

        fun setPillHeight(px: Int) {
            pillH = px
            invalidate()
        }

        fun setCenterY(px: Int) {
            centerY = px
            invalidate()
        }

        fun setIdleEnabled(on: Boolean) {
            idleOn = on
            invalidate()
        }

        fun cycleDemoMode() {
            demoMode = (demoMode + 1) % 4
            animator?.cancel()
            animator = ValueAnimator.ofFloat(0.75f, 1f).apply {
                duration = 260L
                interpolator = DecelerateInterpolator(2.0f)
                addUpdateListener {
                    animFrac = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            // Wallpaper-inspired subtle iOS 18 obsidian titanium gradient frame
            paint.shader = bgGradient
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, 18f * density, 18f * density, paint)
            paint.shader = null

            strokePaint.color = Color.argb(38, 255, 255, 255)
            rect.set(0.6f * density, 0.6f * density, w - 0.6f * density, h - 0.6f * density)
            canvas.drawRoundRect(rect, 17.5f * density, 17.5f * density, strokePaint)

            // Status bar time & signal preview
            val cy = (26f + (centerY - 48f) * 0.25f).coerceIn(22f, 44f) * density
            textPaint.color = Color.WHITE
            textPaint.textAlign = Paint.Align.LEFT
            canvas.drawText("9:41", 18f * density, cy + 4.8f * density, textPaint)

            // Right battery pill
            val batR = w - 18f * density
            val batW = 22f * density
            val batH = 11f * density
            strokePaint.color = Color.argb(180, 255, 255, 255)
            rect.set(batR - batW, cy - batH * 0.5f, batR, cy + batH * 0.5f)
            canvas.drawRoundRect(rect, 3f * density, 3f * density, strokePaint)
            paint.color = Color.WHITE
            rect.set(batR - batW + 2f * density, cy - batH * 0.5f + 2f * density, batR - 4f * density, cy + batH * 0.5f - 2f * density)
            canvas.drawRoundRect(rect, 1.5f * density, 1.5f * density, paint)

            // Dynamic Island miniature scaled accurately from pillHeightPx
            val ph = (pillH / 2.75f).coerceIn(20f, 42f) * density
            val baseW = when (demoMode) {
                0 -> if (idleOn) 92f else 22f
                1 -> 160f
                2 -> 136f
                else -> 176f
            } * density * (0.90f + 0.10f * animFrac)
            val cx = w * 0.5f
            val left = cx - baseW * 0.5f
            val top = cy - ph * 0.5f
            val right = cx + baseW * 0.5f
            val bottom = cy + ph * 0.5f

            paint.color = Color.BLACK
            TapasDeviceProfile.buildIosSquirclePath(pillPath, left, top, right, bottom, ph * 0.5f)
            canvas.drawPath(pillPath, paint)

            strokePaint.color = Color.argb(42, 255, 255, 255)
            canvas.drawPath(pillPath, strokePaint)

            // Inner preview glyph
            val pad = 7f * density
            val ic = (ph - 10f * density).coerceIn(12f * density, 22f * density)
            when (demoMode) {
                0 -> {
                    // Subtle camera hole glint inside idle pill
                    paint.color = colCamGlint
                    canvas.drawCircle(cx, cy, ph * 0.24f, paint)
                }
                1 -> {
                    // Mini album artwork + 6-bar iOS waveform
                    val artL = left + pad
                    val artT = cy - ic * 0.5f
                    val key = artL * 1000f + artT + ic
                    if (artGradient == null || abs(artGradKey - key) > 0.5f) {
                        artGradKey = key
                        artGradient = LinearGradient(
                            artL, artT, artL + ic, artT + ic,
                            colArtStart, colArtEnd, Shader.TileMode.CLAMP
                        )
                    }
                    paint.shader = artGradient
                    rect.set(artL, artT, artL + ic, artT + ic)
                    canvas.drawRoundRect(rect, 4f * density, 4f * density, paint)
                    paint.shader = null

                    paint.color = colBars
                    val barW = 2f * density
                    val gap = 1.4f * density
                    val startX = right - pad - (mediaBarHeights.size * (barW + gap))
                    for (i in mediaBarHeights.indices) {
                        val bh = ic * 0.62f * mediaBarHeights[i]
                        val bx = startX + i * (barW + gap)
                        rect.set(bx, cy - bh * 0.5f, bx + barW, cy + bh * 0.5f)
                        canvas.drawRoundRect(rect, barW * 0.5f, barW * 0.5f, paint)
                    }
                }
                2 -> {
                    // Lock on left + FaceID blue ring on right
                    paint.color = Color.WHITE
                    rect.set(left + pad + 2f * density, cy - 2f * density, left + pad + 11f * density, cy + 5.5f * density)
                    canvas.drawRoundRect(rect, 2f * density, 2f * density, paint)
                    strokePaint.color = colFaceRing
                    strokePaint.strokeWidth = 2f * density
                    canvas.drawCircle(right - pad - ic * 0.45f, cy, ic * 0.36f, strokePaint)
                    strokePaint.strokeWidth = 1.1f * density
                }
                3 -> {
                    // Charging label + green battery
                    textPaint.textSize = 11f * density
                    textPaint.color = Color.WHITE
                    textPaint.textAlign = Paint.Align.LEFT
                    canvas.drawText("Зарядка", left + pad + 2f * density, cy + 3.8f * density, textPaint)
                    textPaint.color = colChargeGreen
                    textPaint.textAlign = Paint.Align.RIGHT
                    canvas.drawText("86%", right - pad - 2f * density, cy + 3.8f * density, textPaint)
                    textPaint.textSize = 13.5f * density
                }
            }

            // Bottom subtle mode caption inside preview card
            val caption = when (demoMode) {
                0 -> if (idleOn) "Капсула в покое · ${pillH} px" else "Скрыт в покое · ${pillH} px"
                1 -> "Медиаплеер iOS · ${pillH} px"
                2 -> "Apple Lock + Face ID · ${pillH} px"
                else -> "Зарядка Apple Battery · ${pillH} px"
            }
            textPaint.color = colCaption
            textPaint.textSize = 11.5f * density
            textPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(caption, cx, h - 14f * density, textPaint)
            textPaint.textSize = 13.5f * density
            textPaint.textAlign = Paint.Align.LEFT
        }
    }
}
