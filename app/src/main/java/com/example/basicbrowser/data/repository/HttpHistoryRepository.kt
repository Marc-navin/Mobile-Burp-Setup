package com.example.basicbrowser.data.repository

import com.example.basicbrowser.data.model.HttpHistoryItem
import com.example.basicbrowser.proxy.ProxyResourceManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class HttpHistoryRepository internal constructor(
    var maxEntries: Int = DEFAULT_MAX_ENTRIES,
    var maxTotalBodyBytes: Long = DEFAULT_MAX_TOTAL_BODY_BYTES
) {

    private val items = ArrayList<HttpHistoryItem>()
    private val _history = MutableStateFlow<List<HttpHistoryItem>>(emptyList())
    val history: StateFlow<List<HttpHistoryItem>> = _history.asStateFlow()

    private var tempFilesDir: java.io.File? = null

    /**
     * Optional directory where temporary body spill files are stored.
     */
    fun setTempFilesDir(dir: java.io.File?) {
        tempFilesDir = dir
        ProxyResourceManager.tempDir = dir
        cleanAllTempFiles()
        if (dir != null) {
            ProxyResourceManager.cleanupOrphanedTempFiles(listOf(dir))
        }
    }

    /**
     * Updates the maximum number of history entries retained in memory.
     * If the new limit is smaller than the current size, older entries are evicted.
     */
    @Synchronized
    fun setMaxEntriesLimit(limit: Int) {
        require(limit > 0) { "limit must be > 0" }
        maxEntries = limit
        var changed = false
        while (items.size > maxEntries) {
            val evicted = items.removeAt(items.size - 1)
            cleanupEvictedItem(evicted)
            changed = true
        }
        if (changed) {
            _history.value = items.toList()
        }
    }

    /**
     * Updates the aggregate in-memory body byte budget across all retained history entries.
     * Oldest entries have their body payloads trimmed (preserving headers/metadata) until
     * total body bytes are within [limitBytes].
     */
    @Synchronized
    fun setMaxTotalBodyBytesLimit(limitBytes: Long) {
        require(limitBytes >= 0L) { "limitBytes must be >= 0" }
        maxTotalBodyBytes = limitBytes
        if (enforceMemoryBudgetLocked(protectedId = null)) {
            _history.value = items.toList()
        }
    }

    @Synchronized
    fun getTotalBodyBytes(): Long {
        return items.sumOf { itemBodySize(it) }
    }

    @Synchronized
    fun addOrUpdate(item: HttpHistoryItem) {
        val index = items.indexOfFirst { it.id == item.id }
        if (index >= 0) {
            val oldItem = items[index]
            if (oldItem == item) {
                // Skip cloning and StateFlow updates when there is no change
                return
            }
            items[index] = item
        } else {
            // New entry added at the top
            items.add(0, item)
            while (items.size > maxEntries) {
                val evicted = items.removeAt(items.size - 1)
                cleanupEvictedItem(evicted)
            }
        }
        enforceMemoryBudgetLocked(protectedId = item.id)
        _history.value = items.toList()
    }

    private fun itemBodySize(item: HttpHistoryItem): Long {
        return (item.requestBody?.size?.toLong() ?: 0L) + (item.responseBody?.size?.toLong() ?: 0L)
    }

    private fun enforceMemoryBudgetLocked(protectedId: String?): Boolean {
        var total = items.sumOf { itemBodySize(it) }
        if (total <= maxTotalBodyBytes) return false

        var changed = false
        // First pass: trim oldest entries other than protectedId, keeping headers & metadata intact
        for (i in items.indices.reversed()) {
            if (total <= maxTotalBodyBytes) break
            val cur = items[i]
            if (cur.id == protectedId) continue
            val size = itemBodySize(cur)
            if (size > 0L || cur.multipartData != null) {
                items[i] = cur.copy(
                    requestBody = null,
                    requestBodyTruncated = cur.requestBodyTruncated || (cur.requestBody != null),
                    responseBody = null,
                    responseBodyTruncated = cur.responseBodyTruncated || (cur.responseBody != null),
                    multipartData = null
                )
                cleanupEvictedItem(cur)
                total -= size
                changed = true
            }
        }
        // Second pass: if a single newly added item itself exceeds budget, trim it too
        if (total > maxTotalBodyBytes && protectedId != null) {
            val idx = items.indexOfFirst { it.id == protectedId }
            if (idx >= 0) {
                val cur = items[idx]
                val size = itemBodySize(cur)
                if (size > 0L || cur.multipartData != null) {
                    items[idx] = cur.copy(
                        requestBody = null,
                        requestBodyTruncated = cur.requestBodyTruncated || (cur.requestBody != null),
                        responseBody = null,
                        responseBodyTruncated = cur.responseBodyTruncated || (cur.responseBody != null),
                        multipartData = null
                    )
                    cleanupEvictedItem(cur)
                    changed = true
                }
            }
        }
        return changed
    }

    @Synchronized
    fun getById(id: String): HttpHistoryItem? {
        return items.find { it.id == id }
    }

    @Synchronized
    fun getItemCount(): Int = items.size

    @Synchronized
    fun deleteById(id: String): Boolean {
        val index = items.indexOfFirst { it.id == id }
        if (index >= 0) {
            val removed = items.removeAt(index)
            cleanupEvictedItem(removed)
            _history.value = items.toList()
            return true
        }
        return false
    }

    @Synchronized
    fun clear(preservedIds: Set<String> = emptySet()) {
        if (preservedIds.isEmpty()) {
            items.clear()
            cleanAllTempFiles()
        } else {
            val toRemove = items.filter { it.id !in preservedIds }
            items.removeAll(toRemove.toSet())
            toRemove.forEach { cleanupEvictedItem(it) }
        }
        _history.value = items.toList()
    }

    private fun cleanupEvictedItem(item: HttpHistoryItem) {
        tempFilesDir?.let { dir ->
            try {
                val file = java.io.File(dir, "body_${item.id}.tmp")
                if (file.exists()) file.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun cleanAllTempFiles() {
        tempFilesDir?.let { dir ->
            try {
                dir.listFiles()?.forEach { file ->
                    if (file.name.startsWith("body_") && file.name.endsWith(".tmp")) {
                        file.delete()
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 200
        const val DEFAULT_MAX_TOTAL_BODY_BYTES = 16L * 1024 * 1024 // 16 MB in-memory body budget

        @Volatile
        private var instance: HttpHistoryRepository? = null

        fun getInstance(): HttpHistoryRepository {
            return instance ?: synchronized(this) {
                instance ?: HttpHistoryRepository().also { instance = it }
            }
        }

        fun resetInstance() {
            synchronized(this) {
                instance?.clear()
                instance = null
            }
        }
    }
}
