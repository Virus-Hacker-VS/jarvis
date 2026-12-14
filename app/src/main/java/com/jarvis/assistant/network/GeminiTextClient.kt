package com.jarvis.assistant.network

import android.content.Context
import android.util.Log
import com.jarvis.assistant.JarvisApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Small text-only Gemini client used by the auto-reply pipeline. The Live API
 * already owns the voice session; this client makes independent one-shot calls
 * so notifications can be answered without opening a microphone session.
 */
object GeminiTextClient {
    private const val TAG = "GeminiTextClient"
    private const val ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/models/"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    suspend fun generateReply(
        context: Context,
        appName: String,
        sender: String,
        message: String
    ): String? = withContext(Dispatchers.IO) {
        val prefs = JarvisApp.instance.preferences
        val apiKey = prefs.apiKey
        if (apiKey.isBlank()) {
            Log.w(TAG, "Auto-reply skipped: Gemini API key is not configured")
            return@withContext null
        }

        val prompt = buildString {
            appendLine("You are JARVIS, the personal assistant of ${prefs.userName}.")
            appendLine("Write ONE short reply to an incoming $appName message.")
            appendLine("Sender: $sender")
            appendLine("Message: \"$message\"")
            appendLine()
            appendLine("Rules:")
            appendLine("- Reply in the same language as the message (Hindi, English, Hinglish, or another Indian language).")
            appendLine("- Keep it natural and human, 1-2 short sentences. No markdown, no quotation marks.")
            appendLine("- Never mention that you are an AI or a bot unless the sender directly asks.")
            appendLine("- If the sender asks for money, OTP, passwords, or private account details, politely say you will check and reply later.")
            appendLine("- If it is a greeting, reply warmly. If it is a question, answer briefly and helpfully.")
            appendLine("- Output only the final reply text, nothing else.")
        }

        for (model in candidateModels(prefs.aiModel)) {
            val reply = requestReply(model, prompt, apiKey)
            if (!reply.isNullOrBlank()) return@withContext reply
        }
        Log.w(TAG, "Auto-reply generation failed for every candidate model")
        null
    }

    private fun candidateModels(configuredModel: String): List<String> {
        val liveModel = configuredModel
            .removePrefix("models/")
            .removeSuffix("-live-preview")
            .removeSuffix("-live")
            .removeSuffix("-agent")
        val models = linkedSetOf<String>()
        if (liveModel.matches(Regex("^gemini-[a-z0-9.\\-]+$"))) {
            models.add(liveModel)
        }
        models.add("gemini-2.5-flash")
        models.add("gemini-2.0-flash")
        models.add("gemini-1.5-flash")
        return models.toList()
    }

    private fun requestReply(model: String, prompt: String, apiKey: String): String? {
        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            }))
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.75)
                put("maxOutputTokens", 120)
                put("candidateCount", 1)
            })
        }

        val request = Request.Builder()
            .url("$ENDPOINT$model:generateContent?key=$apiKey")
            .post(payload.toString().toRequestBody(JSON))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Log.w(TAG, "Model $model failed (${response.code}): ${body.take(160)}")
                    return null
                }
                val text = JSONObject(body)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text")
                    ?.trim()
                text?.takeIf { it.isNotBlank() }?.take(500)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Model $model request failed: ${t.message}")
            null
        }
    }
}
