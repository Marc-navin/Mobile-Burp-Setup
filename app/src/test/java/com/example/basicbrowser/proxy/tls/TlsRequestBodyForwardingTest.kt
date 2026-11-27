package com.example.basicbrowser.proxy.tls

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
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Random

class TlsRequestBodyForwardingTest {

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
        val payload = "Small TLS test payload of 34 bytes".toByteArray(StandardCharsets.UTF_8)
        val input = ByteArrayInputStream(payload)

        val capture = TlsInterceptor.readRequestBody(input, payload.size.toLong(), isChunked = false)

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
        // Create 2.5 MB deterministic test payload (2,500,000 bytes)
        val totalSize = 2_500_000
        val payload = ByteArray(totalSize)
        val rnd = Random(77)
        rnd.nextBytes(payload)

        val input = ByteArrayInputStream(payload)
        val capture = TlsInterceptor.readRequestBody(input, totalSize.toLong(), isChunked = false)

        var tempFileRef: File? = null
        try {
            assertTrue("Should be marked truncated", capture.isTruncated)
            assertNotNull("Display body should be present", capture.displayBody)
            assertEquals("Display body should be capped at MAX_CAPTURE_SIZE (1 MB)", 1024 * 1024, capture.displayBody.size)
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
        val chunk1 = "Secure "
        val chunk2 = "TLS "
        val chunk3 = "Chunked Data!"
        val wire = "${Integer.toHexString(chunk1.length)}\r\n$chunk1\r\n" +
            "${Integer.toHexString(chunk2.length)}\r\n$chunk2\r\n" +
            "${Integer.toHexString(chunk3.length)}\r\n$chunk3\r\n" +
            "0\r\n" +
            "X-Checksum: TLS123\r\n" +
            "\r\n"

        val input = ByteArrayInputStream(wire.toByteArray(StandardCharsets.UTF_8))
        val capture = TlsInterceptor.readRequestBody(input, -1, isChunked = true)

        try {
            assertFalse("Should not be truncated", capture.isTruncated)
            assertNotNull(capture.displayBody)
            assertEquals("Decoded display body must match", "Secure TLS Chunked Data!", String(capture.displayBody, StandardCharsets.UTF_8))
            assertNotNull(capture.fullBodyBytes)
            assertEquals("Full raw bytes must match the exact wire framing", wire, String(capture.fullBodyBytes!!, StandardCharsets.UTF_8))
            assertNull(capture.tempFile)
        } finally {
            capture.close()
        }
    }

    @Test
    fun readRequestBody_largeChunkedPayloadOver1Mb_spoolsRawToTempFile() {
        val chunkSize = 65536
        val numChunks = 20 // 20 * 64KB = 1.25 MB payload (> 1 MB)
        val chunkData = ByteArray(chunkSize) { ((it + 13) % 256).toByte() }

        val wireOut = ByteArrayOutputStream()
        for (i in 0 until numChunks) {
            wireOut.write("${Integer.toHexString(chunkSize)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            wireOut.write(chunkData)
            wireOut.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
        wireOut.write("0\r\nX-Trailer: Val\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        val wireBytes = wireOut.toByteArray()

        val input = ByteArrayInputStream(wireBytes)
        val capture = TlsInterceptor.readRequestBody(input, -1, isChunked = true)

        var tempFileRef: File? = null
        try {
            assertTrue("Should be truncated", capture.isTruncated)
            assertEquals("Display capture must be capped at 1 MB", 1024 * 1024, capture.displayBody.size)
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
        val headers = listOf("Host: secure.example.com", "Content-Type: application/octet-stream", "Content-Length: 4194304")
        val result = TlsInterceptor.normalizeHeadersForUnmodifiedForward(headers, 4194304L, isChunked = false, actualTotalBytes = 4194304L)

        assertTrue(result.contains("Content-Length: 4194304"))
        assertFalse(result.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun normalizeHeadersForUnmodifiedForward_chunked_preservesChunkedRemovesContentLength() {
        val headers = listOf("Host: secure.example.com", "Transfer-Encoding: chunked", "Content-Length: 50")
        val result = TlsInterceptor.normalizeHeadersForUnmodifiedForward(headers, -1L, isChunked = true, actualTotalBytes = 3500L)

        assertTrue(result.contains("Transfer-Encoding: chunked"))
        assertFalse(result.any { it.startsWith("Content-Length:", ignoreCase = true) })
    }

    // -------------------------------------------------------------------------
    // 3. relayLoop Forwarding & Spooling Integration Tests
    // -------------------------------------------------------------------------

    @Test
    fun relayLoop_interceptedLargeUpload_forwardsCompleteBodyByteForByteAndCleansUp() {
        // Setup 2 MB test payload
        val totalPayloadSize = 2_000_000
        val payload = ByteArray(totalPayloadSize)
        val rnd = Random(999)
        rnd.nextBytes(payload)

        val requestHeaderStr = "POST /upload HTTP/1.1\r\n" +
            "Host: upload.example.com\r\n" +
            "Content-Length: $totalPayloadSize\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val browserReqStream = ByteArrayOutputStream()
        browserReqStream.write(requestHeaderStr.toByteArray(StandardCharsets.US_ASCII))
        browserReqStream.write(payload)

        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReqStream.toByteArray()))
        val browserOut = ByteArrayOutputStream()

        val upstreamIn = BufferedInputStream(ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray(StandardCharsets.US_ASCII)))
        val upstreamOut = ByteArrayOutputStream()

        // Enable intercept
        interceptManager.setEnabled(true)
        val interceptThread = Thread {
            // Wait for request to pause, then forward unmodified
            var attempts = 0
            while (attempts < 50) {
                val paused = interceptManager.pausedRequests.value
                if (paused.isNotEmpty()) {
                    val req = paused.first()
                    // Forward unmodified
                    interceptManager.forward(req.id, req.originalRequest)
                    break
                }
                Thread.sleep(50)
                attempts++
            }
        }
        interceptThread.start()

        val dummyBrowserSocket = Socket()
        val dummyUpstreamSocket = Socket()

        TlsInterceptor.relayLoop(
            browserSocket = dummyBrowserSocket,
            upstreamSocket = dummyUpstreamSocket,
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "upload.example.com"
        )

        interceptThread.join(2000)

        // Verify upstream received the full 2 MB payload byte-for-byte!
        val upstreamBytes = upstreamOut.toByteArray()
        val headerEnd = findHeaderEnd(upstreamBytes)
        assertTrue("Upstream must have received header end", headerEnd > 0)

        val receivedBodyBytes = upstreamBytes.copyOfRange(headerEnd, upstreamBytes.size)
        assertEquals("Upstream must receive exact 2 MB body", totalPayloadSize, receivedBodyBytes.size)
        assertArrayEquals("Upstream body must match original byte-for-byte", payload, receivedBodyBytes)

        // Verify history captured capped display body
        val historyItems = historyRepo.history.value
        val historyItem = historyItems.firstOrNull { it.url.contains("/upload") }
        assertNotNull("History item must be recorded", historyItem)
        assertTrue("History item body must be marked truncated", historyItem!!.requestBodyTruncated)
        assertEquals("History item body must be capped at 1 MB", 1024 * 1024, historyItem.requestBody!!.size)
    }

    @Test
    fun relayLoop_interceptedUserModifiedBody_forwardsModifiedBodyWithCorrectContentLength() {
        val originalBody = "Original untouched request body".toByteArray(StandardCharsets.UTF_8)
        val requestHeaderStr = "POST /edit HTTP/1.1\r\n" +
            "Host: edit.example.com\r\n" +
            "Content-Length: ${originalBody.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val browserReqStream = ByteArrayOutputStream()
        browserReqStream.write(requestHeaderStr.toByteArray(StandardCharsets.US_ASCII))
        browserReqStream.write(originalBody)

        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReqStream.toByteArray()))
        val browserOut = ByteArrayOutputStream()

        val upstreamIn = BufferedInputStream(ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray(StandardCharsets.US_ASCII)))
        val upstreamOut = ByteArrayOutputStream()

        val modifiedText = "TAMPERED_BODY_FROM_BURP_INTERCEPT"
        val modifiedBytes = modifiedText.toByteArray(StandardCharsets.UTF_8)

        interceptManager.setEnabled(true)
        val interceptThread = Thread {
            var attempts = 0
            while (attempts < 50) {
                val paused = interceptManager.pausedRequests.value
                if (paused.isNotEmpty()) {
                    val req = paused.first()
                    // Modify the body
                    val modifiedReq = req.originalRequest.copy(
                        body = modifiedBytes,
                        isBodyTruncated = false
                    )
                    interceptManager.forward(req.id, modifiedReq)
                    break
                }
                Thread.sleep(50)
                attempts++
            }
        }
        interceptThread.start()

        val dummyBrowserSocket = Socket()
        val dummyUpstreamSocket = Socket()

        TlsInterceptor.relayLoop(
            browserSocket = dummyBrowserSocket,
            upstreamSocket = dummyUpstreamSocket,
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "edit.example.com"
        )

        interceptThread.join(2000)

        // Verify upstream received the modified body and updated Content-Length
        val upstreamBytes = upstreamOut.toByteArray()
        val headerEnd = findHeaderEnd(upstreamBytes)
        val headerString = String(upstreamBytes, 0, headerEnd, StandardCharsets.US_ASCII)

        assertTrue("Must contain updated Content-Length", headerString.contains("Content-Length: ${modifiedBytes.size}"))
        val receivedBodyBytes = upstreamBytes.copyOfRange(headerEnd, upstreamBytes.size)
        assertArrayEquals("Upstream body must match modified payload", modifiedBytes, receivedBodyBytes)
    }

    @Test
    fun relayLoop_droppedRequest_sends403AndCleansUp() {
        val totalPayloadSize = 1_500_000 // 1.5 MB (> 1 MB limit, triggers spooling)
        val payload = ByteArray(totalPayloadSize)

        val requestHeaderStr = "POST /drop-me HTTP/1.1\r\n" +
            "Host: drop.example.com\r\n" +
            "Content-Length: $totalPayloadSize\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val browserReqStream = ByteArrayOutputStream()
        browserReqStream.write(requestHeaderStr.toByteArray(StandardCharsets.US_ASCII))
        browserReqStream.write(payload)

        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReqStream.toByteArray()))
        val browserOut = ByteArrayOutputStream()

        val upstreamIn = BufferedInputStream(ByteArrayInputStream(ByteArray(0)))
        val upstreamOut = ByteArrayOutputStream()

        interceptManager.setEnabled(true)
        val interceptThread = Thread {
            var attempts = 0
            while (attempts < 50) {
                val paused = interceptManager.pausedRequests.value
                if (paused.isNotEmpty()) {
                    val req = paused.first()
                    interceptManager.drop(req.id)
                    break
                }
                Thread.sleep(50)
                attempts++
            }
        }
        interceptThread.start()

        val dummyBrowserSocket = Socket()
        val dummyUpstreamSocket = Socket()

        TlsInterceptor.relayLoop(
            browserSocket = dummyBrowserSocket,
            upstreamSocket = dummyUpstreamSocket,
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "drop.example.com"
        )

        interceptThread.join(2000)

        // Upstream should have received nothing because request was dropped
        assertEquals("Upstream should receive nothing on drop", 0, upstreamOut.size())

        // Browser should have received 403 Forbidden
        val browserResponse = String(browserOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Browser should receive 403 Forbidden", browserResponse.startsWith("HTTP/1.1 403 Forbidden"))
    }

    @Test
    fun relayLoop_uninterceptedLargeUpload_streamsCompleteBodyByteForByte() {
        interceptManager.setEnabled(false) // Intercept disabled

        val totalPayloadSize = 2_000_000
        val payload = ByteArray(totalPayloadSize) { ((it * 7) % 256).toByte() }

        val requestHeaderStr = "POST /streaming-upload HTTP/1.1\r\n" +
            "Host: stream.example.com\r\n" +
            "Content-Length: $totalPayloadSize\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val browserReqStream = ByteArrayOutputStream()
        browserReqStream.write(requestHeaderStr.toByteArray(StandardCharsets.US_ASCII))
        browserReqStream.write(payload)

        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReqStream.toByteArray()))
        val browserOut = ByteArrayOutputStream()

        val upstreamIn = BufferedInputStream(ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray(StandardCharsets.US_ASCII)))
        val upstreamOut = ByteArrayOutputStream()

        val dummyBrowserSocket = Socket()
        val dummyUpstreamSocket = Socket()

        TlsInterceptor.relayLoop(
            browserSocket = dummyBrowserSocket,
            upstreamSocket = dummyUpstreamSocket,
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "stream.example.com"
        )

        // Verify upstream received complete body
        val upstreamBytes = upstreamOut.toByteArray()
        val headerEnd = findHeaderEnd(upstreamBytes)
        val receivedBodyBytes = upstreamBytes.copyOfRange(headerEnd, upstreamBytes.size)

        assertEquals(totalPayloadSize, receivedBodyBytes.size)
        assertArrayEquals(payload, receivedBodyBytes)

        // Verify history recorded with truncated display body
        val historyItem = historyRepo.history.value.firstOrNull { it.url.contains("/streaming-upload") }
        assertNotNull(historyItem)
        assertTrue(historyItem!!.requestBodyTruncated)
        assertEquals(1024 * 1024, historyItem.requestBody!!.size)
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
