package com.kostya.coloros16island.island

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.kostya.coloros16island.AppleCamlEngine
import com.kostya.coloros16island.ColorOSAssets
import com.kostya.coloros16island.FluidEvent
import com.kostya.coloros16island.FluidType

/**
 * Карточка системных событий с 100% точным соответствием Apple CoreAnimation (.ca/main.caml):
 * - CHARGING: `Battery-D73.ca` (`green` / `red` / `red-low` / `yellow` + dynamic `Fill` width).
 * - LOW_BATTERY: `lpm-asset-v1.ca` (`initialState = null` для сохранения статичных анимаций, `lpm`/`lowbattery`).
 * - RINGER: `Ringer-Leading-D83.ca` (переход противоположное -> `silent`/`ringer` при смене режима).
 * - TORCH: `Flashlight-Leading-D83.ca` + `Flashlight-Leading-Expanded-D83.ca` (`OFF` -> `ON`, сброс в `OFF` при unbind).
 * - UNLOCK: ПАРА `lock-3x-d73.ca` (`Locked` -> `Unlocked` -> `Sleep` через 460мс) + `FaceID-Trailing.ca` (`Faceid` -> `success`).
 * - HOTSPOT: `Tethering-D73.ca` (`breathe`, animated = true).
 * - PRIVACY: зелёный (камера) / оранжевый (микрофон) iOS-индикатор.
 * - BLUETOOTH: вектор `oneui8_ic_bluetooth` + процент заряда.
 */
class CamlEventCard(context: Context) : BaseIslandCardView(context) {

    // Кэш живых Apple CAML инстансов (сохраняются между обновлениями события)
    private var caBattery: AppleCamlEngine.CamlInstance? = null
    private var caLpm: AppleCamlEngine.CamlInstance? = null
    private var caRingerLeading: AppleCamlEngine.CamlInstance? = null
    private var caFlashlightLeading: AppleCamlEngine.CamlInstance? = null
    private var caFlashlightExpanded: AppleCamlEngine.CamlInstance? = null
    private var caTethering: AppleCamlEngine.CamlInstance? = null
    private var caLock: AppleCamlEngine.CamlInstance? = null
    private var caFaceId: AppleCamlEngine.CamlInstance? = null

    private var lastRingerMode: Int = Int.MIN_VALUE
    private var unlockOpenedForCurrent: Boolean = false
    private var lastActionSignature: String = ""

    private val unlockSleepTask = Runnable {
        caLock?.setState("Sleep", animated = true)
        compactLeadingCaml.wake()
    }

    // Компактные элементы (слева и справа от выреза камеры)
    private val compactLeadingCaml = CamlIconView(context)
    private val compactLeadingVector = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val compactPrivacyDot = View(context)
    private val compactTrailingCaml = CamlIconView(context)
    private val compactTrailingText = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansBold
        setTextColor(Color.WHITE)
        fontFeatureSettings = "tnum"
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }

    // Раскрытая 74-86dp капсула (для Torch, Hotspot, Charging, LowBattery, Bluetooth, Privacy)
    private val expandedRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpInt(16f), dpInt(10f), dpInt(16f), dpInt(10f))
    }
    private val expIconBox = FrameLayout(context)
    private val expCaml = CamlIconView(context)
    private val expVector = ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
    }
    private val expTitle = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = ColorOSAssets.sansBold
        setTextColor(Color.WHITE)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val expSubtitle = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        typeface = ColorOSAssets.sansRegular
        setTextColor(0xFFA8A8B0.toInt())
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val expActionBox = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
    }

    init {
        val camlLeadSize = dpInt(26f)
        addView(compactLeadingCaml, LayoutParams(camlLeadSize, camlLeadSize, Gravity.TOP or Gravity.START))
        addView(compactLeadingVector, LayoutParams(dpInt(19f), dpInt(19f), Gravity.TOP or Gravity.START))
        addView(compactPrivacyDot, LayoutParams(dpInt(8f), dpInt(8f), Gravity.TOP or Gravity.START))
        addView(compactTrailingCaml, LayoutParams(dpInt(24f), dpInt(24f), Gravity.TOP or Gravity.START))
        addView(compactTrailingText, LayoutParams(dpInt(92f), dpInt(24f), Gravity.TOP or Gravity.START))

        expIconBox.addView(expCaml, LayoutParams(dpInt(36f), dpInt(36f), Gravity.CENTER))
        expIconBox.addView(expVector, LayoutParams(dpInt(24f), dpInt(24f), Gravity.CENTER))
        expandedRow.addView(expIconBox, LinearLayout.LayoutParams(dpInt(44f), dpInt(44f)))

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(expTitle, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(
                expSubtitle,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dpInt(2f)
                }
            )
        }
        expandedRow.addView(
            textCol,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dpInt(12f)
                marginEnd = dpInt(10f)
            }
        )
        expandedRow.addView(expActionBox, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(expandedRow, LayoutParams(LayoutParams.MATCH_PARENT, dpInt(86f), Gravity.TOP or Gravity.START))
    }

    private fun obtainCaml(
        current: AppleCamlEngine.CamlInstance?,
        pkg: String,
        initialState: String?,
        initialAnimated: Boolean = false,
        setter: (AppleCamlEngine.CamlInstance?) -> Unit
    ): AppleCamlEngine.CamlInstance? {
        if (current != null) return current
        val created = ColorOSAssets.createCamlInstance(pkg, context)
        if (created != null && !initialState.isNullOrEmpty()) {
            created.setState(initialState, animated = initialAnimated)
        }
        setter(created)
        return created
    }

    override fun bind(event: FluidEvent, isUpdateInPlace: Boolean) {
        val prevType = boundEvent?.type
        if (prevType != event.type) {
            removeCallbacks(unlockSleepTask)
            if (prevType == FluidType.UNLOCK) unlockOpenedForCurrent = false
            if (prevType == FluidType.TORCH) resetTorchStates()
        }
        boundEvent = event

        // Сбрасываем видимость слотов перед заполнением
        compactLeadingCaml.visibility = GONE
        compactLeadingVector.visibility = GONE
        compactPrivacyDot.visibility = GONE
        compactTrailingCaml.visibility = GONE
        compactTrailingText.visibility = GONE
        expCaml.visibility = GONE
        expVector.visibility = GONE

        when (event.type) {
            FluidType.CHARGING -> bindCharging(event)
            FluidType.LOW_BATTERY -> bindLowBattery(event)
            FluidType.RINGER -> bindRinger(event)
            FluidType.TORCH -> bindTorch(event)
            FluidType.UNLOCK -> bindUnlock(event)
            FluidType.HOTSPOT -> bindHotspot(event)
            FluidType.PRIVACY -> bindPrivacy(event)
            FluidType.BLUETOOTH -> bindBluetooth(event)
            else -> bindGeneric(event)
        }

        // Раскрытая строка действий (если есть)
        val sig = buildActionSignature(event.actions)
        if (sig != lastActionSignature || !isUpdateInPlace) {
            lastActionSignature = sig
            expActionBox.removeAllViews()
            event.actions.take(2).forEachIndexed { idx, action ->
                val btn = createIosPillButton(action, event, heightDp = 34f)
                val lp = LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dpInt(34f))
                if (idx > 0) lp.marginStart = dpInt(8f)
                expActionBox.addView(btn, lp)
            }
        }
    }

    private fun bindCharging(ev: FluidEvent) {
        val pct = ev.batteryPct.coerceIn(1, 100)
        val st = when {
            ev.isLowPowerMode -> "yellow"
            pct <= 10 -> "red-low"
            pct <= 20 -> "red"
            else -> "green"
        }
        val inst = obtainCaml(caBattery, ColorOSAssets.CA_BATTERY, null) { caBattery = it }
        if (inst != null) {
            if (inst.currentState != st) inst.setState(st, animated = true)
            inst.setDynamicValue("Fill", "bounds.size.width", 103.5f * (pct.coerceAtLeast(6) / 100f))
            compactLeadingCaml.setInstance(inst)
            compactLeadingCaml.visibility = VISIBLE
            expCaml.setInstance(inst)
            expCaml.visibility = VISIBLE
        } else {
            showVectorIcon("oneui8_ic_battery_bolt", ColorOSAssets.COLOR_SUPERVOOC)
        }

        val accent = when {
            ev.isLowPowerMode -> ColorOSAssets.COLOR_TORCH_AMBER
            pct <= 20 -> ColorOSAssets.COLOR_CALL_RED
            else -> ColorOSAssets.COLOR_SUPERVOOC
        }
        compactTrailingText.text = "$pct%"
        compactTrailingText.setTextColor(accent)
        compactTrailingText.visibility = VISIBLE

        expTitle.text = ev.title.ifBlank { "Зарядка $pct%" }
        expSubtitle.text = ev.wattsLabel.ifBlank { ev.subtitle.ifBlank { "Зарядка аккумулятора" } }
        expSubtitle.setTextColor(accent)
    }

    private fun bindLowBattery(ev: FluidEvent) {
        val inst = obtainCaml(caLpm, ColorOSAssets.CA_LPM, null) { caLpm = it }
        if (inst != null) {
            if (ev.isLowPowerMode) {
                if (inst.currentState != "lpm") inst.setState("lpm", animated = true)
            } else if (inst.currentState == "lpm") {
                inst.setState("lowbattery", animated = true)
            }
            compactLeadingCaml.setInstance(inst)
            compactLeadingCaml.visibility = VISIBLE
            expCaml.setInstance(inst)
            expCaml.visibility = VISIBLE
        } else {
            showVectorIcon("oneui8_ic_power_saver", ColorOSAssets.COLOR_TORCH_AMBER)
        }

        val pct = ev.batteryPct.coerceIn(1, 100)
        val color = if (ev.isLowPowerMode) ColorOSAssets.COLOR_TORCH_AMBER else ColorOSAssets.COLOR_CALL_RED
        compactTrailingText.text = if (ev.batteryPct > 0) "$pct%" else ev.badge.ifBlank { "Low" }
        compactTrailingText.setTextColor(color)
        compactTrailingText.visibility = VISIBLE

        expTitle.text = ev.title.ifBlank { if (ev.isLowPowerMode) "Энергосбережение" else "Низкий заряд" }
        expSubtitle.text = ev.subtitle.ifBlank { "$pct% аккумулятора" }
        expSubtitle.setTextColor(color)
    }

    private fun bindRinger(ev: FluidEvent) {
        val isMuted = ev.ringerMode != AudioManager.RINGER_MODE_NORMAL
        val targetSt = if (isMuted) "silent" else "ringer"
        val initSt = if (isMuted) "ringer" else "silent"
        val inst = obtainCaml(caRingerLeading, ColorOSAssets.CA_RINGER_LEADING_D83, initSt) { caRingerLeading = it }
        if (inst != null) {
            if (lastRingerMode != ev.ringerMode) {
                lastRingerMode = ev.ringerMode
                inst.setState(initSt, animated = false)
                inst.setState(targetSt, animated = true)
            }
            compactLeadingCaml.setInstance(inst)
            compactLeadingCaml.visibility = VISIBLE
            expCaml.setInstance(inst)
            expCaml.visibility = VISIBLE
        } else {
            val iconName = when (ev.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "oneui8_ic_sound_mute"
                AudioManager.RINGER_MODE_VIBRATE -> "oneui8_ic_sound_vibrate"
                else -> "oneui8_ic_sound"
            }
            showVectorIcon(iconName, if (isMuted) ColorOSAssets.COLOR_CALL_RED else Color.WHITE)
        }

        val label = when (ev.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "Без звука"
            AudioManager.RINGER_MODE_VIBRATE -> "Вибрация"
            else -> "Звонок"
        }
        compactTrailingText.text = ev.badge.ifBlank { label }
        compactTrailingText.setTextColor(if (isMuted) ColorOSAssets.COLOR_CALL_RED else Color.WHITE)
        compactTrailingText.visibility = VISIBLE

        expTitle.text = ev.title.ifBlank { label }
        expSubtitle.text = ev.subtitle
        expSubtitle.setTextColor(0xFFA8A8B0.toInt())
    }

    private fun bindTorch(ev: FluidEvent) {
        val lead = obtainCaml(caFlashlightLeading, ColorOSAssets.CA_FLASHLIGHT_LEADING, "OFF") { caFlashlightLeading = it }
        if (lead != null && lead.currentState != "ON") lead.setState("ON", animated = true)
        val exp = obtainCaml(caFlashlightExpanded, ColorOSAssets.CA_FLASHLIGHT_EXPANDED, "OFF") { caFlashlightExpanded = it }
        if (exp != null && exp.currentState != "ON") exp.setState("ON", animated = true)

        if (lead != null) {
            compactLeadingCaml.setInstance(lead)
            compactLeadingCaml.visibility = VISIBLE
        } else {
            showVectorIcon("oneui8_ic_flashlight_on", ColorOSAssets.COLOR_TORCH_AMBER)
        }
        if (exp != null) {
            expCaml.setInstance(exp)
            expCaml.visibility = VISIBLE
        } else if (lead != null) {
            expCaml.setInstance(lead)
            expCaml.visibility = VISIBLE
        }

        compactTrailingText.text = ev.badge.ifBlank { "Вкл" }
        compactTrailingText.setTextColor(ColorOSAssets.COLOR_TORCH_AMBER)
        compactTrailingText.visibility = VISIBLE

        expTitle.text = ev.title.ifBlank { "Фонарик" }
        expSubtitle.text = ev.subtitle.ifBlank { "Включён" }
        expSubtitle.setTextColor(ColorOSAssets.COLOR_TORCH_AMBER)
    }

    private fun bindUnlock(ev: FluidEvent) {
        val lockInst = obtainCaml(caLock, ColorOSAssets.CA_LOCK, "Locked") { caLock = it }
        val faceInst = obtainCaml(caFaceId, ColorOSAssets.CA_FACE_ID, "Faceid") { caFaceId = it }

        if (!ev.isUnlocked) {
            removeCallbacks(unlockSleepTask)
            if (unlockOpenedForCurrent || lockInst?.currentState != "Locked") {
                lockInst?.setState("Locked", animated = false)
            }
            if (unlockOpenedForCurrent || faceInst?.currentState != "Faceid") {
                faceInst?.setState("Faceid", animated = false)
            }
            unlockOpenedForCurrent = false
        } else if (!unlockOpenedForCurrent) {
            unlockOpenedForCurrent = true
            removeCallbacks(unlockSleepTask)
            if (lockInst != null && lockInst.currentState != "Locked") {
                lockInst.setState("Locked", animated = false)
            }
            if (faceInst != null && faceInst.currentState != "Faceid") {
                faceInst.setState("Faceid", animated = false)
            }
            lockInst?.setState("Unlocked", animated = true)
            faceInst?.setState("success", animated = true)
            onHapticTick?.invoke()
            postDelayed(unlockSleepTask, 460L)
        }

        if (lockInst != null) {
            compactLeadingCaml.setInstance(lockInst)
            compactLeadingCaml.visibility = VISIBLE
            expCaml.setInstance(lockInst)
            expCaml.visibility = VISIBLE
        }
        if (faceInst != null) {
            compactTrailingCaml.setInstance(faceInst)
            compactTrailingCaml.visibility = VISIBLE
        }
        expTitle.text = if (ev.isUnlocked) "Разблокировано" else "Заблокировано"
        expSubtitle.text = ev.subtitle
    }

    private fun bindHotspot(ev: FluidEvent) {
        val inst = obtainCaml(caTethering, ColorOSAssets.CA_TETHERING, "breathe", initialAnimated = true) { caTethering = it }
        if (inst != null) {
            compactLeadingCaml.setInstance(inst)
            compactLeadingCaml.visibility = VISIBLE
            expCaml.setInstance(inst)
            expCaml.visibility = VISIBLE
        } else {
            showVectorIcon("oneui8_ic_hotspot", ColorOSAssets.COLOR_HOTSPOT_TEAL)
        }
        val countLabel = if (ev.connectedDevices > 0) "${ev.connectedDevices}" else ev.badge.ifBlank { "Вкл" }
        compactTrailingText.text = countLabel
        compactTrailingText.setTextColor(ColorOSAssets.COLOR_HOTSPOT_TEAL)
        compactTrailingText.visibility = VISIBLE

        expTitle.text = ev.title.ifBlank { "Точка доступа" }
        expSubtitle.text = ev.subtitle.ifBlank {
            if (ev.connectedDevices > 0) "Подключено: ${ev.connectedDevices}" else "Активна"
        }
        expSubtitle.setTextColor(ColorOSAssets.COLOR_HOTSPOT_TEAL)
    }

    private fun bindPrivacy(ev: FluidEvent) {
        val dotColor = ev.accentColor
        compactPrivacyDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        compactPrivacyDot.visibility = VISIBLE
        compactTrailingText.text = ev.badge.ifBlank { "" }
        compactTrailingText.setTextColor(dotColor)
        compactTrailingText.visibility = if (compactTrailingText.text.isNotEmpty()) VISIBLE else GONE

        showVectorIcon("oneui8_ic_camera", dotColor, compactVisible = false)
        expTitle.text = ev.title.ifBlank { "Конфиденциальность" }
        expSubtitle.text = ev.subtitle
        expSubtitle.setTextColor(dotColor)
    }

    private fun bindBluetooth(ev: FluidEvent) {
        showVectorIcon("oneui8_ic_bluetooth", ColorOSAssets.COLOR_BT_BLUE)
        val pctLabel = when {
            ev.batteryPct > 0 -> "${ev.batteryPct}%"
            ev.progressMax > 0 && ev.progress > 0 -> "${(ev.progress * 100 / ev.progressMax)}%"
            ev.badge.isNotBlank() -> ev.badge
            else -> "BT"
        }
        compactTrailingText.text = pctLabel
        compactTrailingText.setTextColor(ColorOSAssets.COLOR_BT_BLUE)
        compactTrailingText.visibility = VISIBLE

        expTitle.text = ev.title.ifBlank { "Bluetooth" }
        expSubtitle.text = ev.subtitle.ifBlank { "Подключено" }
        expSubtitle.setTextColor(ColorOSAssets.COLOR_BT_BLUE)
    }

    private fun bindGeneric(ev: FluidEvent) {
        if (ev.icon != null) {
            compactLeadingVector.setImageDrawable(ev.icon)
            compactLeadingVector.visibility = VISIBLE
            expVector.setImageDrawable(ev.icon)
            expVector.visibility = VISIBLE
        }
        compactTrailingText.text = ev.badge
        compactTrailingText.setTextColor(ev.accentColor)
        compactTrailingText.visibility = if (ev.badge.isNotBlank()) VISIBLE else GONE
        expTitle.text = ev.title
        expSubtitle.text = ev.subtitle
        expSubtitle.setTextColor(0xFFA8A8B0.toInt())
    }

    private fun showVectorIcon(resName: String, tint: Int, compactVisible: Boolean = true) {
        val loaded = ColorOSAssets.getOneUi8Icon(resName, context, "caml_card_$resName")
        val d1 = loaded?.constantState?.newDrawable(resources)?.mutate()?.also { it.setTint(tint) }
        val d2 = loaded?.constantState?.newDrawable(resources)?.mutate()?.also { it.setTint(tint) }
        if (compactVisible && d1 != null) {
            compactLeadingVector.setImageDrawable(d1)
            compactLeadingVector.visibility = VISIBLE
        }
        if (d2 != null) {
            expVector.setImageDrawable(d2)
            expVector.visibility = VISIBLE
        }
    }

    private fun resetTorchStates() {
        caFlashlightLeading?.let { if (it.currentState != "OFF") it.setState("OFF", animated = false) }
        caFlashlightExpanded?.let { if (it.currentState != "OFF") it.setState("OFF", animated = false) }
    }

    override fun onMorphFrame(
        curW: Float,
        curH: Float,
        expandProgress: Float,
        cameraClearanceHalfW: Float
    ) {
        lastCurW = curW
        lastCurH = curH
        lastExpandProgress = expandProgress
        lastCamClearHalfW = cameraClearanceHalfW

        val p = expandProgress.coerceIn(0f, 1f)
        val bLeft = bodyLeftLocal(curW)
        val bRight = bLeft + curW
        val compactAlpha = (1f - p * 2.4f).coerceIn(0f, 1f)

        val leadW = compactLeadingCaml.layoutParams.width.toFloat()
        val padLead = maxOf(dp(8f), (curH - leadW) * 0.5f)
        compactLeadingCaml.translationX = bLeft + padLead
        compactLeadingCaml.translationY = (curH - leadW) * 0.5f
        compactLeadingCaml.alpha = compactAlpha

        val vecW = compactLeadingVector.layoutParams.width.toFloat()
        val padVec = maxOf(dp(11f), (curH - vecW) * 0.5f)
        compactLeadingVector.translationX = bLeft + padVec
        compactLeadingVector.translationY = (curH - vecW) * 0.5f
        compactLeadingVector.alpha = compactAlpha

        val dotW = compactPrivacyDot.layoutParams.width.toFloat()
        compactPrivacyDot.translationX = bRight - dp(12f) - dotW
        compactPrivacyDot.translationY = (curH - dotW) * 0.5f
        compactPrivacyDot.alpha = compactAlpha

        val trailCamlW = compactTrailingCaml.layoutParams.width.toFloat()
        val padTrailCaml = maxOf(dp(9f), (curH - trailCamlW) * 0.5f)
        compactTrailingCaml.translationX = bRight - padTrailCaml - trailCamlW
        compactTrailingCaml.translationY = (curH - trailCamlW) * 0.5f
        compactTrailingCaml.alpha = compactAlpha

        val textW = compactTrailingText.layoutParams.width.toFloat()
        val textH = compactTrailingText.layoutParams.height.toFloat()
        compactTrailingText.translationX = bRight - dp(12f) - textW
        compactTrailingText.translationY = (curH - textH) * 0.5f
        compactTrailingText.alpha = compactAlpha

        val expAlpha = ((p - 0.30f) / 0.55f).coerceIn(0f, 1f)
        expandedRow.alpha = expAlpha
        expandedRow.translationY = (1f - expAlpha) * dp(6f)
        setViewVisible(expandedRow, expAlpha > 0.02f)
    }

    override fun setScreenOn(on: Boolean) {
        super.setScreenOn(on)
        compactLeadingCaml.setScreenOn(on)
        compactTrailingCaml.setScreenOn(on)
        expCaml.setScreenOn(on)
    }

    override fun unbind() {
        removeCallbacks(unlockSleepTask)
        resetTorchStates()
        unlockOpenedForCurrent = false
        super.unbind()
    }
}
