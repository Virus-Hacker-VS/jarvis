package com.jarvis.assistant.ui.home

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.BatteryManager
import android.os.Bundle
import android.view.GestureDetector
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.databinding.FragmentHomeBinding
import com.jarvis.assistant.util.LocationWeatherHelper
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private val viewModel: MainViewModel get() = (requireActivity() as MainActivity).viewModel
    private val preferences by lazy { JarvisApp.instance.preferences }

    private var isPageLoaded = false
    private var pendingOrbState: String? = null
    private var pendingThemeKey: String? = null
    private var pendingCustomHex: String? = null
    private var pendingPersonaKey: String? = null
    private var lastAudioPushTime = 0L
    private var taskFallbackPanel: android.widget.LinearLayout? = null
    private var taskFallbackText: android.widget.TextView? = null
    private var batteryRegistered = false
    private var hudController: HudLauncherController? = null
    private var lastHudActive = false
    private var lastHudStatusLabel = "TAP TO START"
    private var isLauncherHomeMode = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateBatteryCard(intent)
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val fineGranted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarseGranted = permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (_binding == null) return@registerForActivityResult
        if (fineGranted || coarseGranted) {
            fetchLiveWeather()
        } else {
            binding.tvWeatherCondition.text = "Location permission"
            binding.tvWeatherDetails.text = "Tap here to allow weather"
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        hudController = HudLauncherController(this, binding.hudLauncher).also { it.setup() }
        createTaskFallbackPanel()
        setupOrbWebView()
        setupActions()
        applyActiveHomeMode()
        updateGreeting()
        updateDateCard()
        observeViewModel()
        checkLocationAndFetchWeather()
    }

    private fun setupActions() {
        binding.btnQuickBolo.setOnClickListener {
            (activity as? MainActivity)?.handleMicOrOrbClick()
        }
        binding.btnQuickYaadein.setOnClickListener {
            (activity as? MainActivity)?.selectPage(MainActivity.TAB_MEMORY)
        }
        binding.btnQuickChat.setOnClickListener {
            (activity as? MainActivity)?.selectPage(MainActivity.TAB_CHAT)
        }

        binding.btnHomeAttach.setOnClickListener {
            (activity as? MainActivity)?.toggleScreenShare()
        }
        binding.btnHomeSend.setOnClickListener { sendHomeInput() }
        binding.etHomeInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendHomeInput()
                true
            } else {
                false
            }
        }

        binding.btnDismissLiveError.setOnClickListener {
            hideLiveErrorOverlay {
                viewModel.clearLiveError()
            }
        }

        binding.cardWeather.setOnClickListener {
            onWeatherCardClicked()
        }

        binding.cardDate.setOnClickListener { openTodayInCalendar() }
        binding.cardBattery.setOnClickListener { openBatteryUsage() }
    }

    internal fun onWeatherCardClicked() {
        if (!PermissionHelper.hasLocationPermission(requireContext())) {
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        } else {
            fetchLiveWeather()
        }
    }

    private fun sendHomeInput() {
        val text = binding.etHomeInput.text?.toString()?.trim().orEmpty()
        if (text.isBlank()) return
        binding.etHomeInput.text?.clear()
        (activity as? MainActivity)?.sendTextToJarvis(text)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupOrbWebView() {
        binding.orbWebView.apply {
            setBackgroundColor(Color.TRANSPARENT)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                @Suppress("DEPRECATION")
                allowFileAccessFromFileURLs = true
                @Suppress("DEPRECATION")
                allowUniversalAccessFromFileURLs = true
                cacheMode = WebSettings.LOAD_DEFAULT
            }

            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    isPageLoaded = true

                    val currentTheme = pendingThemeKey ?: preferences.appTheme
                    val customHex = pendingCustomHex ?: preferences.customThemeColor
                    setOrbTheme(currentTheme, customHex)
                    setOrbPersona(pendingPersonaKey ?: preferences.personality)

                    val state = pendingOrbState ?: when (viewModel.conversationState.value) {
                        ConversationState.LISTENING -> "listening"
                        ConversationState.SPEAKING -> "speaking"
                        ConversationState.THINKING -> "thinking"
                        ConversationState.IDLE -> "idle"
                    }
                    setOrbState(state)
                }
            }

            // Single tap triggers mic/conversation without interrupting 3D rotation drag
            val gestureDetector = GestureDetector(requireContext(), object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    (activity as? MainActivity)?.handleMicOrOrbClick()
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    (activity as? MainActivity)?.handleHoldMicOrOrb()
                }
            })

            setOnTouchListener { v, event ->
                gestureDetector.onTouchEvent(event)
                v.onTouchEvent(event)
            }

            loadUrl("file:///android_asset/orb.html?embedded=1")
        }
    }

    fun setOrbState(state: String) {
        pendingOrbState = state
        if (!isPageLoaded) return
        activity?.runOnUiThread {
            _binding?.orbWebView?.evaluateJavascript(
                "window.JarvisOrb && window.JarvisOrb.setState('$state');",
                null
            )
        }
    }

    fun setOrbTheme(themeKey: String, customHex: String?) {
        pendingThemeKey = themeKey
        pendingCustomHex = customHex
        if (!isPageLoaded) return
        activity?.runOnUiThread {
            val webView = _binding?.orbWebView ?: return@runOnUiThread
            if (themeKey == "custom" && !customHex.isNullOrBlank()) {
                webView.evaluateJavascript("window.JarvisOrb && window.JarvisOrb.setBackground('$customHex');", null)
            } else {
                val mapped = when (themeKey) {
                    "dark", "hud_gold" -> "dark"
                    "red", "hud_red" -> "red"
                    "sunset" -> "sunset"
                    else -> "light"
                }
                webView.evaluateJavascript("window.JarvisOrb && window.JarvisOrb.setTheme('$mapped');", null)
            }
        }
    }

    fun setOrbPersona(personaKey: String) {
        pendingPersonaKey = personaKey
        val normalized = com.jarvis.assistant.data.model.GeminiConstants.normalizePersonality(personaKey)
        val displayName = when (normalized) {
            com.jarvis.assistant.data.model.GeminiConstants.PERSONALITY_VIRUS -> "V.I.R.U.S"
            com.jarvis.assistant.data.model.GeminiConstants.PERSONALITY_GIRLFRIEND -> "I.S.H.A"
            else -> "J.A.R.V.I.S"
        }
        val mapped = when (normalized) {
            com.jarvis.assistant.data.model.GeminiConstants.PERSONALITY_VIRUS -> "virus"
            com.jarvis.assistant.data.model.GeminiConstants.PERSONALITY_GIRLFRIEND -> "isha"
            else -> "jarvis"
        }
        activity?.runOnUiThread {
            _binding?.tvOrbName?.text = displayName
        }
        hudController?.updateStatus(lastHudStatusLabel, lastHudActive, personaKey)
        if (!isPageLoaded) return
        activity?.runOnUiThread {
            _binding?.orbWebView?.evaluateJavascript(
                "window.JarvisOrb && window.JarvisOrb.setPersona('$mapped');",
                null
            )
        }
    }

    private fun pushExternalAudio(amp: Float, bass: Float, high: Float) {
        hudController?.updateAudio(amp)
        if (!isPageLoaded || isHudThemeActive()) return
        val now = System.currentTimeMillis()
        if (now - lastAudioPushTime < 16L) return
        lastAudioPushTime = now
        activity?.runOnUiThread {
            _binding?.orbWebView?.evaluateJavascript(
                "window.JarvisOrb && window.JarvisOrb.setExternalAudio($amp, $bass, $high);",
                null
            )
        }
    }

    override fun onStart() {
        super.onStart()
        if (!batteryRegistered) {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            ContextCompat.registerReceiver(
                requireContext(),
                batteryReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            batteryRegistered = true
            updateBatteryCard(requireContext().registerReceiver(null, filter))
        }
    }

    override fun onStop() {
        if (batteryRegistered) {
            try {
                requireContext().unregisterReceiver(batteryReceiver)
            } catch (_: Exception) {
            }
            batteryRegistered = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (_binding == null) return
        applyActiveHomeMode()
        renderTaskFallback(com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState.value)
        setOrbTheme(preferences.appTheme, preferences.customThemeColor)
        setOrbPersona(preferences.personality)
        updateGreeting()
        updateDateCard()
        updateBatteryCard(requireContext().registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))
    }

    override fun onPause() {
        super.onPause()
        hudController?.stopClock()
        if (_binding != null) {
            binding.orbWebView.onPause()
            binding.orbWebView.pauseTimers()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (_binding == null) return
        if (!hidden) {
            applyActiveHomeMode()
            setOrbTheme(preferences.appTheme, preferences.customThemeColor)
            setOrbPersona(preferences.personality)
            updateGreeting()
            updateDateCard()
        } else {
            hudController?.stopClock()
            binding.orbWebView.onPause()
            binding.orbWebView.pauseTimers()
        }
    }

    private fun isHudThemeActive(): Boolean {
        val t = preferences.appTheme
        return t == "hud_red" || t == "hud_gold"
    }

    private fun applyActiveHomeMode() {
        if (_binding == null) return
        val theme = preferences.appTheme
        val hudActive = theme == "hud_red" || theme == "hud_gold"
        if (hudActive) {
            binding.techBackdrop.visibility = View.GONE
            binding.homeScroll.visibility = View.GONE
            binding.homeInputBar.visibility = View.GONE
            binding.hudLauncher.root.visibility = View.VISIBLE
            binding.orbWebView.onPause()
            binding.orbWebView.pauseTimers()
            hudController?.applyTheme(theme, binding.root)
            hudController?.setLauncherModePadding(isLauncherHomeMode)
            hudController?.startClock()
            hudController?.updateStatus(lastHudStatusLabel, lastHudActive, preferences.personality)
        } else {
            hudController?.stopClock()
            binding.hudLauncher.root.visibility = View.GONE
            binding.techBackdrop.visibility = View.VISIBLE
            binding.homeScroll.visibility = View.VISIBLE
            binding.homeInputBar.visibility = View.VISIBLE
            updateHomeInputBottomMargin()
            com.jarvis.assistant.util.ThemeManager.applyDynamicBackground(binding.root)
            binding.orbWebView.onResume()
            binding.orbWebView.resumeTimers()
        }
    }

    fun setLauncherModePadding(isLauncherHome: Boolean) {
        isLauncherHomeMode = isLauncherHome
        if (_binding == null) return
        hudController?.setLauncherModePadding(isLauncherHome)
        updateHomeInputBottomMargin()
    }

    private fun updateHomeInputBottomMargin() {
        val b = _binding ?: return
        val lp = b.homeInputBar.layoutParams as? android.view.ViewGroup.MarginLayoutParams ?: return
        val density = resources.displayMetrics.density
        val targetMargin = ((if (isLauncherHomeMode) 16 else 96) * density).toInt()
        if (lp.bottomMargin != targetMargin) {
            lp.bottomMargin = targetMargin
            b.homeInputBar.layoutParams = lp
        }
    }

    /** Freeze the orb while a full-screen overlay (drawer / app grid) covers it. */
    fun pauseOrbRendering() {
        if (_binding == null) return
        hudController?.stopClock()
        binding.orbWebView.onPause()
        binding.orbWebView.pauseTimers()
    }

    fun resumeOrbRendering() {
        if (_binding == null) return
        if (isHudThemeActive()) {
            hudController?.startClock()
        } else {
            binding.orbWebView.onResume()
            binding.orbWebView.resumeTimers()
        }
    }

    private fun updateGreeting() {
        if (_binding == null) return
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val timeGreeting = when (hour) {
            in 4..11 -> "Good morning,"
            in 12..16 -> "Good afternoon,"
            in 17..21 -> "Good evening,"
            else -> "Welcome back,"
        }
        val configured = preferences.userName.trim()
        val displayName = if (configured.isBlank() || configured == "TechGPT X") "dost" else configured
        binding.tvGreetingPrefix.text = timeGreeting
        binding.tvGreetingName.text = displayName
    }

    private fun updateDateCard() {
        if (_binding == null) return
        val now = Calendar.getInstance()
        binding.tvDateDay.text = now.get(Calendar.DAY_OF_MONTH).toString()
        binding.tvDateMeta.text = SimpleDateFormat("EEE, MMM", Locale.getDefault()).format(now.time)
        binding.tvDateMonth.text = "${now.get(Calendar.YEAR)} • Week ${now.get(Calendar.WEEK_OF_YEAR)}"
    }

    private fun updateBatteryCard(intent: Intent?) {
        if (_binding == null) return
        val context = context ?: return
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = when {
            level >= 0 && scale > 0 -> level * 100 / scale
            else -> batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        }
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        binding.tvBatteryPercent.text = if (percent in 0..100) "$percent%" else "--%"
        hudController?.updateBattery(percent, tempTenths / 10f)

        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        binding.tvBatteryStatus.text = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Charging"
            BatteryManager.BATTERY_STATUS_FULL -> "Full"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Discharging"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Not charging"
            else -> "On battery"
        }

        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val source = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
            else -> null
        }
        val health = intent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val healthText = when (health) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Health good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheating"
            BatteryManager.BATTERY_HEALTH_COLD -> "Too cold"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Check battery"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over voltage"
            else -> "Phone ready"
        }
        binding.tvBatteryHint.text = if (source != null) "$source • $healthText" else healthText
    }

    private fun checkLocationAndFetchWeather() {
        if (PermissionHelper.hasLocationPermission(requireContext())) {
            fetchLiveWeather()
        } else {
            binding.tvTemperature.text = "--°C"
            binding.tvWeatherCondition.text = "Location permission"
            binding.tvWeatherDetails.text = "Tap to allow weather"
            hudController?.updateWeatherPermissionPrompt("Allow location", "Tap to allow weather")
        }
    }

    private fun fetchLiveWeather() {
        binding.tvWeatherCondition.text = "Locating • Fetching weather…"
        viewLifecycleOwner.lifecycleScope.launch {
            val weather = LocationWeatherHelper.fetchWeather(requireContext())
            if (_binding != null && weather != null) {
                binding.tvTemperature.text = weather.temperature
                binding.tvWeatherCondition.text = weather.condition
                binding.tvWeatherDetails.text = weather.details
                binding.ivWeatherIcon.setImageResource(weather.iconResId)
                preferences.userLocation = weather.cityName
                hudController?.updateWeather(
                    weather.cityName,
                    weather.temperature,
                    weather.condition,
                    weather.details,
                    weather.iconResId
                )
            } else if (_binding != null) {
                binding.tvWeatherCondition.text = "Live weather • Tap to retry"
            }
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    com.jarvis.assistant.automation.agent.AgentTaskEngine.taskState.collect { snapshot ->
                        renderTaskFallback(snapshot)
                    }
                }
                launch {
                    val screenCapture = com.jarvis.assistant.vision.ScreenCaptureManager.getInstance()
                    combine(
                        screenCapture.isSharing,
                        screenCapture.hasReceivedFrame
                    ) { sharing, hasFrame -> sharing to hasFrame }
                        .collect { (sharing, hasFrame) ->
                            val icon = if (sharing && hasFrame) R.drawable.ic_screen_share else R.drawable.ic_attach
                            binding.btnHomeAttach.setImageResource(icon)
                            binding.btnHomeAttach.imageTintList = ColorStateList.valueOf(
                                if (sharing && hasFrame) ContextCompat.getColor(requireContext(), R.color.status_green)
                                else themeColor(R.attr.themeTextPrimary, Color.parseColor("#0C1B3A"))
                            )
                            binding.btnHomeAttach.contentDescription =
                                if (sharing) "Stop sharing screen with Jarvis" else "Share screen with Jarvis"
                        }
                }

                launch {
                    combine(
                        viewModel.isSessionOn,
                        viewModel.isMicMuted,
                        viewModel.conversationState,
                        JarvisConversationService.isStandby,
                        viewModel.connectionStatus
                    ) { isOn, isMuted, state, isStandby, connection ->
                        HomeStatusState(isOn, isMuted, state, isStandby, connection)
                    }.collect { status ->
                        renderHomeStatus(status)
                    }
                }

                launch {
                    viewModel.audioFrequency.collect { freq ->
                        pushExternalAudio(freq.amplitude, freq.bass, freq.high)
                    }
                }

                launch {
                    viewModel.liveError.collect { error ->
                        if (error == null) {
                            hideLiveErrorOverlay()
                        } else {
                            showLiveErrorOverlay()
                            binding.tvLiveErrorTitle.text = error.title
                            binding.tvLiveErrorMessage.text = error.message
                            binding.btnFixLiveError.text = error.actionText

                            when (error.errorCode) {
                                "API_KEY_INVALID", "API_KEY_MISSING" -> {
                                    binding.ivLiveErrorIcon.setImageResource(R.drawable.ic_warning)
                                    binding.ivLiveErrorIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                                    binding.tvLiveErrorTitle.setTextColor(Color.parseColor("#EF4444"))
                                    binding.btnFixLiveError.setOnClickListener {
                                        startActivity(Intent(requireContext(), com.jarvis.assistant.ui.settings.ApiConnectionActivity::class.java))
                                    }
                                }
                                "ACCESSIBILITY_DISABLED" -> {
                                    binding.ivLiveErrorIcon.setImageResource(R.drawable.ic_settings_shield)
                                    binding.ivLiveErrorIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
                                    binding.tvLiveErrorTitle.setTextColor(Color.parseColor("#F59E0B"))
                                    binding.btnFixLiveError.setOnClickListener {
                                        PermissionHelper.openAccessibilitySettings(requireContext())
                                    }
                                }
                                "PERMISSIONS_MISSING" -> {
                                    binding.ivLiveErrorIcon.setImageResource(R.drawable.ic_settings_shield)
                                    binding.ivLiveErrorIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#F59E0B"))
                                    binding.tvLiveErrorTitle.setTextColor(Color.parseColor("#F59E0B"))
                                    binding.btnFixLiveError.setOnClickListener {
                                        startActivity(Intent(requireContext(), com.jarvis.assistant.ui.permission.PermissionActivity::class.java))
                                    }
                                }
                                else -> {
                                    binding.ivLiveErrorIcon.setImageResource(R.drawable.ic_warning)
                                    binding.ivLiveErrorIcon.imageTintList = ColorStateList.valueOf(Color.parseColor("#EF4444"))
                                    binding.tvLiveErrorTitle.setTextColor(Color.parseColor("#EF4444"))
                                    binding.btnFixLiveError.setOnClickListener {
                                        (activity as? MainActivity)?.handleMicOrOrbClick()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun renderHomeStatus(status: HomeStatusState) {
        if (_binding == null) return
        val statusLabel: String
        val hudActive: Boolean
        when {
            status.isStandby -> {
                setOrbState("idle")
                statusLabel = "STANDBY"
                hudActive = false
            }
            !status.isOn -> {
                setOrbState("idle")
                statusLabel = "TAP TO START"
                hudActive = false
            }
            status.isMuted -> {
                setOrbState("idle")
                statusLabel = "MIC MUTED"
                hudActive = false
            }
            status.connection != "LIVE" -> {
                setOrbState("thinking")
                statusLabel = "CONNECTING"
                hudActive = true
            }
            else -> when (status.state) {
                ConversationState.LISTENING -> {
                    setOrbState("listening")
                    statusLabel = "LISTENING"
                    hudActive = true
                }
                ConversationState.SPEAKING -> {
                    setOrbState("speaking")
                    statusLabel = "SPEAKING"
                    hudActive = true
                }
                ConversationState.THINKING -> {
                    setOrbState("thinking")
                    statusLabel = "THINKING"
                    hudActive = true
                }
                ConversationState.IDLE -> {
                    setOrbState("idle")
                    statusLabel = "READY"
                    hudActive = true
                }
            }
        }
        binding.tvOrbStatus.text = statusLabel
        lastHudStatusLabel = statusLabel
        lastHudActive = hudActive
        hudController?.updateStatus(statusLabel, hudActive, preferences.personality)
    }

    private fun openTodayInCalendar() {
        val intents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_CALENDAR),
            Intent(Intent.ACTION_VIEW, android.provider.CalendarContract.CONTENT_URI)
        )
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // Try the next calendar entry point.
            }
        }
        android.widget.Toast.makeText(
            requireContext(),
            "Koi calendar app nahi mila.",
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    internal fun openBatteryUsage() {
        val intents = listOf(
            Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
            Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS)
        )
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // Try the next battery settings screen.
            }
        }
        android.widget.Toast.makeText(
            requireContext(),
            "Battery settings nahi khul payi.",
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }

    private fun showLiveErrorOverlay() {
        if (_binding == null) return
        val card = binding.cardLiveError
        if (card.visibility == View.VISIBLE && card.alpha == 1f) return
        card.alpha = 0f
        card.scaleX = 0.85f
        card.scaleY = 0.85f
        card.visibility = View.VISIBLE
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(240)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.15f))
            .start()
    }

    private fun hideLiveErrorOverlay(onEnd: (() -> Unit)? = null) {
        if (_binding == null) {
            onEnd?.invoke()
            return
        }
        val card = binding.cardLiveError
        if (card.visibility != View.VISIBLE) {
            onEnd?.invoke()
            return
        }
        card.animate()
            .alpha(0f)
            .scaleX(0.85f)
            .scaleY(0.85f)
            .setDuration(180)
            .withEndAction {
                if (_binding != null) {
                    card.visibility = View.GONE
                }
                onEnd?.invoke()
            }
            .start()
    }

    private fun createTaskFallbackPanel() {
        val root = binding.root as? androidx.constraintlayout.widget.ConstraintLayout ?: return
        val primary = themeColor(R.attr.themeTextPrimary, Color.parseColor("#0C1B3A"))
        val accent = themeColor(R.attr.themeAccent, Color.parseColor("#2F8DF6"))
        val panel = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = ContextCompat.getDrawable(requireContext(), R.drawable.bg_ref_card)
            elevation = dp(8).toFloat()
            visibility = View.GONE
        }
        panel.addView(android.widget.TextView(requireContext()).apply {
            text = "JARVIS AGENT PROGRESS"
            textSize = 11f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(accent)
        })
        val details = android.widget.TextView(requireContext()).apply {
            textSize = 12f
            setTextColor(primary)
            maxLines = 5
            setPadding(0, dp(5), 0, dp(4))
        }
        panel.addView(details)
        panel.addView(android.widget.Button(requireContext()).apply {
            text = "Enable floating overlay"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = ContextCompat.getDrawable(requireContext(), R.drawable.bg_ref_blue_button)
            setOnClickListener {
                try {
                    startActivity(
                        Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:${requireContext().packageName}")
                        )
                    )
                } catch (_: Exception) {
                    android.widget.Toast.makeText(
                        requireContext(),
                        "Open Android Settings → Apps → JARVIS → Display over other apps.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        }, android.widget.LinearLayout.LayoutParams(-2, dp(40)))
        val params = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams(0, -2).apply {
            startToStart = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
            topToTop = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
            topMargin = dp(92)
            marginStart = dp(18)
            marginEnd = dp(18)
        }
        root.addView(panel, params)
        taskFallbackPanel = panel
        taskFallbackText = details
    }

    private fun renderTaskFallback(snapshot: com.jarvis.assistant.automation.agent.AgentTaskSnapshot?) {
        val panel = taskFallbackPanel ?: return
        if (snapshot == null || android.provider.Settings.canDrawOverlays(requireContext())) {
            panel.visibility = View.GONE
            return
        }
        panel.visibility = View.VISIBLE
        val activeStep = snapshot.steps.firstOrNull { it.stepId == snapshot.currentStepId }?.title ?: snapshot.currentStatus
        val checklist = snapshot.steps.take(4).joinToString("\n") { step ->
            val mark = if (step.status == com.jarvis.assistant.automation.agent.TaskStepStatus.COMPLETED) "✓" else "○"
            "$mark ${step.title}"
        }
        taskFallbackText?.text =
            "${snapshot.originalGoal}\n${snapshot.progressPercentage}% · ${snapshot.currentStatus.replace('_', ' ')}\nCurrent: $activeStep\n$checklist"
    }

    private fun themeColor(attr: Int, fallback: Int): Int {
        val value = android.util.TypedValue()
        requireContext().theme.resolveAttribute(attr, value, true)
        return if (value.data != 0) value.data else fallback
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroyView() {
        hudController?.stopClock()
        hudController = null
        super.onDestroyView()
        _binding = null
    }
}

private data class HomeStatusState(
    val isOn: Boolean,
    val isMuted: Boolean,
    val state: ConversationState,
    val isStandby: Boolean,
    val connection: String
)
