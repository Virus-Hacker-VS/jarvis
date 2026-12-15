package com.jarvis.assistant.data.memory

import kotlinx.coroutines.flow.Flow

class MemoryRepository(private val memoryDao: MemoryDao) {

    fun getAllMemoriesFlow(): Flow<List<MemoryEntity>> = memoryDao.getAllMemoriesFlow()

    suspend fun getAllMemories(): List<MemoryEntity> = memoryDao.getAllMemories()

    fun getMemoriesByCategoryFlow(category: String): Flow<List<MemoryEntity>> {
        return if (category == "All") {
            memoryDao.getAllMemoriesFlow()
        } else {
            memoryDao.getMemoriesByCategoryFlow(category)
        }
    }

    fun searchMemoriesFlow(query: String): Flow<List<MemoryEntity>> = memoryDao.searchMemoriesFlow(query)

    suspend fun searchMemories(query: String): List<MemoryEntity> = memoryDao.searchMemories(query)

    suspend fun saveMemory(
        rawText: String,
        category: String = MemoryEntity.CATEGORY_NOTES,
        key: String = "",
        value: String = ""
    ): Long {
        val calculatedKey = key.ifBlank {
            rawText.take(30).trim()
        }
        val calculatedValue = value.ifBlank { rawText }

        val entity = MemoryEntity(
            category = category,
            key = calculatedKey,
            value = calculatedValue,
            rawText = rawText
        )
        val id = memoryDao.insertMemory(entity)
        ObjectBoxManager.upsertMemoryVector(
            roomMemoryId = id,
            category = category,
            key = calculatedKey,
            content = rawText,
            timestamp = entity.timestamp
        )
        return id
    }

    /** Restores a memory from a backup, preserving its original timestamp. */
    suspend fun insertImportedMemory(memory: MemoryEntity): Long {
        val id = memoryDao.insertMemory(memory.copy(id = 0))
        ObjectBoxManager.upsertMemoryVector(
            roomMemoryId = id,
            category = memory.category,
            key = memory.key,
            content = memory.rawText,
            timestamp = memory.timestamp
        )
        return id
    }

    suspend fun updateMemory(memory: MemoryEntity) {
        memoryDao.updateMemory(memory)
        ObjectBoxManager.upsertMemoryVector(
            roomMemoryId = memory.id,
            category = memory.category,
            key = memory.key,
            content = memory.rawText,
            timestamp = memory.timestamp
        )
    }

    suspend fun deleteMemoryById(id: Long) {
        memoryDao.deleteMemoryById(id)
        ObjectBoxManager.removeByRoomId(id)
    }

    suspend fun deleteMemoriesByKeyword(keyword: String): Int {
        val matching = memoryDao.searchMemories(keyword)
        matching.forEach { ObjectBoxManager.removeByRoomId(it.id) }
        return memoryDao.deleteMemoriesByKeyword(keyword)
    }

    suspend fun clearAll() {
        memoryDao.clearAllMemories()
        ObjectBoxManager.clearAllVectors()
    }

    /**
     * Hybrid semantic + lexical memory recall using ObjectBox HNSW Vector DB
     * with Room SQL fallback when the vector store is still warming up.
     */
    suspend fun semanticRecall(query: String, limit: Int = 5): List<MemoryEntity> {
        if (query.isBlank()) return emptyList()
        if (ObjectBoxManager.isAvailable()) {
            // Ensure existing Room memories are indexed lazily on first query
            if (ObjectBoxManager.indexCount() == 0L) {
                memoryDao.getAllMemories().forEach { m ->
                    ObjectBoxManager.upsertMemoryVector(
                        roomMemoryId = m.id,
                        category = m.category,
                        key = m.key,
                        content = m.rawText,
                        timestamp = m.timestamp
                    )
                }
            }
            val vectorHits = ObjectBoxManager.semanticSearch(query, maxResults = limit)
            if (vectorHits.isNotEmpty()) {
                val allById = memoryDao.getAllMemories().associateBy { it.id }
                return vectorHits.map { (vec, _) ->
                    allById[vec.roomMemoryId] ?: MemoryEntity(
                        id = vec.roomMemoryId,
                        category = vec.category,
                        key = vec.key,
                        value = vec.content,
                        rawText = vec.content,
                        timestamp = vec.timestamp
                    )
                }
            }
        }
        return memoryDao.searchMemories(query).take(limit)
    }
}
