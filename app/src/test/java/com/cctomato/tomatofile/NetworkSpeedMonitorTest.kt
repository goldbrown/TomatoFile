package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.net.CountingInputStream
import com.cctomato.tomatofile.data.net.NetworkSpeedMonitor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

/** The monitor is driven by a fake clock so windowing and decay are deterministic. */
class NetworkSpeedMonitorTest {

    private var now = 0L
    private val monitor = NetworkSpeedMonitor(clock = { now }, autoStart = false)
    private val halfSecond = 500_000_000L

    @Test
    fun computesDownloadAndUploadRatesOverTheWindow() {
        monitor.sample()
        monitor.addDownload(500_000L)
        now += halfSecond
        monitor.sample()
        assertEquals(1_000_000L, monitor.speed.value.downloadBytesPerSecond)
        assertEquals(0L, monitor.speed.value.uploadBytesPerSecond)

        monitor.addUpload(100_000L)
        now += halfSecond
        monitor.sample()
        // At t=1s the window still spans the first second.
        assertEquals(500_000L, monitor.speed.value.downloadBytesPerSecond)
        assertEquals(100_000L, monitor.speed.value.uploadBytesPerSecond)
    }

    @Test
    fun speedDropsToZeroAfterTheWindowPassesWithoutTraffic() {
        monitor.sample()
        monitor.addDownload(1_000_000L)
        now += halfSecond
        monitor.sample()
        assertTrue(monitor.speed.value.isActive)

        now += halfSecond
        monitor.sample()
        now += halfSecond
        monitor.sample()
        assertEquals(0L, monitor.speed.value.downloadBytesPerSecond)
        assertFalse(monitor.speed.value.isActive)
    }

    @Test
    fun longIdleGapResetsTheWindowInsteadOfUnderreporting() {
        monitor.sample()
        monitor.addDownload(500_000L)
        now += halfSecond
        monitor.sample()
        assertEquals(1_000_000L, monitor.speed.value.downloadBytesPerSecond)

        // 10 seconds pass without sampling (e.g. ticker paused); the stale window is dropped.
        now += 10_000_000_000L
        monitor.sample()
        assertEquals(0L, monitor.speed.value.downloadBytesPerSecond)

        // New traffic after the reset is measured over the normal interval.
        monitor.addDownload(500_000L)
        now += halfSecond
        monitor.sample()
        assertEquals(1_000_000L, monitor.speed.value.downloadBytesPerSecond)
    }

    @Test
    fun trailingWindowKeepsExactRateAcrossTicks() {
        monitor.sample() // t=0
        now += halfSecond
        monitor.sample() // t=0.5
        now += halfSecond
        monitor.sample() // t=1.0
        monitor.addDownload(500_000L)
        now += halfSecond
        monitor.sample() // t=1.5: window [0.5, 1.5] contains 500 KB
        assertEquals(500_000L, monitor.speed.value.downloadBytesPerSecond)

        now += halfSecond
        monitor.sample() // t=2.0: window [1.0, 2.0] still contains the 500 KB once
        assertEquals(500_000L, monitor.speed.value.downloadBytesPerSecond)

        now += halfSecond
        monitor.sample() // t=2.5: window [1.5, 2.5] excludes the burst
        assertEquals(0L, monitor.speed.value.downloadBytesPerSecond)
    }

    @Test
    fun countingStreamReportsBytesForReadsAndSkips() {
        var total = 0L
        val stream = CountingInputStream(
            ByteArrayInputStream(ByteArray(10) { (it + 1).toByte() })
        ) { total += it }

        assertEquals(1, stream.read())
        val buffer = ByteArray(4)
        assertEquals(4, stream.read(buffer, 0, 4))
        assertEquals(2L, stream.skip(2L))
        assertEquals(3, stream.read(buffer, 0, 4))
        assertEquals(-1, stream.read())
        assertEquals(10L, total)
    }
}
