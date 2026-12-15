package com.jarvis.assistant.data.memory

import io.objectbox.annotation.Entity
import io.objectbox.annotation.HnswIndex
import io.objectbox.annotation.Id
import io.objectbox.annotation.Index
import io.objectbox.annotation.VectorDistanceType

/**
 * ObjectBox HNSW Vector entity storing semantic memory embeddings for fast
 * approximate nearest-neighbor retrieval on device.
 */
@Entity
data class MemoryVectorEntity(
    @Id var id: Long = 0,
    @Index var roomMemoryId: Long = 0,
    var category: String = MemoryEntity.CATEGORY_NOTES,
    var key: String = "",
    var content: String = "",
    var timestamp: Long = System.currentTimeMillis(),
    @HnswIndex(
        dimensions = VECTOR_DIMENSIONS.toLong(),
        distanceType = VectorDistanceType.COSINE
    )
    var embedding: FloatArray? = null
) {
    companion object {
        const val VECTOR_DIMENSIONS = 384
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MemoryVectorEntity) return false
        return id == other.id && roomMemoryId == other.roomMemoryId && content == other.content
    }

    override fun hashCode(): Int = (id.hashCode() * 31 + roomMemoryId.hashCode()) * 31 + content.hashCode()
}
