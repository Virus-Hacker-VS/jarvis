package com.jarvis.assistant.privilege

import android.content.Intent
import android.os.IBinder
import android.system.Os
import android.util.Log
import androidx.annotation.Keep
import com.topjohnwu.superuser.ipc.RootService
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Persistent LibSU RootService daemon running with uid=0 for low-latency root shell
 * execution, direct privileged filesystem inspection, and UIAutomator instrumentation dumps.
 */
@Keep
class JarvisRootService : RootService() {

    private val binder = object : IPrivilegedService.Stub() {
        override fun destroy() {
            stopSelf()
        }

        override fun runCommand(command: String, timeoutMs: Int): String {
            return runCommandInternal(command, timeoutMs.coerceIn(1_000, 60_000))
        }

        override fun getIdentity(): String {
            return JSONObject()
                .put("success", true)
                .put("uid", Os.getuid())
                .put("pid", Os.getpid())
                .put("mode", "libsu-root-service")
                .toString()
        }
    }

    override fun onBind(intent: Intent): IBinder {
        Log.i(TAG, "JarvisRootService bound (uid=${Os.getuid()})")
        return binder
    }

    private fun runCommandInternal(command: String, timeoutMs: Int): String {
        if (command.isBlank()) {
            return JSONObject().put("success", false).put("exit_code", -1).put("error", "Empty command").toString()
        }
        return try {
            val process = ProcessBuilder("/system/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val out = process.inputStream.bufferedReader().readText()
            val finished = process.waitFor(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                JSONObject()
                    .put("success", false)
                    .put("exit_code", -1)
                    .put("output", out.take(100_000))
                    .put("error", "Timed out after ${timeoutMs}ms")
                    .toString()
            } else {
                val code = process.exitValue()
                JSONObject()
                    .put("success", code == 0)
                    .put("exit_code", code)
                    .put("output", out.trim().take(100_000))
                    .toString()
            }
        } catch (t: Throwable) {
            JSONObject()
                .put("success", false)
                .put("exit_code", -1)
                .put("error", t.message ?: t.javaClass.simpleName)
                .toString()
        }
    }

    companion object {
        private const val TAG = "JarvisRootService"
    }
}
