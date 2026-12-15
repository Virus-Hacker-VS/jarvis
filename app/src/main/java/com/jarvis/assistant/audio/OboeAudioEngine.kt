package com.jarvis.assistant.audio

import android.util.Log

/**
 * Low-latency C++ AAudio / OpenSL ES bridge backed by Google Oboe (`com.google.oboe:oboe`).
 * Used by [JarvisSoundEffects] for instant hardware earcons and latency diagnostics.
 */
object OboeAudioEngine {

    private const val TAG = "OboeAudioEngine"

    @Volatile
    private var nativeLoaded: Boolean = false

    @Volatile
    private var loadAttempted: Boolean = false

    fun isAvailable(): Boolean {
        if (nativeLoaded) return true
        if (loadAttempted) return false
        loadAttempted = true
        return try {
            System.loadLibrary("jarvis_oboe")
            nativeLoaded = true
            Log.i(TAG, "Native Oboe library loaded")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Oboe native library unavailable: ${t.message}")
            false
        }
    }

    fun playPcm16Mono(pcmBytes: ByteArray, sampleRate: Int): Boolean {
        if (!isAvailable() || pcmBytes.size < 2) return false
        return try {
            nativePlayPcm16Mono(pcmBytes, sampleRate)
        } catch (t: Throwable) {
            Log.w(TAG, "Oboe playPcm16Mono failed: ${t.message}")
            false
        }
    }

    fun stop() {
        if (!nativeLoaded) return
        runCatching { nativeStop() }
    }

    fun probeHardwareSummary(): String {
        if (!isAvailable()) return "Oboe JNI inactive (JVM / fallback AudioTrack)"
        return try {
            nativeProbeHardware()
        } catch (t: Throwable) {
            "Oboe probe failed: ${t.message}"
        }
    }

    private external fun nativePlayPcm16Mono(pcmBytes: ByteArray, sampleRate: Int): Boolean
    private external fun nativeStop()
    private external fun nativeProbeHardware(): String
}
