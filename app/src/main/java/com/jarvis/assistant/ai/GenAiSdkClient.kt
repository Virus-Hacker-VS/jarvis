package com.jarvis.assistant.ai

import android.util.Log
import com.google.genai.Client
import com.google.genai.types.GenerateContentConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Official Google GenAI Java/Android SDK (`com.google.genai:google-genai`) wrapper.
 * Supports direct developer API key initialization stored in EncryptedSharedPreferences.
 */
object GenAiSdkClient {

    private const val TAG = "GenAiSdkClient"

    @Volatile
    private var cachedApiKey: String? = null

    @Volatile
    private var cachedClient: Client? = null

    private fun getOrCreateClient(apiKey: String): Client {
        val clean = apiKey.trim()
        require(clean.isNotEmpty()) { "Gemini API key is missing" }
        val current = cachedClient
        if (current != null && cachedApiKey == clean) return current
        return synchronized(this) {
            val again = cachedClient
            if (again != null && cachedApiKey == clean) return@synchronized again
            Client.builder().apiKey(clean).build().also {
                cachedClient = it
                cachedApiKey = clean
            }
        }
    }

    suspend fun generateText(
        apiKey: String,
        prompt: String,
        model: String = "gemini-2.5-flash",
        systemInstruction: String? = null,
        temperature: Float = 0.4f
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanModel = model.removePrefix("models/").ifBlank { "gemini-2.5-flash" }
            val client = getOrCreateClient(apiKey)
            val cfgBuilder = GenerateContentConfig.builder()
                .temperature(temperature)
            if (!systemInstruction.isNullOrBlank()) {
                cfgBuilder.systemInstruction(
                    com.google.genai.types.Content.fromParts(
                        com.google.genai.types.Part.fromText(systemInstruction)
                    )
                )
            }
            val response = client.models.generateContent(cleanModel, prompt, cfgBuilder.build())
            response.text()?.trim().orEmpty()
        }.onFailure {
            Log.w(TAG, "GenAI SDK generateText failed: ${it.message}")
        }
    }
}
