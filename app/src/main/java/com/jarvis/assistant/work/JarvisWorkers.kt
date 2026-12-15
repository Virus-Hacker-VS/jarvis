package com.jarvis.assistant.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.R
import com.jarvis.assistant.data.memory.ObjectBoxManager
import com.jarvis.assistant.privilege.PrivilegeManager
import com.jarvis.assistant.util.AppUpdateManager
import com.jarvis.assistant.util.CrashLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Periodic OS-managed WorkManager job that survives Doze & app restarts:
 * - Indexes any unindexed Room memories into ObjectBox Vector DB
 * - Prunes stale crash logs older than 14 days
 * - Performs quiet release update check via GitHub API
 */
class JarvisMaintenanceWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val app = applicationContext as? JarvisApp
            if (app != null && ObjectBoxManager.isAvailable()) {
                app.memoryRepository.getAllMemories().forEach { mem ->
                    ObjectBoxManager.upsertMemoryVector(
                        roomMemoryId = mem.id,
                        category = mem.category,
                        key = mem.key,
                        content = mem.rawText,
                        timestamp = mem.timestamp
                    )
                }
            }
            pruneOldCrashLogs(applicationContext)
            AppUpdateManager.checkForUpdate(applicationContext)
            Log.i(TAG, "JarvisMaintenanceWorker completed cleanly")
            Result.success()
        } catch (t: Throwable) {
            Log.w(TAG, "JarvisMaintenanceWorker error: ${t.message}")
            Result.retry()
        }
    }

    private fun pruneOldCrashLogs(context: Context) {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(14)
        val internalDir = File(context.filesDir, "crash_logs")
        if (internalDir.exists()) {
            internalDir.listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() < cutoff) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    companion object {
        private const val TAG = "JarvisMaintenanceWork"
    }
}

/**
 * Persistent delayed reminder / background command worker backed by WorkManager.
 */
class ScheduledTaskWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val title = inputData.getString(KEY_TITLE)?.takeIf { it.isNotBlank() } ?: "JARVIS Reminder"
        val message = inputData.getString(KEY_MESSAGE)?.takeIf { it.isNotBlank() } ?: return@withContext Result.failure()
        val shellCmd = inputData.getString(KEY_SHELL_COMMAND).orEmpty().trim()

        if (shellCmd.isNotBlank()) {
            PrivilegeManager.init(applicationContext)
            PrivilegeManager.runShell(shellCmd, timeoutMs = 15_000)
        }
        postNotification(title, message)
        CrashLogger.breadcrumb("WorkManager", "Executed scheduled task: $title")
        Result.success()
    }

    private fun postNotification(title: String, body: String) {
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "JARVIS Scheduled Tasks",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(ch)
        }
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sparkle)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() and 0x7FFF).toInt(), notif)
    }

    companion object {
        const val KEY_TITLE = "task_title"
        const val KEY_MESSAGE = "task_message"
        const val KEY_SHELL_COMMAND = "task_shell_command"
        private const val CHANNEL_ID = "jarvis_scheduled_tasks"
    }
}

object WorkScheduler {
    private const val MAINTENANCE_WORK_NAME = "jarvis_periodic_maintenance"

    fun scheduleMaintenance(context: Context) {
        runCatching {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<JarvisMaintenanceWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    MAINTENANCE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
        }
    }

    fun scheduleDelayedTask(
        context: Context,
        title: String,
        message: String,
        delayMinutes: Long,
        shellCommand: String = ""
    ): String {
        val data = Data.Builder()
            .putString(ScheduledTaskWorker.KEY_TITLE, title)
            .putString(ScheduledTaskWorker.KEY_MESSAGE, message)
            .putString(ScheduledTaskWorker.KEY_SHELL_COMMAND, shellCommand)
            .build()
        val req = OneTimeWorkRequestBuilder<ScheduledTaskWorker>()
            .setInitialDelay(delayMinutes.coerceAtLeast(1L), TimeUnit.MINUTES)
            .setInputData(data)
            .build()
        val uniqueName = "jarvis_task_${System.currentTimeMillis()}"
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, req)
        return uniqueName
    }
}
