package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.cache.ThumbnailCache
import com.cctomato.tomatofile.data.model.FileEntry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class ThumbnailCacheTest {
    private lateinit var dir: File
    private lateinit var cache: ThumbnailCache

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "tomato-thumb-test-${System.nanoTime()}")
        dir.mkdirs()
        cache = ThumbnailCache(dir, maxBytes = 250L)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun entry(path: String, size: Long = 100L, modified: Long = 5000L) = FileEntry(
        name = path.substringAfterLast('/'),
        path = path,
        isDirectory = false,
        size = size,
        lastModified = modified
    )

    private suspend fun store(sourceId: String, entry: FileEntry, payloadSize: Int = 120): File {
        val temp = cache.createTempFile()
        temp.writeBytes(ByteArray(payloadSize) { 1 })
        return cache.commit(sourceId, entry, temp)
    }

    @Test
    fun commitStoresAndFindsBySourceAndMetadataKey() = runBlocking {
        val first = entry("/a.jpg")
        assertNull(cache.find("s1", first))

        val stored = store("s1", first)
        assertTrue(stored.isFile)
        assertEquals(stored.absolutePath, cache.find("s1", first)?.absolutePath)

        // A modified remote file misses until its new thumbnail is generated.
        assertNull(cache.find("s1", first.copy(lastModified = 6000L)))
        assertNull(cache.find("s1", first.copy(size = 101L)))
        assertNull(cache.find("s2", first))
    }

    @Test
    fun clearSourceOnlyRemovesThatSource() = runBlocking {
        val entry = entry("/a.jpg")
        store("s1", entry)
        store("s2", entry)

        cache.clearSource("s1")
        assertNull(cache.find("s1", entry))
        assertNotNull(cache.find("s2", entry))

        cache.clearAll()
        assertNull(cache.find("s2", entry))
    }

    @Test
    fun trimEvictsLeastRecentlyUsedFiles() = runBlocking {
        val local = ThumbnailCache(dir, maxBytes = 250L)
        val a = store("s1", entry("/a.jpg"))
        val b = store("s1", entry("/b.jpg"))
        val c = store("s1", entry("/c.jpg"))
        a.setLastModified(1_000L)
        b.setLastModified(2_000L)
        c.setLastModified(3_000L)
        assertFalse(a == b || b == c || a == c)

        local.trimToLimit()
        assertFalse(a.exists())
        assertTrue(b.exists())
        assertTrue(c.exists())
        val total = listOf(b, c).sumOf { it.length() }
        assertTrue(total <= 250L)
    }
}
