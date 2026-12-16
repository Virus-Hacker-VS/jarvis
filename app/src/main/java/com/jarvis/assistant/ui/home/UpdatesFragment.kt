package com.jarvis.assistant.ui.home

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.FragmentUpdatesBinding
import com.jarvis.assistant.util.AppReleaseInfo
import com.jarvis.assistant.util.AppUpdateManager
import com.jarvis.assistant.util.CrashLogger
import com.jarvis.assistant.util.ThemeManager
import com.jarvis.assistant.util.UpdateDownloadState
import kotlinx.coroutines.launch

/**
 * Checks signing certificate compatibility before opening Android's PackageInstaller.
 * If the installed JARVIS build used a different keystore, copies the update APK to
 * public Downloads/JARVIS/ first and guides the user through backup + clean reinstall so
 * future updates install seamlessly in-place.
 */
internal fun installUpdateApkOrResolveConflict(
    context: Context,
    apkFile: java.io.File,
    onOpenMemoryBackup: () -> Unit
) {
    if (AppUpdateManager.hasSigningConflict(context, apkFile)) {
        val savedLocation = AppUpdateManager.exportApkToPublicDownloads(context, apkFile)
        val savedNote = if (savedLocation != null) {
            "\n\nAPK safe jagah save kar di gayi hai: $savedLocation\nUninstall ke baad Files app -> Downloads -> JARVIS se direct install karein."
        } else {
            "\n\nUninstall se pehle Yaadein backup zaroor bana lein, phir naya APK install karein."
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("Package Signature Alag Hai")
            .setMessage(
                "Installed JARVIS app aur naye update ka signing key alag hai — direct install karne par Android 'package conflicts with an existing package' error dega.\n\n" +
                    "Ab permanent fixed keystore lag gaya hai: sirf ek baar clean reinstall ke baad aage ke saare updates bina conflict ke direct install honge." +
                    savedNote
            )
            .setPositiveButton("Clean Reinstall (Uninstall)") { _, _ ->
                AppUpdateManager.launchUninstallCurrentPackage(context)
            }
            .setNeutralButton("Backup Yaadein First") { _, _ ->
                onOpenMemoryBackup()
            }
            .setNegativeButton("Cancel", null)
            .show()
        return
    }

    val started = AppUpdateManager.launchApkInstaller(context, apkFile)
    if (!started) {
        Toast.makeText(
            context,
            "Allow 'Install unknown apps' for JARVIS, then tap Install again.",
            Toast.LENGTH_LONG
        ).show()
    }
}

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
        setupCrashLogsCard()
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
                AppUpdateManager.startOrResumeUpdate(requireContext(), info)
            }
        }
    }

    private fun setupCrashLogsCard() {
        refreshCrashCard()
        binding.btnViewCrashLogs.setOnClickListener {
            val text = CrashLogger.getLatestCrashText(requireContext())
            if (text.isNullOrBlank()) {
                Toast.makeText(
                    requireContext(),
                    "No crash log found yet. Logs save to ${CrashLogger.getLogDirectoryDisplay(requireContext())}",
                    Toast.LENGTH_LONG
                ).show()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("Latest Crash / Runtime Log")
                .setMessage(text.take(4000))
                .setPositiveButton("Copy Log") { _, _ ->
                    val cb = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cb?.setPrimaryClip(ClipData.newPlainText("JARVIS Crash Log", text))
                    Toast.makeText(requireContext(), "Full log copied to clipboard", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        }
        binding.btnClearCrashLogs.setOnClickListener {
            CrashLogger.clearLogs(requireContext())
            refreshCrashCard()
            Toast.makeText(requireContext(), "Crash logs cleared", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshCrashCard() {
        if (_binding == null) return
        val latest = CrashLogger.getLatestCrashText(requireContext())
        if (latest.isNullOrBlank()) {
            binding.tvCrashSummary.text = "No crashes recorded. Logs save to ${CrashLogger.getLogDirectoryDisplay(requireContext())}"
        } else {
            val headline = latest.lines().firstOrNull {
                it.startsWith("Exception:") || it.startsWith("Exit Reason:") || it.startsWith("===")
            } ?: latest.lines().firstOrNull().orEmpty()
            binding.tvCrashSummary.text = "Recorded log: $headline"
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

    private fun launchInstaller(apkFile: java.io.File) {
        installUpdateApkOrResolveConflict(requireContext(), apkFile) {
            (activity as? MainActivity)?.selectPage(MainActivity.TAB_MEMORY)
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
                launch {
                    AppUpdateManager.preferredPayload.collect {
                        renderUpdateRelease(AppUpdateManager.latestRelease.value)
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
        val payload = AppUpdateManager.preferredPayload.value
        val dlSizeMb = payload?.let { AppUpdateManager.formatMb(it.sizeBytes) }.orEmpty()
            .ifBlank { AppUpdateManager.formatMb(info.apkSizeBytes) }

        if (info.isUpdateAvailable) {
            binding.tvUpdateBadge.text = if (payload?.isPatch == true) "PATCH" else "AVAILABLE"
            binding.tvUpdateBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge_green)
            binding.tvUpdateTitle.text = "Update Available: ${info.title}"
            val shaPart = info.remoteCommitSha.takeIf { it.isNotBlank() }?.let { "Commit $it" }.orEmpty()
            val modeLabel = if (payload?.isPatch == true && dlSizeMb.isNotBlank()) {
                "Smart Delta ($dlSizeMb)"
            } else {
                dlSizeMb
            }
            binding.tvUpdateDetails.text = listOf(shaPart, modeLabel, info.notes.lines().firstOrNull().orEmpty())
                .filter { it.isNotBlank() }
                .joinToString(" • ")

            val dl = AppUpdateManager.downloadState.value
            if (dl is UpdateDownloadState.Idle || dl is UpdateDownloadState.Failed) {
                binding.btnInstallUpdate.visibility = View.VISIBLE
                binding.btnInstallUpdate.isEnabled = true
                binding.btnInstallUpdate.text = if (payload?.isPatch == true) {
                    "Update ($dlSizeMb)"
                } else {
                    "Update Now"
                }
            }
        } else {
            binding.tvUpdateBadge.text = "LATEST"
            binding.tvUpdateBadge.setBackgroundResource(R.drawable.bg_jarvis_status_badge)
            binding.tvUpdateTitle.text = "JARVIS is up to date"
            binding.tvUpdateDetails.text = "Latest release: ${info.tagName} ${if (dlSizeMb.isNotBlank()) "($dlSizeMb)" else ""}"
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
                binding.progressUpdateDownload.isIndeterminate = false
                binding.progressUpdateDownload.progress = dl.percent
                binding.tvUpdateBadge.text = "${dl.percent}%"
                binding.btnInstallUpdate.visibility = View.VISIBLE
                binding.btnInstallUpdate.isEnabled = false
                val tag = if (dl.isDeltaPatch) "Downloading Patch" else "Downloading"
                binding.btnInstallUpdate.text = "$tag ${dl.percent}%…"
            }
            is UpdateDownloadState.ApplyingPatch -> {
                binding.progressUpdateDownload.visibility = View.VISIBLE
                binding.progressUpdateDownload.isIndeterminate = true
                binding.tvUpdateBadge.text = "PATCHING"
                binding.btnInstallUpdate.visibility = View.VISIBLE
                binding.btnInstallUpdate.isEnabled = false
                binding.btnInstallUpdate.text = "Preparing APK…"
            }
            is UpdateDownloadState.ReadyToInstall -> {
                binding.progressUpdateDownload.visibility = View.GONE
                binding.tvUpdateBadge.text = "READY"
                binding.btnInstallUpdate.visibility = View.VISIBLE
                binding.btnInstallUpdate.isEnabled = true
                binding.btnInstallUpdate.text = "Install Update"
            }
            is UpdateDownloadState.Failed -> {
                binding.progressUpdateDownload.visibility = View.GONE
                binding.tvUpdateBadge.text = "FAILED"
                binding.tvUpdateDetails.text = dl.message
                binding.btnInstallUpdate.visibility = View.VISIBLE
                binding.btnInstallUpdate.isEnabled = true
                binding.btnInstallUpdate.text = "Retry Update"
            }
        }
    }

    private data class FeatureNotice(val feature: String, val title: String, val details: String)

    private fun renderFeatureUpdates() {
        val features = listOf(
            FeatureNotice("Reliable Listening Fix v2.2.5", "Soft-Voice Silero Detection • Safe Mic Handoff • Vector Fallback", "Fixed calm/soft voice misses after GTCRN+NS (lowered Silero amplitude gate from 0.018f to 0.004f), capped noise-floor ballooning, added speaker-embedding raw fallback + short-turn tail silence, and synchronized wake-to-chat mic release."),
            FeatureNotice("Permanent VAD + Instant Listening v2.2.4", "One-Time Silero Load • Restored 3-Layer Stability", "Restored exact 3-layer voice verification thresholds and timings while keeping the verification Silero VAD model loaded permanently once at startup (no per-turn model reload lag) plus immediate LISTENING UI feedback."),
            FeatureNotice("3-Layer Voice Guard v2.2.2", "Manual Gemini VAD • AEC/NS • Strict Speaker Gate", "Added Gemini Live Manual VAD (activityStart/activityEnd), buffered 320ms speaker verification before opening any Gemini stream, and Layer 3 interruption gate so unknown voices never interrupt playback or reach Gemini."),
            FeatureNotice("Package Signing Fix v2.2.1", "Fixed Keystore • Pre-Install Conflict Guard", "Bundled permanent app/debug.keystore across local & CI builds so every update shares one signing certificate. Detects older key mismatches before install, saves the APK safely to Downloads/JARVIS, and guides clean one-time reinstall."),
            FeatureNotice("Core Stack v2.2", "Oboe Native Audio • WorkManager • Silero VAD • LibXposed", "Upgraded sound effects to C++ Oboe low-latency AAudio/OpenSLES, added Doze-safe WorkManager maintenance & scheduled reminders, live Silero VAD speech gating, LibXposed API 102 FLAG_SECURE hook module, plus structured ML Kit OCR extraction & UIAutomator 2.4 scrolling."),
            FeatureNotice("Core Stack Upgrade", "Launcher Removed • Next-Gen AI & Accessibility Engine", "Removed the home launcher completely to focus 100% on pure JARVIS intelligence: Google GenAI SDK, JetBrains Koog, LangChain4j, LangGraph4j, MediaPipe GenAI, LiteRT, ML Kit OCR, OpenCV 5.1, UIAutomator 2.4, LibSU RootService, HiddenApiBypass, Ktor, Room 2.8.5 & ObjectBox Vector DB."),
            FeatureNotice("Updater & Logs", "Background Delta Updates + Crash Logger", "Smart BSDIFF40 delta patches, persistent DownloadManager resume across app closes, and automatic crash/native-exit log capture."),
            FeatureNotice("Auto-Reply", "Real Natural AI Replies", "Reads full notification threads and prepares natural human replies in the sender's language instead of hardcoded templates."),
            FeatureNotice("Voice Engine", "Sherpa-ONNX Offline Audio Stack", "Vosk replaced with bundled Sherpa-ONNX: Keyword Spotting, Silero VAD, GTCRN noise suppression, and Speaker Verification/Identification."),
            FeatureNotice("Home", "Real weather, date and battery", "Status cards show live weather, date and actual battery state."),
            FeatureNotice("Yaadein", "Saved memories with Vector DB + Room", "Hybrid Room SQL + ObjectBox HNSW Vector semantic recall with JSON backup and restore.")
        )
        val list = binding.updatesList
        list.removeAllViews()
        features.forEach { feature ->
            val card = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(requireContext(), R.drawable.bg_ref_card)
                setPadding(dp(18), dp(16), dp(18), dp(16))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            card.addView(TextView(requireContext()).apply {
                text = feature.feature.uppercase()
                textSize = 10f
                letterSpacing = 0.1f
                setTextColor(themeColor(R.attr.themeAccent))
                setTypeface(null, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(requireContext()).apply {
                text = feature.title
                textSize = 15.5f
                setTextColor(themeColor(R.attr.themeTextPrimary))
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, dp(5), 0, dp(4))
            })
            card.addView(TextView(requireContext()).apply {
                text = feature.details
                textSize = 12.5f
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
        AppUpdateManager.syncPendingDownload(requireContext())
    }

    override fun onResume() {
        super.onResume()
        if (_binding != null) {
            ThemeManager.applyDynamicBackground(binding.root)
            AppUpdateManager.syncPendingDownload(requireContext())
            refreshCrashCard()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) {
            binding.root.visibility = View.VISIBLE
            ThemeManager.applyDynamicBackground(binding.root)
            binding.updatesScroll.scrollTo(0, 0)
            AppUpdateManager.syncPendingDownload(requireContext())
            refreshCrashCard()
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
