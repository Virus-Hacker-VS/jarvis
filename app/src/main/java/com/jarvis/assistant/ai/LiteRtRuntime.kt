package com.jarvis.assistant.ai

import android.content.Context
import android.util.Log
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * LiteRT (Google AI Edge / TensorFlow Lite 2.x) on-device hardware inference manager.
 * Probes NPU / GPU / CPU hardware accelerators and runs local `.tflite` models
 * using the modern CompiledModel + TensorBuffer API.
 */
object LiteRtRuntime {

    private const val TAG = "LiteRtRuntime"

    @Volatile
    private var env: Environment? = null

    fun ensureEnvironment(context: Context): Environment? {
        env?.let { return it }
        return synchronized(this) {
            env?.let { return@synchronized it }
            try {
                Environment.create(context.applicationContext).also { env = it }
            } catch (t: Throwable) {
                Log.w(TAG, "LiteRT Environment init unavailable: ${t.message}")
                null
            }
        }
    }

    fun availableAccelerators(context: Context): Set<Accelerator> {
        return try {
            ensureEnvironment(context)?.getAvailableAccelerators() ?: setOf(Accelerator.CPU)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed probing LiteRT accelerators: ${t.message}")
            setOf(Accelerator.CPU)
        }
    }

    suspend fun loadModel(context: Context, modelPath: String): Result<CompiledModel> =
        withContext(Dispatchers.IO) {
            runCatching {
                val file = File(modelPath)
                require(file.exists() && file.canRead()) { "LiteRT model file missing: $modelPath" }
                val e = ensureEnvironment(context)
                    ?: error("LiteRT native Environment unavailable on this ABI")
                val preferred = when {
                    availableAccelerators(context).contains(Accelerator.NPU) -> Accelerator.NPU
                    availableAccelerators(context).contains(Accelerator.GPU) -> Accelerator.GPU
                    else -> Accelerator.CPU
                }
                CompiledModel.create(
                    modelPath,
                    CompiledModel.Options(preferred),
                    e
                )
            }
        }

    fun diagnosticSummary(context: Context): String {
        val accels = availableAccelerators(context)
        return "LiteRT 2.4 Accelerators: ${accels.joinToString { it.name }}"
    }
}
