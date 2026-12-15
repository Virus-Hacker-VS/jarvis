package com.jarvis.assistant.ai

import android.content.Context
import android.os.Environment
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * On-device offline LLM runner powered by Google MediaPipe Tasks GenAI.
 * Automatically discovers `.task` / `.litertlm` / `.bin` bundles under
 * `files/models/` or `Downloads/JARVIS/models/` for 100% offline reasoning.
 */
object MediaPipeLlmEngine {

    private const val TAG = "MediaPipeLlmEngine"

    @Volatile
    private var inference: LlmInference? = null

    @Volatile
    private var loadedModelPath: String? = null

    fun discoverLocalModelFile(context: Context): File? {
        val candidates = listOf(
            File(context.filesDir, "models"),
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "JARVIS/models"
            )
        )
        val extensions = setOf("task", "litertlm", "bin")
        for (dir in candidates) {
            if (!dir.exists() || !dir.isDirectory) continue
            val hit = dir.listFiles()?.firstOrNull { f ->
                f.isFile && f.length() > 1024L && f.extension.lowercase() in extensions
            }
            if (hit != null) return hit
        }
        return null
    }

    suspend fun ensureLoaded(context: Context, customPath: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            val target = customPath?.takeIf { it.isNotBlank() }?.let(::File)
                ?: discoverLocalModelFile(context)
                ?: return@withContext false

            if (!target.exists() || !target.canRead()) return@withContext false
            if (inference != null && loadedModelPath == target.absolutePath) return@withContext true

            synchronized(this@MediaPipeLlmEngine) {
                if (inference != null && loadedModelPath == target.absolutePath) {
                    return@withContext true
                }
                try {
                    inference?.close()
                } catch (_: Throwable) {
                }
                return@withContext try {
                    val options = LlmInference.LlmInferenceOptions.builder()
                        .setModelPath(target.absolutePath)
                        .setMaxTopK(40)
                        .setMaxTokens(512)
                        .build()
                    inference = LlmInference.createFromOptions(context.applicationContext, options)
                    loadedModelPath = target.absolutePath
                    Log.i(TAG, "MediaPipe GenAI loaded model: ${target.name}")
                    true
                } catch (t: Throwable) {
                    Log.w(TAG, "MediaPipe GenAI init failed: ${t.message}")
                    inference = null
                    loadedModelPath = null
                    false
                }
            }
        }

    suspend fun generateOffline(context: Context, prompt: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(prompt.isNotBlank()) { "Prompt cannot be blank" }
                check(ensureLoaded(context)) {
                    "No offline MediaPipe LLM bundle found in Downloads/JARVIS/models/"
                }
                val engine = inference ?: error("MediaPipe LlmInference not initialized")
                engine.generateResponse(prompt)?.trim().orEmpty()
            }
        }

    fun statusSummary(context: Context): String {
        val loaded = loadedModelPath?.let(::File)?.name
        val discovered = discoverLocalModelFile(context)?.name
        return when {
            loaded != null -> "MediaPipe GenAI Ready ($loaded)"
            discovered != null -> "MediaPipe GenAI Model Discovered ($discovered)"
            else -> "MediaPipe GenAI Idle (drop .task model in Downloads/JARVIS/models/)"
        }
    }
}
