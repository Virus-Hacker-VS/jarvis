package com.jarvis.assistant.ai

import com.jarvis.assistant.automation.accessibility.UiAutomatorBridge
import com.jarvis.assistant.data.memory.ObjectBoxManager
import com.jarvis.assistant.network.KtorNetworkClient
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NextGenStackUnitTest {

    @Serializable
    private data class SamplePayload(val name: String, val score: Int)

    @Test
    fun `local semantic vector embeddings preserve relatedness`() {
        val v1 = ObjectBoxManager.computeLocalEmbedding("Mera favourite song Tere aage fike fike hai")
        val v2 = ObjectBoxManager.computeLocalEmbedding("favorite song Tere aage")
        val v3 = ObjectBoxManager.computeLocalEmbedding("database migration docker kubernetes server")

        assertEquals(384, v1.size)
        val simRelated = ObjectBoxManager.cosineSimilarity(v1, v2)
        val simUnrelated = ObjectBoxManager.cosineSimilarity(v1, v3)
        assertTrue("Expected related similarity ($simRelated) > unrelated ($simUnrelated)", simRelated > simUnrelated)
    }

    @Test
    fun `uiAutomator xml parser extracts clickable bounds accurately`() {
        val sampleXml = """
            <hierarchy rotation="0">
              <node index="0" text="" resource-id="" class="android.widget.FrameLayout" bounds="[0,0][1080,2400]" clickable="false" enabled="true">
                <node index="1" text="Connect VPN" resource-id="com.app:id/btn_connect" class="android.widget.Button" content-desc="Connect VPN" bounds="[100,500][500,620]" clickable="true" enabled="true" />
              </node>
            </hierarchy>
        """.trimIndent()

        val nodes = UiAutomatorBridge.parseUiAutomatorXml(sampleXml)
        assertEquals(1, nodes.size)
        val hit = UiAutomatorBridge.findBestPrivilegedNode(nodes, "connect vpn")
        assertNotNull(hit)
        assertEquals(300, hit!!.centerX)
        assertEquals(560, hit.centerY)
    }

    @Test
    fun `ktor kotlinx serialization json roundtrip works cleanly`() {
        val original = SamplePayload("JARVIS", 158)
        val encoded = KtorNetworkClient.json.encodeToString(original)
        val decoded = KtorNetworkClient.json.decodeFromString<SamplePayload>(encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun `structured OCR hint extraction extracts otp urls and emails`() {
        val sample = "Login OTP 482910 for user@example.com at https://jarvis.local/verify."
        val hints = com.jarvis.assistant.vision.ScreenVisionEngine.extractStructuredHints(sample)
        assertEquals(listOf("https://jarvis.local/verify"), hints.urls)
        assertEquals(listOf("user@example.com"), hints.emails)
        assertEquals(listOf("482910"), hints.otps)
    }

    @Test
    fun `all required AI, Vision, Automation and Memory SDK classes resolve`() {
        val requiredClasses = listOf(
            "com.google.genai.Client",
            "ai.koog.agents.core.agent.AIAgent",
            "dev.langchain4j.service.AiServices",
            "org.bsc.langgraph4j.StateGraph",
            "com.google.mediapipe.tasks.genai.llminference.LlmInference",
            "com.google.ai.edge.litert.CompiledModel",
            "com.google.mlkit.vision.text.TextRecognition",
            "androidx.test.uiautomator.UiDevice",
            "org.opencv.android.OpenCVLoader",
            "org.lsposed.hiddenapibypass.HiddenApiBypass",
            "com.topjohnwu.superuser.Shell",
            "io.ktor.client.HttpClient",
            "kotlinx.serialization.json.Json",
            "androidx.room.RoomDatabase",
            "io.objectbox.annotation.HnswIndex",
            "com.konovalov.vad.silero.VadSilero",
            "androidx.work.WorkManager"
        )
        requiredClasses.forEach { fqcn ->
            Class.forName(fqcn, false, this::class.java.classLoader)
        }
        assertEquals(1024, com.jarvis.assistant.audio.VadSpeechGate.FRAME_BYTES_512)
    }
}
