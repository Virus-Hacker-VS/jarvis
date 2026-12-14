package com.jarvis.assistant.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.jarvis.assistant.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class AppReleaseInfo(
    val tagName: String,
    val title: String,
    val notes: String,
    val remoteVersionCode: Int,
    val remoteCommitSha: String,
    val apkUrl: String,
    val apkSizeBytes: Long,
    val htmlUrl: String,
    val isUpdateAvailable: Boolean
)

sealed class UpdateDownloadState {
    data object Idle : UpdateDownloadState()
    data class Downloading(val percent: Int, val downloadedBytes: Long, val totalBytes: Long) : UpdateDownloadState()
    data class ReadyToInstall(val apkFile: File) : UpdateDownloadState()
    data class Failed(val message: String) : UpdateDownloadState()
}

/**
 * Checks GitHub Releases for newer JARVIS builds, downloads the APK with live progress,
 * and triggers Android's package installer via FileProvider.
 */
object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/Virus-Hacker-VS/jarvis/releases/latest"
    private const val PREF_UPDATE = "jarvis_updates"
    private const val KEY_SKIPPED_SHA = "skipped_commit_sha"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _latestRelease = MutableStateFlow<AppReleaseInfo?>(null)
    val latestRelease: StateFlow<AppReleaseInfo?> = _latestRelease.asStateFlow()

    private val _downloadState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val downloadState: StateFlow<UpdateDownloadState> = _downloadState.asStateFlow()

    suspend fun checkForUpdate(context: Context): Result<AppReleaseInfo> = withContext(Dispatchers.IO) {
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

                var apkUrl = ""
                var apkSize = 0L
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = asset.optString("browser_download_url", "")
                            apkSize = asset.optLong("size", 0L)
                            break
                        }
                    }
                }
                if (apkUrl.isBlank()) {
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

                val info = AppReleaseInfo(
                    tagName = tagName,
                    title = title,
                    notes = body,
                    remoteVersionCode = remoteVersionCode,
                    remoteCommitSha = remoteSha,
                    apkUrl = apkUrl,
                    apkSizeBytes = apkSize,
                    htmlUrl = htmlUrl,
                    isUpdateAvailable = isNewer
                )
                _latestRelease.value = info
                info
            }
        }.onFailure { err ->
            Log.w(TAG, "Update check failed: ${err.message}")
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

    suspend fun downloadAndPrepareApk(context: Context, info: AppReleaseInfo): Result<File> = withContext(Dispatchers.IO) {
        _downloadState.value = UpdateDownloadState.Downloading(0, 0L, info.apkSizeBytes)
        runCatching {
            val updatesDir = File(
                context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.cacheDir,
                "updates"
            ).apply { mkdirs() }
            val tempFile = File(updatesDir, "jarvis-update.apk.part")
            val finalFile = File(updatesDir, "jarvis-update.apk")

            val request = Request.Builder()
                .url(info.apkUrl)
                .header("User-Agent", "JARVIS-Android/${BuildConfig.VERSION_NAME}")
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("Download failed with HTTP ${response.code}")
                }
                val body = response.body ?: throw IllegalStateException("Empty APK response")
                val total = body.contentLength().takeIf { it > 0L } ?: info.apkSizeBytes
                var downloaded = 0L
                var lastPct = -1

                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                            if (pct != lastPct) {
                                lastPct = pct
                                _downloadState.value = UpdateDownloadState.Downloading(pct, downloaded, total)
                            }
                        }
                    }
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }
            _downloadState.value = UpdateDownloadState.ReadyToInstall(finalFile)
            finalFile
        }.onFailure { err ->
            Log.e(TAG, "APK download failed: ${err.message}", err)
            _downloadState.value = UpdateDownloadState.Failed(err.message ?: "Download failed")
        }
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

    private fun parseVersionCode(body: String, tagName: String): Int {
        Regex("""VersionCode\s*:\s*(\d+)""", RegexOption.IGNORE_CASE).find(body)?.let {
            return it.groupValues[1].toIntOrNull() ?: 0
        }
        Regex("""b(\d+)""").find(tagName)?.let {
            return it.groupValues[1].toIntOrNull() ?: 0
        }
        return 0
    }

    private fun parseCommitSha(body: String): String {
        Regex("""(?:Commit|from)\s*:?\s*`?([0-9a-fA-F]{7,40})`?""", RegexOption.IGNORE_CASE)
            .find(body)?.let { return it.groupValues[1].take(7).lowercase() }
        return ""
    }
}
