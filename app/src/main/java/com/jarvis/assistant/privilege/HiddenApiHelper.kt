package com.jarvis.assistant.privilege

import android.os.Build
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Unlocks non-SDK Android framework APIs cleanly via LSPosed HiddenApiBypass (API 28+)
 * for enhanced Accessibility, Window, ActivityTask, and Power introspection.
 */
object HiddenApiHelper {

    private const val TAG = "HiddenApiHelper"

    @Volatile
    private var exempted = false

    fun ensureExemptions(): Boolean {
        if (exempted) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            exempted = true
            return true
        }
        return try {
            val ok = HiddenApiBypass.addHiddenApiExemptions("L")
            exempted = ok
            Log.i(TAG, "HiddenApiBypass exemptions active=$ok (API ${Build.VERSION.SDK_INT})")
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "HiddenApiBypass init failed: ${t.message}")
            false
        }
    }

    fun getSystemProperty(key: String, defaultValue: String = ""): String {
        ensureExemptions()
        return try {
            val clazz = Class.forName("android.os.SystemProperties")
            val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                HiddenApiBypass.invoke(clazz, null, "get", key, defaultValue)
            } else {
                clazz.getMethod("get", String::class.java, String::class.java)
                    .invoke(null, key, defaultValue)
            }
            result?.toString() ?: defaultValue
        } catch (_: Throwable) {
            defaultValue
        }
    }

    fun diagnosticStatus(): String {
        val active = ensureExemptions()
        val sdkProp = getSystemProperty("ro.build.version.sdk", Build.VERSION.SDK_INT.toString())
        return "HiddenApiBypass(active=$active, propSdk=$sdkProp)"
    }
}
