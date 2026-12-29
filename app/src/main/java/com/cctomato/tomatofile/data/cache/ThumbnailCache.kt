package com.cctomato.tomatofile.data.cache

import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.thumb.sha256Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Disk cache for small preview thumbnails (JPEG, ~320px). Files are named after the remote
 * metadata so a changed original automatically misses; old variants are removed by LRU trimming.
 * Thumbnails are kept out of RemoteCache so browsing does not evict full-size previews.
 */
class ThumbnailCache(
    private val rootDir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES
) {
    private val tmpDir = File(rootDir, TMP_DIR)
    private val trimLock = Mutex()
    private val writes = AtomicInteger(0)

    fun pathFor(sourceId: String, entry: FileEntry): File {
        val sourceDir = File(rootDir, sha256Hex(sourceId))
        val name = "${sha256Hex(entry.path)}.${entry.lastModified}.${entry.size}.jpg"
        return File(sourceDir, name)
    }

    fun find(sourceId: String, entry: FileEntry): File? {
        val file = pathFor(sourceId, entry)
        if (!file.isFile || file.length() <= 0L) return null
        // Touch so LRU trimming treats recently viewed thumbnails as fresh.
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    fun createTempFile(): File {
        tmpDir.mkdirs()
        return File(tmpDir, "${UUID.randomUUID()}.tmp")
    }

    suspend fun commit(sourceId: String, entry: FileEntry, temp: File): File =
        withContext(Dispatchers.IO) {
            val target = pathFor(sourceId, entry)
            target.parentFile?.mkdirs()
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            target.setLastModified(System.currentTimeMillis())
            if (writes.incrementAndGet() % TRIM_INTERVAL == 0) trimToLimit()
            target
        }

    suspend fun trimToLimit() = withContext(Dispatchers.IO) {
        trimLock.withLock {
            val files = rootDir.listFiles()
                ?.flatMap { child ->
                    if (child.isDirectory && child.name == TMP_DIR) emptyList()
                    else if (child.isDirectory) child.listFiles()?.toList().orEmpty()
                    else listOf(child)
                }
                ?.filter { it.isFile && it.length() > 0L }
                .orEmpty()
            var total = files.sumOf { it.length() }
            if (total <= maxBytes) return@withLock
            for (file in files.sortedBy { it.lastModified() }) {
                if (total <= maxBytes) break
                val length = file.length()
                if (file.delete()) total -= length
            }
        }
    }

    suspend fun clearSource(sourceId: String) = withContext(Dispatchers.IO) {
        File(rootDir, sha256Hex(sourceId)).deleteRecursively()
        Unit
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        trimLock.withLock {
            rootDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private companion object {
        const val TMP_DIR = ".tmp"
        const val TRIM_INTERVAL = 32
        const val DEFAULT_MAX_BYTES = 128L * 1024L * 1024L
    }
}
