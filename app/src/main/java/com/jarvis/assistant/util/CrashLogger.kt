package com.jarvis.assistant.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Environment
import android.util.Log
import com.jarvis.assistant.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Captures uncaught JVM exceptions, Android ApplicationExitInfo (native SIGABRT/SIGSEGV,
 * ANR, LMK), and key runtime breadcrumbs to persistent log files so exact crash reasons are
 * always visible on next app open and in device Downloads/JARVIS/crash_logs.
 */
object CrashLogger {
    private const val TAG = "CrashLogger"
    private const val PREFS_NAME = "jarvis_crash_logger"
    private const val KEY_PENDING_PATH = "pending_crash_path"
    private const val KEY_PENDING_SUMMARY = "pending_crash_summary"
    private const val KEY_LAST_EXIT_TS = "last_recorded_exit_ts"
    private const val MAX_BREADCRUMBS = 40
    private const val MAX_LOG_FILES = 20

    @Volatile
    private var installed = false
    private var appContext: Context? = null
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    private val breadcrumbs = ArrayDeque<String>(MAX_BREADCRUMBS)
    private val lock = Any()

    fun install(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (installed) return
        installed = true

        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                writeCrashReport(ctx, thread.name, throwable)
            } catch (_: Throwable) {
            }
            val prev = previousHandler
            if (prev != null) {
                prev.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
        breadcrumb("App", "Jarvis v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) [${BuildConfig.GIT_SHA}] started")
    }

    fun breadcrumb(tag: String, message: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        synchronized(lock) {
            if (breadcrumbs.size >= MAX_BREADCRUMBS) {
                breadcrumbs.removeFirst()
            }
            breadcrumbs.addLast("$ts [$tag] $message")
        }
    }

    fun recordNonFatal(tag: String, message: String, throwable: Throwable? = null) {
        val ctx = appContext
        breadcrumb("ERR/$tag", "$message ${throwable?.message ?: ""}".trim())
        Log.e(tag, message, throwable)
        if (ctx == null) return
        try {
            val dir = File(ctx.filesDir, "crash_logs").apply { mkdirs() }
            val logFile = File(dir, "runtime-errors.log")
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val entry = buildString {
                appendLine("=== $ts [$tag] ===")
                appendLine(message)
                if (throwable != null) {
                    appendLine(throwable.stackTraceToString())
                }
                appendLine()
            }
            logFile.appendText(entry)
            if (logFile.length() > 256 * 1024) {
                val tail = logFile.readText().takeLast(64 * 1024)
                logFile.writeText(tail)
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Inspects Android 11+ ApplicationExitInfo so even native C++ crashes (SIGABRT/SIGSEGV),
     * ANRs, and low-memory kills are captured into persistent crash logs.
     */
    fun inspectPreviousProcessExit(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val ctx = context.applicationContext
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastSeenTs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val exits = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 5)
            val abnormal = exits.firstOrNull { info ->
                info.timestamp > lastSeenTs && info.reason in setOf(
                    ApplicationExitInfo.REASON_CRASH_NATIVE,
                    ApplicationExitInfo.REASON_CRASH,
                    ApplicationExitInfo.REASON_ANR,
                    ApplicationExitInfo.REASON_LOW_MEMORY,
                    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
                )
            } ?: return

            prefs.edit().putLong(KEY_LAST_EXIT_TS, abnormal.timestamp).apply()

            // If we already captured a Java UncaughtException within 5s of that exit, keep it.
            val existingPending = prefs.getString(KEY_PENDING_PATH, null)
            if (!existingPending.isNullOrBlank() && File(existingPending).exists()) return

            val reasonLabel = when (abnormal.reason) {
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH (SIGABRT/SIGSEGV)"
                ApplicationExitInfo.REASON_CRASH -> "JVM_CRASH"
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY_KILL"
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
                else -> "ABNORMAL_EXIT(${abnormal.reason})"
            }
            val traceText = try {
                val rawBytes = abnormal.traceInputStream?.use { it.readBytes() } ?: ByteArray(0)
                extractPrintableTraceLines(rawBytes)
            } catch (_: Throwable) {
                ""
            }
            val report = buildString {
                appendLine("=== JARVIS PREVIOUS PROCESS EXIT REPORT ===")
                appendLine("Time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(abnormal.timestamp))}")
                appendLine("App: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) commit=${BuildConfig.GIT_SHA}")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
                appendLine("Exit Reason: $reasonLabel (status=${abnormal.status}, importance=${abnormal.importance})")
                appendLine("Description: ${abnormal.description ?: "none"}")
                appendLine("Process: ${abnormal.processName} (PSS=${abnormal.pss} KB, RSS=${abnormal.rss} KB)")
                if (traceText.isNotBlank()) {
                    appendLine()
                    appendLine("--- Native / ANR Trace ---")
                    appendLine(traceText)
                }
            }
            val savedFile = persistReportFiles(ctx, report, prefix = "exit")
            val summary = "$reasonLabel: ${abnormal.description ?: "Process terminated unexpectedly"}"
            prefs.edit()
                .putString(KEY_PENDING_PATH, savedFile?.absolutePath ?: "")
                .putString(KEY_PENDING_SUMMARY, summary)
                .apply()
        } catch (_: Throwable) {
        }
    }

    private fun extractPrintableTraceLines(raw: ByteArray): String {
        if (raw.isEmpty()) return ""
        val out = StringBuilder()
        val cur = StringBuilder()
        for (b in raw) {
            val ch = b.toInt() and 0xFF
            if (ch in 0x20..0x7E) {
                cur.append(ch.toChar())
            } else {
                if (cur.length >= 6) {
                    val line = cur.toString().trim()
                    if (line.isNotEmpty() &&
                        !line.startsWith("/apex/") &&
                        !line.startsWith("[anon_shmem") &&
                        (line.contains("Exception") || line.contains("SIG") ||
                            line.contains("Error") || line.contains("sherpa") ||
                            line.contains("onnx") || line.contains("jarvis") ||
                            line.contains("Status Message") || line.contains("Reshape") ||
                            line.contains("at ") || line.contains("::"))
                    ) {
                        out.appendLine(line)
                    }
                }
                cur.setLength(0)
            }
            if (out.length >= 10_000) break
        }
        if (cur.length >= 6 && out.length < 10_000) {
            out.appendLine(cur.toString().trim())
        }
        if (out.isEmpty()) {
            // Fallback: keep general printable ASCII chunks if no filter keyword matched
            val fallback = StringBuilder()
            cur.setLength(0)
            for (b in raw) {
                val ch = b.toInt() and 0xFF
                if (ch in 0x20..0x7E) cur.append(ch.toChar())
                else {
                    if (cur.length >= 8) fallback.appendLine(cur.toString().trim())
                    cur.setLength(0)
                }
                if (fallback.length >= 8_000) break
            }
            return fallback.toString().trim()
        }
        return out.toString().trim()
    }

    fun consumePendingCrashReport(context: Context): Pair<String, String>? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val summary = prefs.getString(KEY_PENDING_SUMMARY, null)?.takeIf { it.isNotBlank() } ?: return null
        val path = prefs.getString(KEY_PENDING_PATH, null)
        prefs.edit().remove(KEY_PENDING_SUMMARY).remove(KEY_PENDING_PATH).apply()
        val fullText = if (!path.isNullOrBlank() && File(path).exists()) {
            runCatching { File(path).readText() }.getOrDefault(summary)
        } else {
            summary
        }
        return summary to fullText
    }

    fun getLatestCrashText(context: Context): String? {
        val latest = File(File(context.filesDir, "crash_logs"), "crash-latest.txt")
        if (latest.exists() && latest.length() > 0) {
            return runCatching { latest.readText() }.getOrNull()
        }
        val runtime = File(File(context.filesDir, "crash_logs"), "runtime-errors.log")
        if (runtime.exists() && runtime.length() > 0) {
            return runCatching { runtime.readText().takeLast(12_000) }.getOrNull()
        }
        return null
    }

    fun getLogDirectoryDisplay(context: Context): String {
        val publicDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "JARVIS/crash_logs"
        )
        return if (publicDir.exists()) publicDir.absolutePath
        else File(context.getExternalFilesDir("crash_logs"), "").absolutePath
    }

    fun clearLogs(context: Context) {
        runCatching {
            File(context.filesDir, "crash_logs").deleteRecursively()
            context.getExternalFilesDir("crash_logs")?.deleteRecursively()
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }

    private fun writeCrashReport(context: Context, threadName: String, throwable: Throwable) {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val trail = synchronized(lock) { breadcrumbs.toList() }
        val report = buildString {
            appendLine("=== JARVIS CRASH REPORT ===")
            appendLine("Time: $ts")
            appendLine("App: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) commit=${BuildConfig.GIT_SHA}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            appendLine("Thread: $threadName")
            appendLine("Exception: ${throwable.javaClass.name}: ${throwable.message}")
            appendLine()
            appendLine("--- Stack Trace ---")
            appendLine(throwable.stackTraceToString())
            if (trail.isNotEmpty()) {
                appendLine()
                appendLine("--- Breadcrumbs ---")
                trail.forEach { appendLine(it) }
            }
        }
        val savedFile = persistReportFiles(context, report, prefix = "crash")
        val summary = "${throwable.javaClass.simpleName}: ${throwable.message ?: "No details"}"
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_PATH, savedFile?.absolutePath ?: "")
            .putString(KEY_PENDING_SUMMARY, summary)
            .putLong(KEY_LAST_EXIT_TS, System.currentTimeMillis())
            .commit()
    }

    private fun persistReportFiles(context: Context, report: String, prefix: String): File? {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val fileName = "$prefix-$stamp.txt"
        var primaryFile: File? = null

        runCatching {
            val dir = File(context.filesDir, "crash_logs").apply { mkdirs() }
            File(dir, "crash-latest.txt").writeText(report)
            primaryFile = File(dir, fileName).apply { writeText(report) }
            pruneOldLogs(dir)
        }

        runCatching {
            context.getExternalFilesDir("crash_logs")?.let { extDir ->
                extDir.mkdirs()
                File(extDir, "crash-latest.txt").writeText(report)
                File(extDir, fileName).writeText(report)
                pruneOldLogs(extDir)
            }
        }

        runCatching {
            val publicDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "JARVIS/crash_logs"
            )
            if (publicDir.exists() || publicDir.mkdirs()) {
                File(publicDir, "crash-latest.txt").writeText(report)
                File(publicDir, fileName).writeText(report)
                pruneOldLogs(publicDir)
            }
        }
        return primaryFile
    }

    private fun pruneOldLogs(dir: File) {
        val files = dir.listFiles { f ->
            f.isFile && f.name != "crash-latest.txt" && f.name != "runtime-errors.log"
        }?.sortedByDescending { it.lastModified() } ?: return
        files.drop(MAX_LOG_FILES).forEach { runCatching { it.delete() } }
    }
}
