package com.jarvis.assistant.ui.home

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import android.provider.MediaStore
import android.text.TextUtils
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.databinding.ViewHudLauncherBinding
import com.jarvis.assistant.ui.browser.BrowserActivity
import com.jarvis.assistant.ui.permission.PermissionActivity
import com.jarvis.assistant.ui.settings.ThemeSelectionBottomSheet
import com.jarvis.assistant.ui.voice.VoiceEnrollmentActivity
import com.jarvis.assistant.ui.widget.HudNodeFrameView
import com.jarvis.assistant.ui.widget.HudReactorRingView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

/**
 * Controls the two Reference UI HUD Launcher layouts (Crimson Cyber HUD & Royal Gold Tech HUD)
 * inside [HomeFragment] without modifying any voice/service logic.
 */
class HudLauncherController(
    private val fragment: HomeFragment,
    private val binding: ViewHudLauncherBinding
) {
    private val context: Context get() = fragment.requireContext()
    private val preferences get() = JarvisApp.instance.preferences
    private var currentHudTheme: String = "hud_red"
    private var clockRunning = false
    private val clockHandler = Handler(Looper.getMainLooper())
    private val slotViews = mutableListOf<SlotHolder>()
    private var lastBatteryTempC: Float = 0f
    private var lastNetSampleAt: Long = 0L
    private var lastNetBytes: Long = -1L
    private var torchEnabled = false
    private var cachedInstalledAppsCount: Int = -1

    private data class SlotSpec(
        val index: Int,
        val label: String,
        val iconRes: Int,
        val defaultAction: () -> Unit
    )

    private data class SlotHolder(
        val container: FrameLayout,
        val frame: HudNodeFrameView,
        val icon: ImageView,
        val spec: SlotSpec
    )

    private val clockTick = object : Runnable {
        override fun run() {
            if (!clockRunning) return
            updateClock()
            updateSystemTelemetry()
            clockHandler.postDelayed(this, 3_000L)
        }
    }

    private val defaultSlots: List<SlotSpec> by lazy {
        listOf(
            SlotSpec(0, "All Apps", R.drawable.ic_settings_apps) {
                mainActivity()?.openAppDrawer()
            },
            SlotSpec(1, "Music", R.drawable.ic_hud_music) {
                launchFirstAvailable(
                    listOf("com.google.android.youtube", "com.spotify.music", "com.google.android.apps.youtube.music"),
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC),
                    "Music"
                )
            },
            SlotSpec(2, "Phone", R.drawable.ic_hud_phone) {
                launchIntentSafe(Intent(Intent.ACTION_DIAL), "Dialer")
            },
            SlotSpec(3, "Settings", R.drawable.ic_nav_settings) {
                mainActivity()?.selectPage(MainActivity.TAB_SETTINGS)
            },
            SlotSpec(4, "Yaadein", R.drawable.ic_hud_star) {
                mainActivity()?.selectPage(MainActivity.TAB_MEMORY)
            },
            SlotSpec(5, "Permissions", R.drawable.ic_settings_shield) {
                context.startActivity(Intent(context, PermissionActivity::class.java))
            },
            SlotSpec(6, "Chat", R.drawable.ic_nav_chat) {
                mainActivity()?.selectPage(MainActivity.TAB_CHAT)
            },
            SlotSpec(7, "Browser", R.drawable.ic_hud_globe) {
                context.startActivity(
                    Intent(context, BrowserActivity::class.java)
                        .putExtra(BrowserActivity.EXTRA_OPENED_BY_JARVIS, false)
                )
            },
            SlotSpec(8, "Camera", R.drawable.ic_camera) {
                launchIntentSafe(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), "Camera")
            },
            SlotSpec(9, "Messages", R.drawable.ic_hud_mail) {
                launchFirstAvailable(
                    listOf("com.whatsapp", "com.google.android.apps.messaging"),
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING),
                    "Messages"
                )
            }
        )
    }

    fun setup() {
        setupCoreInteractions()
        setupSearchAndQuickPills()
        setupTelemetryAndCornerControls()
        buildOrbitNodes()
        setupSwipeToAppDrawer()
        binding.hudRadialLauncher.onOrbitSpinListener = { angleDeg, deltaDeg ->
            binding.hudReactorRing.addOrbitSpin(angleDeg, deltaDeg)
        }
        binding.hudTopBanner.setOnLongClickListener {
            mainActivity()?.openAppDrawer()
            true
        }
    }

    fun setLauncherModePadding(isLauncherHome: Boolean) {
        val topPad = if (isLauncherHome) dp(10) else 0
        val bottomPad = if (isLauncherHome) dp(16) else dp(96)
        binding.hudLauncherRoot.setPadding(
            dp(16),
            topPad,
            dp(16),
            bottomPad
        )
    }

    fun applyTheme(themeKey: String, rootBackgroundTarget: View) {
        currentHudTheme = themeKey
        val isGold = themeKey == "hud_gold"

        rootBackgroundTarget.setBackgroundResource(
            if (isGold) R.drawable.bg_hud_gold_screen else R.drawable.bg_hud_red_screen
        )

        binding.hudRadialLauncher.isGoldTheme = isGold
        binding.hudReactorRing.setHudStyle(
            if (isGold) HudReactorRingView.HudStyle.GOLD else HudReactorRingView.HudStyle.CRIMSON
        )

        binding.hudTopBanner.setBackgroundResource(
            if (isGold) R.drawable.bg_hud_gold_banner else R.drawable.bg_hud_red_banner
        )
        binding.tvHudTopBanner.setTextColor(
            Color.parseColor(if (isGold) "#1B1206" else "#FFF2F2")
        )

        binding.tvHudGoldWeekday.visibility = if (isGold) View.VISIBLE else View.GONE
        binding.hudGoldTelemetryCard.visibility = if (isGold) View.VISIBLE else View.GONE
        binding.hudGoldStatusRow.visibility = if (isGold) View.VISIBLE else View.GONE
        binding.hudRedQuickModes.visibility = if (isGold) View.GONE else View.VISIBLE
        binding.ivHudFooterChevrons.visibility = if (isGold) View.VISIBLE else View.GONE

        binding.hudRedTelemetryCard.visibility = if (isGold) View.GONE else View.VISIBLE
        binding.tvHudRedNameplate.visibility = if (isGold) View.GONE else View.VISIBLE

        val chipBgRes = if (isGold) R.drawable.bg_hud_gold_search else R.drawable.bg_hud_red_pill
        val chipTextColor = Color.parseColor(if (isGold) "#F2C65A" else "#FFDAD8")
        listOf(
            binding.tvTelemetryRam,
            binding.tvTelemetryNet,
            binding.tvTelemetryTemp,
            binding.btnTelemetryTorch,
            binding.btnCornerTheme,
            binding.btnCornerUpdates,
            binding.btnCornerVoice,
            binding.btnCornerApps
        ).forEach { chip ->
            chip.setBackgroundResource(chipBgRes)
            chip.setTextColor(chipTextColor)
        }
        binding.hudRecentAppsBar.setBackgroundResource(
            if (isGold) R.drawable.bg_hud_gold_panel else R.drawable.bg_hud_red_panel
        )

        binding.tvHudCoreClock.visibility = if (isGold) View.VISIBLE else View.GONE
        binding.tvHudCoreAmPm.visibility = if (isGold) View.VISIBLE else View.GONE
        binding.tvHudCoreState.setTextColor(
            Color.parseColor(if (isGold) "#9BC4EB" else "#FFD0CC")
        )

        binding.hudSearchBar.setBackgroundResource(
            if (isGold) R.drawable.bg_hud_gold_search else R.drawable.bg_hud_red_search
        )
        val accentHex = if (isGold) "#F2C65A" else "#FF6B5B"
        val accentColor = Color.parseColor(accentHex)
        binding.btnHudSearchApps.imageTintList = android.content.res.ColorStateList.valueOf(accentColor)
        binding.btnHudSend.imageTintList = android.content.res.ColorStateList.valueOf(accentColor)
        binding.etHudSearch.setTextColor(Color.parseColor(if (isGold) "#FFF6DF" else "#FFF5F5"))
        binding.etHudSearch.setHintTextColor(Color.parseColor(if (isGold) "#99BAE6FD" else "#99FFACA6"))
        binding.tvHudFooterBrand.setTextColor(Color.parseColor(if (isGold) "#F2C65A" else "#FF8A82"))

        refreshOrbitNodeStyles()
        renderRecentAppsStrip()
        updateSystemTelemetry()
        updateClock()
        binding.hudRadialLauncher.animateOrbitEntrance()
    }

    fun startClock() {
        renderRecentAppsStrip()
        updateSystemTelemetry()
        if (clockRunning) return
        clockRunning = true
        updateClock()
        clockHandler.postDelayed(clockTick, 3_000L)
        binding.hudReactorRing.resumeRendering()
    }

    fun stopClock() {
        clockRunning = false
        clockHandler.removeCallbacks(clockTick)
        binding.hudReactorRing.pauseRendering()
    }

    fun updateClock() {
        val now = Calendar.getInstance()
        val dayNum = SimpleDateFormat("dd", Locale.getDefault()).format(now.time)
        val monthUpper = SimpleDateFormat("MMMM", Locale.getDefault()).format(now.time).uppercase()
        val yearShort = SimpleDateFormat("yy", Locale.getDefault()).format(now.time)
        val weekdayUpper = SimpleDateFormat("EEEE", Locale.getDefault()).format(now.time).uppercase()
        val monthDay = SimpleDateFormat("MMMM dd", Locale.getDefault()).format(now.time)
        val time12 = SimpleDateFormat("hh:mm", Locale.getDefault()).format(now.time)
        val amPm = SimpleDateFormat("a", Locale.getDefault()).format(now.time).uppercase()

        binding.tvHudTopBanner.text = if (currentHudTheme == "hud_gold") {
            "$dayNum $monthUpper $yearShort"
        } else {
            "$dayNum $monthUpper $yearShort • $weekdayUpper"
        }
        binding.tvHudGoldWeekday.text = weekdayUpper
        binding.tvHudRedClock.text = time12
        binding.tvHudRedAmPm.text = amPm
        binding.tvHudRedSubDate.text = monthDay
        binding.tvHudCoreClock.text = time12
        binding.tvHudCoreAmPm.text = amPm
    }

    fun updateWeather(city: String, temp: String, condition: String, details: String, iconResId: Int) {
        val cleanTemp = temp.replace("°C", "°")
        binding.tvHudRedCity.text = city
        binding.tvHudRedTemp.text = cleanTemp
        binding.tvHudRedCondition.text = condition.uppercase()
        binding.ivHudRedWeather.setImageResource(iconResId)

        binding.tvHudGoldCity.text = city
        binding.tvHudGoldTemp.text = cleanTemp
        binding.tvHudGoldCondition.text = condition.uppercase()
        binding.tvHudGoldDetails.text = details
        binding.ivHudGoldWeather.setImageResource(iconResId)
    }

    fun updateWeatherPermissionPrompt(title: String, details: String) {
        binding.tvHudRedCity.text = title
        binding.tvHudRedTemp.text = "--°"
        binding.tvHudRedCondition.text = "TAP"
        binding.tvHudGoldCity.text = title
        binding.tvHudGoldTemp.text = "--°"
        binding.tvHudGoldCondition.text = "WEATHER"
        binding.tvHudGoldDetails.text = details
    }

    fun updateBattery(percent: Int, tempC: Float = 0f) {
        if (tempC > 0f) lastBatteryTempC = tempC
        val pctText = if (percent in 0..100) "$percent%" else "--%"
        binding.tvHudRedBattery.text = "Battery $pctText"
        binding.tvHudGoldBattery.text = pctText
        updateTempChip()
    }

    fun updateStatus(statusLabel: String, isActive: Boolean, personaKey: String) {
        val normalized = GeminiConstants.normalizePersonality(personaKey)
        val brand = when (normalized) {
            GeminiConstants.PERSONALITY_VIRUS -> "V.I.R.U.S."
            GeminiConstants.PERSONALITY_GIRLFRIEND -> "I.S.H.A."
            else -> "J.A.R.V.I.S."
        }
        binding.tvHudRedNameplate.text = brand.removeSuffix(".")
        binding.tvHudFooterBrand.text = brand
        binding.tvHudCoreState.text = statusLabel
        binding.hudReactorRing.setActiveState(isActive)
    }

    fun updateAudio(amp: Float) {
        binding.hudReactorRing.setAudioLevel(amp)
    }

    private fun setupCoreInteractions() {
        binding.hudCenterCore.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            it.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(180L)
                    .setInterpolator(OvershootInterpolator(1.3f)).start()
            }.start()
            mainActivity()?.handleMicOrOrbClick()
        }
        binding.hudCenterCore.setOnLongClickListener {
            mainActivity()?.handleHoldMicOrOrb()
            true
        }
    }

    private fun setupSearchAndQuickPills() {
        binding.hudRedWeatherArea.setOnClickListener { fragment.onWeatherCardClicked() }
        binding.hudGoldTelemetryCard.setOnClickListener { fragment.onWeatherCardClicked() }
        binding.tvHudRedBattery.setOnClickListener { fragment.openBatteryUsage() }
        binding.btnHudGoldBattery.setOnClickListener { fragment.openBatteryUsage() }
        binding.btnHudGoldRemind.setOnClickListener { mainActivity()?.selectPage(MainActivity.TAB_MEMORY) }
        binding.btnHudGoldApps.setOnClickListener { mainActivity()?.openAppDrawer() }
        binding.btnHudGoldVision.setOnClickListener { mainActivity()?.selectPage(MainActivity.TAB_SCAN) }
        binding.btnHudRedScan.setOnClickListener { mainActivity()?.selectPage(MainActivity.TAB_SCAN) }
        binding.btnHudRedChat.setOnClickListener { mainActivity()?.selectPage(MainActivity.TAB_CHAT) }
        binding.btnHudRedMemory.setOnClickListener { mainActivity()?.selectPage(MainActivity.TAB_MEMORY) }
        binding.btnHudRedSettings.setOnClickListener { mainActivity()?.selectPage(MainActivity.TAB_SETTINGS) }

        binding.btnHudSearchApps.setOnClickListener {
            val q = binding.etHudSearch.text?.toString()?.trim()
            binding.etHudSearch.text?.clear()
            mainActivity()?.openAppDrawer(q)
        }
        binding.hudFooterRow.setOnClickListener {
            mainActivity()?.openAppDrawer()
        }
        binding.btnHudSend.setOnClickListener {
            sendSearchToJarvis()
        }
        binding.etHudSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_SEND) {
                val q = binding.etHudSearch.text?.toString()?.trim().orEmpty()
                binding.etHudSearch.text?.clear()
                mainActivity()?.openAppDrawer(q)
                true
            } else {
                false
            }
        }
    }

    private fun sendSearchToJarvis() {
        val text = binding.etHudSearch.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) {
            mainActivity()?.openAppDrawer()
            return
        }
        binding.etHudSearch.text?.clear()
        mainActivity()?.sendTextToJarvis(text)
    }

    private fun setupSwipeToAppDrawer() {
        val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 == null) return false
                val dy = e1.y - e2.y
                val dx = abs(e1.x - e2.x)
                if (dy > dp(52) && abs(velocityY) > abs(velocityX) && dy > dx) {
                    mainActivity()?.openAppDrawer()
                    return true
                }
                return false
            }
        })
        binding.hudLauncherRoot.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            false
        }
    }

    private fun buildOrbitNodes() {
        slotViews.clear()
        // Keep hudCenterCore at index 0; remove any previously added orbit slots
        while (binding.hudRadialLauncher.childCount > 1) {
            binding.hudRadialLauncher.removeViewAt(binding.hudRadialLauncher.childCount - 1)
        }

        val nodePx = dp(52)
        val iconPx = dp(24)

        defaultSlots.forEach { spec ->
            val container = FrameLayout(context).apply {
                layoutParams = FrameLayout.LayoutParams(nodePx, nodePx)
                isClickable = true
                isFocusable = true
                contentDescription = spec.label
            }
            val frame = HudNodeFrameView(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            }
            val icon = ImageView(context).apply {
                layoutParams = FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            container.addView(frame)
            container.addView(icon)

            val holder = SlotHolder(container, frame, icon, spec)
            slotViews.add(holder)

            container.setOnClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                view.animate().scaleX(0.84f).scaleY(0.84f).setDuration(75L).withEndAction {
                    view.animate().scaleX(1f).scaleY(1f).setDuration(190L)
                        .setInterpolator(OvershootInterpolator(1.4f)).start()
                }.start()
                executeSlot(spec)
            }

            if (spec.index > 0) {
                container.setOnLongClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    showCustomizeSlotDialog(holder)
                    true
                }
            }

            binding.hudRadialLauncher.addView(container)
        }
        refreshOrbitNodeStyles()
    }

    private fun refreshOrbitNodeStyles() {
        val isGold = currentHudTheme == "hud_gold"
        val stroke = Color.parseColor(if (isGold) "#F2C65A" else "#FF4B3E")
        val fill = Color.parseColor(if (isGold) "#E6081838" else "#E614070A")
        val inner = Color.parseColor(if (isGold) "#6638BDF8" else "#55FF8880")
        val iconTint = Color.parseColor(if (isGold) "#F6D47A" else "#FF8A80")

        val pm = context.packageManager
        slotViews.forEach { holder ->
            holder.frame.isHexagon = isGold
            holder.frame.strokeColor = stroke
            holder.frame.fillColor = fill
            holder.frame.innerRingColor = inner

            val customPkg = preferences.getHudSlotPackage(holder.spec.index)
            if (customPkg != null) {
                val appIcon = runCatching { pm.getApplicationIcon(customPkg) }.getOrNull()
                if (appIcon != null) {
                    holder.icon.imageTintList = null
                    holder.icon.setImageDrawable(appIcon)
                    return@forEach
                }
            }
            holder.icon.setImageResource(holder.spec.iconRes)
            holder.icon.imageTintList = android.content.res.ColorStateList.valueOf(iconTint)
        }
    }

    private fun executeSlot(spec: SlotSpec) {
        val customPkg = preferences.getHudSlotPackage(spec.index)
        if (!customPkg.isNullOrBlank()) {
            val launch = context.packageManager.getLaunchIntentForPackage(customPkg)
            if (launch != null) {
                runCatching {
                    preferences.recordAppLaunch(customPkg)
                    context.startActivity(launch)
                    return
                }
            }
        }
        spec.defaultAction()
    }

    private fun showCustomizeSlotDialog(holder: SlotHolder) {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        val apps = resolved
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                val label = info.loadLabel(pm).toString().ifBlank { pkg }
                label to pkg
            }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }

        val labels = arrayOf("Reset to default (${holder.spec.label})") + apps.map { it.first }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle("Customize Launcher Slot")
            .setItems(labels) { _, which ->
                if (which == 0) {
                    preferences.setHudSlotPackage(holder.spec.index, null)
                } else {
                    val chosen = apps[which - 1]
                    preferences.setHudSlotPackage(holder.spec.index, chosen.second)
                    Toast.makeText(context, "Pinned ${chosen.first}", Toast.LENGTH_SHORT).show()
                }
                refreshOrbitNodeStyles()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchFirstAvailable(packages: List<String>, fallbackIntent: Intent, label: String) {
        val pm = context.packageManager
        for (pkg in packages) {
            val intent = pm.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                runCatching {
                    preferences.recordAppLaunch(pkg)
                    context.startActivity(intent)
                    return
                }
            }
        }
        launchIntentSafe(fallbackIntent, label)
    }

    private fun launchIntentSafe(intent: Intent, label: String) {
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            try {
                if (label == "Calendar") {
                    context.startActivity(Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI))
                    return
                }
            } catch (_: Throwable) {
            }
            Toast.makeText(context, "$label app nahi mila", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupTelemetryAndCornerControls() {
        binding.btnTelemetryTorch.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            toggleTorch()
        }
        binding.btnCornerTheme.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            runCatching {
                ThemeSelectionBottomSheet.newInstance()
                    .show(fragment.parentFragmentManager, ThemeSelectionBottomSheet.TAG)
            }
        }
        binding.btnCornerUpdates.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            mainActivity()?.selectPage(MainActivity.TAB_UPDATES)
        }
        binding.btnCornerVoice.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            context.startActivity(Intent(context, VoiceEnrollmentActivity::class.java))
        }
        binding.btnCornerApps.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            mainActivity()?.openAppDrawer()
        }
        binding.hudRecentAppsBar.setOnLongClickListener {
            mainActivity()?.openAppDrawer()
            true
        }
    }

    private fun updateSystemTelemetry() {
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                if (mi.totalMem > 0L) {
                    val usedPct = (((mi.totalMem - mi.availMem) * 100L) / mi.totalMem).toInt().coerceIn(0, 100)
                    binding.tvTelemetryRam.text = "RAM $usedPct%"
                }
            }
        }

        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val netLabel = when {
                caps == null -> "OFF"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "5G/4G"
                else -> "NET"
            }
            val now = System.currentTimeMillis()
            val rx = TrafficStats.getTotalRxBytes().coerceAtLeast(0L)
            val tx = TrafficStats.getTotalTxBytes().coerceAtLeast(0L)
            val total = rx + tx
            var rateText = ""
            if (lastNetBytes >= 0L && now > lastNetSampleAt) {
                val dtSec = (now - lastNetSampleAt) / 1000.0
                val bytesPerSec = ((total - lastNetBytes).coerceAtLeast(0L)) / dtSec
                rateText = when {
                    bytesPerSec >= 1_048_576 -> String.format(Locale.US, " %.1fM", bytesPerSec / 1_048_576.0)
                    bytesPerSec >= 1024 -> String.format(Locale.US, " %.0fK", bytesPerSec / 1024.0)
                    else -> ""
                }
            }
            lastNetSampleAt = now
            lastNetBytes = total
            binding.tvTelemetryNet.text = "$netLabel$rateText"
        }

        updateTempChip()

        val voiceActive = preferences.isOwnerVoiceEnabled && preferences.hasOwnerVoiceProfile()
        binding.btnCornerVoice.text = if (voiceActive) "VOICE ON" else "VOICE ID"
        if (cachedInstalledAppsCount > 0) {
            binding.btnCornerApps.text = "APPS $cachedInstalledAppsCount"
        }
    }

    private fun updateTempChip() {
        binding.tvTelemetryTemp.text = if (lastBatteryTempC > 1f) {
            String.format(Locale.US, "%.0f°C", lastBatteryTempC)
        } else {
            "LIVE"
        }
    }

    private fun toggleTorch() {
        try {
            val camMgr = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return
            val backCameraId = camMgr.cameraIdList.firstOrNull { id ->
                val chars = camMgr.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                    chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: camMgr.cameraIdList.firstOrNull { id ->
                camMgr.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (backCameraId == null) {
                Toast.makeText(context, "Flashlight unavailable", Toast.LENGTH_SHORT).show()
                return
            }
            torchEnabled = !torchEnabled
            camMgr.setTorchMode(backCameraId, torchEnabled)
            binding.btnTelemetryTorch.text = if (torchEnabled) "TORCH ON" else "TORCH OFF"
            val isGold = currentHudTheme == "hud_gold"
            binding.btnTelemetryTorch.setTextColor(
                Color.parseColor(
                    when {
                        torchEnabled -> "#34D399"
                        isGold -> "#F2C65A"
                        else -> "#FFACA6"
                    }
                )
            )
        } catch (t: Throwable) {
            torchEnabled = false
            binding.btnTelemetryTorch.text = "TORCH OFF"
            Toast.makeText(context, "Torch error: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderRecentAppsStrip() {
        val bar = binding.hudRecentAppsBar
        bar.removeAllViews()
        val pm = context.packageManager
        val isGold = currentHudTheme == "hud_gold"
        val labelColor = Color.parseColor(if (isGold) "#FFE5A3" else "#FFDAD8")

        val candidates = linkedSetOf<String>()
        candidates.addAll(preferences.getRecentApps(8))
        listOf(
            "com.whatsapp",
            "com.google.android.youtube",
            "com.android.chrome",
            "com.instagram.android",
            "com.google.android.gm",
            "com.spotify.music"
        ).forEach { candidates.add(it) }

        val resolvedApps = mutableListOf<Triple<String, String, android.graphics.drawable.Drawable>>()
        for (pkg in candidates) {
            if (pkg == context.packageName) continue
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: continue
            val label = pm.getApplicationLabel(info).toString()
            val icon = runCatching { pm.getApplicationIcon(info) }.getOrNull() ?: continue
            if (launch.component != null || launch.`package` != null) {
                resolvedApps.add(Triple(pkg, label, icon))
            }
            if (resolvedApps.size >= 5) break
        }

        if (resolvedApps.size < 5 || cachedInstalledAppsCount < 0) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val all = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            val unique = all.mapNotNull { it.activityInfo?.packageName }
                .filter { it != context.packageName }
                .distinct()
            cachedInstalledAppsCount = unique.size
            binding.btnCornerApps.text = "APPS $cachedInstalledAppsCount"

            for (pkg in unique) {
                if (resolvedApps.size >= 5) break
                if (resolvedApps.any { it.first == pkg }) continue
                val info = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: continue
                val label = pm.getApplicationLabel(info).toString()
                val icon = runCatching { pm.getApplicationIcon(info) }.getOrNull() ?: continue
                resolvedApps.add(Triple(pkg, label, icon))
            }
        }

        val iconSize = dp(28)
        resolvedApps.forEach { (pkg, label, iconDrawable) ->
            val item = LinearLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
            }
            val iv = ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageDrawable(iconDrawable)
            }
            val tv = TextView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                text = label
                textSize = 9.5f
                setTextColor(labelColor)
            }
            item.addView(iv)
            item.addView(tv)
            item.setOnClickListener { v ->
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                v.animate().scaleX(0.86f).scaleY(0.86f).setDuration(70L).withEndAction {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(150L).start()
                }.start()
                pm.getLaunchIntentForPackage(pkg)?.let { launch ->
                    runCatching {
                        preferences.recordAppLaunch(pkg)
                        context.startActivity(launch)
                    }
                }
            }
            item.setOnLongClickListener {
                mainActivity()?.openAppDrawer()
                true
            }
            bar.addView(item)
        }
    }

    private fun mainActivity(): MainActivity? = fragment.activity as? MainActivity
    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
