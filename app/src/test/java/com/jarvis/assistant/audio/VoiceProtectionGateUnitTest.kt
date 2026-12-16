package com.jarvis.assistant.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceProtectionGateUnitTest {

    private class RecordingCallbacks : VoiceProtectionGate.Callbacks {
        var speechDetectedCount = 0
        val pendingVerifyRequests = mutableListOf<Pair<Long, Int>>()
        val startEvents = mutableListOf<Pair<Boolean, Int>>()
        val liveChunks = mutableListOf<ByteArray>()
        val endEvents = mutableListOf<Pair<Int, Int>>()
        val rejectedEvents = mutableListOf<Boolean>()
        var noisePopCount = 0

        override fun onSpeechDetected(startedDuringPlayback: Boolean, requiresSpeakerVerification: Boolean) {
            speechDetectedCount++
        }

        override fun onRequestSpeakerVerification(turnToken: Long, pcmSnapshot: ByteArray) {
            pendingVerifyRequests.add(turnToken to pcmSnapshot.size)
        }

        override fun onAuthorizedActivityStart(isBargeIn: Boolean, bufferedChunks: List<ByteArray>) {
            startEvents.add(isBargeIn to bufferedChunks.size)
        }

        override fun onAuthorizedAudioChunk(chunk: ByteArray) {
            liveChunks.add(chunk)
        }

        override fun onAuthorizedActivityEnd(voicedFrames: Int, fullUtterancePcm: ByteArray) {
            endEvents.add(voicedFrames to fullUtterancePcm.size)
        }

        override fun onUnknownSpeakerDropped(
            identifiedSpeaker: String,
            distance: Float,
            similarityPercent: Int,
            whileSpeaking: Boolean
        ) {
            rejectedEvents.add(whileSpeaking)
        }

        override fun onNoisePopReset() {
            noisePopCount++
        }

        override fun onAudioMeterUpdate(amplitude: Float) = Unit
    }

    private fun pcmChunk(tag: Int = 1): ByteArray = ByteArray(640) { tag.toByte() }

    private fun feedSpeechFrames(
        gate: VoiceProtectionGate,
        count: Int,
        startMs: Long,
        amplitude: Float = 0.28f,
        isSpeakerActive: Boolean = false,
        ownerGateRequired: Boolean = true
    ): Long {
        var t = startMs
        repeat(count) { idx ->
            gate.processAudioChunk(
                chunk = pcmChunk(idx + 1),
                amplitude = amplitude,
                isVadSpeech = true,
                isVadAvailable = true,
                nowMs = t,
                isSpeakerActive = isSpeakerActive,
                isHeadsetConnected = false,
                lastPlaybackStartMs = 100L,
                lastPlaybackEndMs = 0L,
                lastPlaybackAmplitude = if (isSpeakerActive) 0.10f else 0f,
                ownerGateRequired = ownerGateRequired
            )
            t += 20L
        }
        return t
    }

    private fun feedSilence(
        gate: VoiceProtectionGate,
        startMs: Long,
        durationMs: Long = 520L,
        isSpeakerActive: Boolean = false,
        ownerGateRequired: Boolean = true
    ): Long {
        var t = startMs
        val steps = (durationMs / 20L).toInt() + 1
        repeat(steps) {
            gate.processAudioChunk(
                chunk = pcmChunk(0),
                amplitude = 0.008f,
                isVadSpeech = false,
                isVadAvailable = true,
                nowMs = t,
                isSpeakerActive = isSpeakerActive,
                isHeadsetConnected = false,
                lastPlaybackStartMs = 100L,
                lastPlaybackEndMs = 0L,
                lastPlaybackAmplitude = 0f,
                ownerGateRequired = ownerGateRequired
            )
            t += 20L
        }
        return t
    }

    @Test
    fun `unknown speaker while idle drops all buffered audio and never starts activity`() {
        val cb = RecordingCallbacks()
        val gate = VoiceProtectionGate(cb)

        var t = 1000L
        t = feedSilence(gate, t, durationMs = 100L, ownerGateRequired = true)
        t = feedSpeechFrames(gate, count = 18, startMs = t, ownerGateRequired = true)

        assertEquals(1, cb.pendingVerifyRequests.size)
        assertTrue("No Gemini audio start before verification", cb.startEvents.isEmpty())

        val (token, _) = cb.pendingVerifyRequests.first()
        gate.submitVerificationResult(
            turnToken = token,
            match = VoiceMatchResult(
                isMatch = false,
                distance = 0.88f,
                similarityPercent = 12,
                threshold = 0.70f,
                hasExtractedVector = true,
                identifiedSpeaker = "unknown"
            ),
            isSpeakerCurrentlyActive = false
        )

        // Feed extra unknown speaker words — must all be dropped
        t = feedSpeechFrames(gate, count = 10, startMs = t, ownerGateRequired = true)
        feedSilence(gate, t, durationMs = 520L, ownerGateRequired = true)

        assertTrue(cb.startEvents.isEmpty())
        assertTrue(cb.liveChunks.isEmpty())
        assertTrue(cb.endEvents.isEmpty())
        assertEquals(listOf(false), cb.rejectedEvents)
        assertEquals(VoiceProtectionGate.Phase.IDLE, gate.phase)
    }

    @Test
    fun `layer 3 interruption gate blocks unknown speaker during playback without barge-in`() {
        val cb = RecordingCallbacks()
        val gate = VoiceProtectionGate(cb)

        val tAfterSpeech = feedSpeechFrames(
            gate,
            count = 20,
            startMs = 2000L,
            amplitude = 0.35f,
            isSpeakerActive = true,
            ownerGateRequired = true
        )

        assertEquals(1, cb.pendingVerifyRequests.size)
        assertTrue("Playback must NOT interrupt before speaker verification", cb.startEvents.isEmpty())

        val (token, _) = cb.pendingVerifyRequests.first()
        gate.submitVerificationResult(
            turnToken = token,
            match = VoiceMatchResult(
                isMatch = false,
                distance = 0.91f,
                similarityPercent = 9,
                threshold = 0.70f,
                hasExtractedVector = true
            ),
            isSpeakerCurrentlyActive = true
        )

        feedSilence(gate, tAfterSpeech, durationMs = 520L, isSpeakerActive = true, ownerGateRequired = true)

        assertTrue(cb.startEvents.isEmpty())
        assertTrue(cb.endEvents.isEmpty())
        assertEquals(listOf(true), cb.rejectedEvents)
        assertEquals(VoiceProtectionGate.Phase.IDLE, gate.phase)
    }

    @Test
    fun `verified owner triggers activityStart, flushes buffered onset, streams live, and sends activityEnd`() {
        val cb = RecordingCallbacks()
        val gate = VoiceProtectionGate(cb)

        var t = 1000L
        t = feedSilence(gate, t, durationMs = 100L, ownerGateRequired = true)
        t = feedSpeechFrames(gate, count = 16, startMs = t, ownerGateRequired = true)

        assertEquals(1, cb.pendingVerifyRequests.size)
        val (token, snapBytes) = cb.pendingVerifyRequests.first()
        assertTrue(snapBytes >= VoiceProtectionGate.MIN_VERIFY_PCM_BYTES)

        gate.submitVerificationResult(
            turnToken = token,
            match = VoiceMatchResult(
                isMatch = true,
                distance = 0.42f,
                similarityPercent = 58,
                threshold = 0.70f,
                hasExtractedVector = true,
                identifiedSpeaker = "owner"
            ),
            isSpeakerCurrentlyActive = false
        )

        assertEquals(1, cb.startEvents.size)
        assertFalse(cb.startEvents.first().first)
        assertTrue("Buffered onset + verification frames should be flushed", cb.startEvents.first().second >= 16)

        t = feedSpeechFrames(gate, count = 5, startMs = t, ownerGateRequired = true)
        assertEquals(5, cb.liveChunks.size)

        feedSilence(gate, t, durationMs = 520L, ownerGateRequired = true)
        assertEquals(1, cb.endEvents.size)
        assertEquals(VoiceProtectionGate.Phase.IDLE, gate.phase)
    }

    @Test
    fun `verified owner during playback triggers authorized barge-in and flushes staged speech`() {
        val cb = RecordingCallbacks()
        val gate = VoiceProtectionGate(cb)

        var t = feedSpeechFrames(
            gate,
            count = 16,
            startMs = 2000L,
            amplitude = 0.35f,
            isSpeakerActive = true,
            ownerGateRequired = true
        )

        val (token, _) = cb.pendingVerifyRequests.first()
        gate.submitVerificationResult(
            turnToken = token,
            match = VoiceMatchResult(
                isMatch = true,
                distance = 0.38f,
                similarityPercent = 62,
                threshold = 0.70f,
                hasExtractedVector = true,
                identifiedSpeaker = "owner"
            ),
            isSpeakerCurrentlyActive = true
        )

        assertEquals(1, cb.startEvents.size)
        assertTrue("Authorized owner must barge-in", cb.startEvents.first().first)
        t = feedSpeechFrames(gate, count = 4, startMs = t, isSpeakerActive = false, ownerGateRequired = true)
        feedSilence(gate, t, durationMs = 520L, isSpeakerActive = false, ownerGateRequired = true)
        assertEquals(1, cb.endEvents.size)
    }

    @Test
    fun `short verified command ending before async verify returns still emits start then end cleanly`() {
        val cb = RecordingCallbacks()
        val gate = VoiceProtectionGate(cb)

        val t = feedSpeechFrames(gate, count = 16, startMs = 1000L, ownerGateRequired = true)
        assertEquals(1, cb.pendingVerifyRequests.size)

        // User stops speaking while async verification is still running
        feedSilence(gate, t, durationMs = 520L, ownerGateRequired = true)
        assertTrue(cb.startEvents.isEmpty())
        assertTrue(cb.endEvents.isEmpty())

        val (token, _) = cb.pendingVerifyRequests.first()
        gate.submitVerificationResult(
            turnToken = token,
            match = VoiceMatchResult(
                isMatch = true,
                distance = 0.45f,
                similarityPercent = 55,
                threshold = 0.70f,
                hasExtractedVector = true,
                identifiedSpeaker = "owner"
            ),
            isSpeakerCurrentlyActive = false
        )

        assertEquals(1, cb.startEvents.size)
        assertEquals(1, cb.endEvents.size)
        assertEquals(VoiceProtectionGate.Phase.IDLE, gate.phase)
    }

    @Test
    fun `manual VAD works cleanly even when owner voice gate is disabled`() {
        val cb = RecordingCallbacks()
        val gate = VoiceProtectionGate(cb)

        var t = feedSpeechFrames(gate, count = 6, startMs = 1000L, ownerGateRequired = false)
        assertEquals(0, cb.pendingVerifyRequests.size)
        assertEquals(1, cb.startEvents.size)
        assertEquals(3, cb.liveChunks.size)

        feedSilence(gate, t, durationMs = 520L, ownerGateRequired = false)
        assertEquals(1, cb.endEvents.size)
        assertEquals(VoiceProtectionGate.Phase.IDLE, gate.phase)
    }

    @Test
    fun `calm soft speech confirmed by Silero VAD is never ignored`() {
        val cb = RecordingCallbacks()
        val gate = VoiceProtectionGate(cb)

        var t = 1000L
        t = feedSilence(gate, t, durationMs = 100L, ownerGateRequired = true)
        // Calm voice after hardware NS + GTCRN often has low RMS (0.008f) while Silero VAD = true
        t = feedSpeechFrames(gate, count = 16, startMs = t, amplitude = 0.008f, ownerGateRequired = true)

        assertEquals(1, cb.pendingVerifyRequests.size)
        val (token, _) = cb.pendingVerifyRequests.first()
        gate.submitVerificationResult(
            turnToken = token,
            match = VoiceMatchResult(
                isMatch = true,
                distance = 0.44f,
                similarityPercent = 56,
                threshold = 0.70f,
                hasExtractedVector = true,
                identifiedSpeaker = "owner"
            ),
            isSpeakerCurrentlyActive = false
        )

        assertEquals(1, cb.startEvents.size)
        feedSilence(gate, t, durationMs = 520L, ownerGateRequired = true)
        assertEquals(1, cb.endEvents.size)
    }
}
