package com.jarvis.assistant.notifications

import com.jarvis.assistant.data.model.GeminiConstants
import com.jarvis.assistant.network.GeminiTextClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoReplyUnitTest {

    @Test
    fun candidateModels_skipsLiveAudioModelsAndIncludesStandardTextModels() {
        val candidates = GeminiTextClient.candidateModels(GeminiConstants.MODEL_3_1_FLASH)
        assertFalse(candidates.any { it.contains("live", ignoreCase = true) })
        assertTrue(candidates.first() == "gemini-2.5-flash")
        assertTrue(candidates.contains("gemini-2.5-flash-lite"))
        assertTrue(candidates.contains("gemini-2.0-flash"))
    }

    @Test
    fun sanitizeGeneratedReply_removesQuotesAndSpeakerPrefix() {
        assertEquals(
            "Haan bhai, sab badhiya hai! Tu bata kya chal raha hai?",
            GeminiTextClient.sanitizeGeneratedReply("  \"Me: Haan bhai, sab badhiya hai! Tu bata kya chal raha hai?\"  ")
        )
        assertEquals(
            "Ok cool, shaam ko milte hain.",
            GeminiTextClient.sanitizeGeneratedReply("JARVIS: \"Ok cool, shaam ko milte hain.\"")
        )
        assertNull(GeminiTextClient.sanitizeGeneratedReply("   "))
    }

    @Test
    fun buildSystemInstruction_enforcesNaturalMessageAwareReplyStyle() {
        val prompt = GeminiTextClient.buildSystemInstruction(
            ownerName = "Vikas",
            preferredLanguage = "Auto",
            personality = GeminiConstants.PERSONALITY_ASSISTANT,
            nowLabel = "Mon, 14 Dec 2026, 06:10 PM"
        )
        assertTrue(prompt.contains("Vikas"))
        assertTrue(prompt.contains("real human"))
        assertTrue(prompt.contains("Mon, 14 Dec 2026"))
    }

    @Test
    fun notificationFilters_skipGenericAndSensitiveMessages() {
        assertTrue(AutoReplyManager.isGenericText("2 new messages"))
        assertTrue(AutoReplyManager.isGenericText("Photo"))
        assertFalse(AutoReplyManager.isGenericText("Kal kitne baje milna hai?"))

        assertTrue(AutoReplyManager.looksSensitive("Your OTP is 482910"))
        assertTrue(AutoReplyManager.looksSensitive("Verification code: 9123"))
        assertFalse(AutoReplyManager.looksSensitive("Bhai aaj class aoge kya?"))
    }
}
