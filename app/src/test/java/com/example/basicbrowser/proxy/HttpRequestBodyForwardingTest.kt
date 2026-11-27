package com.example.basicbrowser.proxy

import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.intercept.HttpRequestData
import com.example.basicbrowser.proxy.intercept.InterceptAction
import com.example.basicbrowser.proxy.intercept.InterceptManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Random

class HttpRequestBodyForwardingTest {

    private lateinit var interceptManager: InterceptManager
    private lateinit var historyRepo: HttpHistoryRepository

    @Before
    fun setUp() {
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
        interceptManager = InterceptManager.getInstance()
        historyRepo = HttpHistoryRepository.getInstance()
    }

    @After
    fun tearDown() {
        interceptManager.releaseAll("test_teardown")
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
    }

    // -------------------------------------------------------------------------
    // 1. readRequestBody Unit Tests
    // -------------------------------------------------------------------------

    @Test
    fun readRequestBody_smallBodyUnder1Mb_storedInMemoryAndNotTruncated() {
        val payload = "Small test payload of 30 bytes".toByteArray(StandardCharsets.UTF_8)
        val input = ByteArrayInputStream(payload)

        val handler = HttpProxyHandler(Socket())
        val capture = handler.readRequestBody(input, payload.size.toLong(), isChunked = false)

        try {
            assertFalse("Should not be truncated", capture.isTruncated)
            assertNotNull(capture.displayBody)
            assertArrayEquals(payload, capture.displayBody)
            assertArrayEquals(payload, capture.fullBodyBytes)
            assertNull("Temp file should not be created for small body", capture.tempFile)
            assertEquals(payload.size.toLong(), capture.totalBytes)
        } finally {
            capture.close()
        }
    }

    @Test
    fun readRequestBody_largeBodyOver1Mb_spooledToTempFileAndTruncatedForDisplay() {
        // Create 2.5 MB deterministic test payload (2,621,440 bytes)
        val totalSize = 2_621_440
        val payload = ByteArray(totalSize)
        val rnd = Random(42)
        rnd.nextBytes(payload)

        val input = ByteArrayInputStream(payload)
        val handler = HttpProxyHandler(Socket())
        val capture = handler.readRequestBody(input, totalSize.toLong(), isChunked = false)

        var tempFileRef: File? = null
        try {
            assertTrue("Should be marked truncated", capture.isTruncated)
            assertNotNull("Display body should be present", capture.displayBody)
            assertEquals("Display body should be capped at MAX_CAPTURE_SIZE (1 MB)", 1024 * 1024, capture.displayBody!!.size)
            assertNull("fullBodyBytes should be null to avoid memory bloat", capture.fullBodyBytes)

            tempFileRef = capture.tempFile
            assertNotNull("Temp file must be created for bodies > 1 MB", tempFileRef)
            assertTrue("Temp file must exist on disk", tempFileRef!!.exists())
            assertEquals("Temp file must hold the complete original payload", totalSize.toLong(), tempFileRef.length())

            // Verify binary fidelity byte-for-byte from temp file
            val fileBytes = tempFileRef.readBytes()
            assertArrayEquals("Temp file content must match original payload exactly", payload, fileBytes)
        } finally {
            capture.close()
            assertFalse("Temp file must be deleted upon close()", tempFileRef?.exists() ?: false)
        }
    }

    @Test
    fun readRequestBody_smallChunkedPayload_preservesRawFramingAndDecodesPayload() {
        val chunk1 = "Hello "
        val chunk2 = "World from "
        val chunk3 = "Chunked HTTP!"
        val wire = "${Integer.toHexString(chunk1.length)}\r\n$chunk1\r\n" +
            "${Integer.toHexString(chunk2.length)}\r\n$chunk2\r\n" +
            "${Integer.toHexString(chunk3.length)}\r\n$chunk3\r\n" +
            "0\r\n" +
            "X-Trailer: TestChecksum\r\n" +
            "\r\n"

        val input = ByteArrayInputStream(wire.toByteArray(StandardCharsets.UTF_8))
        val handler = HttpProxyHandler(Socket())
        val capture = handler.readRequestBody(input, -1, isChunked = true)

        try {
            assertFalse("Should not be truncated", capture.isTruncated)
            assertNotNull(capture.displayBody)
            assertEquals("Decoded display body must match", "Hello World from Chunked HTTP!", String(capture.displayBody!!, StandardCharsets.UTF_8))
            assertNotNull(capture.fullBodyBytes)
            assertEquals("Full raw bytes must match the exact wire framing", wire, String(capture.fullBodyBytes!!, StandardCharsets.UTF_8))
            assertNull(capture.tempFile)
        } finally {
            capture.close()
        }
    }

    @Test
    fun readRequestBody_largeChunkedPayloadOver1Mb_spoolsRawToTempFile() {
        // Generate chunked data exceeding 1 MB
        val chunkSize = 65536
        val numChunks = 20 // 20 * 64KB = 1.25 MB payload
        val totalPayloadSize = numChunks * chunkSize
        val chunkData = ByteArray(chunkSize) { (it % 256).toByte() }

        val wireOut = ByteArrayOutputStream()
        for (i in 0 until numChunks) {
            wireOut.write("${Integer.toHexString(chunkSize)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            wireOut.write(chunkData)
            wireOut.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
        wireOut.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        val wireBytes = wireOut.toByteArray()

        val input = ByteArrayInputStream(wireBytes)
        val handler = HttpProxyHandler(Socket())
        val capture = handler.readRequestBody(input, -1, isChunked = true)

        var tempFileRef: File? = null
        try {
            assertTrue("Should be truncated", capture.isTruncated)
            assertEquals("Display capture must be capped at 1 MB", 1024 * 1024, capture.displayBody!!.size)
            tempFileRef = capture.tempFile
            assertNotNull("Temp file must be created when chunked payload exceeds 1 MB", tempFileRef)
            assertTrue("Temp file must exist", tempFileRef!!.exists())
            assertEquals("Temp file must contain the complete raw chunked stream", wireBytes.size.toLong(), tempFileRef.length())
            assertArrayEquals(wireBytes, tempFileRef.readBytes())
        } finally {
            capture.close()
            assertFalse("Temp file must be deleted on close()", tempFileRef?.exists() ?: false)
        }
    }

    // -------------------------------------------------------------------------
    // 2. normalizeHeadersForUnmodifiedForward Tests
    // -------------------------------------------------------------------------

    @Test
    fun normalizeHeadersForUnmodifiedForward_largeContentLength_preservesFullLength() {
        val headers = listOf("Host: example.com", "Content-Type: application/octet-stream", "Content-Length: 5242880")
        val handler = HttpProxyHandler(Socket())
        val result = handler.normalizeHeadersForUnmodifiedForward(headers, 5242880L, isChunked = false, actualTotalBytes = 5242880L)

        assertTrue(result.contains("Content-Length: 5242880"))
        assertFalse(result.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun normalizeHeadersForUnmodifiedForward_chunked_preservesChunkedRemovesContentLength() {
        val headers = listOf("Host: example.com", "Transfer-Encoding: chunked", "Content-Length: 100")
        val handler = HttpProxyHandler(Socket())
        val result = handler.normalizeHeadersForUnmodifiedForward(headers, -1L, isChunked = true, actualTotalBytes = 2000L)

        assertTrue(result.contains("Transfer-Encoding: chunked"))
        assertFalse(result.any { it.startsWith("Content-Length:", ignoreCase = true) })
    }

    // -------------------------------------------------------------------------
    // 3. Live Pipeline Tests (Mock Client and Server)
    // -------------------------------------------------------------------------

    @Test
    fun proxyPipeline_interceptedLargeUpload_forwardsCompleteBodyByteForByte() {
        // Set up mock upstream server
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val totalPayloadSize = 2_000_000 // 2 MB (> 1 MB limit)
        val payload = ByteArray(totalPayloadSize)
        val rnd = Random(123)
        rnd.nextBytes(payload)

        val serverReceivedBody = ByteArrayOutputStream()
        val serverHeaders = mutableListOf<String>()

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                // Read request line and headers
                val sb = StringBuilder()
                while (true) {
                    val b = ins.read()
                    if (b == -1) break
                    sb.append(b.toChar())
                    if (sb.endsWith("\r\n\r\n")) break
                }
                serverHeaders.addAll(sb.toString().split("\r\n").filter { it.isNotEmpty() })

                // Read exactly 2,000,000 body bytes
                val buf = ByteArray(8192)
                var remaining = totalPayloadSize
                while (remaining > 0) {
                    val toRead = minOf(remaining, buf.size)
                    val read = ins.read(buf, 0, toRead)
                    if (read == -1) break
                    serverReceivedBody.write(buf, 0, read)
                    remaining -= read
                }

                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        // Enable interception
        interceptManager.setEnabled(true)

        // Prepare client request with 2 MB binary body
        val headerLines = "POST http://127.0.0.1:$serverPort/upload HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Length: $totalPayloadSize\r\n" +
            "\r\n"

        val clientRawStream = ByteArrayOutputStream()
        clientRawStream.write(headerLines.toByteArray(StandardCharsets.US_ASCII))
        clientRawStream.write(payload)

        val clientIn = ByteArrayInputStream(clientRawStream.toByteArray())
        val clientOut = ByteArrayOutputStream()

        val mockClientSocket = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val proxyThread = Thread {
            val handler = HttpProxyHandler(mockClientSocket)
            handler.handle()
        }
        proxyThread.start()

        // Wait for request to pause in Intercept queue
        var reqItem: com.example.basicbrowser.proxy.intercept.InterceptedRequest? = null
        for (i in 0 until 50) {
            reqItem = interceptManager.getPausedRequest(interceptManager.pausedRequests.value.firstOrNull()?.id ?: "")
            if (reqItem != null) break
            Thread.sleep(50)
        }
        assertNotNull("Request should be paused in Intercept", reqItem)
        assertTrue("Inspection body should be marked truncated", reqItem!!.originalRequest.isBodyTruncated)
        assertEquals("Inspection buffer must be capped at 1 MB", 1024 * 1024, reqItem.originalRequest.body?.size)

        // Forward request without modifying the body
        interceptManager.forward(reqItem.id, reqItem.originalRequest, interceptResponse = false)

        proxyThread.join(5000)
        serverThread.join(3000)
        server.close()

        // Verify the upstream server received the FULL 2,000,000 bytes, NOT a truncated 1 MB!
        assertEquals("Server must receive the complete original Content-Length", totalPayloadSize, serverReceivedBody.size())
        assertArrayEquals("Server must receive the exact original body byte-for-byte", payload, serverReceivedBody.toByteArray())

        // Verify server headers had the correct Content-Length
        val clHeader = serverHeaders.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        assertEquals("Content-Length: $totalPayloadSize", clHeader)

        // Verify history recorded the truncated capture
        val hist = historyRepo.history.value.find { it.id == reqItem.id }
        assertNotNull(hist)
        assertTrue(hist!!.requestBodyTruncated)
        assertEquals(1024 * 1024, hist.requestBody?.size)
    }

    @Test
    fun proxyPipeline_interceptedSmallUpload_userModifiedBody_forwardsModifiedContent() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverReceivedBody = ByteArrayOutputStream()
        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val b = ins.read()
                    if (b == -1) break
                    if (b == '\n'.code) {
                        // Check if end of headers
                    }
                }
            } catch (_: Exception) {}
        }

        // Test with full flow
        val originalPayload = "Original Data".toByteArray(StandardCharsets.UTF_8)
        val modifiedPayload = "Modified Data by Security Auditor".toByteArray(StandardCharsets.UTF_8)

        val serverHeaders = mutableListOf<String>()
        val serverThread2 = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val sb = StringBuilder()
                while (true) {
                    val b = ins.read()
                    if (b == -1) break
                    sb.append(b.toChar())
                    if (sb.endsWith("\r\n\r\n")) break
                }
                serverHeaders.addAll(sb.toString().split("\r\n").filter { it.isNotEmpty() })

                val buf = ByteArray(1024)
                val read = ins.read(buf)
                if (read > 0) {
                    serverReceivedBody.write(buf, 0, read)
                }

                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread2.start()

        interceptManager.setEnabled(true)

        val clientRaw = "POST http://127.0.0.1:$serverPort/api HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Content-Length: ${originalPayload.size}\r\n" +
            "\r\n" +
            "Original Data"

        val clientIn = ByteArrayInputStream(clientRaw.toByteArray(StandardCharsets.UTF_8))
        val clientOut = ByteArrayOutputStream()

        val mockClientSocket = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val proxyThread = Thread {
            val handler = HttpProxyHandler(mockClientSocket)
            handler.handle()
        }
        proxyThread.start()

        var reqItem: com.example.basicbrowser.proxy.intercept.InterceptedRequest? = null
        for (i in 0 until 50) {
            reqItem = interceptManager.getPausedRequest(interceptManager.pausedRequests.value.firstOrNull()?.id ?: "")
            if (reqItem != null) break
            Thread.sleep(50)
        }
        assertNotNull(reqItem)

        // Modify the body and forward
        val editedRequest = reqItem!!.originalRequest.copy(
            body = modifiedPayload
        )
        interceptManager.forward(reqItem.id, editedRequest, interceptResponse = false)

        proxyThread.join(5000)
        serverThread2.join(3000)
        server.close()

        assertEquals("Modified Data by Security Auditor", String(serverReceivedBody.toByteArray(), StandardCharsets.UTF_8))
        val clHeader = serverHeaders.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        assertEquals("Content-Length: ${modifiedPayload.size}", clHeader)
    }

    @Test
    fun proxyPipeline_uninterceptedLargeUpload_streamsFullBodyDirectly() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val totalPayloadSize = 1_500_000 // 1.5 MB (> 1 MB limit)
        val payload = ByteArray(totalPayloadSize)
        val rnd = Random(999)
        rnd.nextBytes(payload)

        val serverReceivedBody = ByteArrayOutputStream()
        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val b = ins.read()
                    if (b == -1) break
                    if (b == '\n'.code) {
                        // wait for end of headers
                    }
                }
            } catch (_: Exception) {}
        }

        val serverThread2 = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val sb = StringBuilder()
                while (true) {
                    val b = ins.read()
                    if (b == -1) break
                    sb.append(b.toChar())
                    if (sb.endsWith("\r\n\r\n")) break
                }

                val buf = ByteArray(8192)
                var remaining = totalPayloadSize
                while (remaining > 0) {
                    val toRead = minOf(remaining, buf.size)
                    val read = ins.read(buf, 0, toRead)
                    if (read == -1) break
                    serverReceivedBody.write(buf, 0, read)
                    remaining -= read
                }

                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray())
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread2.start()

        // Intercept is OFF
        interceptManager.setEnabled(false)

        val headerLines = "POST http://127.0.0.1:$serverPort/upload HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Content-Length: $totalPayloadSize\r\n" +
            "\r\n"

        val clientRawStream = ByteArrayOutputStream()
        clientRawStream.write(headerLines.toByteArray(StandardCharsets.US_ASCII))
        clientRawStream.write(payload)

        val clientIn = ByteArrayInputStream(clientRawStream.toByteArray())
        val clientOut = ByteArrayOutputStream()

        val mockClientSocket = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val proxyThread = Thread {
            val handler = HttpProxyHandler(mockClientSocket)
            handler.handle()
        }
        proxyThread.start()

        proxyThread.join(5000)
        serverThread2.join(3000)
        server.close()

        assertEquals(totalPayloadSize, serverReceivedBody.size())
        assertArrayEquals(payload, serverReceivedBody.toByteArray())

        val hist = historyRepo.history.value.firstOrNull()
        assertNotNull(hist)
        assertTrue(hist!!.requestBodyTruncated)
        assertEquals(1024 * 1024, hist.requestBody?.size)
    }
}
