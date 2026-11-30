package com.example.basicbrowser.proxy.encoding

import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.filter.data.TrafficFilterRepository
import com.example.basicbrowser.proxy.HttpProxyHandler
import com.example.basicbrowser.proxy.intercept.InterceptManager
import com.example.basicbrowser.scope.data.ScopeRepository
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
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream

class HttpContentEncodingTest {

    private lateinit var interceptManager: InterceptManager
    private lateinit var historyRepo: HttpHistoryRepository

    @Before
    fun setUp() {
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
        TrafficFilterRepository.resetInstanceForTesting()
        ScopeRepository.resetInstanceForTesting()
        interceptManager = InterceptManager.getInstance()
        historyRepo = HttpHistoryRepository.getInstance()
    }

    @After
    fun tearDown() {
        interceptManager.releaseAll("test_teardown")
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
        TrafficFilterRepository.resetInstanceForTesting()
        ScopeRepository.resetInstanceForTesting()
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun brotliUncompressed(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val mlenMinus1 = bytes.size - 1
        out.write((mlenMinus1 and 0x0F) shl 4)
        out.write((mlenMinus1 ushr 4) and 0xFF)
        out.write(((mlenMinus1 ushr 12) and 0x0F) or 0x10)
        out.write(bytes)
        out.write(0x03)
        return out.toByteArray()
    }

    private fun deflateZlib(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun deflateRaw(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        DeflaterOutputStream(out, deflater).use { it.write(bytes) }
        deflater.end()
        return out.toByteArray()
    }

    private fun createMockClient(requestBytes: ByteArray, clientOut: ByteArrayOutputStream): Socket {
        val clientIn = ByteArrayInputStream(requestBytes)
        return object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }
    }

    /**
     * Reads all HTTP request headers until the terminating blank line so the mock
     * server never closes the socket with unread request bytes in the receive buffer
     * (which causes Windows loopback TCP RSTs and flaky Connection reset errors).
     */
    private fun consumeRequestHeaders(sock: Socket) {
        val input = sock.getInputStream()
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) {
                val line = sb.toString().trimEnd('\r')
                sb.setLength(0)
                if (line.isEmpty()) break
            } else {
                sb.append(b.toChar())
            }
        }
    }

    /**
     * Signals EOF on the server's write half and waits briefly for the proxy to
     * finish reading and close its side before tearing down the socket.
     */
    private fun finishServerResponse(sock: Socket) {
        try {
            sock.shutdownOutput()
        } catch (_: Exception) {}
        try {
            sock.soTimeout = 2000
            val input = sock.getInputStream()
            while (input.read() != -1) {
                // drain until client closes
            }
        } catch (_: Exception) {}
    }

    private fun parseRawHttpResponse(data: ByteArray): Pair<List<String>, ByteArray> {
        val input = ByteArrayInputStream(data)
        val lines = mutableListOf<String>()
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) break
            if (b == '\n'.code) {
                val line = sb.toString().trimEnd('\r')
                sb.setLength(0)
                if (line.isEmpty()) break
                lines.add(line)
            } else {
                sb.append(b.toChar())
            }
        }
        val body = input.readBytes()
        return Pair(lines, body)
    }

    @Test
    fun untouchedGzipChunkedResponse_forwardsExactWireBytesAndDecodesForHistory() {
        interceptManager.setEnabled(false)
        val plain = "Hello compressed chunked HTTP response!".toByteArray(StandardCharsets.UTF_8)
        val gz = gzip(plain)
        val split = gz.size / 2
        val chunk1 = gz.copyOfRange(0, split)
        val chunk2 = gz.copyOfRange(split, gz.size)

        val wireBodyOut = ByteArrayOutputStream()
        wireBodyOut.write("${Integer.toHexString(chunk1.size)}\r\n".toByteArray(StandardCharsets.US_ASCII))
        wireBodyOut.write(chunk1)
        wireBodyOut.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        wireBodyOut.write("${Integer.toHexString(chunk2.size)}\r\n".toByteArray(StandardCharsets.US_ASCII))
        wireBodyOut.write(chunk2)
        wireBodyOut.write("\r\n0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        val expectedWireBody = wireBodyOut.toByteArray()

        val upstreamServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = upstreamServer.localPort
        val serverThread = Thread {
            try {
                upstreamServer.accept().use { sock ->
                    consumeRequestHeaders(sock)
                    val out = sock.getOutputStream()
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/plain\r\n" +
                        "Content-Encoding: gzip\r\n" +
                        "Vary: Accept-Encoding\r\n" +
                        "Transfer-Encoding: chunked\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    out.write(expectedWireBody)
                    out.flush()
                    finishServerResponse(sock)
                }
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientOut = ByteArrayOutputStream()
        val req = "GET http://127.0.0.1:$port/gz-chunked HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
        HttpProxyHandler(createMockClient(req.toByteArray(StandardCharsets.US_ASCII), clientOut)).handle()
        serverThread.join(3000)
        upstreamServer.close()

        val (resLines, resBody) = parseRawHttpResponse(clientOut.toByteArray())
        assertTrue(resLines.first().startsWith("HTTP/1.1 200"))
        assertTrue(resLines.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
        assertTrue(resLines.any { it.equals("Transfer-Encoding: chunked", ignoreCase = true) })
        assertArrayEquals("Untouched chunked gzip wire bytes must be preserved exactly", expectedWireBody, resBody)

        val item = historyRepo.history.value.first()
        assertEquals("gzip", item.responseContentEncoding)
        assertTrue(item.responseBodyDecoded)
        assertNull(item.responseDecodingError)
        assertArrayEquals("History must hold decoded content", plain, item.responseBody)
    }

    @Test
    fun interceptedGzipResponse_userEditsDecodedBody_reencodesAndUpdatesContentLength() {
        interceptManager.setEnabled(true)
        val originalPlain = "{\"role\":\"user\"}".toByteArray(StandardCharsets.UTF_8)
        val editedPlain = "{\"role\":\"admin\",\"elevated\":true}".toByteArray(StandardCharsets.UTF_8)
        val gzOriginal = gzip(originalPlain)

        val upstreamServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = upstreamServer.localPort
        val serverThread = Thread {
            upstreamServer.accept().use { sock ->
                consumeRequestHeaders(sock)
                val out = sock.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Encoding: gzip\r\n" +
                    "Vary: Accept-Encoding\r\n" +
                    "Content-Length: ${gzOriginal.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                out.write(gzOriginal)
                out.flush()
                finishServerResponse(sock)
            }
        }
        serverThread.start()

        val observedDecodedInUi = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
        val interceptWorker = Thread {
            for (i in 0 until 60) {
                val req = interceptManager.pausedRequests.value.firstOrNull()
                if (req != null) {
                    interceptManager.forward(req.id, req.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(30)
            }
            for (i in 0 until 60) {
                val res = interceptManager.pausedResponses.value.firstOrNull()
                if (res != null) {
                    observedDecodedInUi.set(res.originalResponse.body)
                    assertTrue(res.originalResponse.isBodyDecoded)
                    assertEquals("gzip", res.originalResponse.contentEncoding)
                    val modified = res.originalResponse.copy(body = editedPlain)
                    interceptManager.forwardResponse(res.id, modified)
                    break
                }
                Thread.sleep(30)
            }
        }
        interceptWorker.start()

        val clientOut = ByteArrayOutputStream()
        val req = "GET http://127.0.0.1:$port/profile HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
        HttpProxyHandler(createMockClient(req.toByteArray(StandardCharsets.US_ASCII), clientOut)).handle()
        interceptWorker.join(4000)
        serverThread.join(3000)
        upstreamServer.close()

        assertArrayEquals("Intercept UI must receive decoded bytes", originalPlain, observedDecodedInUi.get())

        val (resLines, resWireBody) = parseRawHttpResponse(clientOut.toByteArray())
        assertTrue(resLines.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
        assertTrue(resLines.any { it.equals("Vary: Accept-Encoding", ignoreCase = true) })
        assertTrue(resLines.any { it.equals("Content-Type: application/json", ignoreCase = true) })
        assertTrue(resLines.any { it == "Content-Length: ${resWireBody.size}" })

        val decodedWire = ContentEncodingCodec.decodeForInspection(resWireBody, resLines)
        assertTrue(decodedWire.isDecoded)
        assertArrayEquals("Client must receive re-encoded edited body", editedPlain, decodedWire.decodedBytes)
    }

    @Test
    fun interceptedBrotliResponse_userEditsDecodedBody_forwardsUncompressedAndStripsContentEncoding() {
        interceptManager.setEnabled(true)
        val originalPlain = "Original Brotli Page".toByteArray(StandardCharsets.UTF_8)
        val editedPlain = "Edited Uncompressed Page".toByteArray(StandardCharsets.UTF_8)
        val brOriginal = brotliUncompressed(originalPlain)

        val upstreamServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = upstreamServer.localPort
        val serverThread = Thread {
            upstreamServer.accept().use { sock ->
                consumeRequestHeaders(sock)
                val out = sock.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/html\r\n" +
                    "Content-Encoding: br\r\n" +
                    "Vary: Accept-Encoding\r\n" +
                    "Content-Length: ${brOriginal.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                out.write(brOriginal)
                out.flush()
                finishServerResponse(sock)
            }
        }
        serverThread.start()

        val interceptWorker = Thread {
            for (i in 0 until 60) {
                val req = interceptManager.pausedRequests.value.firstOrNull()
                if (req != null) {
                    interceptManager.forward(req.id, req.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(30)
            }
            for (i in 0 until 60) {
                val res = interceptManager.pausedResponses.value.firstOrNull()
                if (res != null) {
                    assertArrayEquals(originalPlain, res.originalResponse.body)
                    assertEquals("br", res.originalResponse.contentEncoding)
                    assertTrue(res.originalResponse.isBodyDecoded)
                    interceptManager.forwardResponse(res.id, res.originalResponse.copy(body = editedPlain))
                    break
                }
                Thread.sleep(30)
            }
        }
        interceptWorker.start()

        val clientOut = ByteArrayOutputStream()
        val req = "GET http://127.0.0.1:$port/br-page HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
        HttpProxyHandler(createMockClient(req.toByteArray(StandardCharsets.US_ASCII), clientOut)).handle()
        interceptWorker.join(4000)
        serverThread.join(3000)
        upstreamServer.close()

        val (resLines, resWireBody) = parseRawHttpResponse(clientOut.toByteArray())
        assertFalse("Content-Encoding: br must be stripped when forwarding uncompressed", resLines.any { it.startsWith("Content-Encoding:", ignoreCase = true) })
        assertTrue(resLines.any { it == "Content-Length: ${editedPlain.size}" })
        assertTrue(resLines.any { it.equals("Vary: Accept-Encoding", ignoreCase = true) })
        assertArrayEquals(editedPlain, resWireBody)
    }

    @Test
    fun corruptGzipResponse_doesNotCrash_forwardsOriginalWireAndReportsError() {
        interceptManager.setEnabled(false)
        val corruptBytes = byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00, 0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())

        val upstreamServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = upstreamServer.localPort
        val serverThread = Thread {
            upstreamServer.accept().use { sock ->
                consumeRequestHeaders(sock)
                val out = sock.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Encoding: gzip\r\n" +
                    "Content-Length: ${corruptBytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                out.write(corruptBytes)
                out.flush()
                finishServerResponse(sock)
            }
        }
        serverThread.start()

        val clientOut = ByteArrayOutputStream()
        val req = "GET http://127.0.0.1:$port/corrupt-gz HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
        HttpProxyHandler(createMockClient(req.toByteArray(StandardCharsets.US_ASCII), clientOut)).handle()
        serverThread.join(3000)
        upstreamServer.close()

        val (_, resWireBody) = parseRawHttpResponse(clientOut.toByteArray())
        assertArrayEquals("Original wire bytes must still be relayed cleanly", corruptBytes, resWireBody)

        val item = historyRepo.history.value.first()
        assertEquals("gzip", item.responseContentEncoding)
        assertFalse(item.responseBodyDecoded)
        assertNotNull("Decoding error must be recorded safely", item.responseDecodingError)
    }

    @Test
    fun deflateResponse_zlibWrapped_forwardedAndDecodedAccurately() {
        interceptManager.setEnabled(false)
        val plainZlib = "Plain text payload encoded with zlib-wrapped deflate RFC 1950".toByteArray(StandardCharsets.UTF_8)
        val zlibBytes = deflateZlib(plainZlib)

        val server1 = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port1 = server1.localPort
        val thread1 = Thread {
            server1.accept().use { sock ->
                consumeRequestHeaders(sock)
                val out = sock.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Encoding: deflate\r\n" +
                    "Content-Length: ${zlibBytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                out.write(zlibBytes)
                out.flush()
                finishServerResponse(sock)
            }
        }
        thread1.start()

        val clientOut1 = ByteArrayOutputStream()
        val req1 = "GET http://127.0.0.1:$port1/zlib HTTP/1.1\r\nHost: 127.0.0.1:$port1\r\nConnection: close\r\n\r\n"
        HttpProxyHandler(createMockClient(req1.toByteArray(StandardCharsets.US_ASCII), clientOut1)).handle()
        thread1.join(3000)
        server1.close()

        val (resLines1, resWireBody1) = parseRawHttpResponse(clientOut1.toByteArray())
        assertTrue(resLines1.any { it.equals("Content-Encoding: deflate", ignoreCase = true) })
        assertArrayEquals("Zlib-wrapped deflate wire bytes must be relayed verbatim", zlibBytes, resWireBody1)

        val item1 = historyRepo.history.value.first()
        assertEquals("deflate", item1.responseContentEncoding)
        assertTrue(item1.responseBodyDecoded)
        assertNull(item1.responseDecodingError)
        assertArrayEquals("History must hold decoded zlib content", plainZlib, item1.responseBody)
    }

    @Test
    fun deflateResponse_rawRfc1951_forwardedAndDecodedAccurately() {
        interceptManager.setEnabled(false)
        val plainRaw = "Plain text payload encoded with raw RFC 1951 deflate without header".toByteArray(StandardCharsets.UTF_8)
        val rawBytes = deflateRaw(plainRaw)

        val server2 = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port2 = server2.localPort
        val thread2 = Thread {
            server2.accept().use { sock ->
                consumeRequestHeaders(sock)
                val out = sock.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Encoding: deflate\r\n" +
                    "Content-Length: ${rawBytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                out.write(rawBytes)
                out.flush()
                finishServerResponse(sock)
            }
        }
        thread2.start()

        val clientOut2 = ByteArrayOutputStream()
        val req2 = "GET http://127.0.0.1:$port2/raw-deflate HTTP/1.1\r\nHost: 127.0.0.1:$port2\r\nConnection: close\r\n\r\n"
        HttpProxyHandler(createMockClient(req2.toByteArray(StandardCharsets.US_ASCII), clientOut2)).handle()
        thread2.join(3000)
        server2.close()

        val (resLines2, resWireBody2) = parseRawHttpResponse(clientOut2.toByteArray())
        assertTrue(resLines2.any { it.equals("Content-Encoding: deflate", ignoreCase = true) })
        assertArrayEquals("Raw RFC 1951 deflate wire bytes must be relayed verbatim", rawBytes, resWireBody2)

        val item2 = historyRepo.history.value.first()
        assertEquals("deflate", item2.responseContentEncoding)
        assertTrue(item2.responseBodyDecoded)
        assertNull(item2.responseDecodingError)
        assertArrayEquals("History must hold decoded raw deflate content", plainRaw, item2.responseBody)
    }

    @Test
    fun largeCompressedResponse_spooledToTempFile_preservesWireBytesAndBoundsDecodedInspection() {
        interceptManager.setEnabled(true)

        val random = Random(42)
        val plain = ByteArray(1024 * 1024 + 10_000)
        random.nextBytes(plain)
        val gz = gzip(plain)
        assertTrue("Compressed wire size must exceed 1 MB to trigger temp file spooling", gz.size > 1024 * 1024)

        val tempDir = File(System.getProperty("java.io.tmpdir"))
        val initialTempFiles = tempDir.listFiles { _, name -> name?.startsWith("abs_res_body_") == true }?.toSet() ?: emptySet()

        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/octet-stream\r\n" +
                        "Content-Encoding: gzip\r\n" +
                        "Content-Length: ${gz.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                    var written = 0
                    val chunkSize = 16384
                    while (written < gz.size) {
                        val len = minOf(chunkSize, gz.size - written)
                        out.write(gz, written, len)
                        written += len
                    }
                    out.flush()
                    finishServerResponse(sock)
                }
            } catch (t: Throwable) {
                serverError.set(t)
            }
        }
        serverThread.start()

        val workerError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val interceptWorker = Thread {
            try {
                var reqFound = false
                for (i in 0 until 300) {
                    val req = interceptManager.pausedRequests.value.firstOrNull()
                    if (req != null) {
                        reqFound = true
                        interceptManager.forward(req.id, req.originalRequest, interceptResponse = true)
                        break
                    }
                    Thread.sleep(30)
                }
                if (!reqFound) {
                    throw AssertionError("Timed out waiting for paused request")
                }
                var resFound = false
                for (i in 0 until 400) {
                    val res = interceptManager.pausedResponses.value.firstOrNull()
                    if (res != null) {
                        resFound = true
                        assertEquals("gzip", res.originalResponse.contentEncoding)
                        assertTrue(res.originalResponse.isBodyDecoded)
                        assertTrue("Inspection must be marked truncated in intercept UI", res.originalResponse.isBodyTruncated)
                        assertEquals(1024 * 1024, res.originalResponse.body?.size)
                        assertArrayEquals(plain.copyOfRange(0, 1024 * 1024), res.originalResponse.body)
                        interceptManager.forwardResponse(res.id, res.originalResponse)
                        break
                    }
                    Thread.sleep(30)
                }
                if (!resFound) {
                    throw AssertionError("Timed out waiting for paused response")
                }
            } catch (t: Throwable) {
                workerError.set(t)
            }
        }
        interceptWorker.start()

        val clientOut = ByteArrayOutputStream()
        val req = "GET http://127.0.0.1:$port/large-gz HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
        HttpProxyHandler(createMockClient(req.toByteArray(StandardCharsets.US_ASCII), clientOut)).handle()
        interceptWorker.join(15000)
        serverThread.join(15000)
        server.close()

        serverError.get()?.let { throw it }
        workerError.get()?.let { throw it }

        val (resLines, resWireBody) = parseRawHttpResponse(clientOut.toByteArray())
        assertTrue("resLines=$resLines, clientOutSize=${clientOut.size()}", resLines.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
        assertEquals(gz.size, resWireBody.size)
        assertArrayEquals("Exact large compressed wire bytes must be forwarded", gz, resWireBody)

        val item = historyRepo.history.value.first()
        assertEquals("gzip", item.responseContentEncoding)
        assertTrue(item.responseBodyDecoded)
        assertTrue("Inspection must be bounded and marked truncated", item.responseBodyTruncated)
        assertNull(item.responseDecodingError)
        assertEquals(1024 * 1024, item.responseBody?.size)
        assertArrayEquals(
            "Decoded history bytes must match first 1 MB of decompressed stream",
            plain.copyOfRange(0, 1024 * 1024),
            item.responseBody
        )

        val remainingTempFiles = tempDir.listFiles { _, name -> name?.startsWith("abs_res_body_") == true }?.toSet() ?: emptySet()
        val leakedFiles = remainingTempFiles - initialTempFiles
        assertTrue("All temporary response spool files must be deleted on completion, found leaked: $leakedFiles", leakedFiles.isEmpty())
    }

    @Test
    fun unmodifiedInterceptedGzipResponse_withHeaderEdits_preservesOriginalWireBytes() {
        interceptManager.setEnabled(true)
        val plain = "{\"status\":\"ok\",\"service\":\"accounting\"}".toByteArray(StandardCharsets.UTF_8)
        val gzOriginal = gzip(plain)

        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val serverThread = Thread {
            server.accept().use { sock ->
                consumeRequestHeaders(sock)
                val out = sock.getOutputStream()
                val headers = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Encoding: gzip\r\n" +
                    "Vary: Accept-Encoding\r\n" +
                    "Content-Length: ${gzOriginal.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(headers.toByteArray(StandardCharsets.US_ASCII))
                out.write(gzOriginal)
                out.flush()
                finishServerResponse(sock)
            }
        }
        serverThread.start()

        val interceptWorker = Thread {
            for (i in 0 until 60) {
                val req = interceptManager.pausedRequests.value.firstOrNull()
                if (req != null) {
                    interceptManager.forward(req.id, req.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(30)
            }
            for (i in 0 until 60) {
                val res = interceptManager.pausedResponses.value.firstOrNull()
                if (res != null) {
                    assertArrayEquals(plain, res.originalResponse.body)
                    assertEquals("gzip", res.originalResponse.contentEncoding)
                    assertTrue(res.originalResponse.isBodyDecoded)
                    val updatedHeaders = res.originalResponse.headers + "X-Custom-Audit: verified-pass"
                    interceptManager.forwardResponse(res.id, res.originalResponse.copy(headers = updatedHeaders))
                    break
                }
                Thread.sleep(30)
            }
        }
        interceptWorker.start()

        val clientOut = ByteArrayOutputStream()
        val req = "GET http://127.0.0.1:$port/unmodified-gz HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
        HttpProxyHandler(createMockClient(req.toByteArray(StandardCharsets.US_ASCII), clientOut)).handle()
        interceptWorker.join(4000)
        serverThread.join(3000)
        server.close()

        val (resLines, resWireBody) = parseRawHttpResponse(clientOut.toByteArray())
        assertTrue("Client must receive added header", resLines.any { it.equals("X-Custom-Audit: verified-pass", ignoreCase = true) })
        assertTrue("Content-Encoding: gzip must be preserved", resLines.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
        assertTrue("Content-Length must match original gzipped wire size", resLines.any { it == "Content-Length: ${gzOriginal.size}" })
        assertArrayEquals("Original gzip wire bytes must be preserved byte-for-byte", gzOriginal, resWireBody)

        val item = historyRepo.history.value.first()
        assertEquals("gzip", item.responseContentEncoding)
        assertTrue(item.responseBodyDecoded)
        assertArrayEquals(plain, item.responseBody)
        assertTrue(item.responseHeaders.any { it.contains("X-Custom-Audit: verified-pass") })
    }
}
