package com.example.basicbrowser.proxy.security

import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.HttpProxyHandler
import com.example.basicbrowser.proxy.intercept.InterceptManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

class HttpResponseHardeningTest {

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

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun readLineFromStream(ins: InputStream): String? {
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

    private data class ParsedResponse(
        val statusLine: String,
        val statusCode: Int,
        val headers: Map<String, String>,
        val rawHeaders: List<String>,
        val body: ByteArray
    )

    private fun parseResponse(ins: InputStream, isHead: Boolean = false): ParsedResponse {
        val statusLine = readLineFromStream(ins) ?: throw java.io.EOFException("Empty response")
        val parts = statusLine.split(" ", limit = 3)
        val code = parts.getOrNull(1)?.toIntOrNull() ?: 0

        val headers = mutableMapOf<String, String>()
        val rawHeaders = mutableListOf<String>()
        while (true) {
            val line = readLineFromStream(ins) ?: break
            if (line.isEmpty()) break
            rawHeaders.add(line)
            val colon = line.indexOf(':')
            if (colon != -1) {
                val k = line.substring(0, colon).trim().lowercase()
                val v = line.substring(colon + 1).trim()
                headers[k] = v
            }
        }

        if (isHead || code == 204 || code == 304) {
            return ParsedResponse(statusLine, code, headers, rawHeaders, ByteArray(0))
        }

        val cl = headers["content-length"]?.toLongOrNull()
        val isChunked = headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true

        val bodyOut = ByteArrayOutputStream()
        if (isChunked) {
            while (true) {
                val sizeLine = readLineFromStream(ins) ?: break
                val size = sizeLine.trim().split(";")[0].toLong(16)
                if (size == 0L) {
                    while (true) {
                        val tr = readLineFromStream(ins) ?: break
                        if (tr.isEmpty()) break
                    }
                    break
                }
                val buf = ByteArray(size.toInt())
                var off = 0
                while (off < buf.size) {
                    val r = ins.read(buf, off, buf.size - off)
                    if (r == -1) break
                    off += r
                }
                bodyOut.write(buf)
                readLineFromStream(ins) // CRLF after chunk
            }
        } else if (cl != null && cl > 0) {
            val buf = ByteArray(cl.toInt())
            var off = 0
            while (off < buf.size) {
                val r = ins.read(buf, off, buf.size - off)
                if (r == -1) break
                off += r
            }
            bodyOut.write(buf)
        } else if (headers["connection"]?.lowercase()?.contains("close") == true || cl == null) {
            val buf = ByteArray(1024)
            while (true) {
                val r = ins.read(buf)
                if (r == -1) break
                bodyOut.write(buf, 0, r)
            }
        }

        return ParsedResponse(statusLine, code, headers, rawHeaders, bodyOut.toByteArray())
    }

    // =========================================================================
    // Tests
    // =========================================================================

    @Test
    fun malformedStatusLine_returns502BadGatewayAndClosesUpstream() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val l = readLineFromStream(ins) ?: break
                    if (l.isEmpty()) break
                }
                val outs = sock.getOutputStream()
                outs.write("HTTP/2.0 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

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

        val clientOut = clientSocket.getOutputStream()
        val clientIn = clientSocket.getInputStream()
        val req = "GET http://127.0.0.1:$serverPort/test HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        clientOut.write(req.toByteArray(StandardCharsets.US_ASCII))
        clientOut.flush()

        val resp = parseResponse(clientIn)
        assertEquals("Must return 502 Bad Gateway on malformed HTTP version", 502, resp.statusCode)
        assertTrue("Must include Connection: close", resp.headers["connection"]?.contains("close") == true)

        clientSocket.close()
        serverThread.join(3000)
        proxyThread.join(3000)
        server.close()
    }

    @Test
    fun whitespaceBeforeColonInHeader_returns502BadGateway() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val l = readLineFromStream(ins) ?: break
                    if (l.isEmpty()) break
                }
                val outs = sock.getOutputStream()
                // Whitespace before colon: HTTP smuggling risk
                outs.write("HTTP/1.1 200 OK\r\nContent-Length : 10\r\n\r\n0123456789".toByteArray(StandardCharsets.US_ASCII))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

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

        val clientOut = clientSocket.getOutputStream()
        val clientIn = clientSocket.getInputStream()
        val req = "GET http://127.0.0.1:$serverPort/smuggling-check HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        clientOut.write(req.toByteArray(StandardCharsets.US_ASCII))
        clientOut.flush()

        val resp = parseResponse(clientIn)
        assertEquals("Must return 502 on whitespace before colon", 502, resp.statusCode)

        clientSocket.close()
        serverThread.join(3000)
        proxyThread.join(3000)
        server.close()
    }

    @Test
    fun conflictingContentLength_returns502BadGateway() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val l = readLineFromStream(ins) ?: break
                    if (l.isEmpty()) break
                }
                val outs = sock.getOutputStream()
                outs.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\nContent-Length: 20\r\n\r\n0123456789".toByteArray(StandardCharsets.US_ASCII))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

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

        val clientOut = clientSocket.getOutputStream()
        val clientIn = clientSocket.getInputStream()
        val req = "GET http://127.0.0.1:$serverPort/cl-conflict HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        clientOut.write(req.toByteArray(StandardCharsets.US_ASCII))
        clientOut.flush()

        val resp = parseResponse(clientIn)
        assertEquals("Must return 502 on conflicting Content-Length", 502, resp.statusCode)

        clientSocket.close()
        serverThread.join(3000)
        proxyThread.join(3000)
        server.close()
    }

    @Test
    fun duplicateIdenticalContentLength_deduplicatedAndRelayed() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort
        val bodyStr = "IdenticalDuplicateCL"
        val bodyBytes = bodyStr.toByteArray(StandardCharsets.UTF_8)

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val l = readLineFromStream(ins) ?: break
                    if (l.isEmpty()) break
                }
                val outs = sock.getOutputStream()
                outs.write("HTTP/1.1 200 OK\r\nContent-Length: ${bodyBytes.size}\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.write(bodyBytes)
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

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

        val clientOut = clientSocket.getOutputStream()
        val clientIn = clientSocket.getInputStream()
        val req = "GET http://127.0.0.1:$serverPort/dedup HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        clientOut.write(req.toByteArray(StandardCharsets.US_ASCII))
        clientOut.flush()

        val resp = parseResponse(clientIn)
        assertEquals(200, resp.statusCode)
        val clCount = resp.rawHeaders.count { it.startsWith("Content-Length:", ignoreCase = true) }
        assertEquals("Must deduplicate duplicate Content-Length headers to exactly 1", 1, clCount)
        assertEquals(bodyBytes.size.toString(), resp.headers["content-length"])
        assertEquals(bodyStr, String(resp.body, StandardCharsets.UTF_8))

        clientSocket.close()
        serverThread.join(3000)
        proxyThread.join(3000)
        server.close()
    }

    @Test
    fun chunkedWithContentLength_stripsContentLengthAndForcesClose() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                while (true) {
                    val l = readLineFromStream(ins) ?: break
                    if (l.isEmpty()) break
                }
                val outs = sock.getOutputStream()
                // Server sends both Transfer-Encoding: chunked and Content-Length: 50
                val wireChunk = "5\r\nHello\r\n0\r\n\r\n"
                outs.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 50\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                outs.write(wireChunk.toByteArray(StandardCharsets.US_ASCII))
                outs.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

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

        val clientOut = clientSocket.getOutputStream()
        val clientIn = clientSocket.getInputStream()
        val req = "GET http://127.0.0.1:$serverPort/chunked-cl HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        clientOut.write(req.toByteArray(StandardCharsets.US_ASCII))
        clientOut.flush()

        val resp = parseResponse(clientIn)
        assertEquals(200, resp.statusCode)
        assertFalse("Content-Length must be stripped per RFC 9112 §6.3", resp.headers.containsKey("content-length"))
        assertTrue("Transfer-Encoding: chunked must be preserved", resp.headers["transfer-encoding"]?.contains("chunked") == true)
        assertEquals("Hello", String(resp.body, StandardCharsets.UTF_8))

        clientSocket.close()
        serverThread.join(3000)
        proxyThread.join(3000)
        server.close()
    }

    @Test
    fun trailingBytesOnPersistentConnection_closesUpstreamSocketAndPreventsPoisoning() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverAcceptedSockets = mutableListOf<Socket>()
        val serverThread = Thread {
            try {
                // Connection 1
                val sock1 = server.accept()
                serverAcceptedSockets.add(sock1)
                val in1 = sock1.getInputStream()
                while (true) {
                    val l = readLineFromStream(in1) ?: break
                    if (l.isEmpty()) break
                }
                val out1 = sock1.getOutputStream()
                val body1 = "CleanBody"
                out1.write("HTTP/1.1 200 OK\r\nContent-Length: ${body1.length}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out1.write(body1.toByteArray(StandardCharsets.US_ASCII))
                // Inject trailing unread smuggled bytes right after Content-Length boundary!
                out1.write("EXTRA_POISON_BYTES".toByteArray(StandardCharsets.US_ASCII))
                out1.flush()

                // Connection 2 (proxy must open a fresh socket because socket 1 was closed due to trailing bytes)
                val sock2 = server.accept()
                serverAcceptedSockets.add(sock2)
                val in2 = sock2.getInputStream()
                while (true) {
                    val l = readLineFromStream(in2) ?: break
                    if (l.isEmpty()) break
                }
                val out2 = sock2.getOutputStream()
                val body2 = "FreshCleanBody2"
                out2.write("HTTP/1.1 200 OK\r\nContent-Length: ${body2.length}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out2.write(body2.toByteArray(StandardCharsets.US_ASCII))
                out2.flush()
                sock2.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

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

        val clientOut = clientSocket.getOutputStream()
        val clientIn = clientSocket.getInputStream()

        // 1. Send Request 1 (keep-alive)
        val req1 = "GET http://127.0.0.1:$serverPort/req1 HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\n\r\n"
        clientOut.write(req1.toByteArray(StandardCharsets.US_ASCII))
        clientOut.flush()

        val resp1 = parseResponse(clientIn)
        assertEquals(200, resp1.statusCode)
        assertEquals("CleanBody", String(resp1.body, StandardCharsets.UTF_8))

        // 2. Send Request 2 on same client connection
        val req2 = "GET http://127.0.0.1:$serverPort/req2 HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\nConnection: close\r\n\r\n"
        clientOut.write(req2.toByteArray(StandardCharsets.US_ASCII))
        clientOut.flush()

        val resp2 = parseResponse(clientIn)
        assertEquals(200, resp2.statusCode)
        assertEquals("FreshCleanBody2", String(resp2.body, StandardCharsets.UTF_8))

        // Verify that server accepted 2 separate connections because socket 1 was closed due to trailing bytes
        serverThread.join(3000)
        assertEquals("Proxy must have closed socket 1 and opened socket 2 for request 2", 2, serverAcceptedSockets.size)

        clientSocket.close()
        proxyThread.join(3000)
        server.close()
    }
}
