package com.jarvis.assistant.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Log
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.Vad
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Real-time wake-word standby listener backed by Sherpa-ONNX:
 * Mic (16kHz PCM16) -> GTCRN Speech Enhancement (noise cancellation) ->
 * Silero VAD -> Zipformer KeywordSpotter -> Callback with clean denoised speech PCM
 * for downstream Speaker Verification & Identification.
 */
class SherpaWakeEngine(
    private val listener: SherpaWakeListener,
    private val sampleRate: Int = SherpaOnnxManager.SAMPLE_RATE,
) {
    interface SherpaWakeListener {
        fun onKeywordDetected(keyword: String, cleanSpeechPcm: ByteArray)
        fun onError(error: Throwable)
        fun onStopped()
    }

    companion object {
        private const val TAG = "SherpaWakeEngine"
        private const val FRAME_SAMPLES = 512 // 32ms @ 16kHz (matches Silero VAD window)
        private const val VAD_WINDOW = SherpaOnnxManager.VAD_WINDOW_SAMPLES
        private const val RING_BUFFER_SAMPLES = 36_000 // 2.25s rolling denoised audio for speaker verification
        private const val WAKE_DEBOUNCE_MS = 1200L
        private const val SILENCE_STREAM_RESET_MS = 3000L
        private const val MAX_INIT_RETRIES = 6
        private const val INIT_RETRY_DELAY_MS = 800L

        fun normalizeKeyword(raw: String): String {
            return raw.trim()
                .removePrefix("@")
                .replace('_', ' ')
                .replace(Regex("\\s+"), " ")
                .lowercase()
        }
    }

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    @Volatile var lastAudioFrameAt: Long = 0L
        private set
    @Volatile var lastResultAt: Long = 0L
        private set
    @Volatile var lastRms: Double = 0.0
        private set
    @Volatile var isSpeechActive: Boolean = false
        private set

    fun start(): Boolean {
        if (!SherpaOnnxManager.isModelReady) {
            Log.e(TAG, "Sherpa KeywordSpotter model is not ready yet")
            return false
        }
        if (!running.compareAndSet(false, true)) {
            Log.w(TAG, "SherpaWakeEngine is already running")
            return true
        }

        lastAudioFrameAt = System.currentTimeMillis()
        lastResultAt = lastAudioFrameAt

        val thread = Thread(::captureLoop, "Jarvis-SherpaWake")
        thread.priority = Thread.NORM_PRIORITY + 1
        captureThread = thread
        thread.start()
        return true
    }

    fun stop() {
        running.set(false)
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        val t = captureThread
        if (t != null && Thread.currentThread() !== t) {
            try {
                t.interrupt()
                t.join(350L)
            } catch (_: Exception) {
            }
        }
        captureThread = null
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Exception) {
        }

        var onlineDenoiser: OnlineSpeechDenoiser? = null
        var vad: Vad? = null
        var kwsStream: OnlineStream? = null

        var readErrors = 0
        var emptyReads = 0
        var initAttempt = 0

        val shortBuffer = ShortArray(FRAME_SAMPLES)
        val rawFloats = FloatArray(FRAME_SAMPLES)
        val vadResidual = FloatArray(VAD_WINDOW * 4)
        var vadResidualCount = 0

        val ringBuffer = FloatArray(RING_BUFFER_SAMPLES)
        var ringWritePos = 0
        var ringTotalWritten = 0L

        var lastWakeAt = 0L
        var lastSpeechAt = System.currentTimeMillis()
        var lastResetAt = lastSpeechAt

        try {
            onlineDenoiser = SherpaOnnxManager.createOnlineDenoiser()
            vad = SherpaOnnxManager.createVad(
                threshold = 0.42f,
                minSilenceDuration = 0.25f,
                minSpeechDuration = 0.16f,
                maxSpeechDuration = 6.0f,
            )
            kwsStream = SherpaOnnxManager.createKeywordStream()
            if (kwsStream == null) {
                throw IllegalStateException("Failed to create Sherpa KWS stream")
            }

            while (running.get() && initAttempt < MAX_INIT_RETRIES) {
                val rec = openMicrophone()
                if (rec == null) {
                    initAttempt++
                    Log.w(TAG, "Microphone unavailable (attempt $initAttempt/$MAX_INIT_RETRIES), retrying...")
                    try {
                        Thread.sleep(INIT_RETRY_DELAY_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }

                audioRecord = rec
                attachAudioEffects(rec.audioSessionId)
                try {
                    rec.startRecording()
                } catch (e: Exception) {
                    Log.e(TAG, "AudioRecord.startRecording failed", e)
                    releaseAudioEffects()
                    try { rec.release() } catch (_: Exception) {}
                    audioRecord = null
                    initAttempt++
                    try { Thread.sleep(INIT_RETRY_DELAY_MS) } catch (_: InterruptedException) { break }
                    continue
                }

                initAttempt = 0
                readErrors = 0
                emptyReads = 0
                Log.i(TAG, "Sherpa standby active (GTCRN denoiser=${onlineDenoiser != null}, Silero VAD=${vad != null})")

                while (running.get()) {
                    val read = rec.read(shortBuffer, 0, FRAME_SAMPLES)
                    if (read > 0) {
                        readErrors = 0
                        emptyReads = 0
                        val now = System.currentTimeMillis()
                        lastAudioFrameAt = now

                        applyDistanceGain(shortBuffer, read)

                        for (i in 0 until read) {
                            rawFloats[i] = shortBuffer[i] / 32768.0f
                        }
                        val chunkFloats = if (read == FRAME_SAMPLES) rawFloats else rawFloats.copyOf(read)

                        val cleanFloats = if (onlineDenoiser != null) {
                            try {
                                val out = onlineDenoiser.run(chunkFloats, sampleRate)
                                if (out.samples.isNotEmpty()) out.samples else chunkFloats
                            } catch (t: Throwable) {
                                chunkFloats
                            }
                        } else {
                            chunkFloats
                        }

                        // Append clean denoised audio into rolling ring buffer for Speaker Verification
                        for (sample in cleanFloats) {
                            ringBuffer[ringWritePos] = sample
                            ringWritePos = (ringWritePos + 1) % RING_BUFFER_SAMPLES
                            ringTotalWritten++
                        }

                        // Feed Silero VAD in exact 512-sample windows
                        var vadSpeech = isSpeechActive
                        if (vad != null) {
                            val toCopy = cleanFloats.size.coerceAtMost(vadResidual.size - vadResidualCount)
                            if (toCopy > 0) {
                                System.arraycopy(cleanFloats, 0, vadResidual, vadResidualCount, toCopy)
                                vadResidualCount += toCopy
                            }
                            var consumed = 0
                            while (consumed + VAD_WINDOW <= vadResidualCount) {
                                val window = vadResidual.copyOfRange(consumed, consumed + VAD_WINDOW)
                                vad.acceptWaveform(window)
                                while (!vad.empty()) {
                                    vad.pop()
                                }
                                consumed += VAD_WINDOW
                            }
                            if (consumed > 0) {
                                val remaining = vadResidualCount - consumed
                                if (remaining > 0) {
                                    System.arraycopy(vadResidual, consumed, vadResidual, 0, remaining)
                                }
                                vadResidualCount = remaining
                            }
                            vadSpeech = vad.isSpeechDetected()
                            isSpeechActive = vadSpeech
                            if (vadSpeech) {
                                lastSpeechAt = now
                            } else if (now - lastSpeechAt > SILENCE_STREAM_RESET_MS && now - lastResetAt > SILENCE_STREAM_RESET_MS) {
                                kwsStream?.let { SherpaOnnxManager.resetKeywordStream(it) }
                                lastResetAt = now
                            }
                        }

                        val stream = kwsStream ?: break
                        val detectedRaw = SherpaOnnxManager.decodeKeywordChunk(stream, cleanFloats)
                        lastResultAt = System.currentTimeMillis()

                        if (detectedRaw.isNotEmpty()) {
                            val hitAt = System.currentTimeMillis()
                            if (hitAt - lastWakeAt >= WAKE_DEBOUNCE_MS) {
                                lastWakeAt = hitAt
                                val normalized = normalizeKeyword(detectedRaw)
                                val speechCount = ringTotalWritten.coerceAtMost(RING_BUFFER_SAMPLES.toLong()).toInt()
                                val speechSnapshot = FloatArray(speechCount)
                                val startIdx = ((ringWritePos - speechCount) + RING_BUFFER_SAMPLES) % RING_BUFFER_SAMPLES
                                for (i in 0 until speechCount) {
                                    speechSnapshot[i] = ringBuffer[(startIdx + i) % RING_BUFFER_SAMPLES]
                                }
                                val cleanPcm = SherpaOnnxManager.floatArrayToPcm16(speechSnapshot)
                                Log.i(TAG, "Sherpa KWS matched '$normalized' (raw='$detectedRaw', vad=$vadSpeech, speechBytes=${cleanPcm.size})")
                                listener.onKeywordDetected(normalized, cleanPcm)
                            }
                        }
                    } else if (read == 0) {
                        emptyReads++
                        if (emptyReads >= 50) {
                            Log.w(TAG, "AudioRecord stalled (50 zero reads); reopening mic")
                            break
                        }
                        try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                    } else {
                        readErrors++
                        Log.w(TAG, "AudioRecord read error code=$read (count=$readErrors)")
                        if (readErrors >= 8) {
                            Log.e(TAG, "Too many AudioRecord read errors; reopening mic")
                            break
                        }
                        try { Thread.sleep(40) } catch (_: InterruptedException) { break }
                    }
                }

                releaseAudioEffects()
                try { rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
                audioRecord = null

                if (!running.get()) break
                initAttempt++
                try { Thread.sleep(INIT_RETRY_DELAY_MS) } catch (_: InterruptedException) { break }
            }

            if (running.get() && initAttempt >= MAX_INIT_RETRIES) {
                listener.onError(IllegalStateException("Could not open microphone after $MAX_INIT_RETRIES attempts"))
            }
        } catch (t: Throwable) {
            Log.e(TAG, "SherpaWakeEngine crashed", t)
            if (running.get()) listener.onError(t)
        } finally {
            running.set(false)
            releaseAudioEffects()
            try { audioRecord?.stop() } catch (_: Exception) {}
            try { audioRecord?.release() } catch (_: Exception) {}
            audioRecord = null
            try { kwsStream?.release() } catch (_: Exception) {}
            try { vad?.release() } catch (_: Exception) {}
            try { onlineDenoiser?.release() } catch (_: Exception) {}
            listener.onStopped()
        }
    }

    @SuppressLint("MissingPermission")
    private fun openMicrophone(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val bufferSize = maxOf(minBuf * 2, FRAME_SAMPLES * 2 * 4)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    Log.d(TAG, "Opened AudioRecord with source=$src buf=$bufferSize")
                    return rec
                }
                rec.release()
            } catch (e: Exception) {
                Log.w(TAG, "AudioSource $src failed: ${e.message}")
            }
        }
        return null
    }

    private fun attachAudioEffects(sessionId: Int) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}
    }

    private fun releaseAudioEffects() {
        try { aec?.release() } catch (_: Exception) {}
        aec = null
        try { ns?.release() } catch (_: Exception) {}
        ns = null
        try { agc?.release() } catch (_: Exception) {}
        agc = null
    }

    private fun applyDistanceGain(buf: ShortArray, count: Int) {
        if (count <= 0) return
        var sumSq = 0.0
        for (i in 0 until count) {
            val s = buf[i].toDouble()
            sumSq += s * s
        }
        val rms = sqrt(sumSq / count)
        lastRms = rms

        val gain = when {
            rms < 15.0 -> 1.0f
            rms < 120.0 -> 4.5f
            rms < 350.0 -> 3.0f
            rms < 750.0 -> 1.8f
            else -> 1.0f
        }
        if (gain > 1.01f) {
            for (i in 0 until count) {
                val boosted = (buf[i] * gain).toInt()
                buf[i] = boosted.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }
    }
}
