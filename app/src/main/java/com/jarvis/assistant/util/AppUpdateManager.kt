package com.jarvis.assistant.util

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.jarvis.assistant.BuildConfig
import com.jarvis.assistant.security.AppIdentityVerifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class DeltaPatchInfo(
    val baseSha256: String,
    val targetSha256: String,
    val assetName: String,
    val url: String,
    val sizeBytes: Long
)

data class UpdatePayload(
    val isPatch: Boolean,
    val url: String,
    val sizeBytes: Long,
    val fileName: String,
    val expectedTargetSha256: String,
    val fullApkSizeBytes: Long
)

data class AppReleaseInfo(
    val tagName: String,
    val title: String,
    val notes: String,
    val remoteVersionCode: Int,
    val remoteCommitSha: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val arm64Url: String,
    val arm64SizeBytes: Long,
    val armeabiUrl: String,
    val armeabiSizeBytes: Long,
    val universalSha256: String,
    val arm64Sha256: String,
    val armeabiSha256: String,
    val patches: List<DeltaPatchInfo>,
    val htmlUrl: String,
    val isUpdateAvailable: Boolean
) {
    val releaseKey: String get() = "$remoteVersionCode:${remoteCommitSha.ifBlank { tagName }}"
}

sealed class UpdateDownloadState {
    data object Idle : UpdateDownloadState()
    data class Downloading(
        val percent: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val isDeltaPatch: Boolean = false
    ) : UpdateDownloadState()
    data class ApplyingPatch(val message: String = "Applying delta patch…") : UpdateDownloadState()
    data class ReadyToInstall(val apkFile: File) : UpdateDownloadState()
    data class Failed(val message: String) : UpdateDownloadState()
}

/**
 * Checks GitHub Releases for newer JARVIS builds, downloads either a tiny BSDIFF40 delta patch
 * (~2-4 MB) or an ABI-matched APK via Android's persistent [DownloadManager] (continues seamlessly
 * even when the app leaves background or is closed), caches ready APKs by version/commit, and
 * launches Android's package installer via FileProvider.
 */
object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/Virus-Hacker-VS/jarvis/releases/latest"
    private const val PREF_UPDATE = "jarvis_updates"
    private const val KEY_SKIPPED_SHA = "skipped_commit_sha"
    private const val KEY_DL_ID = "active_dl_id"
    private const val KEY_DL_KEY = "active_dl_release_key"
    private const val KEY_DL_IS_PATCH = "active_dl_is_patch"
    private const val KEY_DL_TARGET_SHA = "active_dl_target_sha"
    private const val KEY_DL_FILE_NAME = "active_dl_file_name"
    private const val KEY_DL_FINAL_NAME = "active_dl_final_name"
    private const val KEY_READY_KEY = "ready_release_key"
    private const val KEY_READY_PATH = "ready_apk_path"

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _latestRelease = MutableStateFlow<AppReleaseInfo?>(null)
    val latestRelease: StateFlow<AppReleaseInfo?> = _latestRelease.asStateFlow()

    private val _downloadState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val downloadState: StateFlow<UpdateDownloadState> = _downloadState.asStateFlow()

    private val _preferredPayload = MutableStateFlow<UpdatePayload?>(null)
    val preferredPayload: StateFlow<UpdatePayload?> = _preferredPayload.asStateFlow()

    private var monitorJob: Job? = null
    private var cachedLocalApkKey: String = ""
    private var cachedLocalApkSha256: String = ""

    suspend fun checkForUpdate(context: Context): Result<AppReleaseInfo> = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        runCatching {
            val request = Request.Builder()
                .url(LATEST_RELEASE_API)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "JARVIS-Android/${BuildConfig.VERSION_NAME}")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("GitHub API returned HTTP ${response.code}")
                }
                val raw = response.body?.string().orEmpty()
                val json = JSONObject(raw)

                val tagName = json.optString("tag_name", "").trim()
                val title = json.optString("name", tagName).trim().ifBlank { tagName }
                val body = json.optString("body", "").trim()
                val htmlUrl = json.optString("html_url", "https://github.com/Virus-Hacker-VS/jarvis/releases")

                var universalUrl = ""
                var universalSize = 0L
                var arm64Url = ""
                var arm64Size = 0L
                var armeabiUrl = ""
                var armeabiSize = 0L
                val assetMap = mutableMapOf<String, Pair<String, Long>>()

                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        val url = asset.optString("browser_download_url", "")
                        val size = asset.optLong("size", 0L)
                        assetMap[name] = url to size
                        when {
                            name.contains("arm64", ignoreCase = true) && name.endsWith(".apk", true) -> {
                                arm64Url = url
                                arm64Size = size
                            }
                            name.contains("armeabi", ignoreCase = true) && name.endsWith(".apk", true) -> {
                                armeabiUrl = url
                                armeabiSize = size
                            }
                            name.endsWith(".apk", ignoreCase = true) && universalUrl.isBlank() -> {
                                universalUrl = url
                                universalSize = size
                            }
                        }
                    }
                }

                if (universalUrl.isBlank() && arm64Url.isBlank() && armeabiUrl.isBlank()) {
                    throw IllegalStateException("No APK asset attached to release $tagName")
                }

                val remoteVersionCode = parseVersionCode(body, tagName)
                val remoteSha = parseCommitSha(body)
                val localSha = BuildConfig.GIT_SHA.trim()

                val isNewer = when {
                    remoteVersionCode > BuildConfig.VERSION_CODE -> true
                    remoteVersionCode in 1 until BuildConfig.VERSION_CODE -> false
                    remoteSha.isNotBlank() && localSha.isNotBlank() && localSha != "local" ->
                        !remoteSha.startsWith(localSha, ignoreCase = true) &&
                            !localSha.startsWith(remoteSha, ignoreCase = true)
                    else -> false
                }

                val patches = parsePatches(body, assetMap)
                val info = AppReleaseInfo(
                    tagName = tagName,
                    title = title,
                    notes = body,
                    remoteVersionCode = remoteVersionCode,
                    remoteCommitSha = remoteSha,
                    apkUrl = universalUrl.ifBlank { arm64Url.ifBlank { armeabiUrl } },
                    apkSizeBytes = if (universalSize > 0) universalSize else arm64Size.coerceAtLeast(armeabiSize),
                    arm64Url = arm64Url,
                    arm64SizeBytes = arm64Size,
                    armeabiUrl = armeabiUrl,
                    armeabiSizeBytes = armeabiSize,
                    universalSha256 = parseNamedField(body, "UniversalSha256"),
                    arm64Sha256 = parseNamedField(body, "Arm64Sha256"),
                    armeabiSha256 = parseNamedField(body, "ArmeabiSha256"),
                    patches = patches,
                    htmlUrl = htmlUrl,
                    isUpdateAvailable = isNewer
                )
                _latestRelease.value = info
                _preferredPayload.value = selectBestPayload(appCtx, info)
                syncPendingDownload(appCtx, info)
                info
            }
        }.onFailure { err ->
            Log.w(TAG, "Update check failed: ${err.message}")
        }
    }

    /**
     * Synchronizes [downloadState] with any already-completed APK cache or in-progress
     * Android [DownloadManager] task so closing or backgrounding the app never restarts progress.
     */
    fun syncPendingDownload(context: Context, info: AppReleaseInfo? = _latestRelease.value) {
        val appCtx = context.applicationContext
        val release = info ?: return
        val prefs = appCtx.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)

        // 1. Already downloaded & prepared APK for this exact release?
        val readyKey = prefs.getString(KEY_READY_KEY, null)
        val readyPath = prefs.getString(KEY_READY_PATH, null)
        if (readyKey == release.releaseKey && !readyPath.isNullOrBlank()) {
            val readyFile = File(readyPath)
            if (readyFile.exists() && readyFile.length() > 1_000_000L) {
                _downloadState.value = UpdateDownloadState.ReadyToInstall(readyFile)
                return
            }
        }

        // 2. Active/paused/completed system DownloadManager job for this release?
        val dlId = prefs.getLong(KEY_DL_ID, -1L)
        val dlKey = prefs.getString(KEY_DL_KEY, null)
        if (dlId > 0L && dlKey == release.releaseKey) {
            attachToExistingDownload(appCtx, release, dlId)
            return
        }

        if (_downloadState.value !is UpdateDownloadState.Downloading &&
            _downloadState.value !is UpdateDownloadState.ApplyingPatch
        ) {
            _downloadState.value = UpdateDownloadState.Idle
        }
    }

    fun selectBestPayload(context: Context, info: AppReleaseInfo): UpdatePayload {
        val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val abiUrl: String
        val abiSize: Long
        val abiSha: String
        val abiFileName: String

        when {
            primaryAbi == "arm64-v8a" && info.arm64Url.isNotBlank() -> {
                abiUrl = info.arm64Url
                abiSize = info.arm64SizeBytes
                abiSha = info.arm64Sha256
                abiFileName = "jarvis-v${info.remoteVersionCode}-arm64.apk"
            }
            primaryAbi == "armeabi-v7a" && info.armeabiUrl.isNotBlank() -> {
                abiUrl = info.armeabiUrl
                abiSize = info.armeabiSizeBytes
                abiSha = info.armeabiSha256
                abiFileName = "jarvis-v${info.remoteVersionCode}-armeabi.apk"
            }
            else -> {
                abiUrl = info.apkUrl
                abiSize = info.apkSizeBytes
                abiSha = info.universalSha256
                abiFileName = "jarvis-v${info.remoteVersionCode}-universal.apk"
            }
        }

        val installedSha = getInstalledApkSha256(context)
        val matchedPatch = if (installedSha.isNotBlank()) {
            info.patches.firstOrNull { it.baseSha256.equals(installedSha, ignoreCase = true) }
        } else null

        if (matchedPatch != null && matchedPatch.url.isNotBlank()) {
            return UpdatePayload(
                isPatch = true,
                url = matchedPatch.url,
                sizeBytes = matchedPatch.sizeBytes,
                fileName = "jarvis-delta-${info.remoteVersionCode}.bsdiff",
                expectedTargetSha256 = matchedPatch.targetSha256,
                fullApkSizeBytes = abiSize.coerceAtLeast(info.apkSizeBytes)
            )
        }

        return UpdatePayload(
            isPatch = false,
            url = abiUrl,
            sizeBytes = abiSize,
            fileName = abiFileName,
            expectedTargetSha256 = abiSha,
            fullApkSizeBytes = abiSize
        )
    }

    fun startOrResumeUpdate(context: Context, info: AppReleaseInfo) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)

        // Reuse cached prepared APK if already complete
        val readyKey = prefs.getString(KEY_READY_KEY, null)
        val readyPath = prefs.getString(KEY_READY_PATH, null)
        if (readyKey == info.releaseKey && !readyPath.isNullOrBlank()) {
            val readyFile = File(readyPath)
            if (readyFile.exists() && readyFile.length() > 1_000_000L) {
                _downloadState.value = UpdateDownloadState.ReadyToInstall(readyFile)
                return
            }
        }

        // Reuse running/paused system DownloadManager job so backgrounding never restarts download
        val existingDlId = prefs.getLong(KEY_DL_ID, -1L)
        val existingKey = prefs.getString(KEY_DL_KEY, null)
        if (existingDlId > 0L && existingKey == info.releaseKey) {
            if (attachToExistingDownload(appCtx, info, existingDlId)) {
                return
            }
        }

        appScope.launch {
            val payload = selectBestPayload(appCtx, info)
            _preferredPayload.value = payload

            val updatesDir = getUpdatesDir(appCtx)
            // Remove older release files, keep current ones
            updatesDir.listFiles()?.forEach { file ->
                if (!file.name.contains("${info.remoteVersionCode}")) {
                    runCatching { file.delete() }
                }
            }

            val dlFile = File(updatesDir, payload.fileName)
            if (dlFile.exists()) dlFile.delete()

            val dm = appCtx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
            if (dm == null) {
                _downloadState.value = UpdateDownloadState.Failed("DownloadManager unavailable on device")
                return@launch
            }

            val req = DownloadManager.Request(Uri.parse(payload.url))
                .setTitle(
                    if (payload.isPatch) "JARVIS Smart Update (${formatMb(payload.sizeBytes)})"
                    else "JARVIS Update ${info.title}"
                )
                .setDescription(
                    if (payload.isPatch) "Downloading delta patch…"
                    else "Downloading update package…"
                )
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
                .setDestinationInExternalFilesDir(
                    appCtx,
                    Environment.DIRECTORY_DOWNLOADS,
                    "updates/${payload.fileName}"
                )

            val newId = try {
                dm.enqueue(req)
            } catch (t: Throwable) {
                CrashLogger.recordNonFatal(TAG, "DownloadManager enqueue failed", t)
                _downloadState.value = UpdateDownloadState.Failed(t.message ?: "Download start failed")
                return@launch
            }

            val finalName = "jarvis-ready-${info.remoteVersionCode}-${info.remoteCommitSha.ifBlank { "latest" }}.apk"
            prefs.edit()
                .putLong(KEY_DL_ID, newId)
                .putString(KEY_DL_KEY, info.releaseKey)
                .putBoolean(KEY_DL_IS_PATCH, payload.isPatch)
                .putString(KEY_DL_TARGET_SHA, payload.expectedTargetSha256)
                .putString(KEY_DL_FILE_NAME, dlFile.absolutePath)
                .putString(KEY_DL_FINAL_NAME, File(updatesDir, finalName).absolutePath)
                .apply()

            _downloadState.value = UpdateDownloadState.Downloading(0, 0L, payload.sizeBytes, payload.isPatch)
            startMonitorLoop(appCtx, info, newId)
        }
    }

    private fun attachToExistingDownload(context: Context, info: AppReleaseInfo, dlId: Long): Boolean {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return false
        val prefs = context.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)
        val isPatch = prefs.getBoolean(KEY_DL_IS_PATCH, false)

        return dm.query(DownloadManager.Query().setFilterById(dlId))?.use { cursor ->
            if (!cursor.moveToFirst()) return false
            val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val downloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            when (status) {
                DownloadManager.STATUS_RUNNING,
                DownloadManager.STATUS_PENDING,
                DownloadManager.STATUS_PAUSED -> {
                    val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                    _downloadState.value = UpdateDownloadState.Downloading(pct, downloaded, total, isPatch)
                    startMonitorLoop(context, info, dlId)
                    true
                }
                DownloadManager.STATUS_SUCCESSFUL -> {
                    startMonitorLoop(context, info, dlId)
                    true
                }
                else -> {
                    prefs.edit().remove(KEY_DL_ID).remove(KEY_DL_KEY).apply()
                    false
                }
            }
        } ?: false
    }

    private fun startMonitorLoop(context: Context, info: AppReleaseInfo, dlId: Long) {
        if (monitorJob?.isActive == true) return
        monitorJob = appScope.launch {
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return@launch
            val prefs = context.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)
            val isPatch = prefs.getBoolean(KEY_DL_IS_PATCH, false)

            while (isActive) {
                var finished = false
                var status = -1
                var reason = 0
                var downloaded = 0L
                var total = 0L

                dm.query(DownloadManager.Query().setFilterById(dlId))?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        downloaded = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    } else {
                        status = DownloadManager.STATUS_FAILED
                    }
                }

                when (status) {
                    DownloadManager.STATUS_RUNNING,
                    DownloadManager.STATUS_PENDING,
                    DownloadManager.STATUS_PAUSED -> {
                        val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                        _downloadState.value = UpdateDownloadState.Downloading(pct, downloaded, total, isPatch)
                    }
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        finished = true
                        finalizeCompletedDownload(context, info, dlId)
                    }
                    else -> {
                        finished = true
                        prefs.edit().remove(KEY_DL_ID).remove(KEY_DL_KEY).apply()
                        _downloadState.value = UpdateDownloadState.Failed("Download failed (code $reason). Tap Retry.")
                    }
                }

                if (finished) break
                delay(450L)
            }
        }
    }

    private fun finalizeCompletedDownload(context: Context, info: AppReleaseInfo, dlId: Long) {
        val prefs = context.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)
        val isPatch = prefs.getBoolean(KEY_DL_IS_PATCH, false)
        val targetSha = prefs.getString(KEY_DL_TARGET_SHA, "").orEmpty()
        val downloadedPath = prefs.getString(KEY_DL_FILE_NAME, "").orEmpty()
        val readyPath = prefs.getString(KEY_DL_FINAL_NAME, "").orEmpty()

        val downloadedFile = File(downloadedPath)
        val readyFile = File(readyPath)

        try {
            if (!downloadedFile.exists() || downloadedFile.length() == 0L) {
                throw IllegalStateException("Downloaded update file is missing")
            }

            if (isPatch) {
                _downloadState.value = UpdateDownloadState.ApplyingPatch("Applying delta patch cleanly…")
                val baseApk = File(context.applicationInfo.sourceDir)
                BsdiffPatcher.applyPatch(baseApk, downloadedFile, readyFile)
                downloadedFile.delete()
            } else {
                if (readyFile.exists()) readyFile.delete()
                if (!downloadedFile.renameTo(readyFile)) {
                    downloadedFile.copyTo(readyFile, overwrite = true)
                    downloadedFile.delete()
                }
            }

            if (targetSha.isNotBlank()) {
                val actualSha = BsdiffPatcher.sha256Hex(readyFile)
                if (!actualSha.equals(targetSha, ignoreCase = true)) {
                    readyFile.delete()
                    throw IllegalStateException("APK verification mismatch; retrying clean download is required")
                }
            }

            prefs.edit()
                .remove(KEY_DL_ID)
                .remove(KEY_DL_KEY)
                .putString(KEY_READY_KEY, info.releaseKey)
                .putString(KEY_READY_PATH, readyFile.absolutePath)
                .apply()

            _downloadState.value = UpdateDownloadState.ReadyToInstall(readyFile)
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal(TAG, "Failed preparing update APK (isPatch=$isPatch)", t)
            prefs.edit().remove(KEY_DL_ID).remove(KEY_DL_KEY).remove(KEY_READY_KEY).remove(KEY_READY_PATH).apply()
            runCatching { (context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)?.remove(dlId) }
            _downloadState.value = UpdateDownloadState.Failed(t.message ?: "Update preparation failed")
        }
    }

    fun isReleaseSkipped(context: Context, info: AppReleaseInfo): Boolean {
        if (info.remoteCommitSha.isBlank()) return false
        val skipped = context.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)
            .getString(KEY_SKIPPED_SHA, "")
            .orEmpty()
        return skipped.equals(info.remoteCommitSha, ignoreCase = true)
    }

    fun markReleaseSkipped(context: Context, info: AppReleaseInfo) {
        if (info.remoteCommitSha.isBlank()) return
        context.getSharedPreferences(PREF_UPDATE, Context.MODE_PRIVATE)
            .edit().putString(KEY_SKIPPED_SHA, info.remoteCommitSha).apply()
    }

    fun launchApkInstaller(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            return false
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return true
    }

    /**
     * Checks whether [apkFile] is signed with a different certificate than the
     * currently installed JARVIS app, which would cause Android PackageInstaller
     * to fail with "App not installed as package conflicts with an existing package".
     */
    fun hasSigningConflict(context: Context, apkFile: File): Boolean {
        if (!apkFile.exists()) return false
        val installed = AppIdentityVerifier.currentSignerSha256(context)
        val incoming = extractApkSignerSha256(context, apkFile)
        return haveDisjointSigners(installed, incoming)
    }

    fun haveDisjointSigners(installedSigners: List<String>, incomingSigners: List<String>): Boolean {
        val normalize: (String) -> String = { it.trim().lowercase(Locale.ROOT).replace(":", "") }
        val installedNorm = installedSigners.map(normalize).filter { it.isNotBlank() }.toSet()
        val incomingNorm = incomingSigners.map(normalize).filter { it.isNotBlank() }.toSet()
        if (installedNorm.isEmpty() || incomingNorm.isEmpty()) return false
        return installedNorm.intersect(incomingNorm).isEmpty()
    }

    @Suppress("DEPRECATION")
    fun extractApkSignerSha256(context: Context, apkFile: File): List<String> = runCatching {
        val pm = context.packageManager
        val rawSigners = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val flags = PackageManager.GET_SIGNING_CERTIFICATES
            val info = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            val signingInfo = info?.signingInfo
            if (signingInfo?.hasMultipleSigners() == true) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo?.signingCertificateHistory?.takeIf { it.isNotEmpty() }
                    ?: signingInfo?.apkContentsSigners
            }
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)?.signatures
        } ?: return@runCatching emptyList()

        val md = MessageDigest.getInstance("SHA-256")
        rawSigners.map { sig ->
            md.digest(sig.toByteArray()).joinToString(":") { "%02X".format(it) }
        }
    }.getOrDefault(emptyList())

    /**
     * Copies the verified update APK to public Downloads/JARVIS/ so it survives
     * uninstalling a conflicting older build cleanly.
     */
    fun exportApkToPublicDownloads(context: Context, apkFile: File): String? = runCatching {
        if (!apkFile.exists()) return@runCatching null
        val fileName = if (apkFile.name.startsWith("JARVIS", ignoreCase = true)) {
            apkFile.name
        } else {
            "JARVIS-${apkFile.name}"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/JARVIS")
            }
            val destUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return@runCatching null
            resolver.openOutputStream(destUri)?.use { out ->
                apkFile.inputStream().use { input -> input.copyTo(out) }
            } ?: return@runCatching null
            "Downloads/JARVIS/$fileName"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "JARVIS"
            )
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, fileName)
            apkFile.copyTo(outFile, overwrite = true)
            outFile.absolutePath
        }
    }.getOrNull()

    fun launchUninstallCurrentPackage(context: Context) {
        val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:${context.packageName}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun formatMb(bytes: Long): String {
        if (bytes <= 0L) return ""
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }

    private fun getInstalledApkSha256(context: Context): String {
        return try {
            val apk = File(context.applicationInfo.sourceDir)
            if (!apk.exists()) return ""
            val key = "${apk.absolutePath}:${apk.length()}:${apk.lastModified()}"
            if (key == cachedLocalApkKey && cachedLocalApkSha256.isNotBlank()) {
                return cachedLocalApkSha256
            }
            val sha = BsdiffPatcher.sha256Hex(apk)
            cachedLocalApkKey = key
            cachedLocalApkSha256 = sha
            sha
        } catch (_: Throwable) {
            ""
        }
    }

    private fun getUpdatesDir(context: Context): File {
        return File(
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir,
            "updates"
        ).apply { mkdirs() }
    }

    internal fun parseVersionCode(body: String, tagName: String): Int {
        Regex("""VersionCode\s*:\s*(\d+)""", RegexOption.IGNORE_CASE).find(body)?.let {
            return it.groupValues[1].toIntOrNull() ?: 0
        }
        Regex("""b(\d+)""").find(tagName)?.let {
            return it.groupValues[1].toIntOrNull() ?: 0
        }
        return 0
    }

    internal fun parseCommitSha(body: String): String {
        Regex("""(?:Commit|from)\s*:?\s*`?([0-9a-fA-F]{7,40})`?""", RegexOption.IGNORE_CASE)
            .find(body)?.let { return it.groupValues[1].take(7).lowercase() }
        return ""
    }

    private fun parseNamedField(body: String, key: String): String {
        Regex("""$key\s*:\s*([0-9a-fA-F]{64})""", RegexOption.IGNORE_CASE)
            .find(body)?.let { return it.groupValues[1].lowercase() }
        return ""
    }

    internal fun parsePatches(
        body: String,
        assetMap: Map<String, Pair<String, Long>>
    ): List<DeltaPatchInfo> {
        val regex = Regex(
            """Patch\s*:\s*base=([0-9a-fA-F]{64})\s+target=([0-9a-fA-F]{64})\s+asset=(\S+)(?:\s+size=(\d+))?""",
            RegexOption.IGNORE_CASE
        )
        return regex.findAll(body).mapNotNull { m ->
            val baseSha = m.groupValues[1].lowercase()
            val targetSha = m.groupValues[2].lowercase()
            val assetName = m.groupValues[3]
            val asset = assetMap[assetName] ?: return@mapNotNull null
            val parsedSize = m.groupValues[4].toLongOrNull() ?: asset.second
            DeltaPatchInfo(
                baseSha256 = baseSha,
                targetSha256 = targetSha,
                assetName = assetName,
                url = asset.first,
                sizeBytes = parsedSize
            )
        }.toList()
    }
}
