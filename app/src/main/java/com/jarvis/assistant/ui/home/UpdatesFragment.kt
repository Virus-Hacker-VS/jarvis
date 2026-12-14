package com.jarvis.assistant.ui.home

import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.FragmentUpdatesBinding
import com.jarvis.assistant.util.AppReleaseInfo
import com.jarvis.assistant.util.AppUpdateManager
import com.jarvis.assistant.util.ThemeManager
import com.jarvis.assistant.util.UpdateDownloadState
import kotlinx.coroutines.launch

class UpdatesFragment : Fragment() {

    private var _binding: FragmentUpdatesBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentUpdatesBinding.inflate(inflater, container, false)
        val shaSuffix = BuildConfig.GIT_SHA.takeIf { it.isNotBlank() && it != "local" }?.let { " • $it" }.orEmpty()
        binding.tvUpdatesVersion.text = "JARVIS v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})$shaSuffix"
        setupUpdateCard()
        renderFeatureUpdates()
        return binding.root
    }

    private fun setupUpdateCard() {
        binding.btnCheckUpdate.setOnClickListener {
            triggerUpdateCheck()
        }
        binding.btnInstallUpdate.setOnClickListener {
            val info = AppUpdateManager.latestRelease.value ?: return@setOnClickListener
            val dlState = AppUpdateManager.downloadState.value
            if (dlState is UpdateDownloadState.ReadyToInstall) {
                launchInstaller(dlState.apkFile)
            } else {
                startDownloadAndInstall(info)
            }
        }
    }

    private fun triggerUpdateCheck() {
        if (_binding == null) return
        binding.btnCheckUpdate.isEnabled = false
        binding.tvUpdateBadge.text = "CHECKING"
        binding.tvUpdateTitle.text = "Checking GitHub Releases…"
        viewLifecycleOwner.lifecycleScope.launch {
            val res = AppUpdateManager.checkForUpdate(requireContext())
            if (_binding == null) return@launch
            binding.btnCheckUpdate.isEnabled = true
            res.onFailure { err ->
                binding.tvUpdateBadge.text = "ERROR"
                binding.tvUpdateTitle.text = "Update check failed"
                binding.tvUpdateDetails.text = err.message ?: "Network error"
            }
        }
    }

    private fun startDownloadAndInstall(info: AppReleaseInfo) {
        viewLifecycleOwner.lifecycleScope.launch {
            val result = AppUpdateManager.downloadAndPrepareApk(requireContext(), info)
            result.onSuccess { file ->
                if (isAdded) launchInstaller(file)
            }
        }
    }

    private fun launchInstaller(apkFile: java.io.File) {
        val started = AppUpdateManager.launchApkInstaller(requireContext(), apkFile)
        if (!started) {
            Toast.makeText(
                requireContext(),
                "Allow 'Install unknown apps' for JARVIS, then tap Install again.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun observeUpdateState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    AppUpdateManager.latestRelease.collect { info ->
                        renderUpdateRelease(info)
                    }
                }
                launch {
                    AppUpdateManager.downloadState.collect { dl ->
                        renderDownloadState(dl)
                    }
                }
            }
        }
    }

    private fun renderUpdateRelease(info: AppReleaseInfo?) {
        if (_binding == null) return
        if (info == null) {
            binding.tvUpdateBadge.text = "READY"
            binding.tvUpdateTitle.text = "Installed: v${BuildConfig.VERSION_NAME}"
            binding.tvUpdateDetails.text = "Tap Check Updates to inspect the latest GitHub Release."
            binding.btnInstallUpdate.visibility = View.GONE
            return
        }
        val sizeMb = if (info.apkSizeBytes > 0) String.format(java.util.Locale.US, "%.1f MB", info.apkSizeBytes / (1024.0 * 1024.0)) else ""
        if (info.isUpdateAvailable) {
            binding.tvUpdateBadge.text = "AVAILABLE"
            binding.tvUpdateBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
            binding.tvUpdateTitle.text = "Update Available: ${info.title}"
            val shaPart = info.remoteCommitSha.takeIf { it.isNotBlank() }?.let { "Commit $it" }.orEmpty()
            binding.tvUpdateDetails.text = listOf(shaPart, sizeMb, info.notes.lines().firstOrNull().orEmpty())
                .filter { it.isNotBlank() }
                .joinToString(" • ")
            binding.btnInstallUpdate.visibility = View.VISIBLE
            binding.btnInstallUpdate.text = "Update Now"
        } else {
            binding.tvUpdateBadge.text = "LATEST"
            binding.tvUpdateBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            binding.tvUpdateTitle.text = "JARVIS is up to date"
            binding.tvUpdateDetails.text = "Latest release: ${info.tagName} ${if (sizeMb.isNotBlank()) "($sizeMb)" else ""}"
            binding.btnInstallUpdate.visibility = View.GONE
        }
    }

    private fun renderDownloadState(dl: UpdateDownloadState) {
        if (_binding == null) return
        when (dl) {
            is UpdateDownloadState.Idle -> {
                binding.progressUpdateDownload.visibility = View.GONE
                binding.btnInstallUpdate.isEnabled = true
            }
            is UpdateDownloadState.Downloading -> {
                binding.progressUpdateDownload.visibility = View.VISIBLE
                binding.progressUpdateDownload.progress = dl.percent
                binding.tvUpdateBadge.text = "${dl.percent}%"
                binding.btnInstallUpdate.visibility = View.VISIBLE
                binding.btnInstallUpdate.isEnabled = false
                binding.btnInstallUpdate.text = "Downloading ${dl.percent}%…"
            }
            is UpdateDownloadState.ReadyToInstall -> {
                binding.progressUpdateDownload.visibility = View.GONE
                binding.tvUpdateBadge.text = "READY"
                binding.btnInstallUpdate.visibility = View.VISIBLE
                binding.btnInstallUpdate.isEnabled = true
                binding.btnInstallUpdate.text = "Install APK"
            }
            is UpdateDownloadState.Failed -> {
                binding.progressUpdateDownload.visibility = View.GONE
                binding.tvUpdateBadge.text = "FAILED"
                binding.tvUpdateDetails.text = dl.message
                binding.btnInstallUpdate.isEnabled = true
                binding.btnInstallUpdate.text = "Retry Update"
            }
        }
    }

    private data class FeatureNotice(val feature: String, val title: String, val details: String)

    private fun renderFeatureUpdates() {
        val features = listOf(
            FeatureNotice("Auto-Reply", "Real Natural AI Replies", "Reads full notification threads and prepares natural human replies in the sender's language instead of hardcoded templates."),
            FeatureNotice("Voice Engine", "Sherpa-ONNX Offline Audio Stack", "Vosk replaced with bundled Sherpa-ONNX: Keyword Spotting, Silero VAD, GTCRN noise suppression, and Speaker Verification/Identification."),
            FeatureNotice("Launcher", "HUD Themes & App Drawer", "Crimson Cyber HUD and Royal Gold Tech HUD themes with animated arc-reactor core, customizable radial slots, and Pinned & Recent apps."),
            FeatureNotice("Updater", "Direct GitHub Releases Update", "Automatic update notification on startup and one-tap APK download & install directly inside this screen."),
            FeatureNotice("Home", "Real weather, date and battery", "Status cards show live weather, date and actual battery state."),
            FeatureNotice("Yaadein", "Saved memories with backup & restore", "Backup and restore saved memories and chat history to JSON."),
            FeatureNotice("Scanner", "Opt-in screen & camera vision", "Live CameraX and opt-in screen sharing feed.")
        )
        val list = binding.updatesList
        list.removeAllViews()
        features.forEach { feature ->
            val card = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(requireContext(), R.drawable.bg_ref_card)
                setPadding(dp(18), dp(16), dp(18), dp(16))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(10)
                }
            }
            card.addView(TextView(requireContext()).apply {
                text = feature.feature.uppercase()
                textSize = 10f
                letterSpacing = 0.10f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(themeColor(R.attr.themeAccent))
            })
            card.addView(TextView(requireContext()).apply {
                text = feature.title
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(themeColor(R.attr.themeTextPrimary))
                setPadding(0, dp(7), 0, dp(5))
            })
            card.addView(TextView(requireContext()).apply {
                text = feature.details
                textSize = 13f
                setTextColor(themeColor(R.attr.themeTextMuted))
                setLineSpacing(dp(3).toFloat(), 1f)
            })
            list.addView(card)
        }
    }

    private fun themeColor(attribute: Int): Int {
        val value = TypedValue()
        requireContext().theme.resolveAttribute(attribute, value, true)
        return value.data
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ThemeManager.applyDynamicBackground(binding.root)
        observeUpdateState()
        if (AppUpdateManager.latestRelease.value == null) {
            triggerUpdateCheck()
        }
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            ThemeManager.applyDynamicBackground(binding.root)
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            binding.root.visibility = View.VISIBLE
            ThemeManager.applyDynamicBackground(binding.root)
            binding.updatesScroll.scrollTo(0, 0)
            if (AppUpdateManager.latestRelease.value == null) {
                triggerUpdateCheck()
            }
        } else if (hidden && _binding != null) {
            binding.root.visibility = View.GONE
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
