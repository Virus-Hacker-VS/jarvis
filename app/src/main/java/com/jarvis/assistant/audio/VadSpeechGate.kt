package com.jarvis.assistant.audio

import android.content.Context
import android.util.Log
import com.konovalov.vad.silero.Vad
import com.konovalov.vad.silero.VadSilero
import com.konovalov.vad.silero.config.FrameSize
import com.konovalov.vad.silero.config.Mode
import com.konovalov.vad.silero.config.SampleRate

/**
 * Streaming Silero VAD speech-activity gate backed by `com.github.gkonovalov.android-vad:silero`.
 * Accumulates arbitrary PCM16 mono chunks into valid 512-sample (1024-byte) windows at 16kHz
 * and reports real-time speech vs silence state without blocking audio streaming.
 */
class VadSpeechGate(context: Context) {

    companion object {
        private const val TAG = "VadSpeechGate"
        const val REQUIRED_SAMPLE_RATE = 16_000
        const val FRAME_BYTES_512 = 1024 // 512 samples * 2 bytes (PCM16)
    }

    private var vad: VadSilero? = try {
        Vad.builder()
            .setContext(context.applicationContext)
            .setSampleRate(SampleRate.SAMPLE_RATE_16K)
            .setFrameSize(FrameSize.FRAME_SIZE_512)
            .setMode(Mode.NORMAL)
            .setSpeechDurationMs(60)
            .setSilenceDurationMs(360)
            .build()
    } catch (t: Throwable) {
        Log.w(TAG, "VadSilero init unavailable: ${t.message}")
        null
    }

    private val frameBuffer = ByteArray(FRAME_BYTES_512)
    private var fillOffset = 0

    @Volatile
    var lastSpeechState: Boolean = false
        private set

    fun isAvailable(): Boolean = vad != null

    /**
     * Feeds [pcmBytes] (16kHz PCM16 mono) and returns the updated speech state whenever a
     * complete 512-sample window finishes.
     */
    fun processPcm16(pcmBytes: ByteArray): Boolean {
        val detector = vad ?: return false
        var cursor = 0
        while (cursor < pcmBytes.size) {
            val need = FRAME_BYTES_512 - fillOffset
            val copy = minOf(need, pcmBytes.size - cursor)
            System.arraycopy(pcmBytes, cursor, frameBuffer, fillOffset, copy)
            fillOffset += copy
            cursor += copy
            if (fillOffset == FRAME_BYTES_512) {
                lastSpeechState = runCatching { detector.isSpeech(frameBuffer) }.getOrDefault(lastSpeechState)
                fillOffset = 0
            }
        }
        return lastSpeechState
    }

    fun close() {
        runCatching { vad?.close() }
        vad = null
        fillOffset = 0
        lastSpeechState = false
    }
}
