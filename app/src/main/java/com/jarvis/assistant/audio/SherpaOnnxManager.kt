package com.jarvis.assistant.audio

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.util.CrashLogger
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OnlineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingManager
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Central Sherpa-ONNX (v2.0.4) engine manager replacing Vosk.
 *
 * Manages bundled assets under `assets/sherpa/` directly via [AssetManager]:
 * 1. Keyword Spotting ([KeywordSpotter]) — `sherpa/kws/`
 * 2. Voice Activity Detection ([Vad]) — `sherpa/silero_vad.onnx`
 * 3. Speech Enhancement / Background Noise Cancellation ([OnlineSpeechDenoiser] /
 *    [OfflineSpeechDenoiser]) — `sherpa/gtcrn_simple.onnx`
 * 4. Speaker Verification & Speaker Identification ([SpeakerEmbeddingExtractor] +
 *    [SpeakerEmbeddingManager]) — `sherpa/speaker/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx`
 */
object SherpaOnnxManager {
    private const val TAG = "SherpaOnnxManager"

    const val SAMPLE_RATE = 16_000
    const val VAD_WINDOW_SAMPLES = 512

    private const val KWS_ENCODER = "sherpa/kws/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    private const val KWS_DECODER = "sherpa/kws/decoder-epoch-12-avg-2-chunk-16-left-64.onnx"
    private const val KWS_JOINER = "sherpa/kws/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
    private const val KWS_TOKENS = "sherpa/kws/tokens.txt"
    private const val KWS_KEYWORDS = "sherpa/kws/keywords.txt"

    private const val SILERO_VAD_MODEL = "sherpa/silero_vad.onnx"
    private const val GTCRN_DENOISER_MODEL = "sherpa/gtcrn_simple.onnx"
    private const val SPEAKER_MODEL = "sherpa/speaker/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx"

    const val OWNER_SPEAKER_NAME = "owner"

    @Volatile var keywordSpotter: KeywordSpotter? = null
        private set
    @Volatile var isModelReady = false
        private set
    @Volatile var isVadReady = false
        private set
    @Volatile var isDenoiserReady = false
        private set
    @Volatile var isSpeakerModelReady = false
        private set
    @Volatile var speakerEmbeddingDim: Int = 192
        private set

    private var appContext: Context? = null
    private var assetManager: AssetManager? = null

    private var offlineDenoiser: OfflineSpeechDenoiser? = null
    private var speakerExtractor: SpeakerEmbeddingExtractor? = null
    @Volatile var speakerManager: SpeakerEmbeddingManager? = null
        private set

    private val isInitializing = AtomicBoolean(false)
    @Volatile private var nativeLoadAttempted = false
    @Volatile private var nativeLoaded = false
    private val denoiserLock = Any()
    private val speakerLock = Any()
    private val kwsLock = Any()
    private val listeners = mutableListOf<() -> Unit>()

    fun addOnReadyListener(listener: () -> Unit) {
        synchronized(listeners) {
            if (isModelReady) listener()
            else listeners.add(listener)
        }
    }

    private fun ensureNativeLoaded(): Boolean {
        if (nativeLoaded) return true
        if (nativeLoadAttempted) return false
        nativeLoadAttempted = true
        return try {
            CrashLogger.breadcrumb("Sherpa", "Loading native libs (${android.os.Build.SUPPORTED_ABIS.joinToString()})")
            runCatching { System.loadLibrary("onnxruntime") }
            System.loadLibrary("sherpa-onnx-jni")
            nativeLoaded = true
            CrashLogger.breadcrumb("Sherpa", "Native libs loaded")
            true
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal(TAG, "Failed to load sherpa-onnx native library", t)
            false
        }
    }

    fun init(context: Context, scope: CoroutineScope) {
        val ctx = context.applicationContext
        appContext = ctx
        assetManager = ctx.assets

        if (isModelReady && isSpeakerModelReady && isDenoiserReady && isVadReady) return
        if (!isInitializing.compareAndSet(false, true)) return

        scope.launch(Dispatchers.IO) {
            try {
                // Let MainActivity finish inflating before initializing ONNX sessions
                delay(350L)
                if (!ensureNativeLoaded()) return@launch
                val assets = ctx.assets
                loadVadAndDenoiser(assets)
                loadKeywordSpotter(assets)
                // Stagger loading the 26MB speaker model to prevent cold-start memory spikes
                delay(650L)
                loadSpeakerEngine(assets, ctx)

                if (isModelReady) {
                    val pending = synchronized(listeners) {
                        listeners.toList().also { listeners.clear() }
                    }
                    withContext(Dispatchers.Main) {
                        pending.forEach { it() }
                    }
                }
            } catch (t: Throwable) {
                CrashLogger.recordNonFatal(TAG, "Sherpa-ONNX initialization failed", t)
            } finally {
                isInitializing.set(false)
            }
        }
    }

    private fun loadVadAndDenoiser(assets: AssetManager) {
        if (!isVadReady && hasAsset(assets, SILERO_VAD_MODEL)) {
            isVadReady = true
            Log.i(TAG, "Silero VAD asset ready: $SILERO_VAD_MODEL")
        }
        if (offlineDenoiser == null && hasAsset(assets, GTCRN_DENOISER_MODEL)) {
            try {
                CrashLogger.breadcrumb("Sherpa", "Loading GTCRN denoiser")
                val denoiserConfig = OfflineSpeechDenoiserConfig(
                    model = OfflineSpeechDenoiserModelConfig(
                        gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = GTCRN_DENOISER_MODEL),
                        numThreads = 1,
                        debug = false,
                        provider = "cpu",
                    )
                )
                offlineDenoiser = OfflineSpeechDenoiser(assetManager = assets, config = denoiserConfig)
                isDenoiserReady = true
                CrashLogger.breadcrumb("Sherpa", "GTCRN denoiser ready")
                Log.i(TAG, "GTCRN speech enhancement model loaded")
            } catch (t: Throwable) {
                CrashLogger.recordNonFatal(TAG, "Failed to load GTCRN speech denoiser", t)
            }
        }
    }

    private fun loadKeywordSpotter(assets: AssetManager) {
        if (keywordSpotter != null && isModelReady) return
        if (!hasAsset(assets, KWS_ENCODER) ||
            !hasAsset(assets, KWS_DECODER) ||
            !hasAsset(assets, KWS_JOINER) ||
            !hasAsset(assets, KWS_TOKENS) ||
            !hasAsset(assets, KWS_KEYWORDS)
        ) {
            Log.e(TAG, "Missing one or more Sherpa KWS assets under sherpa/kws/")
            return
        }
        try {
            CrashLogger.breadcrumb("Sherpa", "Loading KeywordSpotter")
            val kwsConfig = KeywordSpotterConfig(
                featConfig = FeatureConfig(
                    sampleRate = SAMPLE_RATE,
                    featureDim = 80,
                    dither = 0.0f,
                ),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = KWS_ENCODER,
                        decoder = KWS_DECODER,
                        joiner = KWS_JOINER,
                    ),
                    tokens = KWS_TOKENS,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                    modelType = "zipformer2",
                ),
                maxActivePaths = 4,
                keywordsFile = KWS_KEYWORDS,
                keywordsScore = 1.6f,
                keywordsThreshold = 0.22f,
                numTrailingBlanks = 2,
            )
            keywordSpotter = KeywordSpotter(assetManager = assets, config = kwsConfig)
            isModelReady = true
            CrashLogger.breadcrumb("Sherpa", "KeywordSpotter ready")
            Log.i(TAG, "Sherpa KeywordSpotter loaded (wake words active)")
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal(TAG, "Failed to initialize Sherpa KeywordSpotter", t)
        }
    }

    private fun loadSpeakerEngine(assets: AssetManager, context: Context) {
        if (speakerExtractor != null && isSpeakerModelReady) return
        if (!hasAsset(assets, SPEAKER_MODEL)) {
            Log.e(TAG, "Speaker model missing: $SPEAKER_MODEL")
            return
        }
        try {
            CrashLogger.breadcrumb("Sherpa", "Loading SpeakerEmbeddingExtractor")
            val cfg = SpeakerEmbeddingExtractorConfig(
                model = SPEAKER_MODEL,
                numThreads = 2,
                debug = false,
                provider = "cpu",
            )
            val extractor = SpeakerEmbeddingExtractor(assetManager = assets, config = cfg)
            val dim = extractor.dim().takeIf { it > 0 } ?: 192
            speakerExtractor = extractor
            speakerEmbeddingDim = dim
            speakerManager = SpeakerEmbeddingManager(dim)
            isSpeakerModelReady = true
            syncOwnerToSpeakerManager(AppPreferences(context))
            CrashLogger.breadcrumb("Sherpa", "Speaker model ready (dim=$dim)")
            Log.i(TAG, "Speaker verification/identification loaded (dim=$dim)")
        } catch (t: Throwable) {
            CrashLogger.recordNonFatal(TAG, "Failed to load Sherpa SpeakerEmbeddingExtractor", t)
        }
    }

    fun createVad(
        threshold: Float = 0.45f,
        minSilenceDuration: Float = 0.30f,
        minSpeechDuration: Float = 0.16f,
        maxSpeechDuration: Float = 8.0f,
    ): Vad? {
        val assets = assetManager ?: return null
        if (!isVadReady && !hasAsset(assets, SILERO_VAD_MODEL)) return null
        return try {
            val config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = SILERO_VAD_MODEL,
                    threshold = threshold,
                    minSilenceDuration = minSilenceDuration,
                    minSpeechDuration = minSpeechDuration,
                    windowSize = VAD_WINDOW_SAMPLES,
                    maxSpeechDuration = maxSpeechDuration,
                ),
                sampleRate = SAMPLE_RATE,
                numThreads = 1,
                provider = "cpu",
                debug = false,
            )
            Vad(assetManager = assets, config = config)
        } catch (t: Throwable) {
            Log.e(TAG, "createVad failed", t)
            null
        }
    }

    fun createOnlineDenoiser(): OnlineSpeechDenoiser? {
        val assets = assetManager ?: return null
        if (!hasAsset(assets, GTCRN_DENOISER_MODEL)) return null
        return try {
            val config = OnlineSpeechDenoiserConfig(
                model = OfflineSpeechDenoiserModelConfig(
                    gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = GTCRN_DENOISER_MODEL),
                    numThreads = 1,
                    debug = false,
                    provider = "cpu",
                )
            )
            OnlineSpeechDenoiser(assetManager = assets, config = config)
        } catch (t: Throwable) {
            Log.e(TAG, "createOnlineDenoiser failed", t)
            null
        }
    }

    fun createKeywordStream(extraKeywords: String = ""): OnlineStream? {
        val spotter = keywordSpotter ?: return null
        return synchronized(kwsLock) {
            try {
                spotter.createStream(extraKeywords)
            } catch (t: Throwable) {
                Log.e(TAG, "createKeywordStream failed", t)
                null
            }
        }
    }

    fun decodeKeywordChunk(stream: OnlineStream, samples: FloatArray): String {
        val spotter = keywordSpotter ?: return ""
        return synchronized(kwsLock) {
            try {
                stream.acceptWaveform(samples, SAMPLE_RATE)
                while (spotter.isReady(stream)) {
                    spotter.decode(stream)
                }
                val detected = spotter.getResult(stream).keyword.trim()
                if (detected.isNotEmpty()) {
                    spotter.reset(stream)
                }
                detected
            } catch (t: Throwable) {
                Log.e(TAG, "decodeKeywordChunk error", t)
                ""
            }
        }
    }

    fun resetKeywordStream(stream: OnlineStream) {
        val spotter = keywordSpotter ?: return
        synchronized(kwsLock) {
            try {
                spotter.reset(stream)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Runs GTCRN speech enhancement offline on a complete utterance (16 kHz mono float samples).
     * Falls back to the original samples if the denoiser isn't ready.
     */
    fun denoiseOffline(samples: FloatArray): FloatArray {
        val denoiser = offlineDenoiser ?: return samples
        if (samples.isEmpty()) return samples
        return synchronized(denoiserLock) {
            try {
                val out = denoiser.run(samples, SAMPLE_RATE)
                if (out.samples.isNotEmpty()) out.samples else samples
            } catch (t: Throwable) {
                Log.w(TAG, "denoiseOffline fallback to raw audio", t)
                samples
            }
        }
    }

    /**
     * Filters buffered utterance audio down to VAD-active voiced speech frames when enough voiced
     * frames exist, returning normalized 16 kHz float samples ready for speaker embedding.
     */
    fun extractVoicedSpeech(samples: FloatArray): FloatArray {
        if (samples.size < VAD_WINDOW_SAMPLES) return samples
        val vad = createVad(threshold = 0.42f, minSilenceDuration = 0.25f, minSpeechDuration = 0.12f)
            ?: return samples
        return try {
            val voiced = ArrayList<Float>(samples.size)
            var offset = 0
            while (offset + VAD_WINDOW_SAMPLES <= samples.size) {
                val window = samples.copyOfRange(offset, offset + VAD_WINDOW_SAMPLES)
                vad.acceptWaveform(window)
                while (!vad.empty()) {
                    val seg = vad.front()
                    for (s in seg.samples) voiced.add(s)
                    vad.pop()
                }
                offset += VAD_WINDOW_SAMPLES
            }
            vad.flush()
            while (!vad.empty()) {
                val seg = vad.front()
                for (s in seg.samples) voiced.add(s)
                vad.pop()
            }
            if (voiced.size >= SAMPLE_RATE / 4) voiced.toFloatArray() else samples
        } catch (t: Throwable) {
            Log.w(TAG, "extractVoicedSpeech fallback to full buffer", t)
            samples
        } finally {
            try {
                vad.release()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Computes L2-normalized speaker embedding using GTCRN denoising + Silero VAD + 3DSpeaker ERes2Net.
     */
    fun computeSpeakerEmbedding(pcmBytes: ByteArray): FloatArray? {
        val extractor = speakerExtractor ?: return null
        if (pcmBytes.size < 3200) return null

        val rawSamples = pcm16ToFloatArray(pcmBytes, 0, pcmBytes.size)
        val denoised = denoiseOffline(rawSamples)
        val voiced = extractVoicedSpeech(denoised)
        if (voiced.size < SAMPLE_RATE / 5) return null

        return synchronized(speakerLock) {
            var stream: OnlineStream? = null
            try {
                stream = extractor.createStream()
                stream.acceptWaveform(voiced, SAMPLE_RATE)
                stream.inputFinished()
                if (!extractor.isReady(stream)) return@synchronized null
                val rawEmbedding = extractor.compute(stream)
                if (rawEmbedding.isEmpty()) null else l2Normalize(rawEmbedding)
            } catch (t: Throwable) {
                Log.e(TAG, "computeSpeakerEmbedding failed", t)
                null
            } finally {
                try {
                    stream?.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * Ultra-fast speaker embedding path (~40-60ms) for live AudioRecord audio that has
     * ALREADY passed through hardware NS/AEC + online GTCRN + Silero VadSpeechGate.
     * Avoids redundant second GTCRN denoising and per-turn Silero asset reloading.
     */
    fun computeFastSpeakerEmbedding(pcmBytes: ByteArray): FloatArray? {
        val extractor = speakerExtractor ?: return null
        if (pcmBytes.size < 3200) return null

        val rawSamples = pcm16ToFloatArray(pcmBytes, 0, pcmBytes.size)
        val trimmed = trimSilenceFast(rawSamples)
        val input = if (trimmed.size >= 1600) trimmed else rawSamples
        if (input.size < 1600) return null

        return synchronized(speakerLock) {
            var stream: OnlineStream? = null
            try {
                stream = extractor.createStream()
                stream.acceptWaveform(input, SAMPLE_RATE)
                stream.inputFinished()
                if (!extractor.isReady(stream)) return@synchronized null
                val rawEmbedding = extractor.compute(stream)
                if (rawEmbedding.isEmpty()) null else l2Normalize(rawEmbedding)
            } catch (t: Throwable) {
                Log.e(TAG, "computeFastSpeakerEmbedding failed", t)
                null
            } finally {
                try {
                    stream?.release()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun trimSilenceFast(samples: FloatArray): FloatArray {
        val threshold = 0.010f
        var first = -1
        var last = -1
        for (i in samples.indices) {
            if (kotlin.math.abs(samples[i]) > threshold) {
                first = i
                break
            }
        }
        if (first < 0) return samples
        for (i in samples.indices.reversed()) {
            if (kotlin.math.abs(samples[i]) > threshold) {
                last = i
                break
            }
        }
        val pad = 640 // 40ms padding on both sides
        val start = (first - pad).coerceAtLeast(0)
        val end = (last + pad + 1).coerceAtMost(samples.size)
        return if (end - start >= 1600) samples.copyOfRange(start, end) else samples
    }

    fun syncOwnerToSpeakerManager(prefs: AppPreferences) {
        val mgr = speakerManager ?: return
        val expectedDim = speakerEmbeddingDim
        synchronized(speakerLock) {
            try {
                if (mgr.contains(OWNER_SPEAKER_NAME)) {
                    mgr.remove(OWNER_SPEAKER_NAME)
                }
                val samples = prefs.getOwnerVoiceSamples().filter { it.size == expectedDim }
                if (samples.isNotEmpty()) {
                    mgr.add(OWNER_SPEAKER_NAME, samples.toTypedArray())
                    Log.i(TAG, "Synced ${samples.size} owner voice embeddings into SpeakerEmbeddingManager")
                    return
                }
                val master = prefs.getOwnerVoiceProfile()
                if (master != null && master.size == expectedDim) {
                    mgr.add(OWNER_SPEAKER_NAME, master)
                    Log.i(TAG, "Synced master owner embedding into SpeakerEmbeddingManager")
                } else if (master != null) {
                    Log.w(TAG, "Owner profile dim=${master.size} differs from Sherpa dim=$expectedDim; re-enrollment needed")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "syncOwnerToSpeakerManager error", t)
            }
        }
    }

    /**
     * Registers or updates an enrolled speaker name inside [SpeakerEmbeddingManager] for
     * speaker identification (`identifySpeaker`).
     */
    fun registerSpeaker(name: String, embeddings: Array<FloatArray>): Boolean {
        val mgr = speakerManager ?: return false
        val cleanName = name.trim()
        if (cleanName.isEmpty() || embeddings.isEmpty()) return false
        return synchronized(speakerLock) {
            try {
                if (mgr.contains(cleanName)) {
                    mgr.remove(cleanName)
                }
                mgr.add(cleanName, embeddings)
            } catch (t: Throwable) {
                Log.e(TAG, "registerSpeaker($cleanName) error", t)
                false
            }
        }
    }

    /**
     * Identifies the closest registered speaker above [minCosineSimilarity], or returns empty string.
     */
    fun identifySpeaker(embedding: FloatArray, minCosineSimilarity: Float): String {
        val mgr = speakerManager ?: return ""
        if (embedding.size != speakerEmbeddingDim) return ""
        return synchronized(speakerLock) {
            try {
                mgr.search(embedding, minCosineSimilarity)
            } catch (t: Throwable) {
                Log.w(TAG, "identifySpeaker error", t)
                ""
            }
        }
    }

    /**
     * Verifies [embedding] against [speakerName] using cosine similarity threshold [minCosineSimilarity].
     */
    fun verifyNamedSpeaker(
        speakerName: String,
        embedding: FloatArray,
        minCosineSimilarity: Float,
    ): Boolean {
        val mgr = speakerManager ?: return false
        if (embedding.size != speakerEmbeddingDim) return false
        return synchronized(speakerLock) {
            try {
                if (!mgr.contains(speakerName)) return@synchronized false
                mgr.verify(speakerName, embedding, minCosineSimilarity)
            } catch (t: Throwable) {
                Log.w(TAG, "verifyNamedSpeaker($speakerName) error", t)
                false
            }
        }
    }

    fun pcm16ToFloatArray(pcmBytes: ByteArray, offset: Int = 0, length: Int = pcmBytes.size - offset): FloatArray {
        val sampleCount = (length / 2).coerceAtLeast(0)
        val out = FloatArray(sampleCount)
        var i = 0
        var b = offset
        while (i < sampleCount && b + 1 < offset + length) {
            val lo = pcmBytes[b].toInt() and 0xFF
            val hi = pcmBytes[b + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort()
            out[i] = sample / 32768.0f
            i++
            b += 2
        }
        return out
    }

    fun floatArrayToPcm16(samples: FloatArray, count: Int = samples.size): ByteArray {
        val n = count.coerceIn(0, samples.size)
        val out = ByteArray(n * 2)
        for (i in 0 until n) {
            val clamped = (samples[i] * 32767.0f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (clamped and 0xFF).toByte()
            out[i * 2 + 1] = ((clamped shr 8) and 0xFF).toByte()
        }
        return out
    }

    fun l2Normalize(vector: FloatArray): FloatArray {
        var normSq = 0.0
        for (v in vector) normSq += v * v
        val norm = sqrt(normSq).toFloat()
        if (norm <= 1e-6f) return vector
        return FloatArray(vector.size) { i -> vector[i] / norm }
    }

    private fun hasAsset(assets: AssetManager, path: String): Boolean {
        val slash = path.lastIndexOf('/')
        val dir = if (slash > 0) path.substring(0, slash) else ""
        val file = if (slash >= 0) path.substring(slash + 1) else path
        return try {
            assets.list(dir)?.contains(file) == true
        } catch (_: IOException) {
            false
        }
    }
}
