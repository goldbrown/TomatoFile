package com.cctomato.tomatofile.data.repo

import com.cctomato.tomatofile.data.cache.ListingCache
import com.cctomato.tomatofile.data.cache.RemoteCache
import com.cctomato.tomatofile.data.cache.StreamCache
import com.cctomato.tomatofile.data.fs.FileSystemClient
import com.cctomato.tomatofile.data.fs.FileSystemException
import com.cctomato.tomatofile.data.fs.FtpFileSystem
import com.cctomato.tomatofile.data.fs.LocalFileSystem
import com.cctomato.tomatofile.data.fs.PreconsumedBytes
import com.cctomato.tomatofile.data.fs.SmbFileSystem
import com.cctomato.tomatofile.data.fs.WebDavFileSystem
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.FsPaths
import com.cctomato.tomatofile.data.model.SourceType
import com.cctomato.tomatofile.data.net.CountingInputStream
import com.cctomato.tomatofile.data.net.NetworkSpeedMonitor
import com.cctomato.tomatofile.data.thumb.ThumbnailProtocol
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Entry point used by the UI: creates protocol clients, lists directories, and resolves a remote
 * file to a cached local file for previews.
 */
class FileRepository(
    private val cache: RemoteCache,
    private val networkSpeed: NetworkSpeedMonitor,
    val streamCache: StreamCache? = null,
    private val listingCache: ListingCache = ListingCache()
) {
    private val clients = ConcurrentHashMap<String, FileSystemClient>()

    fun client(source: FileSource): FileSystemClient = clients.getOrPut(source.id) {
        val raw = when (source.type) {
            SourceType.LOCAL -> LocalFileSystem(source)
            SourceType.WEBDAV -> WebDavFileSystem(source)
            SourceType.SMB -> SmbFileSystem(source)
            SourceType.FTP -> FtpFileSystem(source)
        }
        // Wrap every remote client so previews, thumbnails, playback streams and uploads all
        // feed the same speed meter; local file access never counts as network traffic.
        if (source.type == SourceType.LOCAL) raw else CountingFileSystemClient(raw, networkSpeed)
    }

    suspend fun list(
        source: FileSource,
        path: String,
        forceRefresh: Boolean = false
    ): List<FileEntry> {
        val normalized = FsPaths.normalize(path)
        return listingCache.getOrLoad(source.id, normalized, forceRefresh) {
            withContext(Dispatchers.IO) {
                val entries = client(source).list(normalized)
                // Pre-generated thumbnails live in a reserved root folder; keep it out of the browser.
                if (ThumbnailProtocol.supports(source.type)) {
                    entries.filterNot { ThumbnailProtocol.isReservedPath(it.path) }
                } else {
                    entries
                }
            }
        }
    }

    suspend fun test(source: FileSource): Int = list(source, "/", forceRefresh = true).size

    /** Opens a raw stream (optionally at a byte offset) without going through the preview cache. */
    suspend fun openStream(source: FileSource, path: String, position: Long = 0L): java.io.InputStream =
        withContext(Dispatchers.IO) {
            client(source).openStream(path, position)
        }

    /** Downloads (or reuses) a local copy for previews. Local sources are returned in place. */
    suspend fun localFile(source: FileSource, entry: FileEntry): File = withContext(Dispatchers.IO) {
        if (entry.isDirectory) throw IllegalArgumentException("目录不能作为文件预览")
        if (source.type == SourceType.LOCAL) {
            val local = client(source) as LocalFileSystem
            local.fileFor(entry.path)
        } else {
            cache.get(source, entry) { client(source).openStream(entry.path) }
        }
    }

    /** Uploads a local stream into [directory] under [name] and drops any stale cached copy. */
    suspend fun upload(
        source: FileSource,
        directory: String,
        name: String,
        input: InputStream,
        size: Long,
        mimeType: String
    ): String = withContext(Dispatchers.IO) {
        if (name.isBlank() || name == "." || name == ".." ||
            name.contains('/') || name.contains('\\')
        ) {
            throw FileSystemException("文件名无效：$name")
        }
        val target = FsPaths.join(directory, name)
        client(source).upload(target, input, size, mimeType)
        listingCache.invalidate(source.id, directory)
        if (source.type != SourceType.LOCAL) {
            // The PUT already succeeded; finish the cache cleanup even if the caller was cancelled.
            withContext(NonCancellable) {
                cache.invalidate(source.id, target)
                streamCache?.invalidate(source.id, target)
            }
        }
        target
    }

    suspend fun invalidate(sourceId: String) {
        listingCache.invalidateSource(sourceId)
        val removed = clients.remove(sourceId)
        if (removed != null) runCatching { removed.close() }
    }

    suspend fun invalidateAll() {
        listingCache.clear()
        val snapshot = clients.values.toList()
        clients.clear()
        snapshot.forEach { runCatching { it.close() } }
    }

    suspend fun close() = invalidateAll()

    fun cachedFileCount(): Int = clients.size
}

/** Decorator that reports downloaded and uploaded bytes to [monitor]. */
private class CountingFileSystemClient(
    private val delegate: FileSystemClient,
    private val monitor: NetworkSpeedMonitor
) : FileSystemClient {

    override suspend fun list(path: String): List<FileEntry> = delegate.list(path)

    override suspend fun openStream(path: String): InputStream =
        wrapDownload(delegate.openStream(path))

    override suspend fun openStream(path: String, position: Long): InputStream =
        wrapDownload(delegate.openStream(path, position))

    private fun wrapDownload(stream: InputStream): InputStream {
        if (stream is PreconsumedBytes) {
            val preconsumed = stream.takePreconsumedBytes()
            if (preconsumed > 0L) monitor.addDownload(preconsumed)
        }
        return CountingInputStream(stream) { monitor.addDownload(it) }
    }

    override suspend fun upload(path: String, input: InputStream, size: Long, mimeType: String) {
        val counted = CountingInputStream(input) { monitor.addUpload(it) }
        delegate.upload(path, counted, size, mimeType)
    }

    override suspend fun close() = delegate.close()
}