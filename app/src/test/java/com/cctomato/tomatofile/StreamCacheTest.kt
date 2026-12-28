package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.cache.StreamCache
import com.cctomato.tomatofile.data.model.FileEntry
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.SourceType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.io.File

class StreamCacheTest {

    private lateinit var dir: File
    private var limit = Long.MAX_VALUE
    private lateinit var cache: StreamCache
    private val source = FileSource(id = "s1", type = SourceType.WEBDAV, name = "dav")

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "tomato-stream-test-${System.nanoTime()}")
        dir.mkdirs()
        cache = StreamCache(dir) { limit }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun entry(path: String, size: Long, modified: Long = 1000L) = FileEntry(
        name = path.trimStart('/'),
        path = path,
        isDirectory = false,
        size = size,
        lastModified = modified
    )

    private fun fetcher(
        payload: ByteArray,
        calls: MutableList<Pair<Long, Int>>
    ): suspend (Long, Int) -> ByteArray = { offset, length ->
        calls += offset to length
        val start = offset.toInt()
        val end = minOf((offset + length).toLong(), payload.size.toLong()).toInt()
        if (start >= end) ByteArray(0) else payload.copyOfRange(start, end)
    }

    @Test
    fun firstReadFetchesAndSecondReadUsesDiskCache() = runBlocking {
        val payload = ByteArray(10_000) { (it % 251).toByte() }
        val calls = mutableListOf<Pair<Long, Int>>()
        val file = entry("/video.mp4", payload.size.toLong())
        val fetch = fetcher(payload, calls)

        val first = cache.read(source, file, 0L, 1000, fetch)
        assertArrayEquals(payload.copyOfRange(0, 1000), first)
        assertEquals(listOf(0L to 1000), calls)

        val second = cache.read(source, file, 0L, 1000, fetch)
        assertArrayEquals(first, second)
        assertEquals(1, calls.size)
    }

    @Test
    fun fillsOnlyMissingRangesAndMergesAdjacentCachedBytes() = runBlocking {
        val payload = ByteArray(10_000) { (it % 251).toByte() }
        val calls = mutableListOf<Pair<Long, Int>>()
        val file = entry("/video.mp4", payload.size.toLong())
        val fetch = fetcher(payload, calls)

        cache.read(source, file, 0L, 1000, fetch)
        val second = cache.read(source, file, 500L, 1000, fetch)
        assertArrayEquals(payload.copyOfRange(500, 1500), second)
        // [500,1000) came from disk; only the hole [1000,1500) was fetched.
        assertEquals(listOf(0L to 1000, 1000L to 500), calls)

        val third = cache.read(source, file, 0L, 1500, fetch)
        assertArrayEquals(payload.copyOfRange(0, 1500), third)
        assertEquals(2, calls.size)
    }

    @Test
    fun readingBeforeCachedTailFetchesOnlyTheGap() = runBlocking {
        val payload = ByteArray(10_000) { (it % 251).toByte() }
        val calls = mutableListOf<Pair<Long, Int>>()
        val file = entry("/video.mp4", payload.size.toLong())
        val fetch = fetcher(payload, calls)

        cache.read(source, file, 4000L, 1000, fetch)
        val result = cache.read(source, file, 3000L, 2000, fetch)
        assertArrayEquals(payload.copyOfRange(3000, 5000), result)
        assertEquals(listOf(4000L to 1000, 3000L to 1000), calls)
    }

    @Test
    fun remoteChangeInvalidatesCachedRanges() = runBlocking {
        val payload = ByteArray(2000) { (it % 251).toByte() }
        val calls = mutableListOf<Pair<Long, Int>>()
        val fetch = fetcher(payload, calls)

        cache.read(source, entry("/video.mp4", 2000, modified = 1000), 0L, 1000, fetch)
        assertEquals(1, calls.size)

        val newer = cache.read(source, entry("/video.mp4", 2000, modified = 2000), 0L, 1000, fetch)
        assertArrayEquals(payload.copyOfRange(0, 1000), newer)
        assertEquals(2, calls.size)

        val changedSize = cache.read(source, entry("/video.mp4", 1500, modified = 2000), 0L, 1000, fetch)
        assertArrayEquals(payload.copyOfRange(0, 1000), changedSize)
        assertEquals(3, calls.size)
    }

    @Test
    fun lruEvictsLeastRecentEntryWhenOverLimit() = runBlocking {
        limit = 1500L
        val payloadA = ByteArray(1000) { 1 }
        val payloadB = ByteArray(1000) { 2 }
        val callsA = mutableListOf<Pair<Long, Int>>()
        val callsB = mutableListOf<Pair<Long, Int>>()
        val fetchA = fetcher(payloadA, callsA)
        val fetchB = fetcher(payloadB, callsB)
        val fileA = entry("/a.mp4", 1000)
        val fileB = entry("/b.mp4", 1000)

        cache.read(source, fileA, 0L, 1000, fetchA)
        cache.read(source, fileB, 0L, 1000, fetchB)
        assertEquals(1, cache.stats().itemCount)

        cache.read(source, fileB, 0L, 1000, fetchB)
        assertEquals(1, callsB.size)

        cache.read(source, fileA, 0L, 1000, fetchA)
        assertEquals(2, callsA.size)
    }

    @Test
    fun invalidateAndClearSourceDropCachedData() = runBlocking {
        val payload = ByteArray(1000) { (it % 251).toByte() }
        val calls = mutableListOf<Pair<Long, Int>>()
        val file = entry("/video.mp4", 1000)
        val fetch = fetcher(payload, calls)

        cache.read(source, file, 0L, 1000, fetch)
        assertEquals(1000L, cache.stats().totalBytes)

        cache.invalidate(source.id, file.path)
        assertEquals(0L, cache.stats().totalBytes)

        cache.read(source, file, 0L, 1000, fetch)
        assertEquals(2, calls.size)
        cache.clearSource(source.id)
        assertEquals(0, cache.stats().itemCount)
    }

    @Test
    fun shortFetchIsCachedWithoutInventingBytes() = runBlocking {
        val payload = ByteArray(600) { (it % 251).toByte() }
        val calls = mutableListOf<Pair<Long, Int>>()
        val file = entry("/video.mp4", 1000)
        val fetch = fetcher(payload, calls)

        val result = cache.read(source, file, 0L, 1000, fetch)
        assertEquals(600, result.size)
        assertArrayEquals(payload, result)

        val again = cache.read(source, file, 0L, 1000, fetch)
        assertEquals(600, again.size)
        assertArrayEquals(payload, again)
    }
}
