package com.cctomato.tomatofile.data.cache

import android.content.Context
import com.cctomato.tomatofile.data.model.CacheStats
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.FsPaths
import com.cctomato.tomatofile.data.store.SettingsStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Disk cache for ranged media streaming.
 *
 * Fetched byte ranges are written into a per-file sparse file as they arrive, tracked by a merged
 * interval list in the index. A video played once becomes fully cached; seeks hit already
 * downloaded regions; an interrupted session resumes from what was saved. LRU eviction counts only
 * cached bytes, not the file's apparent length, so sparse holes never inflate usage.
 */
class StreamCache(
    private val rootDir: File,
    private val limitBytes: () -> Long
) {
    constructor(context: Context, settings: SettingsStore) : this(
        File(context.cacheDir, "stream-cache"),
        { settings.cacheLimitBytes }
    )

    private val gson = Gson()
    private val indexFile = File(rootDir, INDEX_FILE)
    private val indexLock = Mutex()
    private val entryLocks = ConcurrentHashMap<String, Mutex>()
    private val entries = LinkedHashMap<String, Entry>()
    private var loaded = false

    init {
        rootDir.mkdirs()
    }

    private data class Entry(
        val key: String,
        val sourceId: String,
        val path: String,
        val fileName: String,
        val totalSize: Long,
        val remoteModified: Long,
        val remoteSize: Long,
        val lastUsed: Long,
        val ranges: List<CachedRange>,
        val cachedBytes: Long
    )

    private data class CachedRange(val start: Long, val end: Long) {
        val length: Long get() = end - start
    }

    /**
     * Returns bytes for [[offset], offset + [length]) from [entry], calling [fetch] only for the
     * gaps that are not cached yet. [fetch] must return up to the requested length from that
     * offset, or fewer bytes at end of file.
     */
    suspend fun read(
        source: FileSource,
        entry: FileEntry,
        offset: Long,
        length: Int,
        fetch: suspend (offset: Long, length: Int) -> ByteArray
    ): ByteArray = withContext(Dispatchers.IO) {
        if (offset < 0L || length <= 0 || entry.size <= 0L || offset >= entry.size) {
            return@withContext ByteArray(0)
        }
        val key = cacheKey(source.id, entry.path)
        val lock = entryLocks.getOrPut(key) { Mutex() }
        lock.withLock {
            var cached = openEntry(source, entry, key)
            val wanted = minOf(length.toLong(), entry.size - offset).toInt()
            val end = offset + wanted
            val result = ByteArray(wanted)
            var produced = 0
            var pos = offset
            while (pos < end) {
                val cachedEnd = contiguousCachedEnd(cached.ranges, pos, end)
                if (cachedEnd > pos) {
                    val len = (cachedEnd - pos).toInt()
                    readFromFile(cached.fileName, pos, result, produced, len)
                    produced += len
                    pos = cachedEnd
                    continue
                }
                val nextCached = nextRangeStart(cached.ranges, pos, end)
                val gapLen = (nextCached - pos).toInt()
                val data = fetch(pos, gapLen)
                if (data.isEmpty()) break
                val writeLen = minOf(data.size, gapLen)
                System.arraycopy(data, 0, result, produced, writeLen)
                produced += writeLen
                writeToFile(cached.fileName, pos, data, writeLen)
                cached = recordRange(key, cached, pos, pos + writeLen)
                pos += writeLen
                if (writeLen < gapLen) break
            }
            touch(key)
            enforceLimit(protectedKey = key)
            if (produced == wanted) result else result.copyOf(produced)
        }
    }

    suspend fun stats(): CacheStats = withContext(Dispatchers.IO) {
        indexLock.withLock {
            ensureLoadedLocked()
            var total = 0L
            val perSource = HashMap<String, Long>()
            var count = 0
            for (entry in entries.values) {
                total += entry.cachedBytes
                perSource[entry.sourceId] = (perSource[entry.sourceId] ?: 0L) + entry.cachedBytes
                count++
            }
            CacheStats(
                totalBytes = total,
                maxBytes = limitBytes(),
                itemCount = count,
                perSource = perSource
            )
        }
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        indexLock.withLock {
            ensureLoadedLocked()
            rootDir.listFiles()?.forEach { file ->
                if (file.isFile) file.delete()
            }
            entries.clear()
            loaded = true
        }
    }

    suspend fun clearSource(sourceId: String) = withContext(Dispatchers.IO) {
        indexLock.withLock {
            ensureLoadedLocked()
            var changed = false
            val iterator = entries.values.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.sourceId == sourceId) {
                    File(rootDir, entry.fileName).delete()
                    iterator.remove()
                    changed = true
                }
            }
            if (changed) persistIndexLocked()
        }
    }

    /** Drops the cached stream for one path, e.g. after an upload overwrote it. */
    suspend fun invalidate(sourceId: String, path: String) = withContext(Dispatchers.IO) {
        indexLock.withLock {
            ensureLoadedLocked()
            val key = cacheKey(sourceId, path)
            val removed = entries.remove(key) ?: return@withLock
            File(rootDir, removed.fileName).delete()
            persistIndexLocked()
        }
    }

    suspend fun trimToLimit() = withContext(Dispatchers.IO) {
        indexLock.withLock { ensureLoadedLocked() }
        enforceLimit(protectedKey = null)
    }

    private suspend fun openEntry(
        source: FileSource,
        fileEntry: FileEntry,
        key: String
    ): Entry = indexLock.withLock {
        ensureLoadedLocked()
        val existing = entries[key]
        val existingFile = existing?.let { File(rootDir, it.fileName) }
        val fresh = existing != null && existingFile != null && existingFile.isFile &&
            existing.remoteModified == fileEntry.lastModified &&
            existing.remoteSize == fileEntry.size &&
            existing.totalSize == fileEntry.size
        if (fresh) {
            existing!!
        } else {
            if (existing != null) {
                existingFile?.delete()
                entries.remove(key)
            }
            val fileName = sha256(key)
            File(rootDir, fileName).delete()
            val created = Entry(
                key = key,
                sourceId = source.id,
                path = fileEntry.path,
                fileName = fileName,
                totalSize = fileEntry.size,
                remoteModified = fileEntry.lastModified,
                remoteSize = fileEntry.size,
                lastUsed = System.currentTimeMillis(),
                ranges = emptyList(),
                cachedBytes = 0L
            )
            entries[key] = created
            persistIndexLocked()
            created
        }
    }

    private suspend fun recordRange(
        key: String,
        fallback: Entry,
        start: Long,
        end: Long
    ): Entry = indexLock.withLock {
        val base = entries[key] ?: fallback
        val merged = mergeRange(base.ranges, start, end)
        val updated = base.copy(
            ranges = merged,
            cachedBytes = merged.sumOf { it.length },
            lastUsed = System.currentTimeMillis()
        )
        entries[key] = updated
        persistIndexLocked()
        updated
    }

    private suspend fun touch(key: String) {
        indexLock.withLock {
            val current = entries[key] ?: return@withLock
            entries[key] = current.copy(lastUsed = System.currentTimeMillis())
        }
    }

    private suspend fun enforceLimit(protectedKey: String?) = indexLock.withLock {
        val limit = limitBytes()
        if (limit == Long.MAX_VALUE || limit < 0L) return@withLock
        var total = entries.values.sumOf { it.cachedBytes }
        if (total <= limit) return@withLock
        var changed = false
        for (entry in entries.values.sortedBy { it.lastUsed }) {
            if (total <= limit) break
            if (entry.key == protectedKey) continue
            File(rootDir, entry.fileName).delete()
            entries.remove(entry.key)
            total -= entry.cachedBytes
            changed = true
        }
        if (changed) persistIndexLocked()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        if (indexFile.isFile) {
            runCatching {
                val type = object : TypeToken<List<Entry>>() {}.type
                val stored: List<Entry> = gson.fromJson(indexFile.readText(), type)
                stored.forEach { entry ->
                    if (entry.cachedBytes > 0L &&
                        entry.ranges.isNotEmpty() &&
                        File(rootDir, entry.fileName).isFile
                    ) {
                        entries[entry.key] = entry
                    }
                }
            }
        }
        val known = entries.values.mapTo(HashSet()) { it.fileName }
        rootDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name != INDEX_FILE && file.name !in known) {
                file.delete()
            }
        }
    }

    private fun persistIndexLocked() {
        runCatching {
            val temp = File(rootDir, "$INDEX_FILE.tmp")
            temp.writeText(gson.toJson(entries.values.toList()))
            if (!temp.renameTo(indexFile)) {
                temp.copyTo(indexFile, overwrite = true)
                temp.delete()
            }
        }
    }

    private fun writeToFile(fileName: String, offset: Long, data: ByteArray, length: Int) {
        RandomAccessFile(File(rootDir, fileName), "rw").use { raf ->
            raf.seek(offset)
            raf.write(data, 0, length)
        }
    }

    private fun readFromFile(
        fileName: String,
        offset: Long,
        dest: ByteArray,
        destOffset: Int,
        length: Int
    ) {
        RandomAccessFile(File(rootDir, fileName), "r").use { raf ->
            raf.seek(offset)
            var done = 0
            while (done < length) {
                val read = raf.read(dest, destOffset + done, length - done)
                if (read < 0) break
                done += read
            }
        }
    }

    /** Returns the end of the cached run containing [pos], or [pos] when it is a gap. */
    private fun contiguousCachedEnd(ranges: List<CachedRange>, pos: Long, limit: Long): Long {
        for (range in ranges) {
            if (range.start <= pos && pos < range.end) return minOf(range.end, limit)
            if (range.start > pos) break
        }
        return pos
    }

    /** Returns the next cached range start after [pos], or [limit] when nothing follows. */
    private fun nextRangeStart(ranges: List<CachedRange>, pos: Long, limit: Long): Long {
        for (range in ranges) {
            if (range.end <= pos) continue
            if (range.start > pos) return minOf(range.start, limit)
            return minOf(range.end, limit)
        }
        return limit
    }

    private fun mergeRange(ranges: List<CachedRange>, start: Long, end: Long): List<CachedRange> {
        if (end <= start) return ranges
        val result = ArrayList<CachedRange>(ranges.size + 1)
        var mergedStart = start
        var mergedEnd = end
        var inserted = false
        for (range in ranges) {
            if (range.end < mergedStart) {
                result.add(range)
            } else if (range.start > mergedEnd) {
                if (!inserted) {
                    result.add(CachedRange(mergedStart, mergedEnd))
                    inserted = true
                }
                result.add(range)
            } else {
                mergedStart = minOf(mergedStart, range.start)
                mergedEnd = maxOf(mergedEnd, range.end)
            }
        }
        if (!inserted) result.add(CachedRange(mergedStart, mergedEnd))
        return result
    }

    private fun cacheKey(sourceId: String, path: String): String =
        "$sourceId|${FsPaths.normalize(path)}"

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val INDEX_FILE = "stream-index.json"
    }
}
