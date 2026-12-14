package com.jarvis.assistant.network

import android.content.Context
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.model.GeminiConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ReplyContextTurn(
    val sender: String,
    val text: String,
    val isFromOwner: Boolean
)

/**
 * Text-only Gemini client powering natural contextual auto-replies.
 * Generates genuine message-aware replies in the sender's language and tone.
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
        message: String,
        recentTurns: List<ReplyContextTurn> = emptyList(),
        isGroup: Boolean = false,
        groupName: String = ""
    ): String? = withContext(Dispatchers.IO) {
        val prefs = try {
            JarvisApp.instance.preferences
        } catch (_: Throwable) {
            return@withContext null
        }
        val apiKey = prefs.apiKey.trim()
        if (apiKey.isBlank()) {
            Log.w(TAG, "Auto-reply skipped: Gemini API key is not configured")
            return@withContext null
        }

        val nowLabel = SimpleDateFormat("EEE, dd MMM yyyy, hh:mm a", Locale.US).format(Date())
        val systemPrompt = buildSystemInstruction(
            ownerName = prefs.userName,
            preferredLanguage = prefs.language,
            personality = prefs.personality,
            nowLabel = nowLabel
        )
        val userPrompt = buildUserPrompt(
            appName = appName,
            sender = sender,
            message = message,
            recentTurns = recentTurns,
            isGroup = isGroup,
            groupName = groupName
        )

        val models = candidateModels(prefs.aiModel)
        for (attempt in 1..2) {
            for (model in models) {
                val reply = requestReply(model, systemPrompt, userPrompt, apiKey)
                if (!reply.isNullOrBlank()) return@withContext reply
            }
            if (attempt == 1) delay(350L)
        }

        Log.w(TAG, "Auto-reply generation failed across all candidate models")
        null
    }

    internal fun candidateModels(configuredModel: String): List<String> {
        val normalized = configuredModel
            .removePrefix("models/")
            .trim()
        val models = linkedSetOf<String>()
        // Only include the configured model if it is a standard text-capable Gemini model
        // (Live / native-audio / realtime models 404 or reject :generateContent).
        val isLiveOrAudio = normalized.contains("live", ignoreCase = true) ||
            normalized.contains("audio", ignoreCase = true) ||
            normalized.contains("agent", ignoreCase = true)
        if (!isLiveOrAudio && normalized.matches(Regex("^gemini-[a-z0-9.\\-]+$"))) {
            models.add(normalized)
        }
        models.add("gemini-2.5-flash")
        models.add("gemini-2.5-flash-lite")
        models.add("gemini-2.0-flash")
        models.add("gemini-2.0-flash-lite")
        return models.toList()
    }

    internal fun buildSystemInstruction(
        ownerName: String,
        preferredLanguage: String,
        personality: String,
        nowLabel: String
    ): String {
        val displayOwner = ownerName.takeIf { it.isNotBlank() && it != "dost" } ?: "the phone owner"
        val vibeHint = when (GeminiConstants.normalizePersonality(personality)) {
            GeminiConstants.PERSONALITY_GIRLFRIEND -> "warm, affectionate, attentive, natural casual texting style"
            GeminiConstants.PERSONALITY_VIRUS -> "confident, witty, sharp, straight-to-the-point texting style (still polite enough for chats)"
            else -> "friendly, warm, natural everyday texting style"
        }
        val langRule = if (preferredLanguage.equals("Auto", ignoreCase = true)) {
            "Reply in the exact same language and script as the sender's message (e.g., Hinglish in Roman letters if they write Hinglish, Hindi Devanagari if Devanagari, English if English)."
        } else {
            "Match the sender's message language naturally (default to $preferredLanguage if unclear)."
        }

        return buildString {
            appendLine("You are replying to real chat messages on behalf of $displayOwner.")
            appendLine("Current local date/time: $nowLabel.")
            appendLine("Tone: $vibeHint — sound like a real human texting on WhatsApp/Instagram, NEVER like a bot or customer support template.")
            appendLine()
            appendLine("Strict rules:")
            appendLine("1. Read the actual message and recent conversation context carefully, and reply directly to what the sender just said or asked.")
            appendLine("2. $langRule")
            appendLine("3. Keep it short and natural (1 to 2 casual sentences, just like normal chat). Do not use markdown, bullet points, or surrounding quotes.")
            appendLine("4. NEVER use generic robotic fallback excuses like 'Main abhi busy hoon, baad me reply karta hoon' unless the message specifically asks about right-now availability and no better answer applies.")
            appendLine("5. NEVER mention being an AI/assistant unless directly asked. Never reveal secrets, send money, share OTPs/passwords, or invent fake factual promises (like 'I reached outside' if not known).")
            appendLine("6. If the message asks for private financial details, OTP, or sensitive favors, politely say you'll check yourself and get back in a bit.")
            appendLine("7. Output ONLY the exact reply text to send — nothing else.")
        }
    }

    private fun buildUserPrompt(
        appName: String,
        sender: String,
        message: String,
        recentTurns: List<ReplyContextTurn>,
        isGroup: Boolean,
        groupName: String
    ): String = buildString {
        appendLine("App: $appName")
        if (isGroup && groupName.isNotBlank()) {
            appendLine("Group chat: $groupName")
        }
        appendLine("Sender: $sender")
        if (recentTurns.isNotEmpty()) {
            appendLine()
            appendLine("Recent conversation context (oldest to newest):")
            recentTurns.takeLast(6).forEach { turn ->
                val who = if (turn.isFromOwner) "Me" else turn.sender
                appendLine("$who: ${turn.text}")
            }
        }
        appendLine()
        appendLine("Latest message to reply to:")
        appendLine("$sender: $message")
        appendLine()
        appendLine("Write one natural human reply:")
    }

    internal fun buildRequestPayloadJson(
        model: String,
        systemInstruction: String,
        userPrompt: String
    ): JSONObject {
        val genConfig = JSONObject().apply {
            put("temperature", 0.8)
            put("topP", 0.95)
            put("maxOutputTokens", 256)
            put("candidateCount", 1)
            // gemini-2.5-flash / flash-lite allocate hidden thinking tokens out of maxOutputTokens
            // unless thinkingBudget is set to 0, which can otherwise truncate short replies to empty.
            if (model.startsWith("gemini-2.5") && !model.contains("pro")) {
                put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
        }

        return JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            })
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
            }))
            put("generationConfig", genConfig)
        }
    }

    internal fun extractReplyText(responseJson: String): String? {
        if (responseJson.isBlank()) return null
        return try {
            val root = JSONObject(responseJson)
            val candidate = root.optJSONArray("candidates")?.optJSONObject(0) ?: return null
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: return null
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val text = part.optString("text", "")
                if (text.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(text.trim())
                }
            }
            sanitizeGeneratedReply(sb.toString())
        } catch (_: Throwable) {
            null
        }
    }

    internal fun sanitizeGeneratedReply(raw: String): String? {
        var clean = raw.trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith("```") && clean.endsWith("```")) {
            clean = clean.removePrefix("```").removeSuffix("```").trim()
        }
        fun stripQuotes(s: String): String {
            var cur = s.trim()
            if ((cur.startsWith("\"") && cur.endsWith("\"") && cur.length >= 2) ||
                (cur.startsWith("“") && cur.endsWith("”") && cur.length >= 2)
            ) {
                cur = cur.substring(1, cur.length - 1).trim()
            }
            return cur
        }
        clean = stripQuotes(clean)
        clean = clean.replace(Regex("^(Me|Reply|JARVIS|Jarvis)\\s*:\\s*", RegexOption.IGNORE_CASE), "")
        clean = stripQuotes(clean)
        return clean.takeIf { it.isNotBlank() }?.take(500)
    }

    private fun requestReply(
        model: String,
        systemInstruction: String,
        userPrompt: String,
        apiKey: String
    ): String? {
        val payload = buildRequestPayloadJson(model, systemInstruction, userPrompt)
        val request = Request.Builder()
            .url("$ENDPOINT$model:generateContent?key=$apiKey")
            .post(payload.toString().toRequestBody(JSON))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    Log.w(TAG, "Model $model failed (${response.code}): ${body.take(200)}")
                    return null
                }
                val text = extractReplyText(body)
                if (text == null) {
                    Log.w(TAG, "Model $model returned empty text: ${body.take(200)}")
                }
                text
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Model $model request failed: ${t.message}")
            null
        }
    }
}
