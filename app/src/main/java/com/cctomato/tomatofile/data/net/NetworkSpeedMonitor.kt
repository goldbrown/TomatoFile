package com.cctomato.tomatofile.data.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/** Current throughput in bytes per second for remote transfers. */
data class NetworkSpeed(
    val downloadBytesPerSecond: Long = 0L,
    val uploadBytesPerSecond: Long = 0L
) {
    val isActive: Boolean
        get() = downloadBytesPerSecond > 0L || uploadBytesPerSecond > 0L
}

/**
 * App-wide transfer meter. Protocol clients feed byte counts in, and a ticker samples them into a
 * trailing one-second window so the UI shows a stable speed that decays to zero once idle.
 *
 * The ticker starts on the first byte and stops itself shortly after traffic drains, so an idle
 * or backgrounded app does no periodic work.
 */
class NetworkSpeedMonitor(
    private val clock: () -> Long = { System.nanoTime() },
    private val autoStart: Boolean = true
) {
    private val downloadTotal = AtomicLong(0L)
    private val uploadTotal = AtomicLong(0L)

    private val _speed = MutableStateFlow(NetworkSpeed())
    val speed: StateFlow<NetworkSpeed> = _speed.asStateFlow()

    private val points = ArrayDeque<Point>()
    @Volatile
    private var ticker: Job? = null

    fun addDownload(bytes: Long) {
        if (bytes <= 0L) return
        downloadTotal.addAndGet(bytes)
        if (autoStart) ensureTicker()
    }

    fun addUpload(bytes: Long) {
        if (bytes <= 0L) return
        uploadTotal.addAndGet(bytes)
        if (autoStart) ensureTicker()
    }

    @Synchronized
    private fun ensureTicker() {
        if (ticker?.isActive == true) return
        ticker = CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { runTicker() }
    }

    private suspend fun runTicker() {
        var idleTicks = 0
        try {
            while (currentCoroutineContext().isActive) {
                delay(SAMPLE_INTERVAL_MS)
                sample()
                if (_speed.value.isActive) {
                    idleTicks = 0
                    continue
                }
                idleTicks++
                if (idleTicks < IDLE_STOP_TICKS) continue
                var hasNewBytes: Boolean
                synchronized(this) {
                    val sampled = points.lastOrNull()
                    hasNewBytes = sampled != null &&
                        (sampled.download != downloadTotal.get() ||
                            sampled.upload != uploadTotal.get())
                    if (!hasNewBytes) ticker = null
                }
                if (!hasNewBytes) return
                idleTicks = 0
            }
        } finally {
            val job = coroutineContext[Job]
            synchronized(this) {
                if (ticker === job) ticker = null
            }
        }
    }

    /**
     * Recomputes throughput from the counters. Public so tests can drive it with a fake clock
     * instead of waiting for real ticks.
     */
    @Synchronized
    fun sample() {
        val now = clock()
        val last = points.lastOrNull()
        if (last != null && now - last.timeNanos > IDLE_RESET_NANOS) {
            // The ticker was paused so long that attributing the gap bytes to a one-second window
            // would be wrong; start a fresh window and let the next ticks measure real traffic.
            points.clear()
        }
        points.addLast(Point(now, downloadTotal.get(), uploadTotal.get()))
        _speed.value = computeSpeedLocked(now)
    }

    private fun computeSpeedLocked(now: Long): NetworkSpeed {
        if (points.size < 2) return NetworkSpeed()
        val windowStart = now - WINDOW_NANOS
        // Drop points fully behind the window, keeping the last one at/before the boundary.
        while (points.size > 1 && points[1].timeNanos <= windowStart) {
            points.removeFirst()
        }
        if (points.size < 2) return NetworkSpeed()
        val first = points.first()
        val current = points.last()
        val baseDownload: Long
        val baseUpload: Long
        val elapsedNanos: Long
        if (first.timeNanos >= windowStart) {
            baseDownload = first.download
            baseUpload = first.upload
            elapsedNanos = now - first.timeNanos
        } else {
            // Interpolate the counters at the exact window boundary between the two points that
            // straddle it, so the rate always covers exactly one second.
            val next = points[1]
            val span = next.timeNanos - first.timeNanos
            val ratio = if (span > 0L) {
                (windowStart - first.timeNanos).toDouble() / span
            } else {
                0.0
            }
            baseDownload = first.download + ((next.download - first.download) * ratio).toLong()
            baseUpload = first.upload + ((next.upload - first.upload) * ratio).toLong()
            elapsedNanos = WINDOW_NANOS
        }
        if (elapsedNanos <= 0L) return NetworkSpeed()
        val seconds = elapsedNanos / 1_000_000_000.0
        return NetworkSpeed(
            downloadBytesPerSecond =
                ((current.download - baseDownload).coerceAtLeast(0L) / seconds).toLong(),
            uploadBytesPerSecond =
                ((current.upload - baseUpload).coerceAtLeast(0L) / seconds).toLong()
        )
    }

    private data class Point(val timeNanos: Long, val download: Long, val upload: Long)

    companion object {
        const val SAMPLE_INTERVAL_MS = 500L
        private const val WINDOW_NANOS = 1_000_000_000L
        private const val IDLE_RESET_NANOS = 2_000_000_000L
        private const val IDLE_STOP_TICKS = 2
    }
}

/** Wraps a stream and reports every byte actually transferred through it. */
class CountingInputStream(
    input: InputStream,
    private val onBytes: (Long) -> Unit
) : FilterInputStream(input) {

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) onBytes(1L)
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = super.read(b, off, len)
        if (count > 0) onBytes(count.toLong())
        return count
    }

    override fun skip(n: Long): Long {
        val skipped = super.skip(n)
        if (skipped > 0L) onBytes(skipped)
        return skipped
    }
}
