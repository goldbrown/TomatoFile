package com.cctomato.tomatofile.data.thumb

import com.cctomato.tomatofile.data.model.FsPaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Small in-memory cache for per-directory thumbnail manifests. A missing or malformed manifest
 * is cached too so a directory without server thumbnails does not issue one failing request per
 * visible image.
 */
class ThumbnailManifestStore(
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val negativeTtlMillis: Long = DEFAULT_NEGATIVE_TTL_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private data class Cached(val manifest: ThumbnailManifest?, val expiresAt: Long)

    private val entries = ConcurrentHashMap<String, Cached>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * Returns the manifest for [directory], loading it through [loader] on a miss. Throws only
     * cancellation; network and parse failures are treated as "no server manifest".
     */
    suspend fun get(
        sourceId: String,
        directory: String,
        loader: suspend () -> String?
    ): ThumbnailManifest? {
        val key = key(sourceId, directory)
        val now = clock()
        entries[key]?.let { if (it.expiresAt > now) return it.manifest }

        val lock = locks.getOrPut(key) { Mutex() }
        return lock.withLock {
            val current = clock()
            entries[key]?.let { if (it.expiresAt > current) return@withLock it.manifest }

            val parsed = try {
                loader()?.let { ThumbnailProtocol.parseManifest(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            val ttl = if (parsed == null) negativeTtlMillis else ttlMillis
            entries[key] = Cached(parsed, clock() + ttl)
            parsed
        }
    }

    fun invalidate(sourceId: String, directory: String) {
        entries.remove(key(sourceId, directory))
    }

    fun invalidateSource(sourceId: String) {
        entries.keys.removeIf { it.startsWith("$sourceId|") }
    }

    fun clear() {
        entries.clear()
    }

    private fun key(sourceId: String, directory: String): String =
        "$sourceId|${FsPaths.normalize(directory)}"

    private companion object {
        const val DEFAULT_TTL_MILLIS = 60_000L
        const val DEFAULT_NEGATIVE_TTL_MILLIS = 15_000L
    }
}
