package com.jarvis.assistant.vision

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.util.Locale
import kotlin.coroutines.resume

data class OcrTextElement(
    val text: String,
    val bounds: Rect,
    val isLine: Boolean = true
) {
    val centerX: Float get() = bounds.exactCenterX()
    val centerY: Float get() = bounds.exactCenterY()
}

data class ScreenOcrReport(
    val fullText: String,
    val elements: List<OcrTextElement>,
    val width: Int,
    val height: Int,
    val openCvEnhanced: Boolean
)

/**
 * Hybrid OpenCV + Google ML Kit Screen Vision Engine.
 * Provides:
 * - Contrast-enhanced on-device OCR with exact bounding boxes for tapping Canvas / WebView / unlabeled UI
 * - Pixel-level frame diff detection via OpenCV to verify visual changes when Accessibility emits no events
 */
object ScreenVisionEngine {

    private const val TAG = "ScreenVisionEngine"

    @Volatile
    private var openCvReady: Boolean? = null

    private val textRecognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    fun ensureOpenCvLoaded(): Boolean {
        openCvReady?.let { return it }
        return synchronized(this) {
            openCvReady?.let { return@synchronized it }
            val loaded = try {
                OpenCVLoader.initLocal()
            } catch (t: Throwable) {
                Log.w(TAG, "OpenCVLoader.initLocal failed: ${t.message}")
                false
            }
            openCvReady = loaded
            Log.i(TAG, "OpenCV native init=$loaded")
            loaded
        }
    }

    /**
     * Uses OpenCV CLAHE contrast enhancement on a grayscale copy to sharpen faint HUD/dark-mode
     * captions before ML Kit OCR, falling back safely to the raw Bitmap if OpenCV is unavailable.
     */
    private fun preprocessForOcr(source: Bitmap): Pair<Bitmap, Boolean> {
        if (!ensureOpenCvLoaded() || source.width <= 0 || source.height <= 0) {
            return source to false
        }
        val rgba = Mat()
        val gray = Mat()
        val enhanced = Mat()
        val finalRgba = Mat()
        return try {
            Utils.bitmapToMat(source, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val clahe = Imgproc.createCLAHE(2.2, Size(8.0, 8.0))
            clahe.apply(gray, enhanced)
            Imgproc.cvtColor(enhanced, finalRgba, Imgproc.COLOR_GRAY2RGBA)
            val outBmp = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(finalRgba, outBmp)
            outBmp to true
        } catch (t: Throwable) {
            Log.w(TAG, "OpenCV OCR preprocess skipped: ${t.message}")
            source to false
        } finally {
            rgba.release()
            gray.release()
            enhanced.release()
            finalRgba.release()
        }
    }

    /**
     * Measures percentage (0f..1f) of changed pixels between two screen captures using OpenCV
     * absdiff + threshold so canvas/game/WebView state transitions are reliably verified.
     */
    fun computeVisualChangeRatio(before: Bitmap?, after: Bitmap?): Float {
        if (before == null || after == null || before.isRecycled || after.isRecycled) return 0f
        if (!ensureOpenCvLoaded()) return computeSampledDiffFallback(before, after)

        val m1 = Mat()
        val m2 = Mat()
        val g1 = Mat()
        val g2 = Mat()
        val diff = Mat()
        val thresh = Mat()
        return try {
            val scaledAfter = if (after.width != before.width || after.height != before.height) {
                Bitmap.createScaledBitmap(after, before.width, before.height, true)
            } else {
                after
            }
            Utils.bitmapToMat(before, m1)
            Utils.bitmapToMat(scaledAfter, m2)
            if (scaledAfter !== after) scaledAfter.recycle()

            Imgproc.cvtColor(m1, g1, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.cvtColor(m2, g2, Imgproc.COLOR_RGBA2GRAY)
            Core.absdiff(g1, g2, diff)
            Imgproc.threshold(diff, thresh, 22.0, 255.0, Imgproc.THRESH_BINARY)
            val changed = Core.countNonZero(thresh).toDouble()
            val total = (thresh.rows() * thresh.cols()).coerceAtLeast(1).toDouble()
            (changed / total).toFloat().coerceIn(0f, 1f)
        } catch (t: Throwable) {
            Log.w(TAG, "OpenCV visual diff failed: ${t.message}")
            computeSampledDiffFallback(before, after)
        } finally {
            m1.release()
            m2.release()
            g1.release()
            g2.release()
            diff.release()
            thresh.release()
        }
    }

    private fun computeSampledDiffFallback(before: Bitmap, after: Bitmap): Float {
        val w = minOf(before.width, after.width)
        val h = minOf(before.height, after.height)
        if (w <= 0 || h <= 0) return 0f
        var diffs = 0
        var samples = 0
        val stepX = (w / 24).coerceAtLeast(1)
        val stepY = (h / 36).coerceAtLeast(1)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val p1 = before.getPixel(x, y)
                val p2 = after.getPixel(x, y)
                val dr = kotlin.math.abs(((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF))
                val dg = kotlin.math.abs(((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF))
                val db = kotlin.math.abs((p1 and 0xFF) - (p2 and 0xFF))
                if (dr + dg + db > 45) diffs++
                samples++
                x += stepX
            }
            y += stepY
        }
        return if (samples == 0) 0f else diffs.toFloat() / samples.toFloat()
    }

    suspend fun recognizeText(bitmap: Bitmap): ScreenOcrReport = withContext(Dispatchers.Default) {
        val (processed, enhanced) = preprocessForOcr(bitmap)
        try {
            val image = InputImage.fromBitmap(processed, 0)
            val visionText = withTimeoutOrNull(4_000L) {
                suspendCancellableCoroutine { cont ->
                    textRecognizer.process(image)
                        .addOnSuccessListener { result ->
                            if (cont.isActive) cont.resume(result)
                        }
                        .addOnFailureListener { e ->
                            Log.w(TAG, "ML Kit OCR failed: ${e.message}")
                            if (cont.isActive) cont.resume(null)
                        }
                }
            }
            val items = mutableListOf<OcrTextElement>()
            visionText?.textBlocks?.forEach { block ->
                block.lines.forEach { line ->
                    val rect = line.boundingBox
                    val txt = line.text.trim()
                    if (rect != null && txt.isNotBlank() && !rect.isEmpty) {
                        items += OcrTextElement(txt, rect, isLine = true)
                    }
                }
            }
            ScreenOcrReport(
                fullText = visionText?.text?.trim().orEmpty(),
                elements = items,
                width = bitmap.width,
                height = bitmap.height,
                openCvEnhanced = enhanced
            )
        } finally {
            if (enhanced && processed !== bitmap && !processed.isRecycled) {
                processed.recycle()
            }
        }
    }

    suspend fun scanCurrentScreenOcr(): ScreenOcrReport? = withContext(Dispatchers.IO) {
        val bmp = JarvisAccessibilityService.captureScreenBitmap() ?: return@withContext null
        try {
            recognizeText(bmp)
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    suspend fun findBestOcrTarget(query: String): OcrTextElement? {
        val clean = query.trim().lowercase(Locale.ROOT)
        if (clean.length < 2) return null
        val report = scanCurrentScreenOcr() ?: return null
        val qTokens = clean.split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }

        var best: OcrTextElement? = null
        var bestScore = 0
        for (el in report.elements) {
            val label = el.text.lowercase(Locale.ROOT)
            val score = when {
                label == clean -> 100
                label.contains(clean) -> 80
                clean.contains(label) && label.length >= 3 -> 65
                qTokens.isNotEmpty() && qTokens.all { label.contains(it) } -> 55
                else -> {
                    val matched = qTokens.count { label.contains(it) }
                    if (qTokens.isNotEmpty() && matched * 2 >= qTokens.size) matched * 20 else 0
                }
            }
            if (score > bestScore) {
                bestScore = score
                best = el
            }
        }
        return best
    }

    data class StructuredOcrHints(
        val urls: List<String>,
        val emails: List<String>,
        val otps: List<String>
    )

    fun extractStructuredHints(rawText: String): StructuredOcrHints {
        val urls = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)
            .findAll(rawText).map { it.value.trimEnd('.', ',', ')') }.distinct().take(6).toList()
        val emails = Regex("""[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}""")
            .findAll(rawText).map { it.value }.distinct().take(6).toList()
        val otps = Regex("""\b\d{4,8}\b""")
            .findAll(rawText).map { it.value }.distinct().take(6).toList()
        return StructuredOcrHints(urls = urls, emails = emails, otps = otps)
    }
}
