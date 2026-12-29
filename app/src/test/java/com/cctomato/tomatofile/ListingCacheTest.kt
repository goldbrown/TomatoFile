package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.cache.ListingCache
import com.cctomato.tomatofile.data.model.FileEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ListingCacheTest {
    private var now = 1_000L
    private val cache = ListingCache(ttlMillis = 60_000L, clock = { now })

    private fun entries(name: String) = listOf(
        FileEntry(name = name, path = "/$name", isDirectory = false)
    )

    @Test
    fun cachesListingWithinTtlAndReloadsAfterExpiry() = runBlocking {
        val loads = AtomicInteger()
        val loader: suspend () -> List<FileEntry> = {
            loads.incrementAndGet()
            entries("a.jpg")
        }

        val first = cache.getOrLoad("s1", "/Photos", forceRefresh = false, loader = loader)
        val second = cache.getOrLoad("s1", "/Photos/", forceRefresh = false, loader = loader)
        assertEquals(1, loads.get())
        assertEquals(first, second)

        now += 60_001L
        cache.getOrLoad("s1", "/Photos", forceRefresh = false, loader = loader)
        assertEquals(2, loads.get())
    }

    @Test
    fun forceRefreshBypassesWarmEntry() = runBlocking {
        val loads = AtomicInteger()
        val loader: suspend () -> List<FileEntry> = {
            val count = loads.incrementAndGet()
            entries("a$count.jpg")
        }

        val first = cache.getOrLoad("s1", "/Photos", forceRefresh = false, loader = loader)
        val second = cache.getOrLoad("s1", "/Photos", forceRefresh = true, loader = loader)
        assertEquals(2, loads.get())
        assertEquals("/a1.jpg", first.single().path)
        assertEquals("/a2.jpg", second.single().path)
    }

    @Test
    fun concurrentRequestsShareOneLoad() = runBlocking {
        val loads = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val loader: suspend () -> List<FileEntry> = {
            loads.incrementAndGet()
            started.complete(Unit)
            gate.await()
            entries("a.jpg")
        }

        val jobs = (1..8).map {
            async(Dispatchers.Default) {
                cache.getOrLoad("s1", "/Photos", forceRefresh = false, loader = loader)
            }
        }
        started.await()
        gate.complete(Unit)
        val results = awaitAll(*jobs.toTypedArray())
        assertEquals(1, loads.get())
        assertTrue(results.all { it.single().path == "/a.jpg" })
    }

    @Test
    fun invalidateOnlyAffectsMatchingSourceAndPath() = runBlocking {
        val loads = AtomicInteger()
        val loader: suspend () -> List<FileEntry> = {
            loads.incrementAndGet()
            entries("a.jpg")
        }

        cache.getOrLoad("s1", "/a", forceRefresh = false, loader = loader)
        cache.getOrLoad("s1", "/b", forceRefresh = false, loader = loader)
        cache.getOrLoad("s2", "/a", forceRefresh = false, loader = loader)
        assertEquals(3, loads.get())

        cache.invalidate("s1", "/a")
        cache.getOrLoad("s1", "/a", forceRefresh = false, loader = loader)
        assertEquals(4, loads.get())

        cache.invalidateSource("s1")
        cache.getOrLoad("s1", "/b", forceRefresh = false, loader = loader)
        cache.getOrLoad("s2", "/a", forceRefresh = false, loader = loader)
        assertEquals(5, loads.get())
    }

    @Test
    fun failedLoadIsNotCached() = runBlocking {
        val loads = AtomicInteger()
        val failing: suspend () -> List<FileEntry> = {
            loads.incrementAndGet()
            throw IllegalStateException("network down")
        }

        val first = runCatching {
            cache.getOrLoad("s1", "/a", forceRefresh = false, loader = failing)
        }
        assertTrue(first.isFailure)

        val second = cache.getOrLoad("s1", "/a", forceRefresh = false) {
            loads.incrementAndGet()
            entries("a.jpg")
        }
        assertEquals(2, loads.get())
        assertEquals("/a.jpg", second.single().path)
    }
}
