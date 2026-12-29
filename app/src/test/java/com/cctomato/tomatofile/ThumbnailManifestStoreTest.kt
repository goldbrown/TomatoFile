package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.thumb.ThumbnailManifestStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ThumbnailManifestStoreTest {
    private var now = 1_000L
    private val store = ThumbnailManifestStore(
        ttlMillis = 60_000L,
        negativeTtlMillis = 10_000L,
        clock = { now }
    )

    private val manifestJson = """
        {"version":1,"items":{"a.jpg":{"size":100,"mtime":1700000000,"thumb":"a.jpg"}}}
    """.trimIndent()

    @Test
    fun cachesManifestWithinTtl() = runBlocking {
        val loads = AtomicInteger()
        val loader: suspend () -> String? = {
            loads.incrementAndGet()
            manifestJson
        }

        val first = store.get("s1", "/Photos", loader)
        val second = store.get("s1", "/Photos/", loader)
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(1, loads.get())

        now += 60_001L
        assertNotNull(store.get("s1", "/Photos", loader))
        assertEquals(2, loads.get())
    }

    @Test
    fun negativeResultIsCachedBrieflyThenRetried() = runBlocking {
        val loads = AtomicInteger()
        val missing: suspend () -> String? = { loads.incrementAndGet(); null }

        assertNull(store.get("s1", "/Photos", missing))
        assertNull(store.get("s1", "/Photos", missing))
        assertEquals(1, loads.get())

        now += 10_001L
        assertNotNull(store.get("s1", "/Photos") { loads.incrementAndGet(); manifestJson })
        assertEquals(2, loads.get())
    }

    @Test
    fun invalidateForcesReloadForThatDirectoryOnly() = runBlocking {
        val loads = AtomicInteger()
        val loader: suspend () -> String? = { loads.incrementAndGet(); manifestJson }

        store.get("s1", "/a", loader)
        store.get("s1", "/b", loader)
        store.invalidate("s1", "/a")
        store.get("s1", "/a", loader)
        store.get("s1", "/b", loader)
        assertEquals(3, loads.get())

        store.invalidateSource("s1")
        store.get("s1", "/b", loader)
        assertEquals(4, loads.get())
    }

    @Test
    fun concurrentRequestsShareOneLoad() = runBlocking {
        val loads = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val loader: suspend () -> String? = {
            loads.incrementAndGet()
            started.complete(Unit)
            gate.await()
            manifestJson
        }

        val shared = (1..8).map {
            async(Dispatchers.Default) { store.get("s1", "/shared", loader) }
        }
        started.await()
        gate.complete(Unit)
        awaitAll(*shared.toTypedArray())
        assertEquals(1, loads.get())
    }
}
