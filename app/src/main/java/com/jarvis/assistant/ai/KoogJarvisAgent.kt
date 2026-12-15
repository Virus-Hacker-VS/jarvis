package com.jarvis.assistant.ai

import android.content.Context
import android.util.Log
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.prompt.executor.clients.google.GoogleModels
import ai.koog.prompt.executor.llms.all.simpleGoogleAIExecutor
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.accessibility.UiAutomatorBridge
import com.jarvis.assistant.privilege.PrivilegeManager
import com.jarvis.assistant.vision.ScreenVisionEngine
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * JetBrains Koog (`ai.koog:koog-agents`) autonomous Kotlin tool-calling agent
 * wired directly into JARVIS Accessibility, ML Kit/OpenCV Screen Vision,
 * LibSU/Shizuku privileged shell, and ObjectBox Vector Memory.
 */
object KoogJarvisAgent {

    private const val TAG = "KoogJarvisAgent"

    class JarvisKoogTools(private val context: Context) : ToolSet {

        @Tool
        @LLMDescription("Inspects active Android screen windows and accessibility elements.")
        suspend fun inspectActiveScreen(): String =
            VisualTaskOrchestrator.getInstance().inspectScreen(waitForContent = false)

        @Tool
        @LLMDescription("Runs on-device ML Kit + OpenCV OCR over the current phone screen.")
        suspend fun scanScreenTextOcr(): String {
            val report = ScreenVisionEngine.scanCurrentScreenOcr()
                ?: return "Screen OCR unavailable (Accessibility Service must be enabled on Android 11+)."
            return buildString {
                appendLine("Screen ${report.width}x${report.height} (OpenCV=${report.openCvEnhanced}):")
                append(report.fullText.ifBlank { "No text found." })
            }
        }

        @Tool
        @LLMDescription("Taps an element by visible label, or falls back to ML Kit OCR coordinates.")
        suspend fun tapUiTarget(
            @LLMDescription("Visible button label or text on screen") targetLabel: String
        ): String {
            val res = VisualTaskOrchestrator.getInstance().handleClick(targetName = targetLabel)
            if (res.success) return res.message
            val ocr = ScreenVisionEngine.findBestOcrTarget(targetLabel)
            val svc = JarvisAccessibilityService.instance
            if (ocr != null && svc != null && svc.dispatchTapGesture(ocr.centerX, ocr.centerY)) {
                return "Tapped OCR text '${ocr.text}' at (${ocr.centerX.toInt()}, ${ocr.centerY.toInt()})"
            }
            return "Could not tap '$targetLabel': ${res.message}"
        }

        @Tool
        @LLMDescription("Searches JARVIS ObjectBox HNSW Vector DB memories semantically.")
        suspend fun searchMemoriesSemantic(
            @LLMDescription("Natural language query to search personal memories") query: String
        ): String {
            val hits = JarvisApp.instance.memoryRepository.semanticRecall(query, limit = 5)
            return if (hits.isEmpty()) "No relevant memories found."
            else hits.joinToString("\n") { "- [${it.category}] ${it.rawText}" }
        }

        @Tool
        @LLMDescription("Dumps privileged UIAutomator hierarchy when Root or Shizuku is active.")
        suspend fun inspectPrivilegedUiTree(): String {
            val nodes = UiAutomatorBridge.dumpPrivilegedHierarchy()
            return if (nodes.isEmpty()) {
                "Privileged UI dump unavailable (${PrivilegeManager.status.value.summary})"
            } else {
                nodes.take(25).joinToString("\n") {
                    "${it.primaryLabel} [${it.boundsLeft},${it.boundsTop},${it.boundsRight},${it.boundsBottom}] clickable=${it.clickable}"
                }
            }
        }
    }

    suspend fun runTask(
        context: Context,
        apiKey: String,
        goal: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(apiKey.isNotBlank()) { "Gemini API key required for Koog agent execution" }
            val executor = simpleGoogleAIExecutor(apiKey.trim())
            val tools = JarvisKoogTools(context.applicationContext)
            val registry = ToolRegistry.builder().tools(tools).build()
            val agent = AIAgent.builder()
                .promptExecutor(executor)
                .llmModel(GoogleModels.Gemini2_5Flash)
                .systemPrompt(
                    "You are JARVIS, an autonomous Android AI assistant. " +
                        "Inspect screens, run OCR, recall ObjectBox vector memories, and perform verified Accessibility actions cleanly."
                )
                .toolRegistry(registry)
                .build()
            try {
                agent.run(goal)
            } finally {
                runCatching { executor.close() }
                runCatching { agent.close() }
            }
        }.onFailure {
            Log.w(TAG, "Koog AIAgent failed: ${it.message}")
        }
    }
}
