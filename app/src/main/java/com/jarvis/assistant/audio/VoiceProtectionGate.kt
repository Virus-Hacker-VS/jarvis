package com.jarvis.assistant.audio

import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * 3-Layer Voice Protection & Manual VAD Gate for Gemini Live:
 *
 * Layer 1 (upstream in AudioRecorder): Hardware AEC + NoiseSuppressor + AGC + GTCRN Online Denoiser
 * Layer 2 (here + OwnerVoiceManager): Collects sufficient voiced speech before running
 *         Sherpa-ONNX speaker verification; drops unknown/background speakers BEFORE streaming.
 * Layer 3 (Interruption Gate): Unknown speech neither sends `activityStart`/audio to Gemini Live
 *         nor interrupts JARVIS's active speech playback.
 */
class VoiceProtectionGate(
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onSpeechDetected(startedDuringPlayback: Boolean, requiresSpeakerVerification: Boolean)
        fun onRequestSpeakerVerification(turnToken: Long, pcmSnapshot: ByteArray)
        fun onAuthorizedActivityStart(isBargeIn: Boolean, bufferedChunks: List<ByteArray>)
        fun onAuthorizedAudioChunk(chunk: ByteArray)
        fun onAuthorizedActivityEnd(voicedFrames: Int, fullUtterancePcm: ByteArray)
        fun onUnknownSpeakerDropped(
            identifiedSpeaker: String,
            distance: Float,
            similarityPercent: Int,
            whileSpeaking: Boolean
        )
        fun onNoisePopReset()
        fun onAudioMeterUpdate(amplitude: Float)
    }

    enum class Phase {
        IDLE,
        STAGING,
        VERIFYING,
        STREAMING,
        REJECTED
    }

    companion object {
        const val VAD_MIN_THRESHOLD = 0.030f
        const val VAD_NOISE_MULTIPLIER = 2.0f
        const val VAD_START_FRAMES_IDLE = 2          // 40ms instant real-time trigger
        const val VAD_START_FRAMES_BARGE_IN = 4
        const val MIN_VERIFY_VOICED_FRAMES = 10       // ~200ms voiced + pre-speech buffer (~320ms)
        const val RETRY_VERIFY_INCREMENT_FRAMES = 10
        const val MIN_UTTERANCE_FRAMES = 3
        const val MIN_VERIFY_PCM_BYTES = 16000 * 2 * 15 / 100 // 150ms = 4800 bytes
        const val SILENCE_END_MS = 280L               // + 120ms Silero hold = ~400ms fast turn completion
        const val AEDP_DECAY_MS = 120L
        const val BARGE_IN_GRACE_MS = 240L
        const val MAX_UTTERANCE_BYTES = 480_000
        const val MAX_STAGED_CHUNKS = 250
        const val PRE_SPEECH_RING_SIZE = 8
    }

    private val gateLock = Any()
    private val turnTokenCounter = AtomicLong(1L)

    var phase: Phase = Phase.IDLE
        private set

    private var activeTurnToken: Long = 0L
    private var ambientNoiseFloor: Float = 0.03f
    private var lastSpeechDetectedMs: Long = 0L
    private var consecutiveVoicedFrames: Int = 0
    private var totalVoicedFrames: Int = 0
    private var startedDuringPlayback: Boolean = false
    private var nextVerifyTargetFrames: Int = MIN_VERIFY_VOICED_FRAMES
    private var verifyAttempts: Int = 0
    private var pendingEndAfterVerify: Boolean = false

    private val preSpeechRingBuffer = ArrayDeque<ByteArray>(PRE_SPEECH_RING_SIZE + 2)
    private val stagedChunks = ArrayList<ByteArray>(32)
    private val utteranceStream = ByteArrayOutputStream()

    fun processAudioChunk(
        chunk: ByteArray,
        amplitude: Float,
        isVadSpeech: Boolean,
        isVadAvailable: Boolean,
        nowMs: Long,
        isSpeakerActive: Boolean,
        isHeadsetConnected: Boolean,
        lastPlaybackStartMs: Long,
        lastPlaybackEndMs: Long,
        lastPlaybackAmplitude: Float,
        ownerGateRequired: Boolean
    ) {
        if (chunk.isEmpty()) return

        var notifySpeechDetected = false
        var notifySpeechDuringPlayback = false
        var notifyRequiresVerify = false
        var notifyMeterAmp: Float? = null
        var verifyTokenToRun: Long? = null
        var verifyPcmToRun: ByteArray? = null
        var authorizedStartBargeIn: Boolean? = null
        var authorizedStartChunks: List<ByteArray>? = null
        var authorizedLiveChunk: ByteArray? = null
        var authorizedEndVoiced: Int? = null
        var authorizedEndPcm: ByteArray? = null
        var notifyNoisePop = false

        synchronized(gateLock) {
            // Acoustic Echo Decay Protection (AEDP) only when idle so room reverb tail
            // right after playback ends does not trigger a false turn.
            if (!isSpeakerActive && phase == Phase.IDLE && (nowMs - lastPlaybackEndMs) < AEDP_DECAY_MS) {
                consecutiveVoicedFrames = 0
                return
            }

            if (!isSpeakerActive && amplitude < 0.10f) {
                ambientNoiseFloor = (ambientNoiseFloor * 0.97f + amplitude * 0.03f).coerceIn(0.015f, 0.10f)
            }

            // Maintain pre-speech ring buffer when idle so speech onset is never clipped
            if (phase == Phase.IDLE) {
                if (preSpeechRingBuffer.size >= PRE_SPEECH_RING_SIZE) {
                    preSpeechRingBuffer.removeFirst()
                }
                preSpeechRingBuffer.addLast(chunk.copyOf())
            }

            val voiceThreshold = maxOf(VAD_MIN_THRESHOLD, ambientNoiseFloor * VAD_NOISE_MULTIPLIER)
            val isSpeechFrame = if (isSpeakerActive) {
                val graceElapsed = (nowMs - lastPlaybackStartMs) > BARGE_IN_GRACE_MS
                val activeFloor = if (isHeadsetConnected) {
                    voiceThreshold
                } else {
                    maxOf(0.14f, lastPlaybackAmplitude * 0.58f)
                }
                graceElapsed && (amplitude > activeFloor) && (!isVadAvailable || isVadSpeech || amplitude > activeFloor * 1.35f)
            } else {
                if (isVadAvailable) {
                    if (phase != Phase.IDLE) {
                        isVadSpeech || amplitude > voiceThreshold
                    } else {
                        (isVadSpeech && amplitude > 0.014f) || (amplitude > voiceThreshold * 1.15f)
                    }
                } else {
                    amplitude > voiceThreshold
                }
            }

            if (isSpeechFrame) {
                consecutiveVoicedFrames++
                lastSpeechDetectedMs = nowMs
                if (!isSpeakerActive || !ownerGateRequired) {
                    notifyMeterAmp = amplitude
                }

                when (phase) {
                    Phase.IDLE -> {
                        val neededStartFrames = if (isSpeakerActive) VAD_START_FRAMES_BARGE_IN else VAD_START_FRAMES_IDLE
                        if (consecutiveVoicedFrames >= neededStartFrames) {
                            activeTurnToken = turnTokenCounter.incrementAndGet()
                            startedDuringPlayback = isSpeakerActive
                            totalVoicedFrames = consecutiveVoicedFrames
                            verifyAttempts = 0
                            pendingEndAfterVerify = false
                            nextVerifyTargetFrames = MIN_VERIFY_VOICED_FRAMES
                            utteranceStream.reset()
                            stagedChunks.clear()

                            for (pre in preSpeechRingBuffer) {
                                stagedChunks.add(pre)
                                if (utteranceStream.size() < MAX_UTTERANCE_BYTES) {
                                    utteranceStream.write(pre)
                                }
                            }

                            notifySpeechDetected = true
                            notifySpeechDuringPlayback = isSpeakerActive
                            notifyRequiresVerify = ownerGateRequired

                            if (ownerGateRequired) {
                                phase = Phase.STAGING
                                if (totalVoicedFrames >= nextVerifyTargetFrames && utteranceStream.size() >= MIN_VERIFY_PCM_BYTES) {
                                    phase = Phase.VERIFYING
                                    verifyAttempts = 1
                                    verifyTokenToRun = activeTurnToken
                                    verifyPcmToRun = utteranceStream.toByteArray()
                                }
                            } else {
                                phase = Phase.STREAMING
                                authorizedStartBargeIn = isSpeakerActive
                                authorizedStartChunks = stagedChunks.toList()
                                stagedChunks.clear()
                            }
                        }
                    }

                    Phase.STAGING -> {
                        totalVoicedFrames++
                        val copy = chunk.copyOf()
                        appendStagedAndStreamLocked(copy)
                        if (totalVoicedFrames >= nextVerifyTargetFrames && utteranceStream.size() >= MIN_VERIFY_PCM_BYTES) {
                            phase = Phase.VERIFYING
                            verifyAttempts++
                            verifyTokenToRun = activeTurnToken
                            verifyPcmToRun = utteranceStream.toByteArray()
                        }
                    }

                    Phase.VERIFYING -> {
                        totalVoicedFrames++
                        val copy = chunk.copyOf()
                        appendStagedAndStreamLocked(copy)
                    }

                    Phase.STREAMING -> {
                        totalVoicedFrames++
                        val copy = chunk.copyOf()
                        if (utteranceStream.size() < MAX_UTTERANCE_BYTES) {
                            utteranceStream.write(copy)
                        }
                        authorizedLiveChunk = copy
                    }

                    Phase.REJECTED -> {
                        // Layer 2 & Layer 3: unknown/background speaker — discard completely
                    }
                }
            } else {
                if (consecutiveVoicedFrames > 0) consecutiveVoicedFrames--
                val silentDuration = if (lastSpeechDetectedMs > 0L) nowMs - lastSpeechDetectedMs else Long.MAX_VALUE

                if (phase != Phase.IDLE) {
                    if (silentDuration < SILENCE_END_MS) {
                        // Bridge brief inter-word pauses without dropping audio
                        when (phase) {
                            Phase.STAGING, Phase.VERIFYING -> {
                                val copy = chunk.copyOf()
                                appendStagedAndStreamLocked(copy)
                            }
                            Phase.STREAMING -> {
                                val copy = chunk.copyOf()
                                if (utteranceStream.size() < MAX_UTTERANCE_BYTES) {
                                    utteranceStream.write(copy)
                                }
                                authorizedLiveChunk = copy
                            }
                            else -> {}
                        }
                    } else {
                        // Silence threshold reached (~450ms)
                        when (phase) {
                            Phase.STAGING -> {
                                if (totalVoicedFrames >= MIN_UTTERANCE_FRAMES && ownerGateRequired &&
                                    utteranceStream.size() >= MIN_VERIFY_PCM_BYTES
                                ) {
                                    phase = Phase.VERIFYING
                                    pendingEndAfterVerify = true
                                    verifyAttempts++
                                    verifyTokenToRun = activeTurnToken
                                    verifyPcmToRun = utteranceStream.toByteArray()
                                } else {
                                    resetTurnLocked()
                                    notifyNoisePop = true
                                }
                            }
                            Phase.VERIFYING -> {
                                pendingEndAfterVerify = true
                            }
                            Phase.STREAMING -> {
                                val voiced = totalVoicedFrames
                                val fullPcm = utteranceStream.toByteArray()
                                resetTurnLocked()
                                if (voiced >= MIN_UTTERANCE_FRAMES) {
                                    authorizedEndVoiced = voiced
                                    authorizedEndPcm = fullPcm
                                } else {
                                    notifyNoisePop = true
                                }
                            }
                            Phase.REJECTED -> {
                                resetTurnLocked()
                            }
                            Phase.IDLE -> {}
                        }
                    }
                } else if (!isSpeakerActive) {
                    notifyMeterAmp = 0f
                }
            }
        }

        // Dispatch callbacks strictly outside gateLock
        notifyMeterAmp?.let { callbacks.onAudioMeterUpdate(it) }
        if (notifySpeechDetected) {
            callbacks.onSpeechDetected(notifySpeechDuringPlayback, notifyRequiresVerify)
        }
        val bChunks = authorizedStartChunks
        if (authorizedStartBargeIn != null && bChunks != null) {
            callbacks.onAuthorizedActivityStart(authorizedStartBargeIn!!, bChunks)
        }
        authorizedLiveChunk?.let { callbacks.onAuthorizedAudioChunk(it) }
        if (authorizedEndVoiced != null && authorizedEndPcm != null) {
            callbacks.onAuthorizedActivityEnd(authorizedEndVoiced!!, authorizedEndPcm!!)
        }
        if (verifyTokenToRun != null && verifyPcmToRun != null) {
            callbacks.onRequestSpeakerVerification(verifyTokenToRun!!, verifyPcmToRun!!)
        }
        if (notifyNoisePop) {
            callbacks.onNoisePopReset()
        }
    }

    /**
     * Delivers async speaker-verification output from Layer 2.
     * Stale results from superseded turns are safely ignored.
     */
    fun submitVerificationResult(
        turnToken: Long,
        match: VoiceMatchResult,
        isSpeakerCurrentlyActive: Boolean
    ) {
        var fireStartBargeIn: Boolean? = null
        var fireStartChunks: List<ByteArray>? = null
        var fireEndVoiced: Int? = null
        var fireEndPcm: ByteArray? = null
        var fireRejected: VoiceMatchResult? = null
        var rejectedWhileSpeaking = false
        var fireNoiseReset = false

        synchronized(gateLock) {
            if (phase != Phase.VERIFYING || turnToken != activeTurnToken) {
                return
            }

            if (match.isMatch) {
                val buffered = stagedChunks.toMutableList()
                stagedChunks.clear()
                fireStartBargeIn = isSpeakerCurrentlyActive || startedDuringPlayback

                if (pendingEndAfterVerify) {
                    // Ensure Gemini Live always sees trailing silence before manual activityEnd
                    // so fast single-word / short verified utterances never get ignored silently.
                    buffered.add(ByteArray(3200))
                    val voiced = totalVoicedFrames
                    val fullPcm = utteranceStream.toByteArray()
                    resetTurnLocked()
                    if (voiced >= MIN_UTTERANCE_FRAMES) {
                        fireEndVoiced = voiced
                        fireEndPcm = fullPcm
                    }
                } else {
                    phase = Phase.STREAMING
                }
                fireStartChunks = buffered
            } else if (!match.hasExtractedVector && !pendingEndAfterVerify && verifyAttempts < 2) {
                // First sample had unclear speech onset while user is still speaking; retry once cleanly.
                phase = Phase.STAGING
                nextVerifyTargetFrames = totalVoicedFrames + RETRY_VERIFY_INCREMENT_FRAMES
            } else {
                stagedChunks.clear()
                if (!match.hasExtractedVector) {
                    resetTurnLocked()
                    fireNoiseReset = true
                } else {
                    rejectedWhileSpeaking = isSpeakerCurrentlyActive || startedDuringPlayback
                    fireRejected = match
                    if (pendingEndAfterVerify) {
                        resetTurnLocked()
                    } else {
                        utteranceStream.reset()
                        phase = Phase.REJECTED
                    }
                }
            }
        }

        val startChunks = fireStartChunks
        if (fireStartBargeIn != null && startChunks != null) {
            callbacks.onAuthorizedActivityStart(fireStartBargeIn!!, startChunks)
        }
        if (fireEndVoiced != null && fireEndPcm != null) {
            callbacks.onAuthorizedActivityEnd(fireEndVoiced!!, fireEndPcm!!)
        }
        fireRejected?.let {
            callbacks.onUnknownSpeakerDropped(
                identifiedSpeaker = it.identifiedSpeaker,
                distance = it.distance,
                similarityPercent = it.similarityPercent,
                whileSpeaking = rejectedWhileSpeaking
            )
        }
        if (fireNoiseReset) {
            callbacks.onNoisePopReset()
        }
    }

    /**
     * Resets the gate cleanly on session stop, standby transition, or interruption.
     * If an authorized speech activity was open and [closeOpenActivity] is true, emits [onAuthorizedActivityEnd].
     */
    fun reset(closeOpenActivity: Boolean = false) {
        var closeVoiced: Int? = null
        var closePcm: ByteArray? = null

        synchronized(gateLock) {
            turnTokenCounter.incrementAndGet()
            if (closeOpenActivity && phase == Phase.STREAMING && totalVoicedFrames >= MIN_UTTERANCE_FRAMES) {
                closeVoiced = totalVoicedFrames
                closePcm = utteranceStream.toByteArray()
            }
            resetTurnLocked()
            preSpeechRingBuffer.clear()
        }

        if (closeVoiced != null && closePcm != null) {
            callbacks.onAuthorizedActivityEnd(closeVoiced!!, closePcm!!)
        }
    }

    fun isAuthorizedStreaming(): Boolean = synchronized(gateLock) {
        phase == Phase.STREAMING
    }

    private fun appendStagedAndStreamLocked(copy: ByteArray) {
        if (stagedChunks.size < MAX_STAGED_CHUNKS) {
            stagedChunks.add(copy)
        }
        if (utteranceStream.size() < MAX_UTTERANCE_BYTES) {
            utteranceStream.write(copy)
        }
    }

    private fun resetTurnLocked() {
        phase = Phase.IDLE
        activeTurnToken = 0L
        consecutiveVoicedFrames = 0
        totalVoicedFrames = 0
        startedDuringPlayback = false
        nextVerifyTargetFrames = MIN_VERIFY_VOICED_FRAMES
        verifyAttempts = 0
        pendingEndAfterVerify = false
        stagedChunks.clear()
        utteranceStream.reset()
    }
}
