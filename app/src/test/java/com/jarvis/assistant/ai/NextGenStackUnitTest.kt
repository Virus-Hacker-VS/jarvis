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

    @Test
    fun `signer comparison detects package conflicts accurately`() {
        val certA = "D1:F7:D4:5A:9A:41:53:D3:BD:16:59:A0:2E:C6:E7:72:11:DE:EF:D2:A4:4B:48:08:68:77:80:63:70:8B:31:D1"
        val certANormalized = "d1f7d45a9a4153d3bd1659a02ec6e77211deefd2a44b480868778063708b31d1"
        val certB = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"

        assertTrue(!com.jarvis.assistant.util.AppUpdateManager.haveDisjointSigners(listOf(certA), listOf(certANormalized)))
        assertTrue(com.jarvis.assistant.util.AppUpdateManager.haveDisjointSigners(listOf(certA), listOf(certB)))
        assertTrue(!com.jarvis.assistant.util.AppUpdateManager.haveDisjointSigners(emptyList(), listOf(certB)))
        assertTrue(!com.jarvis.assistant.util.AppUpdateManager.haveDisjointSigners(listOf(certA), emptyList()))
    }
}
