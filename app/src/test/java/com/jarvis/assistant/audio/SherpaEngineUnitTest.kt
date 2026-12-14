package com.jarvis.assistant.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SherpaEngineUnitTest {

    @Test
    fun normalizeKeyword_stripsPrefixAndNormalizesSpaces() {
        assertEquals("hey jarvis", SherpaWakeEngine.normalizeKeyword("@HEY_JARVIS"))
        assertEquals("wake up jarvis", SherpaWakeEngine.normalizeKeyword("@WAKE_UP_JARVIS"))
        assertEquals("jarvis", SherpaWakeEngine.normalizeKeyword("  JARVIS  "))
    }

    @Test
    fun cosineDistance_identicalAndOrthogonalVectors() {
        val v1 = floatArrayOf(1f, 0f, 0f)
        val v2 = floatArrayOf(1f, 0f, 0f)
        val v3 = floatArrayOf(0f, 1f, 0f)

        assertEquals(0.0f, OwnerVoiceManager.calculateCosineDistance(v1, v2), 1e-4f)
        assertEquals(1.0f, OwnerVoiceManager.calculateCosineDistance(v1, v3), 1e-4f)
    }

    @Test
    fun averageVectors_normalizesCentroidToUnitLength() {
        val avg = OwnerVoiceManager.averageVectors(
            listOf(
                floatArrayOf(1f, 0f, 0f),
                floatArrayOf(0f, 1f, 0f)
            )
        )
        assertNotNull(avg)
        assertEquals(3, avg!!.size)
        val expected = 0.70710677f
        assertEquals(expected, avg[0], 1e-3f)
        assertEquals(expected, avg[1], 1e-3f)
        assertEquals(0f, avg[2], 1e-4f)
    }

    @Test
    fun pcm16FloatConversion_preservesPolarityAndBounds() {
        val floats = floatArrayOf(0f, 0.5f, -0.5f, 1.0f, -1.0f)
        val pcm = SherpaOnnxManager.floatArrayToPcm16(floats)
        val restored = SherpaOnnxManager.pcm16ToFloatArray(pcm)
        assertEquals(floats.size, restored.size)
        for (i in floats.indices) {
            assertTrue(kotlin.math.abs(floats[i] - restored[i]) < 0.002f)
        }
        assertArrayEquals(intArrayOf(10), intArrayOf(pcm.size))
    }
}
