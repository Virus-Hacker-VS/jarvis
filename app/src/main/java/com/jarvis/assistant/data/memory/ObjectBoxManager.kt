package com.jarvis.assistant.data.memory

import android.content.Context
import android.util.Log
import io.objectbox.BoxStore
import io.objectbox.kotlin.boxFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.sqrt

/**
 * Manages the ObjectBox Vector DB store and local + neural 384-d embeddings
 * so saved memories and UI workflows can be queried semantically with HNSW.
 */
object ObjectBoxManager {

    private const val TAG = "ObjectBoxManager"
    private const val DIMS = MemoryVectorEntity.VECTOR_DIMENSIONS

    @Volatile
    var store: BoxStore? = null
        private set

    fun init(context: Context): Boolean {
        if (store != null) return true
        return synchronized(this) {
            if (store != null) return@synchronized true
            try {
                store = MyObjectBox.builder()
                    .androidContext(context.applicationContext)
                    .build()
                Log.i(TAG, "ObjectBox Vector DB initialized (HNSW $DIMS-d)")
                true
            } catch (t: Throwable) {
                Log.w(TAG, "ObjectBox init skipped or unavailable: ${t.message}")
                false
            }
        }
    }

    fun isAvailable(): Boolean = store != null

    /**
     * Generates a normalized 384-dimensional hashed bi-gram + token vector so semantic
     * similarity works 100% offline with zero network dependency.
     */
    fun computeLocalEmbedding(text: String, dimensions: Int = DIMS): FloatArray {
        val vec = FloatArray(dimensions)
        val clean = text.lowercase(Locale.ROOT).trim()
        if (clean.isEmpty()) return vec

        val tokens = clean.split(Regex("[^a-z0-9]+")).filter { it.length >= 2 }
        tokens.forEach { token ->
            addHashedFeature(vec, "w:$token", 1.5f)
            if (token.length >= 4) {
                for (i in 0..token.length - 3) {
                    addHashedFeature(vec, "c3:${token.substring(i, i + 3)}", 0.7f)
                }
            }
        }
        for (i in 0 until tokens.size - 1) {
            addHashedFeature(vec, "bg:${tokens[i]}_${tokens[i + 1]}", 1.2f)
        }
        return l2Normalize(vec)
    }

    private fun addHashedFeature(vec: FloatArray, feature: String, weight: Float) {
        val h1 = feature.hashCode()
        val idx = (h1 and Int.MAX_VALUE) % vec.size
        val sign = if ((h1 ushr 31) == 0) 1f else -1f
        vec[idx] += sign * weight
    }

    fun l2Normalize(vec: FloatArray): FloatArray {
        var normSq = 0.0
        for (v in vec) normSq += (v * v).toDouble()
        val norm = sqrt(normSq).toFloat()
        if (norm > 1e-6f) {
            for (i in vec.indices) vec[i] /= norm
        }
        return vec
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += (a[i] * b[i]).toDouble()
            normA += (a[i] * a[i]).toDouble()
            normB += (b[i] * b[i]).toDouble()
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 1e-9) (dot / denom).toFloat() else 0f
    }

    suspend fun upsertMemoryVector(
        roomMemoryId: Long,
        category: String,
        key: String,
        content: String,
        timestamp: Long = System.currentTimeMillis(),
        customEmbedding: FloatArray? = null
    ) = withContext(Dispatchers.IO) {
        val boxStore = store ?: return@withContext
        if (content.isBlank()) return@withContext
        try {
            val box = boxStore.boxFor<MemoryVectorEntity>()
            val existing = if (roomMemoryId > 0L) {
                box.query(MemoryVectorEntity_.roomMemoryId.equal(roomMemoryId)).build().use { it.findFirst() }
            } else {
                null
            }
            val vector = customEmbedding?.takeIf { it.size == DIMS }?.let { l2Normalize(it.copyOf()) }
                ?: computeLocalEmbedding("$category $key $content")
            val entity = (existing ?: MemoryVectorEntity()).apply {
                this.roomMemoryId = roomMemoryId
                this.category = category
                this.key = key
                this.content = content
                this.timestamp = timestamp
                this.embedding = vector
            }
            box.put(entity)
        } catch (t: Throwable) {
            Log.w(TAG, "Vector upsert failed: ${t.message}")
        }
    }

    suspend fun removeByRoomId(roomMemoryId: Long) = withContext(Dispatchers.IO) {
        val boxStore = store ?: return@withContext
        if (roomMemoryId <= 0L) return@withContext
        try {
            val box = boxStore.boxFor<MemoryVectorEntity>()
            box.query(MemoryVectorEntity_.roomMemoryId.equal(roomMemoryId)).build().use { q ->
                q.remove()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Vector delete failed: ${t.message}")
        }
    }

    suspend fun clearAllVectors() = withContext(Dispatchers.IO) {
        val boxStore = store ?: return@withContext
        runCatching { boxStore.boxFor<MemoryVectorEntity>().removeAll() }
    }

    suspend fun semanticSearch(
        query: String,
        maxResults: Int = 5,
        queryVector: FloatArray? = null
    ): List<Pair<MemoryVectorEntity, Double>> = withContext(Dispatchers.IO) {
        val boxStore = store ?: return@withContext emptyList()
        if (query.isBlank() && queryVector == null) return@withContext emptyList()
        try {
            val box = boxStore.boxFor<MemoryVectorEntity>()
            if (box.isEmpty) return@withContext emptyList()
            val vec = queryVector?.takeIf { it.size == DIMS } ?: computeLocalEmbedding(query)
            box.query(MemoryVectorEntity_.embedding.nearestNeighbors(vec, maxResults))
                .build()
                .use { q ->
                    q.findWithScores().map { result -> result.get() to result.score }
                }
        } catch (t: Throwable) {
            Log.w(TAG, "HNSW nearestNeighbors query failed: ${t.message}")
            emptyList()
        }
    }

    suspend fun indexCount(): Long = withContext(Dispatchers.IO) {
        try {
            store?.boxFor<MemoryVectorEntity>()?.count() ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }
}
