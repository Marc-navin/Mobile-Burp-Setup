package com.example.basicbrowser.proxy.tls

import com.example.basicbrowser.data.repository.HttpHistoryRepository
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
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.Random
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

class TlsResponseForwardingTest {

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
        val payload = "Small TLS HTTPS response body of 38 bytes".toByteArray(StandardCharsets.UTF_8)
        val input = ByteArrayInputStream(payload)

        val capture = TlsInterceptor.readResponseBody(input, payload.size.toLong(), isChunked = false)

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
        val totalSize = 2_500_000
        val payload = ByteArray(totalSize)
        val rnd = Random(555)
        rnd.nextBytes(payload)

        val input = ByteArrayInputStream(payload)
        val capture = TlsInterceptor.readResponseBody(input, totalSize.toLong(), isChunked = false)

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

            val fileBytes = tempFileRef.readBytes()
            assertArrayEquals("Temp file content must match original payload exactly", payload, fileBytes)
        } finally {
            capture.close()
            assertFalse("Temp file must be deleted upon close()", tempFileRef?.exists() ?: false)
        }
    }

    @Test
    fun readResponseBody_smallChunkedWithTrailers_preservesRawFramingAndDecodesPayload() {
        val chunk1 = "TLS "
        val chunk2 = "Chunked "
        val chunk3 = "Stream!"
        val wire = "${Integer.toHexString(chunk1.length)}\r\n$chunk1\r\n" +
            "${Integer.toHexString(chunk2.length)}\r\n$chunk2\r\n" +
            "${Integer.toHexString(chunk3.length)}\r\n$chunk3\r\n" +
            "0\r\n" +
            "X-TLS-Trailer: trailer-val\r\n" +
            "\r\n"

        val input = ByteArrayInputStream(wire.toByteArray(StandardCharsets.UTF_8))
        val capture = TlsInterceptor.readResponseBody(input, -1, isChunked = true)

        try {
            assertFalse("Should not be truncated", capture.isTruncated)
            assertNotNull(capture.displayBody)
            assertEquals("Decoded display body must match", "TLS Chunked Stream!", String(capture.displayBody!!, StandardCharsets.UTF_8))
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
        val chunkData = ByteArray(chunkSize) { ((it * 3) % 256).toByte() }

        val wireOut = ByteArrayOutputStream()
        for (i in 0 until numChunks) {
            wireOut.write("${Integer.toHexString(chunkSize)}\r\n".toByteArray(StandardCharsets.US_ASCII))
            wireOut.write(chunkData)
            wireOut.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
        wireOut.write("0\r\nTrailer-Header: Finished\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        val wireBytes = wireOut.toByteArray()

        val input = ByteArrayInputStream(wireBytes)
        val capture = TlsInterceptor.readResponseBody(input, -1, isChunked = true)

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
        val partialPayload = ByteArray(800) { 0x55 }
        val input = ByteArrayInputStream(partialPayload)

        try {
            TlsInterceptor.readResponseBody(input, 8000L, isChunked = false)
            fail("Expected EOFException on premature stream termination")
        } catch (e: EOFException) {
            assertTrue(e.message!!.contains("Premature EOF"))
        }
    }

    @Test
    fun readResponseBody_chunkedPrematureEof_throwsEofException() {
        val truncatedChunked = "200\r\nShortChunk"
        val input = ByteArrayInputStream(truncatedChunked.toByteArray(StandardCharsets.US_ASCII))

        try {
            TlsInterceptor.readResponseBody(input, -1, isChunked = true)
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
        val headers = listOf("Server: SecureServer", "Content-Type: application/pdf", "Content-Length: 4194304")
        val result = TlsInterceptor.normalizeResponseHeadersForUnmodifiedForward(headers, 4194304L, isChunked = false, actualTotalBytes = 4194304L, isNoBody = false)

        assertTrue(result.contains("Content-Length: 4194304"))
        assertFalse(result.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseHeadersForUnmodifiedForward_chunked_preservesChunked() {
        val headers = listOf("Server: SecureServer", "Transfer-Encoding: chunked", "Content-Length: 150")
        val result = TlsInterceptor.normalizeResponseHeadersForUnmodifiedForward(headers, -1L, isChunked = true, actualTotalBytes = 5000L, isNoBody = false)

        assertTrue(result.contains("Transfer-Encoding: chunked"))
        assertFalse(result.any { it.startsWith("Content-Length:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseHeadersForUnmodifiedForward_headRequest_preservesDeclaredLength() {
        val headers = listOf("Server: SecureServer", "Content-Length: 20971520")
        val result = TlsInterceptor.normalizeResponseHeadersForUnmodifiedForward(headers, 20971520L, isChunked = false, actualTotalBytes = 0L, isNoBody = true)

        assertTrue("HEAD responses must retain declared Content-Length", result.contains("Content-Length: 20971520"))
    }

    // -------------------------------------------------------------------------
    // 3. relayLoop Forwarding & Spooling Integration Tests
    // -------------------------------------------------------------------------

    @Test
    fun relayLoop_interceptedLargeDownload_forwardsCompleteBinaryByteForByte() {
        val totalPayloadSize = 2_000_000 // 2 MB
        val payload = ByteArray(totalPayloadSize)
        val rnd = Random(888)
        rnd.nextBytes(payload)

        val browserReq = "GET /secure-download.bin HTTP/1.1\r\n" +
            "Host: secure.example.com\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReq.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()

        val upstreamResStream = ByteArrayOutputStream()
        val upstreamHeaders = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "Content-Length: $totalPayloadSize\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        upstreamResStream.write(upstreamHeaders.toByteArray(StandardCharsets.US_ASCII))
        upstreamResStream.write(payload)

        val upstreamIn = BufferedInputStream(ByteArrayInputStream(upstreamResStream.toByteArray()))
        val upstreamOut = ByteArrayOutputStream()

        interceptManager.setEnabled(true)
        val interceptThread = Thread {
            // 1. Forward request and set interceptResponse = true
            for (i in 0 until 50) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }

            // 2. Wait for response to pause in Intercept, verify truncation, forward unmodified
            for (i in 0 until 50) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    assertTrue("Response body must be marked truncated for inspection", pausedRes.originalResponse.isBodyTruncated)
                    assertEquals("Display buffer capped at 1 MB", 1024 * 1024, pausedRes.originalResponse.body?.size)
                    interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
                    break
                }
                Thread.sleep(50)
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
            hostname = "secure.example.com"
        )

        interceptThread.join(3000)

        // Verify the browser received the FULL 2,000,000 bytes, NOT a truncated 1 MB!
        val browserBytes = browserOut.toByteArray()
        val headerEnd = findHeaderEnd(browserBytes)
        assertTrue("Browser must have received header end", headerEnd > 0)

        val receivedBodyBytes = browserBytes.copyOfRange(headerEnd, browserBytes.size)
        assertEquals("Browser must receive the complete 2 MB body", totalPayloadSize, receivedBodyBytes.size)
        assertArrayEquals("Browser must receive exact original binary payload byte-for-byte", payload, receivedBodyBytes)
    }

    @Test
    fun relayLoop_interceptedResponse_modifiedBody_updatesContentLengthAndForwards() {
        val originalBody = "Original secure response from bank".toByteArray(StandardCharsets.UTF_8)
        val browserReq = "GET /account HTTP/1.1\r\n" +
            "Host: bank.example.com\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReq.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()

        val upstreamResStream = ByteArrayOutputStream()
        val upstreamHeaders = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: ${originalBody.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        upstreamResStream.write(upstreamHeaders.toByteArray(StandardCharsets.US_ASCII))
        upstreamResStream.write(originalBody)

        val upstreamIn = BufferedInputStream(ByteArrayInputStream(upstreamResStream.toByteArray()))
        val upstreamOut = ByteArrayOutputStream()

        val modifiedText = "TAMPERED_HTTPS_RESPONSE_BODY"
        val modifiedBytes = modifiedText.toByteArray(StandardCharsets.UTF_8)

        interceptManager.setEnabled(true)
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

        val dummyBrowserSocket = Socket()
        val dummyUpstreamSocket = Socket()

        TlsInterceptor.relayLoop(
            browserSocket = dummyBrowserSocket,
            upstreamSocket = dummyUpstreamSocket,
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "bank.example.com"
        )

        interceptThread.join(3000)

        val browserBytes = browserOut.toByteArray()
        val headerEnd = findHeaderEnd(browserBytes)
        val headerStr = String(browserBytes, 0, headerEnd, StandardCharsets.US_ASCII)

        assertTrue("Must contain updated Content-Length", headerStr.contains("Content-Length: ${modifiedBytes.size}"))
        val receivedBodyBytes = browserBytes.copyOfRange(headerEnd, browserBytes.size)
        assertArrayEquals("Browser must receive modified body", modifiedBytes, receivedBodyBytes)
    }

    @Test
    fun relayLoop_noBodyResponses_headAnd204_doNotHang() {
        interceptManager.setEnabled(false)

        // 1. HEAD request
        val headReq = "HEAD /large.iso HTTP/1.1\r\nHost: cdn.example.com\r\nConnection: close\r\n\r\n"
        val browserIn1 = BufferedInputStream(ByteArrayInputStream(headReq.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut1 = ByteArrayOutputStream()

        val upstreamRes1 = "HTTP/1.1 200 OK\r\nContent-Length: 50000000\r\nConnection: close\r\n\r\n"
        val upstreamIn1 = BufferedInputStream(ByteArrayInputStream(upstreamRes1.toByteArray(StandardCharsets.US_ASCII)))
        val upstreamOut1 = ByteArrayOutputStream()

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn1,
            browserOut = browserOut1,
            upstreamIn = upstreamIn1,
            upstreamOut = upstreamOut1,
            hostname = "cdn.example.com"
        )

        val resp1 = String(browserOut1.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("HEAD response should be 200 OK", resp1.startsWith("HTTP/1.1 200 OK"))
        assertTrue("HEAD response retains Content-Length", resp1.contains("Content-Length: 50000000"))

        // 2. 204 No Content
        val req204 = "DELETE /item HTTP/1.1\r\nHost: cdn.example.com\r\nConnection: close\r\n\r\n"
        val browserIn2 = BufferedInputStream(ByteArrayInputStream(req204.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut2 = ByteArrayOutputStream()

        val upstreamRes2 = "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
        val upstreamIn2 = BufferedInputStream(ByteArrayInputStream(upstreamRes2.toByteArray(StandardCharsets.US_ASCII)))
        val upstreamOut2 = ByteArrayOutputStream()

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn2,
            browserOut = browserOut2,
            upstreamIn = upstreamIn2,
            upstreamOut = upstreamOut2,
            hostname = "cdn.example.com"
        )

        val resp2 = String(browserOut2.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("204 response should be No Content", resp2.startsWith("HTTP/1.1 204 No Content"))
    }

    @Test
    fun relayLoop_droppedResponse_sends403AndCleansUp() {
        val totalPayloadSize = 1_500_000
        val payload = ByteArray(totalPayloadSize)

        val browserReq = "GET /secret.pdf HTTP/1.1\r\nHost: secret.example.com\r\nConnection: close\r\n\r\n"
        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReq.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()

        val upstreamResStream = ByteArrayOutputStream()
        upstreamResStream.write("HTTP/1.1 200 OK\r\nContent-Length: $totalPayloadSize\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        upstreamResStream.write(payload)

        val upstreamIn = BufferedInputStream(ByteArrayInputStream(upstreamResStream.toByteArray()))
        val upstreamOut = ByteArrayOutputStream()

        interceptManager.setEnabled(true)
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

            // Drop the response
            for (i in 0 until 50) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    interceptManager.dropResponse(pausedRes.id)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "secret.example.com"
        )

        interceptThread.join(3000)

        val browserResponse = String(browserOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Browser should receive 403 Forbidden on dropped response", browserResponse.startsWith("HTTP/1.1 403 Forbidden"))
    }

    @Test
    fun relayLoop_interceptedResponse_untouchedSmallChunkedWithTrailers_preservesExactFramingAndTrailers() {
        val rawChunkedBody = "4;ext=tls\r\nFast\r\n4\r\nWire\r\n0\r\nX-Trailer-Hash: 9988aabb\r\n\r\n"
        val expectedWireBody = rawChunkedBody.toByteArray(StandardCharsets.US_ASCII)

        val browserReq = "GET /chunked HTTP/1.1\r\nHost: secure.example.com\r\nConnection: close\r\n\r\n"
        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReq.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()

        val upstreamResStream = ByteArrayOutputStream()
        val upstreamHeaders = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/plain\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Trailer: X-Trailer-Hash\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        upstreamResStream.write(upstreamHeaders.toByteArray(StandardCharsets.US_ASCII))
        upstreamResStream.write(expectedWireBody)

        val upstreamIn = BufferedInputStream(ByteArrayInputStream(upstreamResStream.toByteArray()))
        val upstreamOut = ByteArrayOutputStream()

        interceptManager.setEnabled(true)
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

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "secure.example.com"
        )

        interceptThread.join(3000)

        val browserBytes = browserOut.toByteArray()
        val headerEnd = findHeaderEnd(browserBytes)
        val headerStr = String(browserBytes, 0, headerEnd, StandardCharsets.US_ASCII)

        assertTrue("Must preserve Transfer-Encoding: chunked", headerStr.contains("Transfer-Encoding: chunked", ignoreCase = true))
        assertFalse("Must not convert untouched chunked response to Content-Length", headerStr.contains("Content-Length:", ignoreCase = true))

        val receivedBodyBytes = browserBytes.copyOfRange(headerEnd, browserBytes.size)
        assertArrayEquals("Browser must receive exact raw chunked wire bytes including extensions and trailers", expectedWireBody, receivedBodyBytes)
    }

    @Test
    fun relayLoop_interceptedResponse_headerOnlyEditOnChunked_preservesExactChunkFraming() {
        val rawChunkedBody = "5\r\nHello\r\n0\r\n\r\n"
        val expectedWireBody = rawChunkedBody.toByteArray(StandardCharsets.US_ASCII)

        val browserReq = "GET /chunked-hdr HTTP/1.1\r\nHost: secure.example.com\r\nConnection: close\r\n\r\n"
        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReq.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()

        val upstreamResStream = ByteArrayOutputStream()
        val upstreamHeaders = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/plain\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        upstreamResStream.write(upstreamHeaders.toByteArray(StandardCharsets.US_ASCII))
        upstreamResStream.write(expectedWireBody)

        val upstreamIn = BufferedInputStream(ByteArrayInputStream(upstreamResStream.toByteArray()))
        val upstreamOut = ByteArrayOutputStream()

        interceptManager.setEnabled(true)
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
                    // Header-only edit: add X-Sec-Audit header, leave body untouched
                    val edited = pausedRes.originalResponse.copy(
                        headers = pausedRes.originalResponse.headers + "X-Sec-Audit: verified"
                    )
                    interceptManager.forwardResponse(pausedRes.id, edited)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "secure.example.com"
        )

        interceptThread.join(3000)

        val browserBytes = browserOut.toByteArray()
        val headerEnd = findHeaderEnd(browserBytes)
        val headerStr = String(browserBytes, 0, headerEnd, StandardCharsets.US_ASCII)

        assertTrue("Must preserve Transfer-Encoding: chunked", headerStr.contains("Transfer-Encoding: chunked", ignoreCase = true))
        assertTrue("Must contain added header", headerStr.contains("X-Sec-Audit: verified"))
        assertFalse("Must not convert chunked response to Content-Length on header-only edit", headerStr.contains("Content-Length:", ignoreCase = true))

        val receivedBodyBytes = browserBytes.copyOfRange(headerEnd, browserBytes.size)
        assertArrayEquals("Browser must receive exact raw chunked bytes", expectedWireBody, receivedBodyBytes)
    }

    @Test
    fun relayLoop_informational100ContinueFollowedBy200Ok_relays100AndIntercepts200Ok() {
        val finalPayload = "Final HTTPS 200 OK Payload".toByteArray(StandardCharsets.UTF_8)

        val browserReq = "GET /interim HTTP/1.1\r\nHost: secure.example.com\r\nConnection: close\r\n\r\n"
        val browserIn = BufferedInputStream(ByteArrayInputStream(browserReq.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()

        val upstreamResStream = ByteArrayOutputStream()
        // 1. 100 Continue
        upstreamResStream.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        // 2. 200 OK
        val upstreamHeaders = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: ${finalPayload.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        upstreamResStream.write(upstreamHeaders.toByteArray(StandardCharsets.US_ASCII))
        upstreamResStream.write(finalPayload)

        val upstreamIn = BufferedInputStream(ByteArrayInputStream(upstreamResStream.toByteArray()))
        val upstreamOut = ByteArrayOutputStream()

        interceptManager.setEnabled(true)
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

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "secure.example.com"
        )

        interceptThread.join(3000)

        assertEquals("Intercept manager must pause the final 200 OK response, NOT 100 Continue", 200, interceptedStatusCode)

        val browserOutputStr = String(browserOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Browser must have received interim 100 Continue", browserOutputStr.contains("HTTP/1.1 100 Continue\r\n\r\n"))
        assertTrue("Browser must have received final 200 OK", browserOutputStr.contains("HTTP/1.1 200 OK"))
        assertTrue("Browser must have received final body", browserOutputStr.contains("Final HTTPS 200 OK Payload"))
    }

    @Test
    fun relayLoop_switchingProtocols101_relaysAndTunnels() {
        val browserListener = ServerSocket(0)
        val browserPeer = Socket("127.0.0.1", browserListener.localPort)
        val browserSocket = browserListener.accept()
        browserListener.close()

        val upstreamListener = ServerSocket(0)
        val upstreamSocket = Socket("127.0.0.1", upstreamListener.localPort)
        val upstreamPeer = upstreamListener.accept()
        upstreamListener.close()

        val relayThread = Thread {
            try {
                TlsInterceptor.relayLoop(
                    browserSocket = browserSocket,
                    upstreamSocket = upstreamSocket,
                    browserIn = BufferedInputStream(browserSocket.getInputStream()),
                    browserOut = browserSocket.getOutputStream(),
                    upstreamIn = BufferedInputStream(upstreamSocket.getInputStream()),
                    upstreamOut = upstreamSocket.getOutputStream(),
                    hostname = "secure-ws.example.com"
                )
            } catch (_: Exception) {}
        }
        relayThread.start()

        val upstreamThread = Thread {
            try {
                val ins = upstreamPeer.getInputStream()
                while (true) {
                    val line = readLineFromStream(ins) ?: break
                    if (line.isEmpty()) break
                }
                val out = upstreamPeer.getOutputStream()
                val response101 = "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "\r\n"
                out.write(response101.toByteArray(StandardCharsets.US_ASCII))
                out.flush()

                // 1. Receive browser-to-upstream WebSocket frame and verify exact bytes
                val frame1 = ByteArray(19)
                readFully(ins, frame1)
                assertEquals("TLS_BROWSER_TO_UP_1", String(frame1, StandardCharsets.UTF_8))

                // 2. Send upstream-to-browser WebSocket frame
                out.write("TLS_UP_TO_BROWSER_1".toByteArray(StandardCharsets.UTF_8))
                out.flush()

                // 3. Browser half-closes; upstream receives clean EOF (-1)
                val eof = ins.read()
                assertEquals(-1, eof)

                // 4. Verify half-close does not kill reverse direction:
                // Upstream sends frame after browser half-close
                out.write("TLS_UP_AFTER_HALF_CLOSE".toByteArray(StandardCharsets.UTF_8))
                out.flush()

                // 5. Upstream closes, finishing the tunnel
                upstreamPeer.close()
            } catch (_: Exception) {}
        }
        upstreamThread.start()

        interceptManager.setEnabled(false)

        val browserOut = browserPeer.getOutputStream()
        val browserIn = browserPeer.getInputStream()

        val upgradeReq = "GET /ws HTTP/1.1\r\n" +
            "Host: secure-ws.example.com\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "\r\n"
        browserOut.write(upgradeReq.toByteArray(StandardCharsets.US_ASCII))
        browserOut.flush()

        // Read 101 response status line and headers
        val statusLine = readLineFromStream(browserIn)
        assertTrue("Status line must be 101", statusLine?.startsWith("HTTP/1.1 101 Switching Protocols") == true)
        while (true) {
            val line = readLineFromStream(browserIn) ?: break
            if (line.isEmpty()) break
        }

        // 1. Browser sends frame to upstream
        browserOut.write("TLS_BROWSER_TO_UP_1".toByteArray(StandardCharsets.UTF_8))
        browserOut.flush()

        // 2. Browser receives frame from upstream and verifies exact bytes
        val received1 = ByteArray(19)
        readFully(browserIn, received1)
        assertEquals("TLS_UP_TO_BROWSER_1", String(received1, StandardCharsets.UTF_8))

        // 3. Browser half-closes its output direction (sends TCP FIN)
        browserPeer.shutdownOutput()

        // 4. Browser must still receive frames sent by upstream after browser half-close!
        val received2 = ByteArray(23)
        readFully(browserIn, received2)
        assertEquals("TLS_UP_AFTER_HALF_CLOSE", String(received2, StandardCharsets.UTF_8))

        // 5. Upstream closed its side, so browser reads clean EOF
        val finalEof = browserIn.read()
        assertEquals(-1, finalEof)

        browserPeer.close()
        upstreamThread.join(3000)
        relayThread.join(3000)
    }

    @Test
    fun relayLoop_205ResetContent_treatedAsNoBody_doesNotHangOnEof() {
        interceptManager.setEnabled(false)

        val req205 = "POST /reset HTTP/1.1\r\nHost: cdn.example.com\r\nConnection: close\r\n\r\n"
        val browserIn = BufferedInputStream(ByteArrayInputStream(req205.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()

        val upstreamRes = "HTTP/1.1 205 Reset Content\r\nConnection: close\r\n\r\n"
        val upstreamIn = BufferedInputStream(ByteArrayInputStream(upstreamRes.toByteArray(StandardCharsets.US_ASCII)))
        val upstreamOut = ByteArrayOutputStream()

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "cdn.example.com"
        )

        val resp = String(browserOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("205 response should start with 205 Reset Content", resp.startsWith("HTTP/1.1 205 Reset Content"))
    }

    @Test
    fun persistentConnection_realSslSocket_205_staleContentLength_nonIntercepted() {
        runRealTls205PersistentTest(
            intercepted = false,
            staleHeaderLine = "Content-Length: 55"
        )
    }

    @Test
    fun persistentConnection_realSslSocket_205_staleChunked_nonIntercepted() {
        runRealTls205PersistentTest(
            intercepted = false,
            staleHeaderLine = "Transfer-Encoding: chunked"
        )
    }

    @Test
    fun persistentConnection_realSslSocket_205_staleContentLength_intercepted() {
        runRealTls205PersistentTest(
            intercepted = true,
            staleHeaderLine = "Content-Length: 66"
        )
    }

    @Test
    fun persistentConnection_realSslSocket_205_staleChunked_intercepted() {
        runRealTls205PersistentTest(
            intercepted = true,
            staleHeaderLine = "Transfer-Encoding: chunked"
        )
    }

    private data class ParsedResponse(
        val statusLine: String,
        val statusCode: Int,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private fun parseHttpResponse(ins: java.io.InputStream, isHead: Boolean = false): ParsedResponse {
        val statusLine = readLineFromStream(ins) ?: throw java.io.EOFException("Unexpected EOF reading status line")
        val parts = statusLine.split(" ", limit = 3)
        val statusCode = parts.getOrNull(1)?.toIntOrNull() ?: throw java.io.IOException("Malformed status line: $statusLine")
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLineFromStream(ins) ?: throw java.io.EOFException("Unexpected EOF reading headers")
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon != -1) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                headers[key] = value
            }
        }

        val isNoBody = isHead || statusCode == 204 || statusCode == 205 || statusCode == 304 || statusCode in 100..199
        val body = if (isNoBody) {
            ByteArray(0)
        } else if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            val out = ByteArrayOutputStream()
            while (true) {
                val chunkSizeLine = readLineFromStream(ins) ?: throw java.io.EOFException("EOF reading chunk size")
                val size = chunkSizeLine.trim().split(";")[0].toInt(16)
                if (size == 0) {
                    while (true) {
                        val tr = readLineFromStream(ins) ?: break
                        if (tr.isEmpty()) break
                    }
                    break
                }
                val buf = ByteArray(size)
                readFully(ins, buf)
                out.write(buf)
                readLineFromStream(ins) ?: throw java.io.EOFException("EOF reading chunk crlf")
            }
            out.toByteArray()
        } else if (headers.containsKey("content-length")) {
            val len = headers["content-length"]!!.toInt()
            val buf = ByteArray(len)
            readFully(ins, buf)
            buf
        } else {
            ins.readBytes()
        }

        return ParsedResponse(statusLine, statusCode, headers, body)
    }

    private fun runRealTls205PersistentTest(
        intercepted: Boolean,
        staleHeaderLine: String
    ) {
        interceptManager.setEnabled(intercepted)
        val (serverCtx, clientCtx) = createTestSslContexts()

        // 1. Upstream TLS Server
        val upstreamListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamListener.localPort
        val upstreamServerSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val upstreamServerThread = Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamServerSockFuture.complete(s)
            } catch (e: Exception) {
                upstreamServerSockFuture.completeExceptionally(e)
            }
        }
        upstreamServerThread.start()

        // 2. Proxy Browser Listener
        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort
        val proxyBrowserSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val proxyBrowserThread = Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                proxyBrowserSockFuture.complete(s)
            } catch (e: Exception) {
                proxyBrowserSockFuture.completeExceptionally(e)
            }
        }
        proxyBrowserThread.start()

        // 3. Connect Browser to Proxy
        val browserClientSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserClientSocket.startHandshake()
        val proxyBrowserSocket = proxyBrowserSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        proxyBrowserListener.close()

        // 4. Connect Proxy to Upstream
        val proxyUpstreamSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        proxyUpstreamSocket.startHandshake()
        val upstreamServerSocket = upstreamServerSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        upstreamListener.close()

        // 5. Start relayLoop in Proxy
        val relayThread = Thread {
            try {
                TlsInterceptor.relayLoop(
                    browserSocket = proxyBrowserSocket,
                    upstreamSocket = proxyUpstreamSocket,
                    browserIn = BufferedInputStream(proxyBrowserSocket.getInputStream()),
                    browserOut = proxyBrowserSocket.getOutputStream(),
                    upstreamIn = BufferedInputStream(proxyUpstreamSocket.getInputStream()),
                    upstreamOut = proxyUpstreamSocket.getOutputStream(),
                    hostname = "127.0.0.1"
                )
            } catch (_: Exception) {
            } finally {
                try {
                    try { proxyBrowserSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyBrowserSocket.close()
                } catch (_: Exception) {}
                try {
                    try { proxyUpstreamSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyUpstreamSocket.close()
                } catch (_: Exception) {}
            }
        }
        relayThread.start()

        // 6. If intercepted, start interceptor thread to forward 2 requests and 2 responses
        val interceptWorker = if (intercepted) {
            Thread {
                for (step in 1..2) {
                    var req: com.example.basicbrowser.proxy.intercept.InterceptedRequest? = null
                    for (i in 0 until 50) {
                        req = interceptManager.pausedRequests.value.firstOrNull()
                        if (req != null) break
                        Thread.sleep(50)
                    }
                    if (req != null) {
                        interceptManager.forward(req.id, req.originalRequest, interceptResponse = true)
                    }
                    var res: com.example.basicbrowser.proxy.intercept.InterceptedResponse? = null
                    for (i in 0 until 50) {
                        res = interceptManager.pausedResponses.value.firstOrNull()
                        if (res != null) break
                        Thread.sleep(50)
                    }
                    if (res != null) {
                        interceptManager.forwardResponse(res.id, res.originalResponse)
                    }
                }
            }.also { it.start() }
        } else null

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        // --- REQUEST 1 & 205 RESPONSE ---
        bOut.write("GET /reset HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val req1Line = readLineFromStream(uIn)
        assertEquals("GET /reset HTTP/1.1", req1Line)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        uOut.write("HTTP/1.1 205 Reset Content\r\n$staleHeaderLine\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        val resp1 = parseHttpResponse(bIn)
        assertEquals(205, resp1.statusCode)
        assertEquals("0", resp1.headers["content-length"])
        assertFalse("Must not contain Transfer-Encoding header", resp1.headers.containsKey("transfer-encoding"))
        assertEquals(0, resp1.body.size)

        // --- REQUEST 2 & 200 RESPONSE ON THE SAME PERSISTENT TLS CONNECTION ---
        val expectedBody = "Hello Real TLS Persistent Connection Body!".toByteArray(StandardCharsets.UTF_8)
        bOut.write("GET /next HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val req2Line = readLineFromStream(uIn)
        assertEquals("GET /next HTTP/1.1", req2Line)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        uOut.write("HTTP/1.1 200 OK\r\nContent-Length: ${expectedBody.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.write(expectedBody)
        uOut.flush()

        val resp2 = parseHttpResponse(bIn)
        assertEquals(200, resp2.statusCode)
        assertEquals("${expectedBody.size}", resp2.headers["content-length"])
        assertTrue("Response 2 body must match expected", resp2.body.contentEquals(expectedBody))

        interceptWorker?.join(3000)
        browserClientSocket.close()
        upstreamServerSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
        relayThread.join(3000)
        interceptManager.setEnabled(false)
    }

    @Test
    fun headAnd304_preservesContentLengthSemantics() {
        interceptManager.setEnabled(false)

        val headers304 = listOf("HTTP/1.1 304 Not Modified", "Content-Length: 1024", "ETag: \"abc\"")
        val normalized304 = TlsInterceptor.normalizeResponseHeadersForUnmodifiedForward(
            headers = headers304,
            declaredContentLength = 1024,
            isChunked = false,
            actualTotalBytes = 0,
            isNoBody = true,
            statusCode = 304
        )
        assertTrue("Content-Length: 1024 must be preserved for 304", normalized304.contains("Content-Length: 1024"))

        val headersHead = listOf("HTTP/1.1 200 OK", "Content-Length: 2048", "Content-Type: text/html")
        val normalizedHead = TlsInterceptor.normalizeResponseHeadersForUnmodifiedForward(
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
        val normalized = TlsInterceptor.normalizeResponseHeadersForUnmodifiedForward(
            headers = headers204,
            declaredContentLength = 100,
            isChunked = true,
            actualTotalBytes = 0,
            isNoBody = true,
            statusCode = 204
        )
        assertFalse("Must strip Content-Length for 204", normalized.any { it.startsWith("Content-Length:", ignoreCase = true) })
        assertFalse("Must strip Transfer-Encoding for 204", normalized.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertTrue("Must preserve Date header", normalized.contains("Date: Wed, 25 Nov 2026"))
    }

    @Test
    fun persistentConnection_realSslSocket_204NoContent_withStaleHeaders_followedByValid200() {
        interceptManager.setEnabled(false)
        val (serverCtx, clientCtx) = createTestSslContexts()

        val upstreamListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamListener.localPort
        val upstreamServerSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val upstreamServerThread = Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamServerSockFuture.complete(s)
            } catch (e: Exception) {
                upstreamServerSockFuture.completeExceptionally(e)
            }
        }
        upstreamServerThread.start()

        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort
        val proxyBrowserSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val proxyBrowserThread = Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                proxyBrowserSockFuture.complete(s)
            } catch (e: Exception) {
                proxyBrowserSockFuture.completeExceptionally(e)
            }
        }
        proxyBrowserThread.start()

        val browserClientSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserClientSocket.startHandshake()
        val proxyBrowserSocket = proxyBrowserSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        proxyBrowserListener.close()

        val proxyUpstreamSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        proxyUpstreamSocket.startHandshake()
        val upstreamServerSocket = upstreamServerSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        upstreamListener.close()

        val relayThread = Thread {
            try {
                TlsInterceptor.relayLoop(
                    browserSocket = proxyBrowserSocket,
                    upstreamSocket = proxyUpstreamSocket,
                    browserIn = BufferedInputStream(proxyBrowserSocket.getInputStream()),
                    browserOut = proxyBrowserSocket.getOutputStream(),
                    upstreamIn = BufferedInputStream(proxyUpstreamSocket.getInputStream()),
                    upstreamOut = proxyUpstreamSocket.getOutputStream(),
                    hostname = "127.0.0.1"
                )
            } catch (_: Exception) {
            } finally {
                try {
                    try { proxyBrowserSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyBrowserSocket.close()
                } catch (_: Exception) {}
                try {
                    try { proxyUpstreamSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyUpstreamSocket.close()
                } catch (_: Exception) {}
            }
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        // 1. Request 1 -> 204 with misleading Content-Length & Transfer-Encoding
        bOut.write("GET /empty HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val req1Line = readLineFromStream(uIn)
        assertEquals("GET /empty HTTP/1.1", req1Line)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        uOut.write("HTTP/1.1 204 No Content\r\nContent-Length: 100\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        val resp1 = parseHttpResponse(bIn)
        assertEquals(204, resp1.statusCode)
        assertFalse("Must not contain Content-Length on 204", resp1.headers.containsKey("content-length"))
        assertFalse("Must not contain Transfer-Encoding on 204", resp1.headers.containsKey("transfer-encoding"))
        assertEquals(0, resp1.body.size)

        // 2. Request 2 on same persistent TLS connection -> 200 OK
        val expectedBody = "Valid Body 2 After 204".toByteArray(StandardCharsets.UTF_8)
        bOut.write("GET /next HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val req2Line = readLineFromStream(uIn)
        assertEquals("GET /next HTTP/1.1", req2Line)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        uOut.write("HTTP/1.1 200 OK\r\nContent-Length: ${expectedBody.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.write(expectedBody)
        uOut.flush()

        val resp2 = parseHttpResponse(bIn)
        assertEquals(200, resp2.statusCode)
        assertEquals("${expectedBody.size}", resp2.headers["content-length"])
        assertTrue("Body 2 must match expected", resp2.body.contentEquals(expectedBody))

        browserClientSocket.close()
        upstreamServerSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
        relayThread.join(3000)
    }

    @Test
    fun persistentConnection_realSslSocket_headRequest_withMisleadingChunkedHeader_stripsChunkedAndPreservesContentLength() {
        interceptManager.setEnabled(false)
        val (serverCtx, clientCtx) = createTestSslContexts()

        val upstreamListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamListener.localPort
        val upstreamServerSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val upstreamServerThread = Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamServerSockFuture.complete(s)
            } catch (e: Exception) {
                upstreamServerSockFuture.completeExceptionally(e)
            }
        }
        upstreamServerThread.start()

        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort
        val proxyBrowserSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val proxyBrowserThread = Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                proxyBrowserSockFuture.complete(s)
            } catch (e: Exception) {
                proxyBrowserSockFuture.completeExceptionally(e)
            }
        }
        proxyBrowserThread.start()

        val browserClientSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserClientSocket.startHandshake()
        val proxyBrowserSocket = proxyBrowserSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        proxyBrowserListener.close()

        val proxyUpstreamSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        proxyUpstreamSocket.startHandshake()
        val upstreamServerSocket = upstreamServerSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        upstreamListener.close()

        val relayThread = Thread {
            try {
                TlsInterceptor.relayLoop(
                    browserSocket = proxyBrowserSocket,
                    upstreamSocket = proxyUpstreamSocket,
                    browserIn = BufferedInputStream(proxyBrowserSocket.getInputStream()),
                    browserOut = proxyBrowserSocket.getOutputStream(),
                    upstreamIn = BufferedInputStream(proxyUpstreamSocket.getInputStream()),
                    upstreamOut = proxyUpstreamSocket.getOutputStream(),
                    hostname = "127.0.0.1"
                )
            } catch (_: Exception) {
            } finally {
                try {
                    try { proxyBrowserSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyBrowserSocket.close()
                } catch (_: Exception) {}
                try {
                    try { proxyUpstreamSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyUpstreamSocket.close()
                } catch (_: Exception) {}
            }
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        // 1. HEAD request
        bOut.write("HEAD /resource HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val req1Line = readLineFromStream(uIn)
        assertEquals("HEAD /resource HTTP/1.1", req1Line)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        // Server returns 200 with Content-Length: 1024 and misleading Transfer-Encoding: chunked, but no body
        uOut.write("HTTP/1.1 200 OK\r\nContent-Length: 1024\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        // Browser independently parses HEAD response
        val resp1 = parseHttpResponse(bIn, isHead = true)
        assertEquals(200, resp1.statusCode)
        assertEquals("1024", resp1.headers["content-length"])
        assertFalse("Must strip Transfer-Encoding for HEAD", resp1.headers.containsKey("transfer-encoding"))
        assertEquals(0, resp1.body.size)

        // 2. Request 2 on same persistent TLS connection -> GET /next
        val expectedBody = "Valid Body After HEAD".toByteArray(StandardCharsets.UTF_8)
        bOut.write("GET /next HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val req2Line = readLineFromStream(uIn)
        assertEquals("GET /next HTTP/1.1", req2Line)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        uOut.write("HTTP/1.1 200 OK\r\nContent-Length: ${expectedBody.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.write(expectedBody)
        uOut.flush()

        val resp2 = parseHttpResponse(bIn)
        assertEquals(200, resp2.statusCode)
        assertEquals("${expectedBody.size}", resp2.headers["content-length"])
        assertTrue("Body must match expected", resp2.body.contentEquals(expectedBody))

        browserClientSocket.close()
        upstreamServerSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
        relayThread.join(3000)
    }

    @Test
    fun persistentConnection_realSslSocket_closeDelimitedResponse_forwardsBodyAndCloses() {
        interceptManager.setEnabled(false)
        val (serverCtx, clientCtx) = createTestSslContexts()

        val upstreamListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamListener.localPort
        val upstreamServerSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val upstreamServerThread = Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamServerSockFuture.complete(s)
            } catch (e: Exception) {
                upstreamServerSockFuture.completeExceptionally(e)
            }
        }
        upstreamServerThread.start()

        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort
        val proxyBrowserSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val proxyBrowserThread = Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                proxyBrowserSockFuture.complete(s)
            } catch (e: Exception) {
                proxyBrowserSockFuture.completeExceptionally(e)
            }
        }
        proxyBrowserThread.start()

        val browserClientSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserClientSocket.startHandshake()
        val proxyBrowserSocket = proxyBrowserSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        proxyBrowserListener.close()

        val proxyUpstreamSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        proxyUpstreamSocket.startHandshake()
        val upstreamServerSocket = upstreamServerSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        upstreamListener.close()

        val relayThread = Thread {
            try {
                TlsInterceptor.relayLoop(
                    browserSocket = proxyBrowserSocket,
                    upstreamSocket = proxyUpstreamSocket,
                    browserIn = BufferedInputStream(proxyBrowserSocket.getInputStream()),
                    browserOut = proxyBrowserSocket.getOutputStream(),
                    upstreamIn = BufferedInputStream(proxyUpstreamSocket.getInputStream()),
                    upstreamOut = proxyUpstreamSocket.getOutputStream(),
                    hostname = "127.0.0.1"
                )
            } catch (_: Exception) {
            } finally {
                try {
                    try { proxyBrowserSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyBrowserSocket.close()
                } catch (_: Exception) {}
                try {
                    try { proxyUpstreamSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyUpstreamSocket.close()
                } catch (_: Exception) {}
            }
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        bOut.write("GET /close-delimited HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val reqLine = readLineFromStream(uIn)
        assertEquals("GET /close-delimited HTTP/1.1", reqLine)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        val closeBody = "TLS Close Delimited Payload Content".toByteArray(StandardCharsets.UTF_8)
        uOut.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.write(closeBody)
        uOut.flush()
        // Close upstream to signal EOF
        upstreamServerSocket.close()

        val resp = parseHttpResponse(bIn)
        assertEquals(200, resp.statusCode)
        assertTrue("Body must match close-delimited content", resp.body.contentEquals(closeBody))

        relayThread.join(3000)
        assertFalse("Relay thread must terminate after close-delimited response", relayThread.isAlive)
        browserClientSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
    }

    @Test
    fun tunnelBidirectional_realSslSocketPair_bidirectionalAndOrderlyShutdown() {
        val (serverCtx, clientCtx) = createTestSslContexts()

        // 1. Setup Upstream TLS Server
        val upstreamServerListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamServerListener.localPort

        val upstreamSocketFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val upstreamServerThread = Thread {
            try {
                val s = upstreamServerListener.accept() as SSLSocket
                s.startHandshake()
                upstreamSocketFuture.complete(s)
            } catch (e: Exception) {
                upstreamSocketFuture.completeExceptionally(e)
            }
        }
        upstreamServerThread.start()

        val upstreamSslSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        upstreamSslSocket.startHandshake()
        val upstreamPeerSslSocket = upstreamSocketFuture.get()
        upstreamServerListener.close()

        // 2. Setup Proxy Browser TLS Server
        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort

        val browserSocketFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val proxyBrowserThread = Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                browserSocketFuture.complete(s)
            } catch (e: Exception) {
                browserSocketFuture.completeExceptionally(e)
            }
        }
        proxyBrowserThread.start()

        val browserPeerSslSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserPeerSslSocket.startHandshake()
        val browserSslSocket = browserSocketFuture.get()
        proxyBrowserListener.close()

        // 3. Start tunnelBidirectional with real SSLSocket instances
        val tunnelThread = Thread {
            try {
                TlsInterceptor.tunnelBidirectional(
                    in1 = BufferedInputStream(browserSslSocket.getInputStream()),
                    out1 = browserSslSocket.getOutputStream(),
                    in2 = BufferedInputStream(upstreamSslSocket.getInputStream()),
                    out2 = upstreamSslSocket.getOutputStream(),
                    sock1 = browserSslSocket,
                    sock2 = upstreamSslSocket
                )
            } catch (_: Exception) {}
        }
        tunnelThread.start()

        val bOut = browserPeerSslSocket.getOutputStream()
        val bIn = browserPeerSslSocket.getInputStream()
        val uOut = upstreamPeerSslSocket.getOutputStream()
        val uIn = upstreamPeerSslSocket.getInputStream()

        // A. Verify bidirectional frame forwarding
        val msg1 = "TLS_CLIENT_TO_SERVER_FRAME_1"
        bOut.write(msg1.toByteArray(StandardCharsets.UTF_8))
        bOut.flush()
        val rcv1 = ByteArray(msg1.length)
        readFully(uIn, rcv1)
        assertEquals(msg1, String(rcv1, StandardCharsets.UTF_8))

        val msg2 = "TLS_SERVER_TO_CLIENT_FRAME_2"
        uOut.write(msg2.toByteArray(StandardCharsets.UTF_8))
        uOut.flush()
        val rcv2 = ByteArray(msg2.length)
        readFully(bIn, rcv2)
        assertEquals(msg2, String(rcv2, StandardCharsets.UTF_8))

        // B. One-direction shutdown & reverse-direction delivery:
        // Client initiates shutdownOutput() sending TLS close_notify
        browserPeerSslSocket.shutdownOutput()

        // Upstream receives clean EOF (-1)
        val eofAtUpstream = uIn.read()
        assertEquals(-1, eofAtUpstream)

        // Reverse direction survives and transmits frames: Upstream sends to Browser
        val msgReverse = "TLS_REVERSE_FRAME_AFTER_CLIENT_SHUTDOWN"
        uOut.write(msgReverse.toByteArray(StandardCharsets.UTF_8))
        uOut.flush()

        val rcvReverse = ByteArray(msgReverse.length)
        readFully(bIn, rcvReverse)
        assertEquals(msgReverse, String(rcvReverse, StandardCharsets.UTF_8))

        // Upstream completes its direction
        upstreamPeerSslSocket.shutdownOutput()

        // C. Orderly completion and no leaked tunnel threads
        tunnelThread.join(3000)
        assertFalse("Tunnel thread must terminate cleanly", tunnelThread.isAlive)
        assertTrue("Browser socket should be closed by closeAll", browserSslSocket.isClosed)
        assertTrue("Upstream socket should be closed by closeAll", upstreamSslSocket.isClosed)
    }

    private data class RealTlsSetup(
        val browserClientSocket: SSLSocket,
        val upstreamServerSocket: SSLSocket,
        val proxyBrowserSocket: SSLSocket,
        val proxyUpstreamSocket: SSLSocket,
        val relayThread: Thread,
        val bIn: BufferedInputStream,
        val bOut: OutputStream,
        val uIn: BufferedInputStream,
        val uOut: OutputStream
    ) : AutoCloseable {
        override fun close() {
            try { browserClientSocket.close() } catch (_: Exception) {}
            try { upstreamServerSocket.close() } catch (_: Exception) {}
            try { proxyBrowserSocket.close() } catch (_: Exception) {}
            try { proxyUpstreamSocket.close() } catch (_: Exception) {}
            relayThread.join(1000)
        }
    }

    private fun setupRealTlsProxyEnvironment(): RealTlsSetup {
        val (serverCtx, clientCtx) = createTestSslContexts()

        val upstreamListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamListener.localPort
        val upstreamServerSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val upstreamServerThread = Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamServerSockFuture.complete(s)
            } catch (e: Exception) {
                upstreamServerSockFuture.completeExceptionally(e)
            }
        }
        upstreamServerThread.start()

        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort
        val proxyBrowserSockFuture = java.util.concurrent.CompletableFuture<SSLSocket>()
        val proxyBrowserThread = Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                proxyBrowserSockFuture.complete(s)
            } catch (e: Exception) {
                proxyBrowserSockFuture.completeExceptionally(e)
            }
        }
        proxyBrowserThread.start()

        val browserClientSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserClientSocket.startHandshake()
        val proxyBrowserSocket = proxyBrowserSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        proxyBrowserListener.close()

        val proxyUpstreamSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        proxyUpstreamSocket.startHandshake()
        val upstreamServerSocket = upstreamServerSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        upstreamListener.close()

        val relayThread = Thread {
            try {
                TlsInterceptor.relayLoop(
                    browserSocket = proxyBrowserSocket,
                    upstreamSocket = proxyUpstreamSocket,
                    browserIn = BufferedInputStream(proxyBrowserSocket.getInputStream()),
                    browserOut = proxyBrowserSocket.getOutputStream(),
                    upstreamIn = BufferedInputStream(proxyUpstreamSocket.getInputStream()),
                    upstreamOut = proxyUpstreamSocket.getOutputStream(),
                    hostname = "127.0.0.1"
                )
            } catch (_: Exception) {
            } finally {
                try {
                    try { proxyBrowserSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyBrowserSocket.close()
                } catch (_: Exception) {}
                try {
                    try { proxyUpstreamSocket.soTimeout = 50 } catch (_: Exception) {}
                    proxyUpstreamSocket.close()
                } catch (_: Exception) {}
            }
        }
        relayThread.start()

        return RealTlsSetup(
            browserClientSocket = browserClientSocket,
            upstreamServerSocket = upstreamServerSocket,
            proxyBrowserSocket = proxyBrowserSocket,
            proxyUpstreamSocket = proxyUpstreamSocket,
            relayThread = relayThread,
            bIn = BufferedInputStream(browserClientSocket.getInputStream()),
            bOut = browserClientSocket.getOutputStream(),
            uIn = BufferedInputStream(upstreamServerSocket.getInputStream()),
            uOut = upstreamServerSocket.getOutputStream()
        )
    }

    @Test
    fun persistentConnection_realSslSocket_100Continue_withInvalidFramingHeaders_stripsFramingAndFollowedBy200() {
        interceptManager.setEnabled(false)
        val setup = setupRealTlsProxyEnvironment()
        setup.use { s ->
            s.bOut.write("GET /interim-100 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.bOut.flush()

            val reqLine = readLineFromStream(s.uIn)
            assertEquals("GET /interim-100 HTTP/1.1", reqLine)
            while (true) {
                val h = readLineFromStream(s.uIn) ?: break
                if (h.isEmpty()) break
            }

            // Upstream sends 100 Continue with invalid Content-Length and Transfer-Encoding
            s.uOut.write("HTTP/1.1 100 Continue\r\nContent-Length: 15\r\nTransfer-Encoding: chunked\r\nX-Interim: TLS-100\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.flush()

            // Upstream immediately sends valid 200 OK
            val body200 = "TLS Final Body 100".toByteArray(StandardCharsets.UTF_8)
            s.uOut.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body200.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.write(body200)
            s.uOut.flush()

            // Client parses 100 Continue
            val resp100 = parseHttpResponse(s.bIn)
            assertEquals(100, resp100.statusCode)
            assertFalse("100 Continue must strip Content-Length", resp100.headers.containsKey("content-length"))
            assertFalse("100 Continue must strip Transfer-Encoding", resp100.headers.containsKey("transfer-encoding"))
            assertEquals("TLS-100", resp100.headers["x-interim"])
            assertEquals(0, resp100.body.size)

            // Client parses 200 OK
            val resp200 = parseHttpResponse(s.bIn)
            assertEquals(200, resp200.statusCode)
            assertEquals("${body200.size}", resp200.headers["content-length"])
            assertTrue("Body must match", resp200.body.contentEquals(body200))
        }
    }

    @Test
    fun persistentConnection_realSslSocket_103EarlyHints_withInvalidFramingHeaders_stripsFramingAndFollowedBy200() {
        interceptManager.setEnabled(false)
        val setup = setupRealTlsProxyEnvironment()
        setup.use { s ->
            s.bOut.write("GET /interim-103 HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.bOut.flush()

            val reqLine = readLineFromStream(s.uIn)
            assertEquals("GET /interim-103 HTTP/1.1", reqLine)
            while (true) {
                val h = readLineFromStream(s.uIn) ?: break
                if (h.isEmpty()) break
            }

            // Upstream sends 103 Early Hints with invalid Content-Length and Transfer-Encoding
            s.uOut.write("HTTP/1.1 103 Early Hints\r\nLink: </style.css>; rel=preload\r\nContent-Length: 30\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.flush()

            // Upstream immediately sends valid 200 OK
            val body200 = "TLS Final Body 103".toByteArray(StandardCharsets.UTF_8)
            s.uOut.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: ${body200.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.write(body200)
            s.uOut.flush()

            // Client parses 103 Early Hints
            val resp103 = parseHttpResponse(s.bIn)
            assertEquals(103, resp103.statusCode)
            assertFalse("103 Early Hints must strip Content-Length", resp103.headers.containsKey("content-length"))
            assertFalse("103 Early Hints must strip Transfer-Encoding", resp103.headers.containsKey("transfer-encoding"))
            assertEquals("</style.css>; rel=preload", resp103.headers["link"])
            assertEquals(0, resp103.body.size)

            // Client parses 200 OK
            val resp200 = parseHttpResponse(s.bIn)
            assertEquals(200, resp200.statusCode)
            assertEquals("${body200.size}", resp200.headers["content-length"])
            assertTrue("Body must match", resp200.body.contentEquals(body200))
        }
    }

    @Test
    fun persistentConnection_realSslSocket_head_withTransferEncodingOnly_preservesHeaderAndNoBody() {
        interceptManager.setEnabled(false)
        val setup = setupRealTlsProxyEnvironment()
        setup.use { s ->
            // 1. HEAD request
            s.bOut.write("HEAD /head-chunked HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.bOut.flush()

            val reqLine = readLineFromStream(s.uIn)
            assertEquals("HEAD /head-chunked HTTP/1.1", reqLine)
            while (true) {
                val h = readLineFromStream(s.uIn) ?: break
                if (h.isEmpty()) break
            }

            // Upstream sends 200 OK with Transfer-Encoding: chunked only (no Content-Length) and no body
            s.uOut.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nDate: Wed, 25 Nov 2026\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.flush()

            val respHead = parseHttpResponse(s.bIn, isHead = true)
            assertEquals(200, respHead.statusCode)
            assertTrue("Must preserve Transfer-Encoding: chunked for HEAD when no Content-Length", respHead.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true)
            assertFalse("Must not have Content-Length", respHead.headers.containsKey("content-length"))
            assertEquals(0, respHead.body.size)

            // 2. Next request on persistent connection
            val body2 = "Payload After HEAD TE".toByteArray(StandardCharsets.UTF_8)
            s.bOut.write("GET /after-head HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.bOut.flush()

            val req2Line = readLineFromStream(s.uIn)
            assertEquals("GET /after-head HTTP/1.1", req2Line)
            while (true) {
                val h = readLineFromStream(s.uIn) ?: break
                if (h.isEmpty()) break
            }

            s.uOut.write("HTTP/1.1 200 OK\r\nContent-Length: ${body2.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.write(body2)
            s.uOut.flush()

            val resp2 = parseHttpResponse(s.bIn)
            assertEquals(200, resp2.statusCode)
            assertTrue("Body must match", resp2.body.contentEquals(body2))
        }
    }

    @Test
    fun persistentConnection_realSslSocket_304_withTransferEncodingOnly_preservesHeaderAndNoBody() {
        interceptManager.setEnabled(false)
        val setup = setupRealTlsProxyEnvironment()
        setup.use { s ->
            // 1. GET request resulting in 304
            s.bOut.write("GET /cached-resource HTTP/1.1\r\nHost: 127.0.0.1\r\nIf-None-Match: \"v304\"\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.bOut.flush()

            val reqLine = readLineFromStream(s.uIn)
            assertEquals("GET /cached-resource HTTP/1.1", reqLine)
            while (true) {
                val h = readLineFromStream(s.uIn) ?: break
                if (h.isEmpty()) break
            }

            // Upstream sends 304 with Transfer-Encoding: chunked only and no body
            s.uOut.write("HTTP/1.1 304 Not Modified\r\nTransfer-Encoding: chunked\r\nETag: \"v304\"\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.flush()

            val resp304 = parseHttpResponse(s.bIn)
            assertEquals(304, resp304.statusCode)
            assertTrue("Must preserve Transfer-Encoding for 304 when no Content-Length", resp304.headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true)
            assertFalse("Must not have Content-Length", resp304.headers.containsKey("content-length"))
            assertEquals(0, resp304.body.size)

            // 2. Next request on persistent connection
            val body2 = "Payload After 304 TE".toByteArray(StandardCharsets.UTF_8)
            s.bOut.write("GET /after-304 HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.bOut.flush()

            val req2Line = readLineFromStream(s.uIn)
            assertEquals("GET /after-304 HTTP/1.1", req2Line)
            while (true) {
                val h = readLineFromStream(s.uIn) ?: break
                if (h.isEmpty()) break
            }

            s.uOut.write("HTTP/1.1 200 OK\r\nContent-Length: ${body2.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.write(body2)
            s.uOut.flush()

            val resp2 = parseHttpResponse(s.bIn)
            assertEquals(200, resp2.statusCode)
            assertTrue("Body must match", resp2.body.contentEquals(body2))
        }
    }

    @Test
    fun persistentConnection_realSslSocket_intercepted_closeDelimitedResponse_capturesAndForwardsBodyAndCloses() {
        interceptManager.setEnabled(true)
        val setup = setupRealTlsProxyEnvironment()
        val closeBody = "TLS Intercepted Close Delimited Payload Content".toByteArray(StandardCharsets.UTF_8)

        val interceptWorker = Thread {
            // Forward request with interceptResponse = true
            for (i in 0 until 50) {
                val req = interceptManager.pausedRequests.value.firstOrNull()
                if (req != null) {
                    interceptManager.forward(req.id, req.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }

            // Wait for response to be intercepted, verify captured body, forward unmodified
            for (i in 0 until 50) {
                val res = interceptManager.pausedResponses.value.firstOrNull()
                if (res != null) {
                    assertNotNull("Paused response must capture body", res.originalResponse.body)
                    assertEquals("Captured body must match original content", String(closeBody, StandardCharsets.UTF_8), String(res.originalResponse.body!!, StandardCharsets.UTF_8))
                    interceptManager.forwardResponse(res.id, res.originalResponse)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptWorker.start()

        setup.use { s ->
            s.bOut.write("GET /intercepted-close-tls HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.bOut.flush()

            val reqLine = readLineFromStream(s.uIn)
            assertEquals("GET /intercepted-close-tls HTTP/1.1", reqLine)
            while (true) {
                val h = readLineFromStream(s.uIn) ?: break
                if (h.isEmpty()) break
            }

            s.uOut.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            s.uOut.write(closeBody)
            s.uOut.flush()
            // Close upstream to signal EOF
            s.upstreamServerSocket.close()

            val resp = parseHttpResponse(s.bIn)
            assertEquals(200, resp.statusCode)
            assertTrue("Body must match close-delimited content", resp.body.contentEquals(closeBody))

            interceptWorker.join(3000)
            s.relayThread.join(3000)
            assertFalse("Relay thread must terminate after close-delimited response", s.relayThread.isAlive)
        }
    }

    private fun createTestSslContexts(): Pair<SSLContext, SSLContext> {
        val keyGen = KeyPairGenerator.getInstance("RSA")
        keyGen.initialize(2048, SecureRandom())
        val keyPair = keyGen.generateKeyPair()

        val now = Date(System.currentTimeMillis() - 60_000)
        val notAfter = Date(System.currentTimeMillis() + 3600_000)
        val subject = X500Name("CN=127.0.0.1")
        val certBuilder = JcaX509v3CertificateBuilder(
            subject,
            BigInteger.valueOf(1),
            now,
            notAfter,
            subject,
            keyPair.public
        )
        val sans = GeneralNames(arrayOf(GeneralName(GeneralName.iPAddress, "127.0.0.1")))
        certBuilder.addExtension(Extension.subjectAlternativeName, false, sans)
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val cert = JcaX509CertificateConverter().getCertificate(certBuilder.build(signer))

        val serverKs = KeyStore.getInstance("PKCS12")
        serverKs.load(null, null)
        serverKs.setKeyEntry("key", keyPair.private, "pass".toCharArray(), arrayOf<Certificate>(cert))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(serverKs, "pass".toCharArray())
        val serverCtx = SSLContext.getInstance("TLS")
        serverCtx.init(kmf.keyManagers, null, SecureRandom())

        val clientKs = KeyStore.getInstance("PKCS12")
        clientKs.load(null, null)
        clientKs.setCertificateEntry("cert", cert)
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(clientKs)
        val clientCtx = SSLContext.getInstance("TLS")
        clientCtx.init(null, tmf.trustManagers, SecureRandom())

        return Pair(serverCtx, clientCtx)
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

    private fun readFully(ins: java.io.InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val r = ins.read(buf, offset, buf.size - offset)
            if (r == -1) throw java.io.EOFException("Unexpected EOF after $offset bytes, expected ${buf.size}")
            offset += r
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
