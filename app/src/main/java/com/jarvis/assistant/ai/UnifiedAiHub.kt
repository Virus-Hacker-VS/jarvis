package com.jarvis.assistant.ai

import android.content.Context
import com.jarvis.assistant.automation.accessibility.UiAutomatorBridge
import com.jarvis.assistant.data.memory.ObjectBoxManager
import com.jarvis.assistant.privilege.PrivilegeManager
import com.jarvis.assistant.vision.ScreenVisionEngine

/**
 * Unified orchestrator exposing JARVIS's AI, Agent, Vision, Privilege, and Memory stack
 * across Google GenAI SDK, JetBrains Koog, LangChain4j, LangGraph4j, MediaPipe GenAI,
 * LiteRT, ML Kit OCR, OpenCV, UIAutomator 2.4, LibSU, HiddenApiBypass, Ktor, Room, and ObjectBox.
 */
object UnifiedAiHub {

    suspend fun runAutonomousGoal(
        context: Context,
        apiKey: String,
        goal: String,
        useKoogAgent: Boolean = false
    ): Result<String> {
        return if (useKoogAgent && apiKey.isNotBlank()) {
            KoogJarvisAgent.runTask(context, apiKey, goal)
                .recoverCatching {
                    LangGraphTaskWorkflow.runGoalWorkflow(context, apiKey, goal).getOrThrow()
                }
        } else {
            LangGraphTaskWorkflow.runGoalWorkflow(context, apiKey, goal)
        }
    }

    suspend fun askSmartAdvisor(
        context: Context,
        apiKey: String,
        question: String
    ): Result<String> {
        return LangChainJarvisAdvisor.askWithTools(context, apiKey, question)
    }

    suspend fun diagnosticReport(context: Context): String {
        val openCv = ScreenVisionEngine.ensureOpenCvLoaded()
        val vectorCount = ObjectBoxManager.indexCount()
        val priv = PrivilegeManager.status.value.summary
        val liteRt = LiteRtRuntime.diagnosticSummary(context)
        val mp = MediaPipeLlmEngine.statusSummary(context)
        val uia = UiAutomatorBridge.sdkVersionSummary()
        val oboe = com.jarvis.assistant.audio.OboeAudioEngine.probeHardwareSummary()
        val hiddenApi = com.jarvis.assistant.privilege.HiddenApiHelper.diagnosticStatus()

        return buildString {
            appendLine("JARVIS Next-Gen Engine Stack:")
            appendLine("• AI Frameworks: Google GenAI SDK 2.9, Koog 1.4, LangChain4j 1.25, LangGraph4j 1.9")
            appendLine("• Offline AI: $mp | $liteRt")
            appendLine("• Vision: OpenCV 5.1 (native=$openCv) + ML Kit Text Recognition 16")
            appendLine("• Audio: $oboe | Silero VAD Gate 2.0.10")
            appendLine("• Automation: $uia | LibSU + $hiddenApi ($priv) | LibXposed API 102 | WorkManager 2.12")
            appendLine("• Memory & Net: Ktor 3.3 + Kotlinx Serialization + Room 2.8.5 + ObjectBox Vector DB ($vectorCount vectors)")
        }.trim()
    }
}
