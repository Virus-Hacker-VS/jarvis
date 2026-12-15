package com.jarvis.assistant.ai

import android.content.Context
import android.util.Log
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.automation.accessibility.UiAutomatorBridge
import com.jarvis.assistant.vision.ScreenVisionEngine
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.bsc.langgraph4j.CompileConfig
import org.bsc.langgraph4j.StateGraph
import org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async
import org.bsc.langgraph4j.action.AsyncNodeAction.node_async
import org.bsc.langgraph4j.checkpoint.MemorySaver
import org.bsc.langgraph4j.state.AgentState
import org.json.JSONObject

class AutomationWorkflowState(initData: Map<String, Any>) : AgentState(initData) {
    val goal: String get() = value<String>("goal").orElse("")
    val stepIndex: Int get() = value<Int>("stepIndex").orElse(0)
    val maxSteps: Int get() = value<Int>("maxSteps").orElse(3)
    val screenSummary: String get() = value<String>("screenSummary").orElse("")
    val ocrSummary: String get() = value<String>("ocrSummary").orElse("")
    val plannedActionJson: String get() = value<String>("plannedActionJson").orElse("")
    val lastResult: String get() = value<String>("lastResult").orElse("")
    val done: Boolean get() = value<Boolean>("done").orElse(false)
}

/**
 * Stateful multi-step Android UI automation graph built on **LangGraph4j**.
 * Executes an Observe (Accessibility + OCR + UIAutomator) -> Plan (GenAI/Offline) -> Act -> Verify loop
 * with MemorySaver checkpoints so interrupted flows can recover cleanly.
 */
object LangGraphTaskWorkflow {

    private const val TAG = "LangGraphTaskWorkflow"

    suspend fun runGoalWorkflow(
        context: Context,
        apiKey: String,
        goal: String,
        model: String = "gemini-2.5-flash",
        maxSteps: Int = 3
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val orchestrator = VisualTaskOrchestrator.getInstance()
            val graph = StateGraph(::AutomationWorkflowState)

            graph.addNode("observe", node_async { state ->
                runBlocking {
                    val accessibilitySummary = orchestrator.inspectScreen(waitForContent = false)
                    val ocr = ScreenVisionEngine.scanCurrentScreenOcr()
                    val ocrSnippet = ocr?.fullText?.take(700).orEmpty()
                    val privilegedHint = if (accessibilitySummary.contains("unavailable", true)) {
                        UiAutomatorBridge.dumpPrivilegedHierarchy()
                            .take(12)
                            .joinToString("; ") { "${it.primaryLabel}(${it.centerX},${it.centerY})" }
                    } else {
                        ""
                    }
                    mapOf(
                        "screenSummary" to listOf(accessibilitySummary.take(1200), privilegedHint)
                            .filter { it.isNotBlank() }
                            .joinToString("\nPrivileged Tree: "),
                        "ocrSummary" to ocrSnippet
                    )
                }
            })

            graph.addNode("plan", node_async { state ->
                runBlocking {
                    val prompt = """
                        You are JARVIS Android Accessibility Action Planner.
                        Goal: ${state.goal}
                        Step: ${state.stepIndex + 1} of ${state.maxSteps}
                        Previous Result: ${state.lastResult.ifBlank { "none" }}
                        Accessibility Screen:
                        ${state.screenSummary}
                        On-Screen OCR Text:
                        ${state.ocrSummary.ifBlank { "none" }}

                        Return STRICT JSON only with one next action:
                        {"action":"click|type|scroll|back|home|done","target":"label or id","text":"if type","direction":"down|up","reason":"short reason"}
                    """.trimIndent()

                    val rawPlan = if (apiKey.isNotBlank()) {
                        GenAiSdkClient.generateText(apiKey, prompt, model = model, temperature = 0.1f)
                            .getOrElse { MediaPipeLlmEngine.generateOffline(context, prompt).getOrElse { "" } }
                    } else {
                        MediaPipeLlmEngine.generateOffline(context, prompt).getOrElse { "" }
                    }
                    mapOf("plannedActionJson" to rawPlan)
                }
            })

            graph.addNode("act", node_async { state ->
                runBlocking {
                    val nextStep = state.stepIndex + 1
                    val jsonMatch = Regex("""\{[\s\S]*\}""").find(state.plannedActionJson)?.value
                    if (jsonMatch == null) {
                        return@runBlocking mapOf(
                            "stepIndex" to nextStep,
                            "done" to true,
                            "lastResult" to (state.plannedActionJson.ifBlank { "Observation collected; no runnable JSON action returned." })
                        )
                    }
                    val obj = JSONObject(jsonMatch)
                    val action = obj.optString("action", "done").lowercase()
                    val target = obj.optString("target", "").trim()
                    val text = obj.optString("text", "")
                    val dir = obj.optString("direction", "down")
                    val reason = obj.optString("reason", "")

                    var isDone = false
                    val resultText = when (action) {
                        "done" -> {
                            isDone = true
                            "Goal completed: $reason"
                        }
                        "click" -> {
                            val res = orchestrator.handleClick(targetName = target, taskGoal = state.goal)
                            if (res.success) {
                                "Clicked '$target': ${res.message}"
                            } else {
                                // OCR fallback tap via ML Kit + OpenCV
                                val ocrHit = ScreenVisionEngine.findBestOcrTarget(target)
                                val svc = JarvisAccessibilityService.instance
                                if (ocrHit != null && svc != null && svc.dispatchTapGesture(ocrHit.centerX, ocrHit.centerY)) {
                                    "Tapped OCR match '${ocrHit.text}' at (${ocrHit.centerX.toInt()},${ocrHit.centerY.toInt()})"
                                } else {
                                    "Click failed for '$target': ${res.message}"
                                }
                            }
                        }
                        "type" -> {
                            val res = orchestrator.handleType(text = text, targetInputName = target.ifBlank { null })
                            res.message
                        }
                        "scroll" -> orchestrator.handleScroll(dir).message
                        "back", "home", "recents" -> orchestrator.handleKey(action).message
                        else -> {
                            isDone = true
                            "Finished workflow ($reason)"
                        }
                    }

                    mapOf(
                        "stepIndex" to nextStep,
                        "done" to (isDone || nextStep >= state.maxSteps),
                        "lastResult" to resultText
                    )
                }
            })

            graph.addEdge(StateGraph.START, "observe")
            graph.addEdge("observe", "plan")
            graph.addEdge("plan", "act")
            graph.addConditionalEdges(
                "act",
                edge_async { state -> if (state.done || state.stepIndex >= state.maxSteps) "end" else "continue" },
                mapOf("continue" to "observe", "end" to StateGraph.END)
            )

            val compiled = graph.compile(
                CompileConfig.builder()
                    .checkpointSaver(MemorySaver())
                    .build()
            )
            val finalStateOpt = compiled.invoke(
                mapOf(
                    "goal" to goal,
                    "stepIndex" to 0,
                    "maxSteps" to maxSteps.coerceIn(1, 5),
                    "done" to false
                )
            )
            val finalState = finalStateOpt.orElse(null)
                ?: return@runCatching "LangGraph4j workflow did not return a state."
            Log.i(TAG, "LangGraph4j finished in ${finalState.stepIndex} steps: ${finalState.lastResult}")
            finalState.lastResult.ifBlank { finalState.screenSummary.take(400) }
        }
    }
}
