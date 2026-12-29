package com.cctomato.tomatofile.data.cache

import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FsPaths
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Short-lived in-memory cache for directory listings. Entering a directory again or opening the
 * image viewer reuses the recent PROPFIND result instead of waiting for another round trip through
 * a large directory; concurrent requests for the same directory are folded into one load.
 */
class ListingCache(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private data class Cached(val entries: List<FileEntry>, val loadedAt: Long)

    private val entries = ConcurrentHashMap<String, Cached>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun getOrLoad(
        sourceId: String,
        path: String,
        forceRefresh: Boolean,
        loader: suspend () -> List<FileEntry>
    ): List<FileEntry> {
        val key = key(sourceId, path)
        val now = clock()
        if (!forceRefresh) {
            entries[key]?.let { if (now - it.loadedAt < ttlMillis) return it.entries }
        }

        val lock = locks.getOrPut(key) { Mutex() }
        return lock.withLock {
            val current = clock()
            if (!forceRefresh) {
                entries[key]?.let {
                    if (current - it.loadedAt < ttlMillis) return@withLock it.entries
                }
            }
            val loaded = loader()
            entries[key] = Cached(loaded, clock())
            loaded
        }
    }

    fun invalidate(sourceId: String, path: String) {
        entries.remove(key(sourceId, path))
    }

    fun invalidateSource(sourceId: String) {
        entries.keys.removeIf { it.startsWith("$sourceId|") }
    }

    fun clear() {
        entries.clear()
    }

    private fun key(sourceId: String, path: String): String =
        "$sourceId|${FsPaths.normalize(path)}"

    companion object {
        const val DEFAULT_TTL_MILLIS = 120_000L
    }
}
