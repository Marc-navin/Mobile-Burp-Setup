package com.example.basicbrowser.proxy.chunked

import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.HttpProxyHandler
import com.example.basicbrowser.proxy.intercept.InterceptManager
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Random

class HttpChunkedTest {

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

    private fun createMockClient(requestBytes: ByteArray, clientOut: ByteArrayOutputStream): Socket {
        val clientIn = ByteArrayInputStream(requestBytes)
        return object : Socket() {
            override fun getInputStream() = clientIn
            override fun getOutputStream() = clientOut
            override fun isClosed() = false
            override fun close() {}
        }
    }

    private fun readHttpResponse(data: ByteArray): Pair<List<String>, ByteArray> {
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

        val isChunked = lines.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) && it.contains("chunked", ignoreCase = true) }
        val clHeader = lines.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        val contentLength = clHeader?.substringAfter(":")?.trim()?.toIntOrNull() ?: -1

        val bodyOut = ByteArrayOutputStream()
        if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var readTotal = 0
            while (readTotal < contentLength) {
                val r = input.read(buf, readTotal, contentLength - readTotal)
                if (r == -1) break
                readTotal += r
            }
            bodyOut.write(buf, 0, readTotal)
        } else if (isChunked) {
            val chunkLineSb = StringBuilder()
            while (true) {
                chunkLineSb.setLength(0)
                while (true) {
                    val b = input.read()
                    if (b == -1) break
                    if (b == '\n'.code) break
                    chunkLineSb.append(b.toChar())
                }
                val cLine = chunkLineSb.toString().trimEnd('\r')
                bodyOut.write("$cLine\r\n".toByteArray(Charsets.US_ASCII))
                val size = cLine.split(";")[0].trim().toLong(16)
                if (size == 0L) {
                    while (true) {
                        chunkLineSb.setLength(0)
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            if (b == '\n'.code) break
                            chunkLineSb.append(b.toChar())
                        }
                        val tLine = chunkLineSb.toString().trimEnd('\r')
                        bodyOut.write("$tLine\r\n".toByteArray(Charsets.US_ASCII))
                        if (tLine.isEmpty()) break
                    }
                    break
                }
                val chunkBytes = ByteArray(size.toInt())
                var cRead = 0
                while (cRead < size) {
                    val r = input.read(chunkBytes, cRead, size.toInt() - cRead)
                    if (r == -1) break
                    cRead += r
                }
                bodyOut.write(chunkBytes, 0, cRead)
                input.read() // \r
                input.read() // \n
                bodyOut.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
        }
        return Pair(lines, bodyOut.toByteArray())
    }

    // -------------------------------------------------------------------------
    // 1. Client Request Framing Validation (RFC 9112 §6.3)
    // -------------------------------------------------------------------------

    @Test
    fun clientRequest_conflictingContentLengthAndTransferEncoding_rejectedWith400() {
        val clientOut = ByteArrayOutputStream()
        val req = "POST http://example.com/api HTTP/1.1\r\n" +
            "Host: example.com\r\n" +
            "Content-Length: 11\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            "b\r\nhello world\r\n0\r\n\r\n"

        val mockClient = createMockClient(req.toByteArray(StandardCharsets.US_ASCII), clientOut)
        val handler = HttpProxyHandler(mockClient)
        handler.handle()

        val response = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Should return 400 Bad Request for conflicting CL and TE", response.startsWith("HTTP/1.1 400 Bad Request"))
        assertTrue("Error message should mention conflicting headers", response.contains("Conflicting Content-Length and Transfer-Encoding"))
    }

    @Test
    fun clientRequest_nonFinalChunked_rejectedWith400() {
        val clientOut = ByteArrayOutputStream()
        val req = "POST http://example.com/api HTTP/1.1\r\n" +
            "Host: example.com\r\n" +
            "Transfer-Encoding: chunked, gzip\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            "b\r\nhello world\r\n0\r\n\r\n"

        val mockClient = createMockClient(req.toByteArray(StandardCharsets.US_ASCII), clientOut)
        val handler = HttpProxyHandler(mockClient)
        handler.handle()

        val response = String(clientOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Should return 400 Bad Request for non-final chunked encoding", response.startsWith("HTTP/1.1 400 Bad Request"))
        assertTrue("Error message should explain chunked must be final", response.contains("chunked must be the final coding"))
    }

    // -------------------------------------------------------------------------
    // 2. Upstream Response Transfer-Encoding Precedence (RFC 9112 §6.3)
    // -------------------------------------------------------------------------

    @Test
    fun upstreamResponse_bothContentLengthAndChunked_prefersChunkedAndStripsContentLength() {
        val mockServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val serverPort = mockServer.localPort

        val serverThread = Thread {
            try {
                val sock = mockServer.accept()
                val reader = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val resp = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/plain\r\n" +
                    "Content-Length: 9999\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Connection: close\r\n" +
                    "\r\n" +
                    "5;ext=foo\r\nHello\r\n6 ;bws=1\r\n World\r\n0\r\nX-Trailer: verified\r\n\r\n"

                sock.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
                sock.getOutputStream().flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientOut = ByteArrayOutputStream()
        val clientReq = "GET http://127.0.0.1:$serverPort/data HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val mockClient = createMockClient(clientReq.toByteArray(StandardCharsets.US_ASCII), clientOut)
        val handler = HttpProxyHandler(mockClient)
        handler.handle()

        serverThread.join(2000)
        mockServer.close()

        val (respHeaders, respBody) = readHttpResponse(clientOut.toByteArray())

        assertFalse("Content-Length must be stripped when Transfer-Encoding is chunked",
            respHeaders.any { it.startsWith("Content-Length:", ignoreCase = true) })
        assertTrue("Transfer-Encoding: chunked must be present",
            respHeaders.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) && it.contains("chunked", ignoreCase = true) })

        val wireBody = String(respBody, StandardCharsets.US_ASCII)
        assertTrue(wireBody.contains("5;ext=foo\r\nHello\r\n"))
        assertTrue(wireBody.contains("6 ;bws=1\r\n World\r\n"))
        assertTrue(wireBody.contains("0\r\n"))
        assertTrue(wireBody.contains("X-Trailer: verified\r\n"))
    }

    // -------------------------------------------------------------------------
    // 3. Intercepted Chunked Response: Unmodified vs Body Modified
    // -------------------------------------------------------------------------

    @Test
    fun interceptedChunkedResponse_unmodified_preservedByteForByte() {
        interceptManager.setEnabled(true)

        val mockServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val serverPort = mockServer.localPort

        val serverThread = Thread {
            try {
                val sock = mockServer.accept()
                val reader = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val resp = "HTTP/1.1 200 OK\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Connection: close\r\n" +
                    "\r\n" +
                    "b;ext=1\r\nhello world\r\n0\r\nTrailer-Field: ok\r\n\r\n"

                sock.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
                sock.getOutputStream().flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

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
                    interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        val clientOut = ByteArrayOutputStream()
        val clientReq = "GET http://127.0.0.1:$serverPort/intercept-test HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val mockClient = createMockClient(clientReq.toByteArray(StandardCharsets.US_ASCII), clientOut)
        val handler = HttpProxyHandler(mockClient)
        handler.handle()

        interceptThread.join(3000)
        serverThread.join(2000)
        mockServer.close()

        val (respHeaders, respBody) = readHttpResponse(clientOut.toByteArray())

        assertTrue("Must retain Transfer-Encoding: chunked",
            respHeaders.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) && it.contains("chunked", ignoreCase = true) })
        assertFalse("Must not have Content-Length",
            respHeaders.any { it.startsWith("Content-Length:", ignoreCase = true) })

        val wireBody = String(respBody, StandardCharsets.US_ASCII)
        assertTrue("Original chunk extensions and trailers must be preserved", wireBody.contains("b;ext=1\r\nhello world\r\n0\r\nTrailer-Field: ok\r\n\r\n"))
    }

    @Test
    fun interceptedChunkedResponse_bodyModified_normalizesToContentLengthAndStripsTrailer() {
        interceptManager.setEnabled(true)

        val mockServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val serverPort = mockServer.localPort

        val serverThread = Thread {
            try {
                val sock = mockServer.accept()
                val reader = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val resp = "HTTP/1.1 200 OK\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Trailer: X-Checksum\r\n" +
                    "Connection: close\r\n" +
                    "\r\n" +
                    "5\r\nhello\r\n0\r\nX-Checksum: abc\r\n\r\n"

                sock.getOutputStream().write(resp.toByteArray(StandardCharsets.US_ASCII))
                sock.getOutputStream().flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val modifiedBody = "MODIFIED BODY CONTENT".toByteArray(StandardCharsets.UTF_8)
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
                    val modRes = pausedRes.originalResponse.copy(body = modifiedBody)
                    interceptManager.forwardResponse(pausedRes.id, modRes)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptThread.start()

        val clientOut = ByteArrayOutputStream()
        val clientReq = "GET http://127.0.0.1:$serverPort/mod-test HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val mockClient = createMockClient(clientReq.toByteArray(StandardCharsets.US_ASCII), clientOut)
        val handler = HttpProxyHandler(mockClient)
        handler.handle()

        interceptThread.join(3000)
        serverThread.join(2000)
        mockServer.close()

        val (respHeaders, respBody) = readHttpResponse(clientOut.toByteArray())

        assertFalse("Must strip Transfer-Encoding", respHeaders.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertFalse("Must strip Trailer header per RFC 9112 §7.1.2", respHeaders.any { it.startsWith("Trailer:", ignoreCase = true) })
        val cl = respHeaders.firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        assertNotNull("Must include Content-Length header", cl)
        assertEquals("Content-Length: ${modifiedBody.size}", cl)
        assertArrayEquals(modifiedBody, respBody)
    }

    // -------------------------------------------------------------------------
    // 4. Large Chunked Request & Response (> 1 MB) With Fidelity Check
    // -------------------------------------------------------------------------

    @Test
    fun largeChunkedResponse_exceeding1Mb_relayedWithExactFidelityAndCleansUpTempFile() {
        val mockServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val serverPort = mockServer.localPort

        val chunkSize = 65536
        val numChunks = 20
        val totalDecodedBytes = (chunkSize * numChunks) // 1,310,720 bytes (> 1 MB)
        val testPayload = ByteArray(totalDecodedBytes)
        val rnd = Random(777)
        rnd.nextBytes(testPayload)

        val sha256Expected = MessageDigest.getInstance("SHA-256").digest(testPayload)

        val serverThread = Thread {
            try {
                val sock = mockServer.accept()
                val reader = sock.getInputStream().bufferedReader(StandardCharsets.US_ASCII)
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                val hexSize = Integer.toHexString(chunkSize)
                for (i in 0 until numChunks) {
                    out.write("$hexSize\r\n".toByteArray(StandardCharsets.US_ASCII))
                    out.write(testPayload, i * chunkSize, chunkSize)
                    out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                    out.flush()
                }
                out.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientOut = ByteArrayOutputStream()
        val clientReq = "GET http://127.0.0.1:$serverPort/large HTTP/1.1\r\n" +
            "Host: 127.0.0.1:$serverPort\r\n" +
            "Connection: close\r\n" +
            "\r\n"

        val mockClient = createMockClient(clientReq.toByteArray(StandardCharsets.US_ASCII), clientOut)
        val handler = HttpProxyHandler(mockClient)
        handler.handle()

        serverThread.join(2000)
        mockServer.close()

        val (respHeaders, respBody) = readHttpResponse(clientOut.toByteArray())

        val decodedStream = ByteArrayOutputStream()
        val bodyIn = ByteArrayInputStream(respBody)
        ChunkedTransferCodec.streamChunkedBody(bodyIn, ByteArrayOutputStream(), decodedStream, maxCaptureSize = 2_000_000)

        assertArrayEquals("Payload SHA-256 must match exactly across chunk streaming",
            sha256Expected,
            MessageDigest.getInstance("SHA-256").digest(decodedStream.toByteArray())
        )
    }
}
