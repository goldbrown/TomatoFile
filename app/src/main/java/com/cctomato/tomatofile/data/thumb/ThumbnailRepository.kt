package com.cctomato.tomatofile.data.thumb

import com.cctomato.tomatofile.data.cache.ThumbnailCache
import com.cctomato.tomatofile.data.fs.FileSystemException
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.FsPaths
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.data.repo.FileRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves a local thumbnail file for an image entry.
 *
 * Order: local thumbnail cache -> pre-generated WebDAV thumbnail (see [ThumbnailProtocol]) ->
 * generate from the original image. Downloads are de-duplicated per entry, concurrency is
 * bounded, and cancellation stops copying from the network.
 */
class ThumbnailRepository(
    private val cache: ThumbnailCache,
    private val repository: FileRepository,
    private val manifests: ThumbnailManifestStore = ThumbnailManifestStore(),
    private val generator: ThumbnailGenerator = AndroidThumbnailGenerator,
    maxConcurrent: Int = 3
) {
    private val semaphore = Semaphore(maxConcurrent)
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun thumbnail(source: FileSource, entry: FileEntry): File =
        withContext(Dispatchers.IO) {
            if (entry.isDirectory) throw IllegalArgumentException("目录没有缩略图")
            cache.find(source.id, entry)?.let { return@withContext it }

            val lockKey = cache.pathFor(source.id, entry).absolutePath
            val lock = locks.getOrPut(lockKey) { Mutex() }
            return@withContext lock.withLock {
                cache.find(source.id, entry)?.let { return@withLock it }
                semaphore.withPermit {
                    currentCoroutineContext().ensureActive()
                    produce(source, entry)
                }
            }
        }

    fun invalidateDirectory(sourceId: String, directory: String) {
        manifests.invalidate(sourceId, directory)
    }

    fun invalidateSource(sourceId: String) {
        manifests.invalidateSource(sourceId)
    }

    suspend fun clearSource(sourceId: String) {
        cache.clearSource(sourceId)
        manifests.invalidateSource(sourceId)
    }

    suspend fun clearAll() {
        cache.clearAll()
        manifests.clear()
    }

    private suspend fun produce(source: FileSource, entry: FileEntry): File {
        if (ThumbnailProtocol.supports(source.type)) {
            serverThumbnail(source, entry)?.let { return it }
        }
        return generateFromOriginal(source, entry)
    }

    private suspend fun serverThumbnail(source: FileSource, entry: FileEntry): File? {
        val directory = FsPaths.parent(entry.path)
        val manifest = manifests.get(source.id, directory) {
            loadManifestText(source, ThumbnailProtocol.manifestPath(directory))
        } ?: return null
        // The manifest is keyed by the on-disk file name, which matches the path segment from
        // PROPFIND hrefs (displayname may differ on some servers).
        val item = manifest.items[FsPaths.name(entry.path)] ?: return null
        if (!item.matches(entry)) return null
        val thumbPath = ThumbnailProtocol.thumbnailPath(directory, item.thumb) ?: return null

        val downloaded = cache.createTempFile()
        return try {
            repository.openStream(source, thumbPath).use { input ->
                downloaded.outputStream().use { output -> copyCancellable(input, output) }
            }
            encode(source.id, entry, downloaded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        } finally {
            downloaded.delete()
        }
    }

    private suspend fun generateFromOriginal(source: FileSource, entry: FileEntry): File {
        var downloaded: File? = null
        try {
            val inputFile: File = if (source.type == SourceType.LOCAL) {
                repository.localFile(source, entry)
            } else {
                val temp = cache.createTempFile().also { downloaded = it }
                repository.openStream(source, entry.path).use { input ->
                    temp.outputStream().use { output -> copyCancellable(input, output) }
                }
                temp
            }
            return encode(source.id, entry, inputFile)
        } finally {
            downloaded?.delete()
        }
    }

    private suspend fun encode(sourceId: String, entry: FileEntry, input: File): File {
        val output = cache.createTempFile()
        try {
            val ok = withContext(Dispatchers.Default) { generator.generate(input, output) }
            if (!ok) throw FileSystemException("无法生成图片缩略图")
            return cache.commit(sourceId, entry, output)
        } catch (t: Throwable) {
            output.delete()
            throw t
        }
    }

    private suspend fun loadManifestText(source: FileSource, path: String): String? {
        repository.openStream(source, path).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > MAX_MANIFEST_BYTES) return null
                out.write(buffer, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private suspend fun copyCancellable(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
    }

    private companion object {
        const val MAX_MANIFEST_BYTES = 4 * 1024 * 1024
    }
}
