package com.jarvis.assistant.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.util.Log
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import org.vosk.android.RecognitionListener
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Continuous 16 kHz wake-word recognizer.
 *
 * Compared with org.vosk.android.SpeechService this engine:
 *  - applies stepped software gain so speech from across the room reaches Vosk;
 *  - retries the microphone forever instead of stopping after one error;
 *  - exposes audio/result timestamps so the service can watchdog a stalled mic.
 */
class VoskWakeEngine(
    private val model: Model,
    private val speakerModel: SpeakerModel?,
    private val grammar: String,
    private val listener: RecognitionListener
) {
    companion object {
        private const val TAG = "VoskWakeEngine"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 3200 // 200 ms
    }

    @Volatile
    var lastAudioFrameAt: Long = 0L
        private set

    @Volatile
    var lastResultAt: Long = 0L
        private set

    /** RMS of the most recent microphone frame (pre-gain), used by the wake fast-path. */
    @Volatile
    var lastRms: Float = 0f
        private set

    @Volatile
    private var running = false

    @Volatile
    private var activeRecord: AudioRecord? = null

    private var worker: Thread? = null

    fun start(): Boolean {
        if (running) return true
        running = true
        worker = Thread({ runLoop() }, "JarvisVoskWake").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun stop() {
        running = false
        try {
            activeRecord?.stop()
        } catch (_: Throwable) {
        }
        val thread = worker
        worker = null
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(1200L)
            } catch (_: Throwable) {
            }
        }
        activeRecord = null
    }

    private fun runLoop() {
        var failures = 0
        while (running) {
            var recognizer: Recognizer? = null
            var record: AudioRecord? = null
            try {
                recognizer = Recognizer(model, SAMPLE_RATE.toFloat(), grammar).apply {
                    setWords(true)
                    speakerModel?.let { setSpeakerModel(it) }
                }
                record = openMicrophone()
                    ?: throw IllegalStateException("No usable microphone input")
                activeRecord = record
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("Microphone did not start recording")
                }
                failures = 0
                Log.i(TAG, "Wake microphone active (source=${record.audioSource})")

                val buffer = ShortArray(FRAME_SAMPLES)
                var frame = 0
                while (running) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) {
                        if (read == AudioRecord.ERROR_DEAD_OBJECT ||
                            read == AudioRecord.ERROR_INVALID_OPERATION
                        ) {
                            throw IllegalStateException("Microphone read failed: $read")
                        }
                        continue
                    }
                    lastAudioFrameAt = System.currentTimeMillis()
                    applyDistanceGain(buffer, read)
                    val endOfUtterance = recognizer.acceptWaveForm(buffer, read)
                    if (endOfUtterance) {
                        lastResultAt = System.currentTimeMillis()
                        val json = try {
                            recognizer.result
                        } catch (_: Throwable) {
                            ""
                        }
                        if (json.isNotBlank()) listener.onResult(json)
                        frame = 0
                    } else {
                        frame++
                        if (frame % 5 == 0) {
                            val partial = try {
                                recognizer.partialResult
                            } catch (_: Throwable) {
                                ""
                            }
                            if (partial.isNotBlank()) listener.onPartialResult(partial)
                        }
                    }
                }
            } catch (t: Throwable) {
                if (running) {
                    failures++
                    Log.w(TAG, "Wake mic restart #$failures: ${t.message}")
                    listener.onError(Exception("Wake microphone retry: ${t.message}"))
                    try {
                        Thread.sleep(min(3000L, 350L * failures))
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            } finally {
                try {
                    record?.stop()
                } catch (_: Throwable) {
                }
                try {
                    record?.release()
                } catch (_: Throwable) {
                }
                activeRecord = null
                try {
                    recognizer?.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun openMicrophone(): AudioRecord? {
        val minimum = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minimum <= 0) return null
        val bufferSize = maxOf(minimum * 2, FRAME_SAMPLES * 4)
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        )
        for (source in sources) {
            var record: AudioRecord? = null
            try {
                record = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .build()
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    try {
                        AutomaticGainControl.create(record.audioSessionId)?.let {
                            it.enabled = true
                            it.release()
                        }
                    } catch (_: Throwable) {
                    }
                    return record
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Audio source $source unavailable: ${t.message}")
            }
            try {
                record?.release()
            } catch (_: Throwable) {
            }
        }
        return null
    }

    /**
     * Far-field speech is quiet. Boost low-level frames before Vosk sees them while
     * leaving loud speech untouched, so close-range recognition is not distorted.
     */
    private fun applyDistanceGain(buffer: ShortArray, count: Int) {
        var sum = 0.0
        for (i in 0 until count) {
            val sample = buffer[i].toDouble()
            sum += sample * sample
        }
        if (count <= 0) return
        val rms = sqrt(sum / count)
        lastRms = rms.toFloat()
        val gain = when {
            rms < 70.0 -> 1.0f
            rms < 260.0 -> 4.5f
            rms < 650.0 -> 3.0f
            rms < 1400.0 -> 2.0f
            rms < 2800.0 -> 1.35f
            else -> 1.0f
        }
        if (gain <= 1.0f) return
        for (i in 0 until count) {
            buffer[i] = (buffer[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
    }
}
