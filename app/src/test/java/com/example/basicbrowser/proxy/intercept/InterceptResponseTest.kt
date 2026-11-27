package com.example.basicbrowser.proxy.intercept

import com.example.basicbrowser.data.model.HttpHistoryItem
import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.HttpProxyHandler
import com.example.basicbrowser.proxy.tls.TlsInterceptor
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
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class InterceptResponseTest {

    private lateinit var manager: InterceptManager
    private lateinit var historyRepo: HttpHistoryRepository

    @Before
    fun setUp() {
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
        manager = InterceptManager(maxPaused = 10, timeoutSeconds = 60L)
        historyRepo = HttpHistoryRepository.getInstance()
    }

    @After
    fun tearDown() {
        manager.releaseAll("test_teardown")
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
    }

    // ==================================================================
    // 1. InterceptManager Response Lifecycle Tests
    // ==================================================================

    @Test
    fun whenEnabled_pausesResponseUntilForwarded() {
        manager.setEnabled(true)
        assertTrue(manager.isEnabled())

        val response = HttpResponseData(
            httpVersion = "HTTP/1.1",
            statusCode = 200,
            reasonPhrase = "OK",
            headers = listOf("Content-Type: text/plain", "Content-Length: 12"),
            body = "Hello Server".toByteArray(StandardCharsets.UTF_8)
        )

        val startedLatch = CountDownLatch(1)
        var actionResult: ResponseInterceptAction? = null

        val thread = Thread {
            startedLatch.countDown()
            actionResult = manager.interceptResponseOrPass(
                id = "res-1",
                response = response,
                requestUrl = "https://example.com/api",
                requestMethod = "GET",
                isHttps = true,
                hostname = "example.com"
            )
        }
        thread.start()

        startedLatch.await(2, TimeUnit.SECONDS)
        Thread.sleep(60)

        assertEquals(1, manager.getPausedCount())
        val paused = manager.getPausedResponse("res-1")
        assertNotNull(paused)
        assertEquals("res-1", paused?.id)
        assertEquals("GET", paused?.requestMethod)
        assertEquals(200, paused?.originalResponse?.statusCode)

        manager.forwardResponse("res-1")
        thread.join(2000)

        assertTrue(actionResult is ResponseInterceptAction.Forward)
        val forwarded = (actionResult as ResponseInterceptAction.Forward).response
        assertEquals(200, forwarded.statusCode)
        assertArrayEquals(response.body, forwarded.body)
        assertEquals(0, manager.getPausedCount())
    }

    @Test
    fun whenEnabled_canEditResponseAndNormalizeFramingHeaders() {
        manager.setEnabled(true)

        val originalResponse = HttpResponseData(
            httpVersion = "HTTP/1.1",
            statusCode = 200,
            reasonPhrase = "OK",
            headers = listOf(
                "Content-Type: text/plain",
                "Content-Length: 100",
                "Transfer-Encoding: chunked"
            ),
            body = "old body".toByteArray(StandardCharsets.UTF_8)
        )

        var actionResult: ResponseInterceptAction? = null
        val thread = Thread {
            actionResult = manager.interceptResponseOrPass(
                id = "res-edit",
                response = originalResponse,
                requestUrl = "https://example.com/item",
                requestMethod = "POST",
                isHttps = true,
                hostname = "example.com"
            )
        }
        thread.start()
        Thread.sleep(60)

        val newBody = "{\"intercepted\": true, \"code\": 418}".toByteArray(StandardCharsets.UTF_8)
        val editedResponse = HttpResponseData(
            httpVersion = "HTTP/1.1",
            statusCode = 418,
            reasonPhrase = "I'm a teapot",
            headers = listOf("Content-Type: application/json"),
            body = newBody
        )

        manager.forwardResponse("res-edit", editedResponse)
        thread.join(2000)

        assertTrue(actionResult is ResponseInterceptAction.Forward)
        val forwarded = (actionResult as ResponseInterceptAction.Forward).response

        assertEquals(418, forwarded.statusCode)
        assertEquals("I'm a teapot", forwarded.reasonPhrase)
        assertArrayEquals(newBody, forwarded.body)
        assertTrue(forwarded.headers.contains("Content-Length: ${newBody.size}"))
        assertFalse(forwarded.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertEquals(0, manager.getPausedCount())
    }

    @Test
    fun whenEnabled_canDropResponse() {
        manager.setEnabled(true)

        val response = HttpResponseData(
            httpVersion = "HTTP/1.1",
            statusCode = 200,
            reasonPhrase = "OK",
            headers = listOf("Content-Type: text/html"),
            body = "secret content".toByteArray(StandardCharsets.UTF_8)
        )

        var actionResult: ResponseInterceptAction? = null
        val thread = Thread {
            actionResult = manager.interceptResponseOrPass(
                id = "res-drop",
                response = response,
                requestUrl = "https://example.com/admin",
                requestMethod = "GET",
                isHttps = true,
                hostname = "example.com"
            )
        }
        thread.start()
        Thread.sleep(60)

        assertEquals(1, manager.getPausedCount())
        manager.dropResponse("res-drop")
        thread.join(2000)

        assertTrue(actionResult is ResponseInterceptAction.Drop)
        assertEquals(0, manager.getPausedCount())
    }

    @Test
    fun queueLimit_overloadAutoForwardsResponse() {
        manager.setEnabled(true)
        val threads = mutableListOf<Thread>()

        for (i in 1..10) {
            val res = HttpResponseData(statusCode = 200, reasonPhrase = "OK", headers = emptyList())
            val t = Thread {
                manager.interceptResponseOrPass("res-$i", res, "https://test.com/$i", "GET", true, "test.com")
            }
            threads.add(t)
            t.start()
        }

        Thread.sleep(100)
        assertEquals(10, manager.getPausedCount())

        // 11th item exceeds queue limit: must auto-forward immediately
        val res11 = HttpResponseData(statusCode = 204, reasonPhrase = "No Content", headers = emptyList())
        val action11 = manager.interceptResponseOrPass("res-11", res11, "https://test.com/11", "GET", true, "test.com")

        assertTrue("11th response must pass through without deadlock", action11 is ResponseInterceptAction.Forward)
        assertEquals(res11, (action11 as ResponseInterceptAction.Forward).response)
        assertEquals(10, manager.getPausedCount())

        manager.forwardAll()
        threads.forEach { it.join(1000) }
        assertEquals(0, manager.getPausedCount())
    }

    @Test
    fun timeout_autoForwardsResponse() {
        val fastManager = InterceptManager(maxPaused = 10, timeoutSeconds = 1L)
        fastManager.setEnabled(true)

        val response = HttpResponseData(
            statusCode = 200,
            reasonPhrase = "OK",
            headers = listOf("Content-Type: text/plain"),
            body = "timeout test".toByteArray(StandardCharsets.UTF_8)
        )

        val start = System.currentTimeMillis()
        val action = fastManager.interceptResponseOrPass("res-timeout", response, "https://example.com/slow", "GET", true, "example.com")
        val elapsed = System.currentTimeMillis() - start

        assertTrue(elapsed >= 900)
        assertTrue(action is ResponseInterceptAction.Forward)
        assertEquals(response, (action as ResponseInterceptAction.Forward).response)
        assertEquals(0, fastManager.getPausedCount())
    }

    @Test
    fun releaseAll_and_dropAll_unblockWaitingResponseWorkers() {
        manager.setEnabled(true)
        val actions = ConcurrentLinkedQueue<ResponseInterceptAction>()
        val threads = mutableListOf<Thread>()

        for (i in 1..4) {
            val res = HttpResponseData(statusCode = 200, reasonPhrase = "OK", headers = emptyList())
            val t = Thread {
                actions.add(manager.interceptResponseOrPass("res-rel-$i", res, "https://test.com/$i", "GET", true, "test.com"))
            }
            threads.add(t)
            t.start()
        }

        Thread.sleep(60)
        assertEquals(4, manager.getPausedCount())

        manager.releaseAll("test_shutdown")
        threads.forEach { it.join(1000) }

        assertEquals(0, manager.getPausedCount())
        assertEquals(4, actions.size)
        assertTrue(actions.all { it is ResponseInterceptAction.Forward })
    }

    // ==================================================================
    // 2. Framing Normalization Tests
    // ==================================================================

    @Test
    fun normalizeResponseFraming_standard200WithBody_recalculatesContentLength() {
        val body = "Hello World".toByteArray(StandardCharsets.UTF_8)
        val response = HttpResponseData(
            statusCode = 200,
            reasonPhrase = "OK",
            headers = listOf(
                "Content-Type: text/plain",
                "Content-Length: 999",
                "Transfer-Encoding: chunked"
            ),
            body = body
        )

        val normalized = InterceptManager.normalizeResponseFramingHeaders(response, "GET")

        assertTrue(normalized.headers.contains("Content-Length: ${body.size}"))
        assertFalse(normalized.headers.contains("Content-Length: 999"))
        assertFalse(normalized.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseFraming_standard200EmptyBody_setsContentLength0() {
        val response = HttpResponseData(
            statusCode = 200,
            reasonPhrase = "OK",
            headers = listOf("Content-Type: text/plain", "Transfer-Encoding: chunked"),
            body = null
        )

        val normalized = InterceptManager.normalizeResponseFramingHeaders(response, "GET")

        assertTrue(normalized.headers.contains("Content-Length: 0"))
        assertFalse(normalized.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseFraming_204NoContent_neverHasContentLength() {
        val response = HttpResponseData(
            statusCode = 204,
            reasonPhrase = "No Content",
            headers = listOf("Content-Length: 0", "Transfer-Encoding: chunked"),
            body = null
        )

        val normalized = InterceptManager.normalizeResponseFramingHeaders(response, "DELETE")

        assertFalse(normalized.headers.any { it.startsWith("Content-Length:", ignoreCase = true) })
        assertFalse(normalized.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }

    @Test
    fun normalizeResponseFraming_205ResetContent_hasNoBodyAndNoStaleFraming() {
        val response = HttpResponseData(
            statusCode = 205,
            reasonPhrase = "Reset Content",
            headers = listOf("Content-Length: 12", "Transfer-Encoding: chunked"),
            body = "must-not-be-sent".toByteArray(StandardCharsets.UTF_8)
        )

        val normalized = InterceptManager.normalizeResponseFramingHeaders(response, "POST")

        assertTrue(normalized.headers.contains("Content-Length: 0"))
        assertFalse(normalized.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertTrue("205 response body must be suppressed", normalized.body == null)
    }


    @Test
    fun normalizeResponseFraming_304NotModified_preservesExistingContentLength() {
        val response = HttpResponseData(
            statusCode = 304,
            reasonPhrase = "Not Modified",
            headers = listOf("ETag: \"abc\"", "Content-Length: 1024", "Transfer-Encoding: chunked"),
            body = null
        )

        val normalized = InterceptManager.normalizeResponseFramingHeaders(response, "GET")

        assertTrue(normalized.headers.contains("Content-Length: 1024"))
        assertFalse(normalized.headers.contains("Content-Length: 0"))
        assertFalse(normalized.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
    }
    @Test
    fun tunnelHelpers_preserveBothDirectionsAndPropagateHalfClose() {
        assertTunnelHalfClose { in1, out1, in2, out2, onIn1Eof, onIn2Eof ->
            HttpProxyHandler.tunnelBidirectional(in1, out1, in2, out2, onIn1Eof, onIn2Eof)
        }
        assertTunnelHalfClose { in1, out1, in2, out2, onIn1Eof, onIn2Eof ->
            TlsInterceptor.tunnelBidirectional(in1, out1, in2, out2, onIn1Eof, onIn2Eof)
        }
    }

    private fun assertTunnelHalfClose(
        tunnel: (
            java.io.InputStream,
            java.io.OutputStream,
            java.io.InputStream,
            java.io.OutputStream,
            () -> Unit,
            () -> Unit
        ) -> Unit
    ) {
        fun socketPair(): Pair<Socket, Socket> {
            val listener = ServerSocket(0)
            val peer = Socket("127.0.0.1", listener.localPort)
            val proxy = listener.accept()
            listener.close()
            peer.soTimeout = 3000
            proxy.soTimeout = 3000
            return proxy to peer
        }

        val (proxyBrowser, browserPeer) = socketPair()
        val (proxyUpstream, upstreamPeer) = socketPair()
        val tunnelThread = Thread {
            tunnel(
                proxyBrowser.getInputStream(), proxyBrowser.getOutputStream(),
                proxyUpstream.getInputStream(), proxyUpstream.getOutputStream(),
                { proxyUpstream.shutdownOutput() },
                { proxyBrowser.shutdownOutput() }
            )
        }
        tunnelThread.start()

        try {
            val browserFrame = "BROWSER_TO_UPSTREAM_FRAME".toByteArray(StandardCharsets.US_ASCII)
            browserPeer.getOutputStream().write(browserFrame)
            browserPeer.getOutputStream().flush()
            browserPeer.shutdownOutput()
            val receivedUpstream = ByteArrayOutputStream()
            upstreamPeer.getInputStream().copyTo(receivedUpstream)
            assertArrayEquals("Browser-to-upstream frame must be relayed before half-close", browserFrame, receivedUpstream.toByteArray())

            val upstreamFrame = "UPSTREAM_TO_BROWSER_FRAME".toByteArray(StandardCharsets.US_ASCII)
            upstreamPeer.getOutputStream().write(upstreamFrame)
            upstreamPeer.getOutputStream().flush()
            upstreamPeer.shutdownOutput()
            val receivedBrowser = ByteArrayOutputStream()
            browserPeer.getInputStream().copyTo(receivedBrowser)
            assertArrayEquals("Upstream-to-browser frame must survive the opposite half-close", upstreamFrame, receivedBrowser.toByteArray())

            tunnelThread.join(3000)
            assertFalse("Tunnel worker must terminate after both directions close", tunnelThread.isAlive)
        } finally {
            try { browserPeer.close() } catch (_: Exception) {}
            try { upstreamPeer.close() } catch (_: Exception) {}
            try { proxyBrowser.close() } catch (_: Exception) {}
            try { proxyUpstream.close() } catch (_: Exception) {}
        }
    }



    @Test
    fun normalizeResponseFraming_headRequest_preservesExistingContentLengthWithoutAdding0() {
        val response = HttpResponseData(
            statusCode = 200,
            reasonPhrase = "OK",
            headers = listOf("Content-Type: text/html", "Content-Length: 5432"),
            body = null
        )

        val normalized = InterceptManager.normalizeResponseFramingHeaders(response, "HEAD")

        assertTrue(normalized.headers.contains("Content-Length: 5432"))
        assertFalse(normalized.headers.contains("Content-Length: 0"))
    }

    // ==================================================================
    // 3. End-to-End Proxy Pipeline Flow Tests
    // ==================================================================

    @Test
    fun proxyPipeline_interceptsResponseAndDeliversEditedResponseToClient() {
        // Start a mock upstream HTTP server
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
            try {
                val sock = server.accept()
                val ins = sock.getInputStream()
                // Read request
                val sb = StringBuilder()
                while (true) {
                    val b = ins.read()
                    if (b == -1) break
                    sb.append(b.toChar())
                    if (sb.endsWith("\r\n\r\n")) break
                }
                // Respond with original server response
                val out = sock.getOutputStream()
                val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 12\r\n\r\nHello Server"
                out.write(resp.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val interceptMgr = InterceptManager.getInstance()
        interceptMgr.setEnabled(true)

        // Mock client request socket
        val clientRequest = "GET http://127.0.0.1:$serverPort/data HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientRequest.toByteArray(StandardCharsets.UTF_8))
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

        // 1. Wait for request to pause in InterceptManager
        var reqItem: InterceptedRequest? = null
        for (i in 0 until 50) {
            reqItem = interceptMgr.getPausedRequest(interceptMgr.pausedRequests.value.firstOrNull()?.id ?: "")
            if (reqItem != null) break
            Thread.sleep(50)
        }
        assertNotNull("Request should pause in InterceptManager", reqItem)

        // Forward request with interceptResponse = true
        interceptMgr.forward(reqItem!!.id, interceptResponse = true)

        // 2. Wait for response to pause in InterceptManager
        var resItem: InterceptedResponse? = null
        for (i in 0 until 50) {
            resItem = interceptMgr.getPausedResponse(interceptMgr.pausedResponses.value.firstOrNull()?.id ?: "")
            if (resItem != null) break
            Thread.sleep(50)
        }
        assertNotNull("Response should pause in InterceptManager", resItem)
        assertEquals(200, resItem!!.originalResponse.statusCode)

        // Edit the response and forward
        val editedPayload = "{\"injected\": true}".toByteArray(StandardCharsets.UTF_8)
        val editedRes = HttpResponseData(
            httpVersion = "HTTP/1.1",
            statusCode = 201,
            reasonPhrase = "Created",
            headers = listOf("Content-Type: application/json", "X-Intercept-Test: Passed"),
            body = editedPayload
        )
        interceptMgr.forwardResponse(resItem.id, editedRes)

        proxyThread.join(4000)
        serverThread.join(2000)
        server.close()

        // 3. Verify client received the edited response
        val clientOutput = clientOut.toString(StandardCharsets.UTF_8.name())
        assertTrue("Client should receive 201 Created", clientOutput.startsWith("HTTP/1.1 201 Created\r\n"))
        assertTrue("Client should receive X-Intercept-Test header", clientOutput.contains("X-Intercept-Test: Passed\r\n"))
        assertTrue("Client should receive recalculated Content-Length", clientOutput.contains("Content-Length: ${editedPayload.size}\r\n"))
        assertTrue("Client should receive edited body", clientOutput.endsWith("{\"injected\": true}"))

        // 4. Verify HttpHistoryRepository recorded the delivered response
        val historyItem = historyRepo.history.value.find { it.id == reqItem.id }
        assertNotNull("History should record intercepted transaction", historyItem)
        assertEquals(201, historyItem?.statusCode)
        assertArrayEquals(editedPayload, historyItem?.responseBody)
        assertTrue(historyItem?.responseHeaders?.any { it.contains("X-Intercept-Test: Passed") } == true)
    }

    @Test
    fun proxyPipeline_interceptsResponseAndDrops() {
        val server = ServerSocket(0)
        val serverPort = server.localPort

        val serverThread = Thread {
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
                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nTest".toByteArray())
                out.flush()
                sock.close()
            } catch (_: Exception) {}
        }
        serverThread.start()

        val interceptMgr = InterceptManager.getInstance()
        interceptMgr.setEnabled(true)

        val clientRequest = "GET http://127.0.0.1:$serverPort/drop-me HTTP/1.1\r\nHost: 127.0.0.1:$serverPort\r\n\r\n"
        val clientIn = ByteArrayInputStream(clientRequest.toByteArray(StandardCharsets.UTF_8))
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

        var reqItem: InterceptedRequest? = null
        for (i in 0 until 50) {
            reqItem = interceptMgr.getPausedRequest(interceptMgr.pausedRequests.value.firstOrNull()?.id ?: "")
            if (reqItem != null) break
            Thread.sleep(50)
        }
        assertNotNull(reqItem)

        // Forward request with interceptResponse = true
        interceptMgr.forward(reqItem!!.id, interceptResponse = true)

        var resItem: InterceptedResponse? = null
        for (i in 0 until 50) {
            resItem = interceptMgr.getPausedResponse(interceptMgr.pausedResponses.value.firstOrNull()?.id ?: "")
            if (resItem != null) break
            Thread.sleep(50)
        }
        assertNotNull(resItem)

        // Drop the response
        interceptMgr.dropResponse(resItem!!.id)

        proxyThread.join(4000)
        serverThread.join(2000)
        server.close()

        val clientOutput = clientOut.toString(StandardCharsets.UTF_8.name())
        assertTrue("Client should receive 403 Forbidden on dropped response", clientOutput.startsWith("HTTP/1.1 403 Forbidden\r\n"))

        val historyItem = historyRepo.history.value.find { it.id == reqItem.id }
        assertNotNull(historyItem)
        assertEquals(403, historyItem?.statusCode)
        assertTrue(historyItem?.responseHeaders?.any { it.contains("X-Intercept-Status: Response Dropped") } == true)
    }

    @Test
    fun tlsInterceptor_readResponseBody_chunkedAndEofFraming() {
        // 1. Chunked with trailers
        val chunkedWire = "4\r\nWiki\r\n5\r\npedia\r\n0\r\nChecksum: xyz\r\n\r\n"
        val chunkedIn = ByteArrayInputStream(chunkedWire.toByteArray(StandardCharsets.UTF_8))
        val (chunkedBody, chunkedTruncated) = TlsInterceptor.readResponseBody(chunkedIn, -1, isChunked = true)

        assertFalse(chunkedTruncated)
        assertNotNull(chunkedBody)
        assertEquals("Wikipedia", String(chunkedBody!!, StandardCharsets.UTF_8))

        // 2. Content-Length
        val clWire = "Fixed Length Body"
        val clIn = ByteArrayInputStream(clWire.toByteArray(StandardCharsets.UTF_8))
        val (clBody, clTruncated) = TlsInterceptor.readResponseBody(clIn, clWire.length.toLong(), isChunked = false)

        assertFalse(clTruncated)
        assertNotNull(clBody)
        assertEquals(clWire, String(clBody!!, StandardCharsets.UTF_8))

        // 3. EOF framing
        val eofWire = "Streamed until EOF"
        val eofIn = ByteArrayInputStream(eofWire.toByteArray(StandardCharsets.UTF_8))
        val (eofBody, eofTruncated) = TlsInterceptor.readResponseBody(eofIn, -1, isChunked = false)

        assertFalse(eofTruncated)
        assertNotNull(eofBody)
        assertEquals(eofWire, String(eofBody!!, StandardCharsets.UTF_8))
    }
}
