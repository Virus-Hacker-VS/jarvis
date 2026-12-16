package com.jarvis.assistant.audio

import android.util.Log
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlin.math.sqrt

data class VoiceMatchResult(
    val isMatch: Boolean,
    val distance: Float,
    val similarityPercent: Int,
    val threshold: Float,
    val hasExtractedVector: Boolean = true,
    val identifiedSpeaker: String = "",
)

/**
 * Owner Voice Verification & Speaker Identification powered by Sherpa-ONNX:
 * - GTCRN Speech Enhancement (removes background noise)
 * - Silero VAD (extracts voiced speech frames)
 * - 3DSpeaker ERes2Net VoxCeleb 16k (`SpeakerEmbeddingExtractor`)
 * - `SpeakerEmbeddingManager` for multi-speaker verification & identification
 */
object OwnerVoiceManager {
    private const val TAG = "OwnerVoiceManager"

    // Cosine distance (1.0 - cosine_similarity) thresholds for 192-d 3DSpeaker ERes2Net embeddings.
    // Same speaker typically scores cosSim 0.38..0.85 (distance 0.15..0.62); strangers > 0.78.
    const val DEFAULT_THRESHOLD = 0.70f
    const val STRICT_THRESHOLD = 0.62f
    const val RELAXED_THRESHOLD = 0.78f

    /**
     * Calculates cosine distance in [0.0, 2.0]: 1.0 - dot(norm(v1), norm(v2)).
     */
    fun calculateCosineDistance(v1: FloatArray, v2: FloatArray): Float {
        if (v1.isEmpty() || v2.isEmpty() || v1.size != v2.size) return 1.0f

        var dot = 0.0
        var norm1 = 0.0
        var norm2 = 0.0

        for (i in v1.indices) {
            val a = v1[i].toDouble()
            val b = v2[i].toDouble()
            dot += a * b
            norm1 += a * a
            norm2 += b * b
        }

        val denom = sqrt(norm1) * sqrt(norm2)
        if (denom <= 1e-9) return 1.0f

        val cosSim = (dot / denom).coerceIn(-1.0, 1.0)
        return (1.0 - cosSim).toFloat()
    }

    /**
     * Computes L2-normalized mean centroid of enrolled speaker embeddings.
     */
    fun averageVectors(vectors: List<FloatArray>): FloatArray? {
        if (vectors.isEmpty()) return null
        val dim = vectors[0].size
        if (dim == 0) return null

        val avg = FloatArray(dim)
        var count = 0
        for (vec in vectors) {
            if (vec.size == dim) {
                for (i in 0 until dim) {
                    avg[i] += vec[i]
                }
                count++
            }
        }
        if (count == 0) return null

        var normSq = 0.0
        for (i in 0 until dim) {
            avg[i] /= count.toFloat()
            normSq += avg[i] * avg[i]
        }
        val norm = sqrt(normSq).toFloat()
        if (norm > 1e-6f) {
            for (i in 0 until dim) {
                avg[i] /= norm
            }
        }
        return avg
    }

    /**
     * Extracts a 192-d Sherpa-ONNX speaker embedding from raw 16kHz PCM16 audio.
     * Pass [alreadyDenoised] = true for live AudioRecord streams that already ran
     * GTCRN + Silero VAD to skip redundant denoising and respond in ~45ms.
     */
    fun extractSpeakerVector(pcmBytes: ByteArray, alreadyDenoised: Boolean = false): FloatArray? {
        if (!SherpaOnnxManager.isSpeakerModelReady) {
            Log.w(TAG, "Sherpa speaker model not ready yet")
            return null
        }
        if (pcmBytes.size < 3200) return null
        return if (alreadyDenoised) {
            SherpaOnnxManager.computeFastSpeakerEmbedding(pcmBytes)
        } else {
            SherpaOnnxManager.computeSpeakerEmbedding(pcmBytes)
        }
    }

    fun hasCompatibleOwnerProfile(prefs: AppPreferences): Boolean {
        val master = prefs.getOwnerVoiceProfile() ?: return false
        return master.isNotEmpty() && master.size == SherpaOnnxManager.speakerEmbeddingDim
    }

    /**
     * Verifies a pre-extracted speaker embedding against enrolled owner embeddings and
     * Sherpa's [SpeakerEmbeddingManager] for owner authentication & identification.
     */
    fun verifySpeakerVector(currentVector: FloatArray, prefs: AppPreferences): VoiceMatchResult {
        val threshold = prefs.ownerVoiceThreshold
        if (!prefs.isOwnerVoiceEnabled || !prefs.hasOwnerVoiceProfile()) {
            return VoiceMatchResult(isMatch = true, distance = 0.0f, similarityPercent = 100, threshold = threshold)
        }

        val masterProfile = prefs.getOwnerVoiceProfile()
        val individualSamples = prefs.getOwnerVoiceSamples()

        val compatibleSamples = individualSamples.filter { it.size == currentVector.size }
        val compatibleMaster = masterProfile?.takeIf { it.size == currentVector.size }

        if (compatibleMaster == null && compatibleSamples.isEmpty()) {
            Log.w(
                TAG,
                "Stored owner profile dim (${masterProfile?.size ?: 0}) != Sherpa embedding dim (${currentVector.size}); re-enrollment needed"
            )
            return VoiceMatchResult(
                isMatch = false,
                distance = 1.0f,
                similarityPercent = 0,
                threshold = threshold,
                hasExtractedVector = false,
            )
        }

        val distances = mutableListOf<Float>()
        if (compatibleMaster != null) {
            distances.add(calculateCosineDistance(compatibleMaster, currentVector))
        }
        for (sampleVec in compatibleSamples) {
            distances.add(calculateCosineDistance(sampleVec, currentVector))
        }

        val minDistance = distances.minOrNull() ?: 1.0f
        val minSimilarity = (1.0f - threshold).coerceIn(0.05f, 0.95f)
        val managerVerified = SherpaOnnxManager.verifyNamedSpeaker(
            SherpaOnnxManager.OWNER_SPEAKER_NAME,
            currentVector,
            minSimilarity,
        )
        val identified = SherpaOnnxManager.identifySpeaker(currentVector, minSimilarity)

        val simPercent = (((1.0f - minDistance).coerceIn(0f, 1f)) * 100f).toInt()
        val isMatch = (minDistance <= threshold) || managerVerified

        Log.d(
            TAG,
            "Voice check: minDist=${"%.3f".format(minDistance)} (thr=$threshold), mgrVerified=$managerVerified, speaker='$identified', sim=$simPercent%, match=$isMatch"
        )

        return VoiceMatchResult(
            isMatch = isMatch,
            distance = minDistance,
            similarityPercent = simPercent,
            threshold = threshold,
            hasExtractedVector = true,
            identifiedSpeaker = identified,
        )
    }

    /**
     * Verifies raw 16 kHz PCM16 audio against enrolled owner profile.
     */
    fun verifySpeakerAudio(
        pcmBytes: ByteArray,
        prefs: AppPreferences,
        alreadyDenoised: Boolean = false
    ): VoiceMatchResult {
        val threshold = prefs.ownerVoiceThreshold
        if (!prefs.isOwnerVoiceEnabled || !prefs.hasOwnerVoiceProfile()) {
            return VoiceMatchResult(isMatch = true, distance = 0.0f, similarityPercent = 100, threshold = threshold)
        }

        val currentVector = extractSpeakerVector(pcmBytes, alreadyDenoised = alreadyDenoised)
        if (currentVector == null) {
            Log.w(TAG, "Could not extract speaker vector from ${pcmBytes.size} bytes")
            return VoiceMatchResult(
                isMatch = false,
                distance = 1.0f,
                similarityPercent = 0,
                threshold = threshold,
                hasExtractedVector = false,
            )
        }

        return verifySpeakerVector(currentVector, prefs)
    }
}
