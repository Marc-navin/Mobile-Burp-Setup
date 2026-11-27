package com.example.basicbrowser.proxy

import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.intercept.InterceptAction
import com.example.basicbrowser.proxy.intercept.InterceptManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Random

class HttpResponseForwardingTest {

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
    // 1. readResponseBody Unit Tests
    // -------------------------------------------------------------------------

    @Test
    fun readResponseBody_smallBodyUnder1Mb_storedInMemoryAndNotTruncated() {
        val payload = "Small HTTP response body of 32 bytes".toByteArray(StandardCharsets.UTF_8)
        val input = ByteArrayInputStream(payload)

        val handler = HttpProxyHandler(Socket())
        val capture = handler.readResponseBody(input, payload.size.toLong(), isChunked = false)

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
    fun readResponseBody_largeBinaryExceeding1Mb_spooledToTempFileAndTruncatedForDisplay() {
        // Create 2.5 MB deterministic test payload (2,500,000 bytes)
        val totalSize = 2_500_000
        val payload = ByteArray(totalSize)
        val rnd = Random(101)
        rnd.nextBytes(payload)

        val input = ByteArrayInputStream(payload)
        val handler = HttpProxyHandler(Socket())
        val capture = handler.readResponseBody(input, totalSize.toLong(), isChunked = false)

        var tempFileRef: File? = null
        try {
            assertTrue("Should be marked truncated", capture.isTruncated)
            assertNotNull("Display body should be present", capture.displayBody)
            assertEquals("Display body capped at MAX_CAPTURE_SIZE (1 MB)", 1024 * 1024, capture.displayBody!!.size)
            assertNull("fullBodyBytes should be null for large bodies", capture.fullBodyBytes)

            tempFileRef = capture.tempFile
            assertNotNull("Temp file must be created for bodies > 1 MB", tempFileRef)
            assertTrue("Temp file must exist on disk", tempFileRef!!.exists())
            assertEquals("Temp file must hold the complete payload", totalSize.toLong(), tempFileRef.length())

            // Verify binary fidelity byte-for-byte from temp file
            val fileBytes = tempFileRef.readBytes()
            assertArrayEquals("Temp file content must match original payload exactly", payload, fileBytes)
        } finally {
            capture.close()
            assertFalse("Temp file must be deleted upon close()", tempFileRef?.exists() ?: false)
        }
    }

    @Test
    fun readResponseBody_smallChunkedWithTrailers_preservesRawFramingAndDecodesPayload() {
        val chunk1 = "Chunked "
        val chunk2 = "Response "
        val chunk3 = "Data!"
        val wire = "${Integer.toHexString(chunk1.length)}\r\n$chunk1\r\n" +
            "${Integer.toHexString(chunk2.length)}\r\n$chunk2\r\n" +
            "${Integer.toHexString(chunk3.length)}\r\n$chunk3\r\n" +
            "0\r\n" +
            "X-Checksum: res-abc123\r\n" +
            "\r\n"

        val input = ByteArrayInputStream(wire.toByteArray(StandardCharsets.UTF_8))
        val handler = HttpProxyHandler(Socket())
        val capture = handler.readResponseBody(input, -1, isChunked = true)

        try {
            assertFalse("Should not be truncated", capture.isTruncated)
            assertNotNull(capture.displayBody)
            assertEquals("Decoded display body must match", "Chunked Response Data!", String(capture.displayBody!!, StandardCharsets.UTF_8))
            assertNotNull(capture.fullBodyBytes)
            assertEquals("Full raw bytes must match the exact wire framing", wire, String(capture.fullBodyBytes!!, StandardCharsets.UTF_8))
            assertNull(capture.tempFile)
        } finally {
            capture.close()
        }
    }

    @Test
    fun readResponseBody_largeChunkedExceeding1Mb_spoolsRawToTempFile() {
        val chunkSize = 65536
        val numChunks = 20 // 20 * 64KB = 1.25 MB payload (> 1 MB)
        val chunkData = ByteArray(chunkSize) { ((it + 7) % 256).toByte() }

        val wireOut = ByteArrayOutputStream()
        for (i in 0 until numChunks) {
            wireOut.write("${Integer.toHexString(chunkSize)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            wireOut.write(chunkData)
            wireOut.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
        wireOut.write("0\r\nX-Trailer: Val\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        val wireBytes = wireOut.toByteArray()

        val input = ByteArrayInputStream(wireBytes)
        val handler = HttpProxyHandler(Socket())
        val capture = handler.readResponseBody(input, -1, isChunked = true)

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

    @Test
    fun readResponseBody_prematureEof_throwsEofException() {
        val partialPayload = ByteArray(500) { 0x41 }
        val input = ByteArrayInputStream(partialPayload)

        val handler = HttpProxyHandler(Socket())
        try {
            handler.readResponseBody(input, 5000L, isChunked = false)
            fail("Expected EOFException on premature stream termination")
        } catch (e: EOFException) {
            assertTrue(e.message!!.contains("Premature EOF"))
        }
    }

    @Test
    fun readResponseBody_chunkedPrematureEof_throwsEofException() {
        val truncatedChunked = "100\r\nShortData" // Declares 256 bytes, stream abruptly ends
        val input = ByteArrayInputStream(truncatedChunked.toByteArray(StandardCharsets.US_ASCII))

        val handler = HttpProxyHandler(Socket())
        try {
            handler.readResponseBody(input, -1, isChunked = true)
            fail("Expected EOFException on premature chunked stream termination")
        } catch (e: EOFException) {
            assertTrue(e.message!!.contains("Premature EOF"))
        }
    }

    // -------------------------------------------------------------------------
    // 2. normalizeResponseHeadersForUnmodifiedForward Tests
    // -------------------------------------------------------------------------

    @Test
    fun normalizeResponseHeadersForUnmodifiedForward_preservesContentLength() {
        val headers = listOf("Server: MockServer", "Content-Type: application/pdf", "Content-Length: 3145728")
        val handler = HttpProxyHandler(Socket())
        val result = handler.normalizeResponseHeadersForUnmodifiedForward(headers, 3145728L, isChunked = false, actualTotalBytes = 3145728L, isNoBody = false)

        assertTrue(result.contains("Content-Length: 3145728"))
        assertFalse(result.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseHeadersForUnmodifiedForward_chunked_preservesChunked() {
        val headers = listOf("Server: MockServer", "Transfer-Encoding: chunked", "Content-Length: 200")
        val handler = HttpProxyHandler(Socket())
        val result = handler.normalizeResponseHeadersForUnmodifiedForward(headers, -1L, isChunked = true, actualTotalBytes = 4500L, isNoBody = false)

        assertTrue(result.contains("Transfer-Encoding: chunked"))
        assertFalse(result.any { it.startsWith("Content-Length:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseHeadersForUnmodifiedForward_headRequest_preservesDeclaredLength() {
        val headers = listOf("Server: MockServer", "Content-Length: 10485760")
        val handler = HttpProxyHandler(Socket())
        val result = handler.normalizeResponseHeadersForUnmodifiedForward(headers, 10485760L, isChunked = false, actualTotalBytes = 0L, isNoBody = true)

        assertTrue("HEAD responses must retain declared Content-Length", result.contains("Content-Length: 10485760"))
    }

    // -------------------------------------------------------------------------
    // 3. Live Pipeline Tests (Mock Upstream Server and Mock Browser Client)
    // -------------------------------------------------------------------------

    @Test
    fun livePipeline_interceptedLargeDownload_forwardsCompleteBinaryByteForByte() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val totalPayloadSize = 2_000_000 // 2 MB (> 1 MB limit)
        val payload = ByteArray(totalPayloadSize)
        val rnd = Random(321)
        rnd.nextBytes(payload)

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                // Consume client request
                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                // Send 2 MB response
                val out = sock.getOutputStream()
                val responseHeader = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Content-Length: $totalPayloadSize\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
                out.write(responseHeader.toByteArray(StandardCharsets.US_ASCII))
                out.write(payload)
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(true)

        // Request that will be paused in Intercept
        val clientReq = "GET http://127.0.0.1:$serverPort/download.bin HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        val mockClientSocket = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val interceptThread = Thread {
            // 1. Forward request and mark interceptResponse = true
            for (i in 0 until 50) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }

            // 2. Wait for response to pause in Intercept, then forward unmodified
            for (i in 0 until 50) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    assertTrue("Response body must be marked truncated for inspection", pausedRes.originalResponse.isBodyTruncated)
                    assertEquals("Display buffer capped at 1 MB", 1024 * 1024, pausedRes.originalResponse.body?.size)
                    // Forward response unmodified
                    interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        val handler = HttpProxyHandler(mockClientSocket)
        handler.handle()

        interceptThread.join(3000)
        serverThread.join(3000)
        server.close()

        // Verify the browser client received the FULL 2,000,000 bytes, NOT a truncated 1 MB!
        val clientBytes = clientOut.toByteArray()
        val headerEnd = findHeaderEnd(clientBytes)
        assertTrue("Client must have received header end", headerEnd > 0)

        val receivedBodyBytes = clientBytes.copyOfRange(headerEnd, clientBytes.size)
        assertEquals("Client must receive the complete 2 MB body", totalPayloadSize, receivedBodyBytes.size)
        assertArrayEquals("Client must receive exact original binary payload byte-for-byte", payload, receivedBodyBytes)
    }

    @Test
    fun livePipeline_interceptedResponse_modifiedBody_updatesContentLengthAndForwards() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val originalBody = "Original server response text".toByteArray(StandardCharsets.UTF_8)

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                val out = sock.getOutputStream()
                val responseHeader = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: ${originalBody.size}\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
                out.write(responseHeader.toByteArray(StandardCharsets.US_ASCII))
                out.write(originalBody)
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(true)

        val clientReq = "GET http://127.0.0.1:$serverPort/message HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        val mockClientSocket = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val modifiedText = "TAMPERED_HTTP_RESPONSE_BODY"
        val modifiedBytes = modifiedText.toByteArray(StandardCharsets.UTF_8)

        val interceptThread = Thread {
            // Forward request with interceptResponse = true
            for (i in 0 until 50) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }

            // Modify the response body
            for (i in 0 until 50) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    val editedRes = pausedRes.originalResponse.copy(
                        body = modifiedBytes,
                        isBodyTruncated = false
                    )
                    interceptManager.forwardResponse(pausedRes.id, editedRes)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        val handler = HttpProxyHandler(mockClientSocket)
        handler.handle()

        interceptThread.join(3000)
        serverThread.join(3000)
        server.close()

        val clientBytes = clientOut.toByteArray()
        val headerEnd = findHeaderEnd(clientBytes)
        val headerStr = String(clientBytes, 0, headerEnd, StandardCharsets.US_ASCII)

        assertTrue("Must contain updated Content-Length", headerStr.contains("Content-Length: ${modifiedBytes.size}"))
        val receivedBodyBytes = clientBytes.copyOfRange(headerEnd, clientBytes.size)
        assertArrayEquals("Client must receive modified body", modifiedBytes, receivedBodyBytes)
    }

    @Test
    fun livePipeline_noBodyResponses_headAnd304_doNotHang() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                // Response 1: HEAD request -> sends Content-Length: 88888 with NO body
                val sock1 = server.accept()
                val in1 = sock1.getInputStream()
                while (true) {
                    val l = readLineFromStream(in1) ?: break
                    if (l.isEmpty()) break
                }
                val out1 = sock1.getOutputStream()
                out1.write("HTTP/1.1 200 OK\r\nContent-Length: 88888\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out1.flush()
                sock1.close()

                // Response 2: 304 Not Modified -> sends Content-Length: 500 with NO body
                val sock2 = server.accept()
                val in2 = sock2.getInputStream()
                while (true) {
                    val l = readLineFromStream(in2) ?: break
                    if (l.isEmpty()) break
                }
                val out2 = sock2.getOutputStream()
                out2.write("HTTP/1.1 304 Not Modified\r\nContent-Length: 500\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out2.flush()
                sock2.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(false)

        // 1. HEAD request
        val headReq = "HEAD http://127.0.0.1:$serverPort/file.zip HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientOut1 = ByteArrayOutputStream()
        val sock1 = object : Socket() {
            override fun getInputStream() = ByteArrayInputStream(headReq.toByteArray(StandardCharsets.US_ASCII))
            override fun getOutputStream() = clientOut1
            override fun isClosed() = false
            override fun close() {}
        }
        HttpProxyHandler(sock1).handle()

        val resp1 = String(clientOut1.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("HEAD response should be 200 OK", resp1.startsWith("HTTP/1.1 200 OK"))
        assertTrue("HEAD response retains Content-Length", resp1.contains("Content-Length: 88888"))

        // 2. 304 request
        val req304 = "GET http://127.0.0.1:$serverPort/cached HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nIf-None-Match: \"123\"\r\nConnection: close\r\n\r\n"
        val clientOut2 = ByteArrayOutputStream()
        val sock2 = object : Socket() {
            override fun getInputStream() = ByteArrayInputStream(req304.toByteArray(StandardCharsets.US_ASCII))
            override fun getOutputStream() = clientOut2
            override fun isClosed() = false
            override fun close() {}
        }
        HttpProxyHandler(sock2).handle()

        val resp2 = String(clientOut2.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("304 response should be Not Modified", resp2.startsWith("HTTP/1.1 304 Not Modified"))

        serverThread.join(3000)
        server.close()
    }

    @Test
    fun livePipeline_interceptedResponse_untouchedSmallChunkedWithTrailers_preservesExactFramingAndTrailers() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val rawChunkedBody = "4;ext=test\r\nWiki\r\n5\r\npedia\r\n0\r\nX-Checksum: a1b2c3d4\r\n\r\n"
        val expectedWireBody = rawChunkedBody.toByteArray(StandardCharsets.US_ASCII)

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }
                val out = sock.getOutputStream()
                val responseHeader = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Trailer: X-Checksum\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
                out.write(responseHeader.toByteArray(StandardCharsets.US_ASCII))
                out.write(expectedWireBody)
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(true)
        val clientReq = "GET http://127.0.0.1:$serverPort/chunked HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()
        val mockClientSocket = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val interceptThread = Thread {
            for (i in 0 until 50) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }
            for (i in 0 until 50) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    // Forward response unmodified
                    interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        HttpProxyHandler(mockClientSocket).handle()
        interceptThread.join(3000)
        serverThread.join(3000)
        server.close()

        val clientBytes = clientOut.toByteArray()
        val headerEnd = findHeaderEnd(clientBytes)
        val headerStr = String(clientBytes, 0, headerEnd, StandardCharsets.US_ASCII)

        assertTrue("Must preserve Transfer-Encoding: chunked", headerStr.contains("Transfer-Encoding: chunked", ignoreCase = true))
        assertFalse("Must not convert untouched chunked response to Content-Length", headerStr.contains("Content-Length:", ignoreCase = true))

        val receivedBodyBytes = clientBytes.copyOfRange(headerEnd, clientBytes.size)
        assertArrayEquals("Client must receive exact raw chunked wire bytes including extensions and trailers", expectedWireBody, receivedBodyBytes)
    }

    @Test
    fun livePipeline_interceptedResponse_headerOnlyEditOnChunked_preservesExactChunkFraming() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val rawChunkedBody = "4\r\nTest\r\n0\r\n\r\n"
        val expectedWireBody = rawChunkedBody.toByteArray(StandardCharsets.US_ASCII)

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }
                val out = sock.getOutputStream()
                val responseHeader = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
                out.write(responseHeader.toByteArray(StandardCharsets.US_ASCII))
                out.write(expectedWireBody)
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(true)
        val clientReq = "GET http://127.0.0.1:$serverPort/chunked-hdr HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()
        val mockClientSocket = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val interceptThread = Thread {
            for (i in 0 until 50) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }
            for (i in 0 until 50) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    // Header-only edit: add X-Header-Audit, keep body untouched
                    val editedRes = pausedRes.originalResponse.copy(
                        headers = pausedRes.originalResponse.headers + "X-Header-Audit: modified"
                    )
                    interceptManager.forwardResponse(pausedRes.id, editedRes)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        HttpProxyHandler(mockClientSocket).handle()
        interceptThread.join(3000)
        serverThread.join(3000)
        server.close()

        val clientBytes = clientOut.toByteArray()
        val headerEnd = findHeaderEnd(clientBytes)
        val headerStr = String(clientBytes, 0, headerEnd, StandardCharsets.US_ASCII)

        assertTrue("Must preserve Transfer-Encoding: chunked on header-only edit", headerStr.contains("Transfer-Encoding: chunked", ignoreCase = true))
        assertTrue("Must include added header", headerStr.contains("X-Header-Audit: modified"))
        assertFalse("Must not convert chunked response to Content-Length on header-only edit", headerStr.contains("Content-Length:", ignoreCase = true))

        val receivedBodyBytes = clientBytes.copyOfRange(headerEnd, clientBytes.size)
        assertArrayEquals("Client must receive exact raw chunked wire bytes", expectedWireBody, receivedBodyBytes)
    }

    @Test
    fun livePipeline_informational100ContinueFollowedBy200Ok_relays100AndIntercepts200Ok() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val finalPayload = "Final 200 OK Response Body".toByteArray(StandardCharsets.UTF_8)

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }
                val out = sock.getOutputStream()
                // 1. Send interim 100 Continue
                out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                Thread.sleep(50)

                // 2. Send final 200 OK
                val responseHeader = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: ${finalPayload.size}\r\n" +
                    "Connection: close\r\n" +
                    "\r\n"
                out.write(responseHeader.toByteArray(StandardCharsets.US_ASCII))
                out.write(finalPayload)
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(true)
        val clientReq = "GET http://127.0.0.1:$serverPort/interim HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()
        val mockClientSocket = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        var interceptedStatusCode = -1
        val interceptThread = Thread {
            for (i in 0 until 50) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }
            for (i in 0 until 50) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    interceptedStatusCode = pausedRes.originalResponse.statusCode
                    interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        HttpProxyHandler(mockClientSocket).handle()
        interceptThread.join(3000)
        serverThread.join(3000)
        server.close()

        assertEquals("Intercept manager must pause the final 200 OK response, NOT 100 Continue", 200, interceptedStatusCode)

        val clientOutputStr = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Client must have received interim 100 Continue", clientOutputStr.contains("HTTP/1.1 100 Continue\r\n\r\n"))
        assertTrue("Client must have received final 200 OK", clientOutputStr.contains("HTTP/1.1 200 OK"))
        assertTrue("Client must have received final body", clientOutputStr.contains("Final 200 OK Response Body"))
    }

    @Test
    fun livePipeline_switchingProtocols101_relaysAndTunnels() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val clientListener = ServerSocket(0)
        val clientSocket = Socket("127.0.0.1", clientListener.localPort)
        val proxyClientSocket = clientListener.accept()
        clientListener.close()

        val proxyThread = Thread {
            try {
                HttpProxyHandler(proxyClientSocket).handle()
            } catch (_: Exception) {}
        }
        proxyThread.start()

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }
                val out = sock.getOutputStream()
                val response101 = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "\r\n"
                out.write(response101.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                // 1. Receive client-to-upstream WebSocket frame and verify exact bytes
                val clientFrame = ByteArray(22)
                readFully(ins, clientFrame)
                assertEquals("CLIENT_TO_UPSTREAM_WS1", String(clientFrame, StandardCharsets.UTF_8))

                // 2. Send upstream-to-client WebSocket frame
                out.write("UPSTREAM_TO_CLIENT_WS1".toByteArray(StandardCharsets.UTF_8))
                out.flush()

                // 3. Client half-closes output (sends FIN); verify upstream reads EOF (-1)
                val eof = ins.read()
                assertEquals(-1, eof)

                // 4. Verify closing one direction does not prematurely terminate the other:
                // Upstream sends frame after client half-close
                out.write("UPSTREAM_AFTER_HALF_CLOSE".toByteArray(StandardCharsets.UTF_8))
                out.flush()

                // 5. Upstream closes, finishing the tunnel
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(false)

        val clientOut = clientSocket.getOutputStream()
        val clientIn = clientSocket.getInputStream()

        val upgradeReq = "GET http://127.0.0.1:$serverPort/ws HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "\r\n"
        clientOut.write(upgradeReq.toByteArray(StandardCharsets.US_ASCII))
        clientOut.flush()

        // Read 101 Switching Protocols response header
        val statusLine = readLineFromStream(clientIn)
        assertTrue("Status line must be 101", statusLine?.startsWith("HTTP/1.1 101 Switching Protocols") == true)
        while (true) {
            val line = readLineFromStream(clientIn) ?: break
            if (line.isEmpty()) break
        }

        // 1. Send client-to-upstream frame
        clientOut.write("CLIENT_TO_UPSTREAM_WS1".toByteArray(StandardCharsets.UTF_8))
        clientOut.flush()

        // 2. Receive upstream-to-client frame and verify exact bytes
        val upstreamFrame1 = ByteArray(22)
        readFully(clientIn, upstreamFrame1)
        assertEquals("UPSTREAM_TO_CLIENT_WS1", String(upstreamFrame1, StandardCharsets.UTF_8))

        // 3. Half-close client output direction (send TCP FIN)
        clientSocket.shutdownOutput()

        // 4. Client should still receive data sent from upstream after client half-close!
        val upstreamFrame2 = ByteArray(25)
        readFully(clientIn, upstreamFrame2)
        assertEquals("UPSTREAM_AFTER_HALF_CLOSE", String(upstreamFrame2, StandardCharsets.UTF_8))

        // 5. Upstream closed its side, so client now reads clean EOF
        val finalEof = clientIn.read()
        assertEquals(-1, finalEof)

        clientSocket.close()
        serverThread.join(3000)
        proxyThread.join(3000)
        server.close()
    }

    @Test
    fun livePipeline_205ResetContent_treatedAsNoBody_doesNotHangOnEof() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val in1 = sock.getInputStream()
                while (true) {
                    val l = readLineFromStream(in1) ?: break
                    if (l.isEmpty()) break
                }
                val out1 = sock.getOutputStream()
                // Server sends 205 Reset Content without body and without Content-Length
                out1.write("HTTP/1.1 205 Reset Content\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out1.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(false)

        val req205 = "GET http://127.0.0.1:$serverPort/reset HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientOut = ByteArrayOutputStream()
        val sock = object : Socket() {
            override fun getInputStream() = ByteArrayInputStream(req205.toByteArray(StandardCharsets.US_ASCII))
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }
        HttpProxyHandler(sock).handle()

        val resp = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("205 response should start with 205 Reset Content", resp.startsWith("HTTP/1.1 205 Reset Content"))

        serverThread.join(3000)
        server.close()
    }

    @Test
    fun persistentConnection_205ResetContent_withStaleContentLength_followedByValid200_nonIntercepted() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val in1 = sock.getInputStream()
                val out1 = sock.getOutputStream()

                // Request 1: /reset
                while (true) {
                    val l = readLineFromStream(in1) ?: break
                    if (l.isEmpty()) break
                }
                // Server sends 205 with stale Content-Length: 42 and no body
                out1.write("HTTP/1.1 205 Reset Content\r\nContent-Length: 42\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out1.flush()

                // Request 2: /page
                while (true) {
                    val l = readLineFromStream(in1) ?: break
                    if (l.isEmpty()) break
                }
                out1.write("HTTP/1.1 200 OK\r\nContent-Length: 12\r\nConnection: close\r\n\r\nHello World!".toByteArray(StandardCharsets.US_ASCII))
                out1.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(false)

        val toProxy = java.io.PipedOutputStream()
        val fromClient = java.io.PipedInputStream(toProxy)
        val toClient = java.io.PipedOutputStream()
        val fromProxy = java.io.PipedInputStream(toClient)

        val sock = object : Socket() {
            override fun getInputStream() = fromClient
            override fun getOutputStream() = toClient
            override fun isClosed() = false
            override fun close() {
                try { fromClient.close() } catch (_: Exception) {}
                try { toClient.close() } catch (_: Exception) {}
            }
        }

        val proxyThread = Thread {
            try {
                HttpProxyHandler(sock).handle()
            } catch (_: Exception) {}
        }
        proxyThread.start()

        // 1. Client sends Request 1
        val req1 = "GET http://127.0.0.1:$serverPort/reset HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\n\r\n"
        toProxy.write(req1.toByteArray(StandardCharsets.US_ASCII))
        toProxy.flush()

        // 2. Client reads Response 1
        val statusLine1 = readLineFromStream(fromProxy)
        assertEquals("HTTP/1.1 205 Reset Content", statusLine1)
        val headers1 = mutableListOf<String>()
        var cl1 = -1L
        while (true) {
            val h = readLineFromStream(fromProxy) ?: break
            if (h.isEmpty()) break
            headers1.add(h)
            if (h.startsWith("Content-Length:", ignoreCase = true)) {
                cl1 = h.substringAfter(":").trim().toLongOrNull() ?: -1
            }
            assertFalse("Transfer-Encoding should not be present in 205", h.startsWith("Transfer-Encoding:", ignoreCase = true))
        }
        assertEquals("Content-Length must be normalized to 0 for 205", 0L, cl1)
        assertFalse("Stale Content-Length: 42 must be stripped", headers1.any { it.contains("42") })

        // 3. Client sends Request 2 on the SAME persistent connection
        val req2 = "GET http://127.0.0.1:$serverPort/page HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        toProxy.write(req2.toByteArray(StandardCharsets.US_ASCII))
        toProxy.flush()

        // 4. Client reads Response 2
        val statusLine2 = readLineFromStream(fromProxy)
        assertEquals("HTTP/1.1 200 OK", statusLine2)
        var cl2 = -1L
        while (true) {
            val h = readLineFromStream(fromProxy) ?: break
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", ignoreCase = true)) {
                cl2 = h.substringAfter(":").trim().toLongOrNull() ?: -1
            }
        }
        assertEquals(12L, cl2)
        val body2 = ByteArray(12)
        readFully(fromProxy, body2)
        assertEquals("Hello World!", String(body2, StandardCharsets.UTF_8))

        toProxy.close()
        serverThread.join(3000)
        proxyThread.join(3000)
        server.close()
    }

    @Test
    fun persistentConnection_205ResetContent_withStaleContentLength_followedByValid200_intercepted() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val in1 = sock.getInputStream()
                val out1 = sock.getOutputStream()

                // Request 1: /reset
                while (true) {
                    val l = readLineFromStream(in1) ?: break
                    if (l.isEmpty()) break
                }
                out1.write("HTTP/1.1 205 Reset Content\r\nContent-Length: 42\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out1.flush()

                // Request 2: /page
                while (true) {
                    val l = readLineFromStream(in1) ?: break
                    if (l.isEmpty()) break
                }
                out1.write("HTTP/1.1 200 OK\r\nContent-Length: 24\r\nConnection: close\r\n\r\nHello Intercepted World!".toByteArray(StandardCharsets.US_ASCII))
                out1.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        interceptManager.setEnabled(true)

        val toProxy = java.io.PipedOutputStream()
        val fromClient = java.io.PipedInputStream(toProxy)
        val toClient = java.io.PipedOutputStream()
        val fromProxy = java.io.PipedInputStream(toClient)

        val sock = object : Socket() {
            override fun getInputStream() = fromClient
            override fun getOutputStream() = toClient
            override fun isClosed() = false
            override fun close() {
                try { fromClient.close() } catch (_: Exception) {}
                try { toClient.close() } catch (_: Exception) {}
            }
        }

        val proxyThread = Thread {
            try {
                HttpProxyHandler(sock).handle()
            } catch (_: Exception) {}
        }
        proxyThread.start()

        // Forward Request 1 when intercepted
        val req1Thread = Thread {
            var pausedReq: com.example.basicbrowser.proxy.intercept.InterceptedRequest? = null
            for (i in 0 until 50) {
                pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) break
                Thread.sleep(50)
            }
            if (pausedReq != null) {
                interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
            }
            var pausedRes: com.example.basicbrowser.proxy.intercept.InterceptedResponse? = null
            for (i in 0 until 50) {
                pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) break
                Thread.sleep(50)
            }
            if (pausedRes != null) {
                interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
            }
        }

        val req1 = "GET http://127.0.0.1:$serverPort/reset HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\n\r\n"
        toProxy.write(req1.toByteArray(StandardCharsets.US_ASCII))
        toProxy.flush()
        req1Thread.start()

        val statusLine1 = readLineFromStream(fromProxy)
        assertEquals("HTTP/1.1 205 Reset Content", statusLine1)
        val headers1 = mutableListOf<String>()
        var cl1 = -1L
        while (true) {
            val h = readLineFromStream(fromProxy) ?: break
            if (h.isEmpty()) break
            headers1.add(h)
            if (h.startsWith("Content-Length:", ignoreCase = true)) {
                cl1 = h.substringAfter(":").trim().toLongOrNull() ?: -1
            }
        }
        assertEquals("Intercepted 205 must be normalized to Content-Length: 0", 0L, cl1)
        assertFalse("Stale Content-Length: 42 must be stripped in intercepted response", headers1.any { it.contains("42") })

        req1Thread.join(3000)

        // Request 2
        val req2Thread = Thread {
            var pausedReq: com.example.basicbrowser.proxy.intercept.InterceptedRequest? = null
            for (i in 0 until 50) {
                pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) break
                Thread.sleep(50)
            }
            if (pausedReq != null) {
                interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
            }
            var pausedRes: com.example.basicbrowser.proxy.intercept.InterceptedResponse? = null
            for (i in 0 until 50) {
                pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) break
                Thread.sleep(50)
            }
            if (pausedRes != null) {
                interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
            }
        }

        val req2 = "GET http://127.0.0.1:$serverPort/page HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        toProxy.write(req2.toByteArray(StandardCharsets.US_ASCII))
        toProxy.flush()
        req2Thread.start()

        val statusLine2 = readLineFromStream(fromProxy)
        assertEquals("HTTP/1.1 200 OK", statusLine2)
        var cl2 = -1L
        while (true) {
            val h = readLineFromStream(fromProxy) ?: break
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", ignoreCase = true)) {
                cl2 = h.substringAfter(":").trim().toLongOrNull() ?: -1
            }
        }
        assertEquals(24L, cl2)
        val body2 = ByteArray(24)
        readFully(fromProxy, body2)
        assertEquals("Hello Intercepted World!", String(body2, StandardCharsets.UTF_8))

        req2Thread.join(3000)
        toProxy.close()
        serverThread.join(3000)
        proxyThread.join(3000)
        server.close()
    }

    @Test
    fun headAnd304_preservesContentLengthSemantics() {
        interceptManager.setEnabled(false)

        val handler = HttpProxyHandler(Socket())
        // 304 response with Content-Length: 1024 (RFC 9110 allows Content-Length describing target resource)
        val headers304 = listOf("HTTP/1.1 304 Not Modified", "Content-Length: 1024", "ETag: \"abc\"")
        val normalized304 = handler.normalizeResponseHeadersForUnmodifiedForward(
            headers = headers304,
            declaredContentLength = 1024,
            isChunked = false,
            actualTotalBytes = 0,
            isNoBody = true,
            statusCode = 304
        )
        assertTrue("Content-Length: 1024 must be preserved for 304", normalized304.contains("Content-Length: 1024"))

        // HEAD response with Content-Length: 2048
        val headersHead = listOf("HTTP/1.1 200 OK", "Content-Length: 2048", "Content-Type: text/html")
        val normalizedHead = handler.normalizeResponseHeadersForUnmodifiedForward(
            headers = headersHead,
            declaredContentLength = 2048,
            isChunked = false,
            actualTotalBytes = 0,
            isNoBody = true,
            statusCode = 200
        )
        assertTrue("Content-Length: 2048 must be preserved for HEAD", normalizedHead.contains("Content-Length: 2048"))
    }

    @Test
    fun normalizeResponseHeadersForUnmodifiedForward_204NoContent_stripsContentLengthAndChunked() {
        val headers204 = listOf("HTTP/1.1 204 No Content", "Content-Length: 100", "Transfer-Encoding: chunked", "Date: Wed, 25 Nov 2026")
        val handler = HttpProxyHandler(Socket())
        val normalized = handler.normalizeResponseHeadersForUnmodifiedForward(
            headers = headers204,
            declaredContentLength = 100,
            isChunked = true,
            actualTotalBytes = 0,
            isNoBody = true,
            statusCode = 204
        )
        assertFalse("Must strip Content-Length for 204", normalized.any { h: String -> h.startsWith("Content-Length:", ignoreCase = true) })
        assertFalse("Must strip Transfer-Encoding for 204", normalized.any { h: String -> h.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertTrue("Must preserve Date header", normalized.contains("Date: Wed, 25 Nov 2026"))
    }

    @Test
    fun livePipeline_204NoContent_withStaleContentLengthAndChunked_stripsFramingAndNoBody() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val outs = sock.getOutputStream()

                // Read request
                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                // Send 204 with stale Content-Length and Transfer-Encoding headers
                outs.write("HTTP/1.1 204 No Content\r\nContent-Length: 50\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientReq = "GET http://127.0.0.1:$serverPort/empty HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        val mockClient = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val handler = HttpProxyHandler(mockClient)
        handler.handle()
        serverThread.join(3000)
        server.close()

        val responseStr = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Must contain 204 No Content", responseStr.startsWith("HTTP/1.1 204 No Content"))
        assertFalse("Must not contain Content-Length for 204", responseStr.contains("Content-Length:", ignoreCase = true))
        assertFalse("Must not contain Transfer-Encoding for 204", responseStr.contains("Transfer-Encoding:", ignoreCase = true))
    }

    @Test
    fun livePipeline_closeDelimitedResponse_forwardsEntireBodyAndTerminatesConnection() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort
        val bodyContent = "Close Delimited Response Body Payload"

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val outs = sock.getOutputStream()

                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                // Close-delimited response: no Content-Length, no Transfer-Encoding, socket closed to signal EOF
                outs.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.write(bodyContent.toByteArray(StandardCharsets.UTF_8))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientReq = "GET http://127.0.0.1:$serverPort/close-delimited HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        val mockClient = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val handler = HttpProxyHandler(mockClient)
        handler.handle()
        serverThread.join(3000)
        server.close()

        val responseStr = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Must contain 200 OK", responseStr.startsWith("HTTP/1.1 200 OK"))
        assertTrue("Must contain complete body payload", responseStr.contains(bodyContent))
    }

    @Test
    fun livePipeline_100Continue_withInvalidFramingHeaders_stripsFramingAndFollowedBy200() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val outs = sock.getOutputStream()

                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                // Send 100 Continue with invalid Content-Length and Transfer-Encoding headers
                outs.write("HTTP/1.1 100 Continue\r\nContent-Length: 10\r\nTransfer-Encoding: chunked\r\nX-Interim: Test100\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.flush()

                // Immediately send valid final 200 response
                val body = "Hello From 200 OK".toByteArray(StandardCharsets.UTF_8)
                outs.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.write(body)
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientReq = "GET http://127.0.0.1:$serverPort/interim HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        val mockClient = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val handler = HttpProxyHandler(mockClient)
        handler.handle()
        serverThread.join(3000)
        server.close()

        val responseStr = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Must contain 100 Continue", responseStr.contains("HTTP/1.1 100 Continue"))
        assertTrue("Must preserve X-Interim header", responseStr.contains("X-Interim: Test100"))
        val interimPart = responseStr.substringBefore("HTTP/1.1 200 OK")
        assertFalse("Interim 100 must not contain Content-Length", interimPart.contains("Content-Length:", ignoreCase = true))
        assertFalse("Interim 100 must not contain Transfer-Encoding", interimPart.contains("Transfer-Encoding:", ignoreCase = true))
        assertTrue("Must contain final 200 OK", responseStr.contains("HTTP/1.1 200 OK"))
        assertTrue("Must contain final body", responseStr.contains("Hello From 200 OK"))
    }

    @Test
    fun livePipeline_103EarlyHints_withInvalidFramingHeaders_stripsFramingAndFollowedBy200() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val outs = sock.getOutputStream()

                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                // Send 103 Early Hints with invalid framing headers and valid Link header
                outs.write("HTTP/1.1 103 Early Hints\r\nLink: </style.css>; rel=preload; as=style\r\nContent-Length: 50\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.flush()

                // Immediately send valid final 200 response
                val body = "<h1>Final Page</h1>".toByteArray(StandardCharsets.UTF_8)
                outs.write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.write(body)
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientReq = "GET http://127.0.0.1:$serverPort/hints HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        val mockClient = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val handler = HttpProxyHandler(mockClient)
        handler.handle()
        serverThread.join(3000)
        server.close()

        val responseStr = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Must contain 103 Early Hints", responseStr.contains("HTTP/1.1 103 Early Hints"))
        assertTrue("Must preserve Link header", responseStr.contains("Link: </style.css>; rel=preload; as=style"))
        val interimPart = responseStr.substringBefore("HTTP/1.1 200 OK")
        assertFalse("Interim 103 must not contain Content-Length", interimPart.contains("Content-Length:", ignoreCase = true))
        assertFalse("Interim 103 must not contain Transfer-Encoding", interimPart.contains("Transfer-Encoding:", ignoreCase = true))
        assertTrue("Must contain final 200 OK", responseStr.contains("HTTP/1.1 200 OK"))
        assertTrue("Must contain final body", responseStr.contains("<h1>Final Page</h1>"))
    }

    @Test
    fun normalizeResponseHeaders_head_withTransferEncodingOnly_preservesTransferEncoding() {
        val handler = HttpProxyHandler(Socket())
        val headers = listOf("HTTP/1.1 200 OK", "Transfer-Encoding: chunked", "Date: Wed, 25 Nov 2026")
        val normalized = handler.normalizeResponseHeadersForUnmodifiedForward(
            headers = headers,
            declaredContentLength = -1L,
            isChunked = true,
            actualTotalBytes = 0L,
            isNoBody = true,
            statusCode = 200
        )
        assertTrue("Must preserve Transfer-Encoding for HEAD when no Content-Length", normalized.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertFalse("Must not have Content-Length", normalized.any { it.startsWith("Content-Length:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseHeaders_304_withTransferEncodingOnly_preservesTransferEncoding() {
        val handler = HttpProxyHandler(Socket())
        val headers = listOf("HTTP/1.1 304 Not Modified", "Transfer-Encoding: chunked", "ETag: \"v1\"")
        val normalized = handler.normalizeResponseHeadersForUnmodifiedForward(
            headers = headers,
            declaredContentLength = -1L,
            isChunked = true,
            actualTotalBytes = 0L,
            isNoBody = true,
            statusCode = 304
        )
        assertTrue("Must preserve Transfer-Encoding for 304 when no Content-Length", normalized.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertFalse("Must not have Content-Length", normalized.any { it.startsWith("Content-Length:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseHeaders_head_withConflictingContentLengthAndChunked_stripsChunkedPreservesContentLength() {
        val handler = HttpProxyHandler(Socket())
        val headers = listOf("HTTP/1.1 200 OK", "Content-Length: 1024", "Transfer-Encoding: chunked", "Date: Wed, 25 Nov 2026")
        val normalized = handler.normalizeResponseHeadersForUnmodifiedForward(
            headers = headers,
            declaredContentLength = 1024L,
            isChunked = true,
            actualTotalBytes = 0L,
            isNoBody = true,
            statusCode = 200
        )
        assertTrue("Must preserve Content-Length for HEAD", normalized.contains("Content-Length: 1024"))
        assertFalse("Must strip conflicting Transfer-Encoding for HEAD", normalized.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseHeaders_304_withConflictingContentLengthAndChunked_stripsChunkedPreservesContentLength() {
        val handler = HttpProxyHandler(Socket())
        val headers = listOf("HTTP/1.1 304 Not Modified", "Content-Length: 2048", "Transfer-Encoding: chunked", "ETag: \"v2\"")
        val normalized = handler.normalizeResponseHeadersForUnmodifiedForward(
            headers = headers,
            declaredContentLength = 2048L,
            isChunked = true,
            actualTotalBytes = 0L,
            isNoBody = true,
            statusCode = 304
        )
        assertTrue("Must preserve Content-Length for 304", normalized.contains("Content-Length: 2048"))
        assertFalse("Must strip conflicting Transfer-Encoding for 304", normalized.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun livePipeline_headRequest_withTransferEncodingOnly_preservesTransferEncodingAndNoBody() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val outs = sock.getOutputStream()

                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                // Upstream HEAD response with Transfer-Encoding: chunked and no body
                outs.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientReq = "HEAD http://127.0.0.1:$serverPort/head-te HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        val mockClient = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val handler = HttpProxyHandler(mockClient)
        handler.handle()
        serverThread.join(3000)
        server.close()

        val clientBytes = clientOut.toByteArray()
        val headerEnd = findHeaderEnd(clientBytes)
        assertTrue("Must contain header end", headerEnd > 0)
        val responseStr = String(clientBytes, 0, headerEnd, StandardCharsets.US_ASCII)
        assertTrue("Must contain 200 OK", responseStr.startsWith("HTTP/1.1 200 OK"))
        assertTrue("Must preserve Transfer-Encoding: chunked", responseStr.contains("Transfer-Encoding: chunked", ignoreCase = true))
        assertEquals("Must send no body bytes after headers for HEAD", headerEnd, clientBytes.size)
    }

    @Test
    fun livePipeline_304NotModified_withTransferEncodingOnly_preservesTransferEncodingAndNoBody() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val outs = sock.getOutputStream()

                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                outs.write("HTTP/1.1 304 Not Modified\r\nTransfer-Encoding: chunked\r\nETag: \"etag-te\"\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientReq = "GET http://127.0.0.1:$serverPort/cached HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nIf-None-Match: \"etag-te\"\r\nConnection: close\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        val mockClient = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }

        val handler = HttpProxyHandler(mockClient)
        handler.handle()
        serverThread.join(3000)
        server.close()

        val clientBytes = clientOut.toByteArray()
        val headerEnd = findHeaderEnd(clientBytes)
        assertTrue("Must contain header end", headerEnd > 0)
        val responseStr = String(clientBytes, 0, headerEnd, StandardCharsets.US_ASCII)
        assertTrue("Must contain 304 Not Modified", responseStr.startsWith("HTTP/1.1 304 Not Modified"))
        assertTrue("Must preserve Transfer-Encoding: chunked", responseStr.contains("Transfer-Encoding: chunked", ignoreCase = true))
        assertEquals("Must send no body bytes after headers for 304", headerEnd, clientBytes.size)
    }

    @Test
    fun livePipeline_intercepted_closeDelimitedResponse_capturesAndForwardsBodyAndCloses() {
        interceptManager.setEnabled(true)
        val server = ServerSocket(0)
        val serverPort = server.localPort
        val bodyContent = "Intercepted Close Delimited Response Body Payload"

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                val outs = sock.getOutputStream()

                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }

                outs.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.write(bodyContent.toByteArray(StandardCharsets.UTF_8))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val interceptThread = Thread {
            // Forward request with interceptResponse = true
            for (i in 0 until 50) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }

            // Wait for response to be intercepted, then forward unmodified
            for (i in 0 until 50) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    assertNotNull("Paused response must capture body", pausedRes.originalResponse.body)
                    assertEquals("Paused body must match original content", bodyContent, String(pausedRes.originalResponse.body!!, StandardCharsets.UTF_8))
                    interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        val clientReq = "GET http://127.0.0.1:$serverPort/intercepted-close HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientReq.toByteArray(StandardCharsets.US_ASCII))
        val clientOut = ByteArrayOutputStream()

        var clientSocketClosed = false
        val mockClient = object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = clientSocketClosed
            override fun close() { clientSocketClosed = true }
        }

        val handler = HttpProxyHandler(mockClient)
        handler.handle()

        interceptThread.join(3000)
        serverThread.join(3000)
        server.close()

        val responseStr = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Must contain 200 OK", responseStr.startsWith("HTTP/1.1 200 OK"))
        assertTrue("Must contain complete body payload", responseStr.contains(bodyContent))
        assertTrue("Client socket must be closed to signal EOF to client", clientSocketClosed)
    }

    private fun readFully(ins: java.io.InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val r = ins.read(buf, offset, buf.size - offset)
            if (r == -1) throw java.io.EOFException("Unexpected EOF after $offset bytes, expected ${buf.size}")
            offset += r
        }
    }

    private fun readLineFromStream(ins: java.io.InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') {
                    sb.deleteCharAt(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }

    private fun findHeaderEnd(data: ByteArray): Int {
        for (i in 0 until data.size - 3) {
            if (data[i] == '\r'.code.toByte() &&
                data[i + 1] == '\n'.code.toByte() &&
                data[i + 2] == '\r'.code.toByte() &&
                data[i + 3] == '\n'.code.toByte()
            ) {
                return i + 4
            }
        }
        return -1
    }
}
