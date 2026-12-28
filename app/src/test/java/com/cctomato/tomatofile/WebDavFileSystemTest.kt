package com.cctomato.tomatofile

import com.cctomato.tomatofile.data.fs.FileSystemException
import com.cctomato.tomatofile.data.fs.WebDavFileSystem
import com.cctomato.tomatofile.data.model.FileSource
import com.cctomato.tomatofile.data.model.SourceType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/**
 * Exercises the WebDAV upload path against a real local socket: servers expect a PUT to the
 * encoded target path with Basic auth and the exact request body. A raw ServerSocket is used
 * because the test must see the un-decoded request target and chunked bodies.
 */
class WebDavFileSystemTest {

    private class Captured(
        val method: String,
        val path: String,
        val authorization: String?,
        val contentType: String?,
        val body: ByteArray
    )

    private class RawServer {
        private val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val captured = AtomicReference<Captured>()
        @Volatile
        var responseCode = 201

        init {
            Thread {
                runCatching { handle() }
            }.apply { isDaemon = true }.start()
        }

        private fun handle() {
            socket.accept().use { connection ->
                val input = connection.getInputStream()
                val output = connection.getOutputStream()
                val requestLine = readLine(input)
                val parts = requestLine.split(" ")
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input)
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] =
                            line.substring(colon + 1).trim()
                    }
                }
                val body = if (headers["transfer-encoding"]?.contains("chunked", true) == true) {
                    readChunked(input)
                } else {
                    val length = headers["content-length"]?.toIntOrNull() ?: 0
                    val buffer = ByteArray(length)
                    var done = 0
                    while (done < length) {
                        val read = input.read(buffer, done, length - done)
                        if (read < 0) break
                        done += read
                    }
                    buffer.copyOf(done)
                }
                captured.set(
                    Captured(
                        method = parts.getOrElse(0) { "" },
                        path = parts.getOrElse(1) { "" },
                        authorization = headers["authorization"],
                        contentType = headers["content-type"],
                        body = body
                    )
                )
                val reason = if (responseCode == 201) "Created" else "Error"
                val location = if (responseCode in 300..399) {
                    "Location: http://127.0.0.1:$port/moved\r\n"
                } else {
                    ""
                }
                val response = "HTTP/1.1 $responseCode $reason\r\n$location" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                output.write(response.toByteArray(StandardCharsets.US_ASCII))
                output.flush()
            }
        }

        private fun readLine(input: InputStream): String {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) break
                if (b == '\n'.code) break
                if (b != '\r'.code) out.write(b)
            }
            return out.toString(StandardCharsets.US_ASCII.name())
        }

        private fun readChunked(input: InputStream): ByteArray {
            val out = ByteArrayOutputStream()
            while (true) {
                val size = readLine(input).substringBefore(';').trim().toInt(16)
                if (size == 0) {
                    readLine(input)
                    break
                }
                val chunk = ByteArray(size)
                var done = 0
                while (done < size) {
                    val read = input.read(chunk, done, size - done)
                    if (read < 0) break
                    done += read
                }
                out.write(chunk.copyOf(done))
                readLine(input)
            }
            return out.toByteArray()
        }

        fun close() {
            runCatching { socket.close() }
        }
    }

    private val server = RawServer()

    private fun source() = FileSource(
        type = SourceType.WEBDAV,
        name = "test",
        url = "http://127.0.0.1:${server.port}/dav/",
        username = "alice",
        password = "secret"
    )

    private fun upload(
        path: String,
        payload: ByteArray,
        size: Long,
        mimeType: String
    ): Throwable? {
        val client = WebDavFileSystem(source())
        val error = runCatching {
            runBlocking {
                client.upload(
                    path = path,
                    input = ByteArrayInputStream(payload),
                    size = size,
                    mimeType = mimeType
                )
            }
        }.exceptionOrNull()
        runBlocking { client.close() }
        return error
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun uploadStreamsBodyWithPutAndAuth() {
        val payload = "hello tomato".toByteArray(StandardCharsets.UTF_8)
        val error = upload("/docs/report.txt", payload, payload.size.toLong(), "text/plain")
        assertEquals(null, error)

        val request = server.captured.get()
        assertNotNull(request)
        assertEquals("PUT", request!!.method)
        assertEquals("/dav/docs/report.txt", request.path)
        assertTrue(request.authorization?.startsWith("Basic ") == true)
        assertEquals("text/plain", request.contentType)
        assertArrayEquals(payload, request.body)
    }

    @Test
    fun uploadEncodesSpacesAndSpecialCharacters() {
        val payload = byteArrayOf(1, 2, 3)
        val error = upload("/相册/a b#c.txt", payload, payload.size.toLong(), "application/octet-stream")
        assertEquals(null, error)

        val request = server.captured.get()
        assertEquals("PUT", request!!.method)
        assertEquals(
            "/dav/%E7%9B%B8%E5%86%8C/a%20b%23c.txt",
            request.path
        )
    }

    @Test
    fun uploadUnknownSizeStillSendsBody() {
        val payload = ByteArray(4096) { it.toByte() }
        val error = upload("/stream.bin", payload, -1L, "application/octet-stream")
        assertEquals(null, error)

        val request = server.captured.get()
        assertEquals("PUT", request!!.method)
        assertArrayEquals(payload, request.body)
    }

    @Test
    fun uploadFailureSurfacesReadableError() {
        server.responseCode = 403
        val error = upload("/locked.txt", byteArrayOf(1), 1L, "text/plain")

        assertTrue(error is FileSystemException)
        assertTrue(error!!.message!!.contains("403"))
    }

    @Test
    fun redirectIsReportedInsteadOfTurningPutIntoGet() {
        server.responseCode = 302
        val error = upload("/redirected.txt", byteArrayOf(1, 2), 2L, "text/plain")

        assertTrue(error is FileSystemException)
        assertTrue(error!!.message!!.contains("302"))
        assertEquals("PUT", server.captured.get()?.method)
    }

    @Test
    fun uploadAbortsWhenStreamIsShorterThanDeclaredSize() {
        val error = upload("/short.txt", byteArrayOf(1, 2, 3, 4), 10L, "text/plain")

        assertTrue(error != null)
        assertTrue(error!!.message?.contains("声明大小") == true)
    }

    @Test
    fun uploadAbortsWhenStreamIsLongerThanDeclaredSize() {
        val error = upload("/long.txt", ByteArray(16) { 1 }, 8L, "text/plain")

        assertTrue(error != null)
        assertTrue(error!!.message?.contains("声明大小") == true)
    }
}
