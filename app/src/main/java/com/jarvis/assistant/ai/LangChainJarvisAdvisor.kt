package com.jarvis.assistant.ai

import android.content.Context
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.privilege.PrivilegeManager
import com.jarvis.assistant.vision.ScreenVisionEngine
import dev.langchain4j.agent.tool.P
import dev.langchain4j.agent.tool.Tool
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.SystemMessage
import dev.langchain4j.data.message.UserMessage
import dev.langchain4j.model.chat.ChatModel
import dev.langchain4j.model.chat.request.ChatRequest
import dev.langchain4j.model.chat.response.ChatResponse
import dev.langchain4j.service.AiServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Android-safe **LangChain4j** `ChatModel` adapter backed by Google GenAI SDK / MediaPipe,
 * paired with `@Tool`-annotated JARVIS Accessibility, Vision OCR, Root/Shizuku, and
 * ObjectBox Vector Memory tools via `AiServices`.
 */
object LangChainJarvisAdvisor {

    class JarvisDeviceToolBox(private val context: Context) {

        @Tool("Reads visible text currently shown on the user's phone screen using ML Kit + OpenCV OCR.")
        fun readScreenOcr(): String = runBlocking {
            ScreenVisionEngine.scanCurrentScreenOcr()?.fullText?.ifBlank { "No text detected on screen." }
                ?: "Accessibility screen capture unavailable."
        }

        @Tool("Searches the user's personal JARVIS ObjectBox semantic vector memory for saved facts.")
        fun searchVectorMemory(@P("Semantic query to recall") query: String): String = runBlocking {
            val hits = JarvisApp.instance.memoryRepository.semanticRecall(query, limit = 5)
            if (hits.isEmpty()) "No matching memories."
            else hits.joinToString("\n") { "- [${it.category}] ${it.rawText}" }
        }

        @Tool("Checks active Root/Shizuku privilege mode for device diagnostics.")
        fun getPrivilegeStatus(): String = PrivilegeManager.status.value.summary
    }

    private class GenAiBackedChatModel(
        private val context: Context,
        private val apiKey: String,
        private val modelName: String
    ) : ChatModel {
        override fun doChat(request: ChatRequest): ChatResponse {
            val sysText = request.messages()
                .filterIsInstance<SystemMessage>()
                .joinToString("\n") { it.text() }
                .takeIf { it.isNotBlank() }

            val userPrompt = request.messages().joinToString("\n") { msg ->
                when (msg) {
                    is UserMessage -> "User: ${msg.singleText()}"
                    is AiMessage -> "Assistant: ${msg.text()}"
                    else -> msg.toString()
                }
            }

            val reply = runBlocking {
                if (apiKey.isNotBlank()) {
                    GenAiSdkClient.generateText(
                        apiKey = apiKey,
                        prompt = userPrompt,
                        model = modelName,
                        systemInstruction = sysText
                    ).getOrElse {
                        MediaPipeLlmEngine.generateOffline(context, userPrompt).getOrElse {
                            "LangChain4j error: ${it.message}"
                        }
                    }
                } else {
                    MediaPipeLlmEngine.generateOffline(context, userPrompt).getOrElse {
                        "Set a Gemini API key or load an offline MediaPipe model."
                    }
                }
            }
            return ChatResponse.builder()
                .aiMessage(AiMessage.from(reply))
                .build()
        }
    }

    interface AdvisorContract {
        fun answer(question: String): String
    }

    suspend fun askWithTools(
        context: Context,
        apiKey: String,
        question: String,
        modelName: String = "gemini-2.5-flash"
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val chatModel = GenAiBackedChatModel(context.applicationContext, apiKey, modelName)
            val advisor = AiServices.builder(AdvisorContract::class.java)
                .chatModel(chatModel)
                .systemMessage("You are JARVIS. Use your device tools when helpful, and respond clearly and concisely.")
                .tools(JarvisDeviceToolBox(context.applicationContext))
                .build()
            advisor.answer(question)
        }
    }
}
