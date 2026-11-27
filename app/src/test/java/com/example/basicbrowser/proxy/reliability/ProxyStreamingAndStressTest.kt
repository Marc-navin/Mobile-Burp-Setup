package com.example.basicbrowser.proxy.reliability

import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.HttpProxyHandler
import com.example.basicbrowser.proxy.ProxyResourceManager
import com.example.basicbrowser.proxy.intercept.InterceptManager
import com.example.basicbrowser.proxy.tls.TlsInterceptor
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.Date
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class ProxyStreamingAndStressTest {

    private lateinit var interceptManager: InterceptManager
    private lateinit var historyRepo: HttpHistoryRepository
    private lateinit var testTempDir: File

    @Before
    fun setUp() {
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
        interceptManager = InterceptManager.getInstance()
        historyRepo = HttpHistoryRepository.getInstance()
        testTempDir = File(System.getProperty("java.io.tmpdir"), "abs_stage8_stress_${UUID.randomUUID()}")
        testTempDir.mkdirs()
        ProxyResourceManager.tempDir = testTempDir
        historyRepo.setTempFilesDir(testTempDir)
    }

    @After
    fun tearDown() {
        interceptManager.releaseAll("test_teardown")
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
        ProxyResourceManager.closeAllUpstreamSockets()
        ProxyResourceManager.cleanupOrphanedTempFiles(listOf(testTempDir))
        ProxyResourceManager.tempDir = null
        testTempDir.deleteRecursively()
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun usedHeapBytes(): Long {
        System.gc()
        Thread.sleep(30)
        System.gc()
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }

    private fun countAbsTempFiles(): Int {
        return testTempDir.listFiles()?.count {
            it.isFile && it.name.startsWith("abs_") && it.name.endsWith(".tmp")
        } ?: 0
    }

    private fun readLine(ins: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = ins.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') sb.deleteCharAt(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }

    private data class StreamStats(
        val statusCode: Int,
        val bytesReceived: Long,
        val sha256: ByteArray,
        val throughputMbPerSec: Double,
        val heapDeltaBytes: Long
    )

    private fun readHeadersAndHashBody(
        ins: InputStream,
        throttleMsPerChunk: Long = 0L
    ): Triple<Int, Long, ByteArray> {
        val statusLine = readLine(ins) ?: throw IOException("Premature EOF on status line")
        val code = statusLine.split(" ", limit = 3).getOrNull(1)?.toIntOrNull() ?: 0
        var contentLength = -1L
        while (true) {
            val h = readLine(ins) ?: throw IOException("Premature EOF reading headers")
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = h.substringAfter(":").trim().toLongOrNull() ?: -1L
            }
        }
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16384)
        var remaining = contentLength
        var total = 0L
        while (remaining != 0L) {
            val toRead = if (remaining > 0) minOf(remaining, buf.size.toLong()).toInt() else buf.size
            val r = ins.read(buf, 0, toRead)
            if (r == -1) {
                if (contentLength > 0 && total < contentLength) {
                    throw IOException("Truncated body: expected $contentLength, got $total")
                }
                break
            }
            md.update(buf, 0, r)
            total += r
            if (remaining > 0) remaining -= r
            if (throttleMsPerChunk > 0L) Thread.sleep(throttleMsPerChunk)
        }
        return Triple(code, total, md.digest())
    }

    private fun runLargeHttpStreamTest(sizeBytes: Long): StreamStats {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val port = server.localPort
        val expectedDigestFuture = CompletableFuture<ByteArray>()

        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val ins = sock.getInputStream()
                    while (true) {
                        val l = readLine(ins) ?: break
                        if (l.isEmpty()) break
                    }
                    val outs = sock.getOutputStream()
                    outs.write(
                        "HTTP/1.1 200 OK\r\nContent-Length: $sizeBytes\r\nConnection: close\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII)
                    )
                    val chunk = ByteArray(16384) { ((it * 31 + 7) and 0xFF).toByte() }
                    val md = MessageDigest.getInstance("SHA-256")
                    var rem = sizeBytes
                    while (rem > 0) {
                        val n = minOf(rem, chunk.size.toLong()).toInt()
                        outs.write(chunk, 0, n)
                        md.update(chunk, 0, n)
                        rem -= n
                    }
                    outs.flush()
                    expectedDigestFuture.complete(md.digest())
                }
            } catch (e: Exception) {
                expectedDigestFuture.completeExceptionally(e)
            }
        }
        serverThread.start()

        val clientListener = ServerSocket(0)
        val clientSocket = Socket("127.0.0.1", clientListener.localPort)
        val proxyClientSocket = clientListener.accept()
        clientListener.close()

        val heapBefore = usedHeapBytes()
        val startNs = System.nanoTime()

        val proxyThread = Thread {
            HttpProxyHandler(proxyClientSocket).handle()
        }
        proxyThread.start()

        val clientOut = clientSocket.getOutputStream()
        clientOut.write(
            "GET http://127.0.0.1:$port/stream HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                .toByteArray(StandardCharsets.US_ASCII)
        )
        clientOut.flush()

        val (status, total, actualDigest) = readHeadersAndHashBody(BufferedInputStream(clientSocket.getInputStream()))
        val elapsedSec = maxOf(0.001, (System.nanoTime() - startNs) / 1_000_000_000.0)
        val heapAfter = usedHeapBytes()

        clientSocket.close()
        serverThread.join(15_000)
        proxyThread.join(15_000)
        server.close()

        val expectedDigest = expectedDigestFuture.get(5, TimeUnit.SECONDS)
        assertArrayEquals("SHA-256 mismatch for HTTP $sizeBytes bytes", expectedDigest, actualDigest)

        val throughputMbPerSec = (total / (1024.0 * 1024.0)) / elapsedSec
        val heapDelta = maxOf(0L, heapAfter - heapBefore)
        println(
            "[Stage8 Benchmark] HTTP stream ${sizeBytes / (1024 * 1024)} MB: " +
                "${"%.2f".format(throughputMbPerSec)} MB/s, heapDelta=${heapDelta / (1024 * 1024)} MB"
        )
        return StreamStats(status, total, actualDigest, throughputMbPerSec, heapDelta)
    }

    private fun runLargeHttpsStreamTest(sizeBytes: Long): StreamStats {
        interceptManager.setEnabled(false)
        val (serverCtx, clientCtx) = createTestSslContexts()

        val upstreamListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamListener.localPort
        val upstreamServerSockFuture = CompletableFuture<SSLSocket>()
        Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamServerSockFuture.complete(s)
            } catch (e: Exception) {
                upstreamServerSockFuture.completeExceptionally(e)
            }
        }.start()

        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort
        val proxyBrowserSockFuture = CompletableFuture<SSLSocket>()
        Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                proxyBrowserSockFuture.complete(s)
            } catch (e: Exception) {
                proxyBrowserSockFuture.completeExceptionally(e)
            }
        }.start()

        val browserClientSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserClientSocket.startHandshake()
        val proxyBrowserSocket = proxyBrowserSockFuture.get(5, TimeUnit.SECONDS)
        proxyBrowserListener.close()

        val proxyUpstreamSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        proxyUpstreamSocket.startHandshake()
        val upstreamServerSocket = upstreamServerSockFuture.get(5, TimeUnit.SECONDS)
        upstreamListener.close()

        val expectedDigestFuture = CompletableFuture<ByteArray>()
        val upstreamThread = Thread {
            try {
                val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
                while (true) {
                    val l = readLine(uIn) ?: break
                    if (l.isEmpty()) break
                }
                val uOut = upstreamServerSocket.getOutputStream()
                uOut.write(
                    "HTTP/1.1 200 OK\r\nContent-Length: $sizeBytes\r\nConnection: close\r\n\r\n"
                        .toByteArray(StandardCharsets.US_ASCII)
                )
                val chunk = ByteArray(16384) { ((it * 17 + 3) and 0xFF).toByte() }
                val md = MessageDigest.getInstance("SHA-256")
                var rem = sizeBytes
                while (rem > 0) {
                    val n = minOf(rem, chunk.size.toLong()).toInt()
                    uOut.write(chunk, 0, n)
                    md.update(chunk, 0, n)
                    rem -= n
                }
                uOut.flush()
                expectedDigestFuture.complete(md.digest())
            } catch (e: Exception) {
                expectedDigestFuture.completeExceptionally(e)
            }
        }
        upstreamThread.start()

        val heapBefore = usedHeapBytes()
        val startNs = System.nanoTime()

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
                try { proxyBrowserSocket.close() } catch (_: Exception) {}
                try { proxyUpstreamSocket.close() } catch (_: Exception) {}
            }
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        bOut.write("GET /tls-stream HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val (status, total, actualDigest) = readHeadersAndHashBody(BufferedInputStream(browserClientSocket.getInputStream()))
        val elapsedSec = maxOf(0.001, (System.nanoTime() - startNs) / 1_000_000_000.0)
        val heapAfter = usedHeapBytes()

        browserClientSocket.close()
        upstreamServerSocket.close()
        upstreamThread.join(15_000)
        relayThread.join(15_000)

        val expectedDigest = expectedDigestFuture.get(5, TimeUnit.SECONDS)
        assertArrayEquals("SHA-256 mismatch for HTTPS $sizeBytes bytes", expectedDigest, actualDigest)

        val throughputMbPerSec = (total / (1024.0 * 1024.0)) / elapsedSec
        val heapDelta = maxOf(0L, heapAfter - heapBefore)
        println(
            "[Stage8 Benchmark] HTTPS stream ${sizeBytes / (1024 * 1024)} MB: " +
                "${"%.2f".format(throughputMbPerSec)} MB/s, heapDelta=${heapDelta / (1024 * 1024)} MB"
        )
        return StreamStats(status, total, actualDigest, throughputMbPerSec, heapDelta)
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

    // =========================================================================
    // Tests: 10 MB, 50 MB, 100 MB Streaming (HTTP & HTTPS)
    // =========================================================================

    @Test
    fun httpStreaming_10Mb_50Mb_100Mb_boundedHeapAndFullIntegrity() {
        val s10 = runLargeHttpStreamTest(10L * 1024 * 1024)
        assertEquals(200, s10.statusCode)
        assertEquals(10L * 1024 * 1024, s10.bytesReceived)
        assertTrue("10MB heap delta too large: ${s10.heapDeltaBytes}", s10.heapDeltaBytes < 12L * 1024 * 1024)

        val s50 = runLargeHttpStreamTest(50L * 1024 * 1024)
        assertEquals(200, s50.statusCode)
        assertEquals(50L * 1024 * 1024, s50.bytesReceived)
        assertTrue("50MB heap delta too large: ${s50.heapDeltaBytes}", s50.heapDeltaBytes < 16L * 1024 * 1024)

        val s100 = runLargeHttpStreamTest(100L * 1024 * 1024)
        assertEquals(200, s100.statusCode)
        assertEquals(100L * 1024 * 1024, s100.bytesReceived)
        assertTrue("100MB heap delta too large: ${s100.heapDeltaBytes}", s100.heapDeltaBytes < 16L * 1024 * 1024)

        assertEquals(0, countAbsTempFiles())
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
    }

    @Test
    fun httpsStreaming_10Mb_50Mb_100Mb_boundedHeapAndFullIntegrity() {
        val s10 = runLargeHttpsStreamTest(10L * 1024 * 1024)
        assertEquals(200, s10.statusCode)
        assertEquals(10L * 1024 * 1024, s10.bytesReceived)
        assertTrue("TLS 10MB heap delta too large: ${s10.heapDeltaBytes}", s10.heapDeltaBytes < 16L * 1024 * 1024)

        val s50 = runLargeHttpsStreamTest(50L * 1024 * 1024)
        assertEquals(200, s50.statusCode)
        assertEquals(50L * 1024 * 1024, s50.bytesReceived)
        assertTrue("TLS 50MB heap delta too large: ${s50.heapDeltaBytes}", s50.heapDeltaBytes < 16L * 1024 * 1024)

        val s100 = runLargeHttpsStreamTest(100L * 1024 * 1024)
        assertEquals(200, s100.statusCode)
        assertEquals(100L * 1024 * 1024, s100.bytesReceived)
        assertTrue("TLS 100MB heap delta too large: ${s100.heapDeltaBytes}", s100.heapDeltaBytes < 16L * 1024 * 1024)

        assertEquals(0, countAbsTempFiles())
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
    }

    @Test
    fun interceptedLargeResponse_12Mb_spoolsToTempFileAndCleansUpAfterForward() {
        interceptManager.setEnabled(true)
        val totalSize = 12L * 1024 * 1024
        val server = ServerSocket(0)
        val port = server.localPort
        val expectedDigestFuture = CompletableFuture<ByteArray>()

        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val ins = sock.getInputStream()
                    while (true) {
                        val l = readLine(ins) ?: break
                        if (l.isEmpty()) break
                    }
                    val outs = sock.getOutputStream()
                    outs.write(
                        "HTTP/1.1 200 OK\r\nContent-Length: $totalSize\r\nConnection: close\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII)
                    )
                    val chunk = ByteArray(16384) { ((it * 13 + 5) and 0xFF).toByte() }
                    val md = MessageDigest.getInstance("SHA-256")
                    var rem = totalSize
                    while (rem > 0) {
                        val n = minOf(rem, chunk.size.toLong()).toInt()
                        outs.write(chunk, 0, n)
                        md.update(chunk, 0, n)
                        rem -= n
                    }
                    outs.flush()
                    expectedDigestFuture.complete(md.digest())
                }
            } catch (e: Exception) {
                expectedDigestFuture.completeExceptionally(e)
            }
        }
        serverThread.start()

        val interceptThread = Thread {
            for (i in 0 until 100) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(30)
            }
            for (i in 0 until 200) {
                val pausedRes = interceptManager.pausedResponses.value.firstOrNull()
                if (pausedRes != null) {
                    assertTrue("Spooled response must be marked truncated for display", pausedRes.originalResponse.isBodyTruncated)
                    assertEquals(1024 * 1024, pausedRes.originalResponse.body?.size)
                    interceptManager.forwardResponse(pausedRes.id, pausedRes.originalResponse)
                    break
                }
                Thread.sleep(30)
            }
        }
        interceptThread.start()

        val clientListener = ServerSocket(0)
        val clientSocket = Socket("127.0.0.1", clientListener.localPort)
        val proxyClientSocket = clientListener.accept()
        clientListener.close()

        val proxyThread = Thread { HttpProxyHandler(proxyClientSocket).handle() }
        proxyThread.start()

        val clientOut = clientSocket.getOutputStream()
        clientOut.write(
            "GET http://127.0.0.1:$port/intercept-12mb HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                .toByteArray(StandardCharsets.US_ASCII)
        )
        clientOut.flush()

        val (status, total, actualDigest) = readHeadersAndHashBody(BufferedInputStream(clientSocket.getInputStream()))
        assertEquals(200, status)
        assertEquals(totalSize, total)
        assertArrayEquals(expectedDigestFuture.get(5, TimeUnit.SECONDS), actualDigest)

        clientSocket.close()
        interceptThread.join(5_000)
        serverThread.join(5_000)
        proxyThread.join(5_000)
        server.close()

        assertEquals("Temp spool file must be deleted after forward", 0, countAbsTempFiles())
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
    }

    // =========================================================================
    // Tests: Slow Peers & Backpressure
    // =========================================================================

    @Test
    fun slowUpstreamAndSlowClient_backpressureWorksWithoutTimeoutOrOom() {
        interceptManager.setEnabled(false)
        val payloadSize = 512 * 1024L // 512 KB transferred slowly in throttled writes/reads
        val server = ServerSocket(0)
        val port = server.localPort
        val expectedDigestFuture = CompletableFuture<ByteArray>()

        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val ins = sock.getInputStream()
                    while (true) {
                        val l = readLine(ins) ?: break
                        if (l.isEmpty()) break
                    }
                    val outs = sock.getOutputStream()
                    outs.write(
                        "HTTP/1.1 200 OK\r\nContent-Length: $payloadSize\r\nConnection: close\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII)
                    )
                    val chunk = ByteArray(16384) { ((it * 7 + 1) and 0xFF).toByte() }
                    val md = MessageDigest.getInstance("SHA-256")
                    var rem = payloadSize
                    while (rem > 0) {
                        val n = minOf(rem, chunk.size.toLong()).toInt()
                        outs.write(chunk, 0, n)
                        outs.flush()
                        md.update(chunk, 0, n)
                        rem -= n
                        Thread.sleep(5)
                    }
                    expectedDigestFuture.complete(md.digest())
                }
            } catch (e: Exception) {
                expectedDigestFuture.completeExceptionally(e)
            }
        }
        serverThread.start()

        val clientListener = ServerSocket(0)
        val clientSocket = Socket("127.0.0.1", clientListener.localPort)
        val proxyClientSocket = clientListener.accept()
        clientListener.close()

        val proxyThread = Thread { HttpProxyHandler(proxyClientSocket).handle() }
        proxyThread.start()

        clientSocket.getOutputStream().apply {
            write(
                "GET http://127.0.0.1:$port/slow HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII)
            )
            flush()
        }

        val (status, total, actualDigest) = readHeadersAndHashBody(
            BufferedInputStream(clientSocket.getInputStream()),
            throttleMsPerChunk = 5L
        )
        assertEquals(200, status)
        assertEquals(payloadSize, total)
        assertArrayEquals(expectedDigestFuture.get(5, TimeUnit.SECONDS), actualDigest)

        clientSocket.close()
        serverThread.join(10_000)
        proxyThread.join(10_000)
        server.close()
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
    }

    // =========================================================================
    // Tests: Mid-Stream Disconnects & Timeouts
    // =========================================================================

    @Test
    fun midStreamClientDisconnect_abortsUpstreamAndCleansUpResources() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val port = server.localPort
        val upstreamSawDisconnect = CountDownLatch(1)

        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val ins = sock.getInputStream()
                    while (true) {
                        val l = readLine(ins) ?: break
                        if (l.isEmpty()) break
                    }
                    val outs = sock.getOutputStream()
                    val totalSize = 50L * 1024 * 1024
                    outs.write(
                        "HTTP/1.1 200 OK\r\nContent-Length: $totalSize\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII)
                    )
                    val chunk = ByteArray(16384) { 0x41 }
                    var rem = totalSize
                    while (rem > 0) {
                        val n = minOf(rem, chunk.size.toLong()).toInt()
                        outs.write(chunk, 0, n)
                        outs.flush()
                        rem -= n
                        Thread.sleep(2)
                    }
                }
            } catch (_: IOException) {
                // Expected broken pipe / reset once proxy closes upstream after client abort
                upstreamSawDisconnect.countDown()
            }
        }
        serverThread.start()

        val clientListener = ServerSocket(0)
        val clientSocket = Socket("127.0.0.1", clientListener.localPort)
        val proxyClientSocket = clientListener.accept()
        clientListener.close()

        val proxyThread = Thread { HttpProxyHandler(proxyClientSocket).handle() }
        proxyThread.start()

        clientSocket.getOutputStream().apply {
            write(
                "GET http://127.0.0.1:$port/abort HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII)
            )
            flush()
        }

        // Read headers + first ~128 KB, then abruptly close client socket mid-download
        val clientIn = BufferedInputStream(clientSocket.getInputStream())
        val statusLine = readLine(clientIn)
        assertTrue(statusLine?.contains("200") == true)
        while (true) {
            val h = readLine(clientIn) ?: break
            if (h.isEmpty()) break
        }
        val buf = ByteArray(16384)
        for (i in 0 until 8) {
            clientIn.read(buf)
        }
        clientSocket.close()

        assertTrue(
            "Upstream must observe disconnect promptly after client closes",
            upstreamSawDisconnect.await(5, TimeUnit.SECONDS)
        )
        proxyThread.join(5_000)
        assertFalse("Proxy worker thread must exit cleanly", proxyThread.isAlive)
        server.close()

        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
        assertEquals(0, countAbsTempFiles())
    }

    @Test
    fun midStreamUpstreamDisconnect_interceptedReturns502AndDeletesTempFile() {
        interceptManager.setEnabled(true)
        val server = ServerSocket(0)
        val port = server.localPort

        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val ins = sock.getInputStream()
                    while (true) {
                        val l = readLine(ins) ?: break
                        if (l.isEmpty()) break
                    }
                    val outs = sock.getOutputStream()
                    // Promise 5 MB (>1 MB so temp file is created) then disconnect after 2 MB!
                    val declared = 5L * 1024 * 1024
                    outs.write(
                        "HTTP/1.1 200 OK\r\nContent-Length: $declared\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII)
                    )
                    val chunk = ByteArray(16384) { 0x42 }
                    for (i in 0 until 128) { // 2 MB
                        outs.write(chunk)
                    }
                    outs.flush()
                    sock.close()
                }
            } catch (_: Exception) {}
        }
        serverThread.start()

        val interceptThread = Thread {
            for (i in 0 until 100) {
                val pausedReq = interceptManager.pausedRequests.value.firstOrNull()
                if (pausedReq != null) {
                    interceptManager.forward(pausedReq.id, pausedReq.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(20)
            }
        }
        interceptThread.start()

        val clientListener = ServerSocket(0)
        val clientSocket = Socket("127.0.0.1", clientListener.localPort)
        val proxyClientSocket = clientListener.accept()
        clientListener.close()

        val proxyThread = Thread { HttpProxyHandler(proxyClientSocket).handle() }
        proxyThread.start()

        clientSocket.getOutputStream().apply {
            write(
                "GET http://127.0.0.1:$port/upstream-cut HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII)
            )
            flush()
        }

        val statusLine = readLine(clientSocket.getInputStream())
        assertTrue("Expected 502 Bad Gateway when upstream cuts off before headers sent, got: $statusLine", statusLine?.startsWith("HTTP/1.1 502") == true)

        clientSocket.close()
        interceptThread.join(3_000)
        serverThread.join(3_000)
        proxyThread.join(3_000)
        server.close()

        assertEquals("Spooled temp file must be deleted when upstream disconnects mid-body", 0, countAbsTempFiles())
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
    }

    @Test
    fun midStreamUpstreamDisconnect_streamingChunkedAbortsCleanlyWithoutFakeEof() {
        interceptManager.setEnabled(false)
        val server = ServerSocket(0)
        val port = server.localPort

        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    val ins = sock.getInputStream()
                    while (true) {
                        val l = readLine(ins) ?: break
                        if (l.isEmpty()) break
                    }
                    val outs = sock.getOutputStream()
                    outs.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    outs.write("5\r\nHello\r\n10\r\nTruncatedChunk".toByteArray(StandardCharsets.US_ASCII))
                    outs.flush()
                    sock.close() // Truncate mid-chunk!
                }
            } catch (_: Exception) {}
        }
        serverThread.start()

        val clientListener = ServerSocket(0)
        val clientSocket = Socket("127.0.0.1", clientListener.localPort)
        val proxyClientSocket = clientListener.accept()
        clientListener.close()

        val proxyThread = Thread { HttpProxyHandler(proxyClientSocket).handle() }
        proxyThread.start()

        clientSocket.getOutputStream().apply {
            write(
                "GET http://127.0.0.1:$port/chunk-cut HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII)
            )
            flush()
        }

        val clientIn = clientSocket.getInputStream()
        val raw = clientIn.readBytes()
        val rawStr = String(raw, StandardCharsets.US_ASCII)
        assertTrue(rawStr.startsWith("HTTP/1.1 200 OK"))
        assertFalse("Must NOT synthesize a terminating 0\\r\\n\\r\\n chunk on truncated upstream", rawStr.endsWith("0\r\n\r\n"))

        clientSocket.close()
        serverThread.join(3_000)
        proxyThread.join(3_000)
        server.close()
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
    }

    @Test
    fun readTimeoutHandling_stalledUpstreamUnblocksCleanlyAndClosesSockets() {
        interceptManager.setEnabled(false)
        val clientListener = ServerSocket(0)
        val clientSocket = Socket("127.0.0.1", clientListener.localPort)
        val proxyClientSocket = clientListener.accept()
        clientListener.close()

        val closedUpstream = AtomicBoolean(false)
        val stalledTlsUpstream = object : Socket() {
            override fun setSoTimeout(timeout: Int) {}
            override fun close() {
                closedUpstream.set(true)
            }
            override fun isClosed(): Boolean = closedUpstream.get()
        }

        // Emulate upstream stall triggering SocketTimeoutException in TlsInterceptor.relayLoop
        val browserOut = proxyClientSocket.getOutputStream()
        val stalledUpstreamIn = BufferedInputStream(object : InputStream() {
            override fun read(): Int {
                throw SocketTimeoutException("Simulated upstream read timeout")
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                throw SocketTimeoutException("Simulated upstream read timeout")
            }
        })
        val noopUpstreamOut = ByteArrayOutputStream()

        val relayThread = Thread {
            try {
                TlsInterceptor.relayLoop(
                    browserSocket = proxyClientSocket,
                    upstreamSocket = stalledTlsUpstream,
                    browserIn = BufferedInputStream(proxyClientSocket.getInputStream()),
                    browserOut = browserOut,
                    upstreamIn = stalledUpstreamIn,
                    upstreamOut = noopUpstreamOut,
                    hostname = "stalled.example.com"
                )
            } catch (_: SocketTimeoutException) {
                // Expected timeout propagation out of relayLoop -> intercept() closes sockets in finally
                try { stalledTlsUpstream.close() } catch (_: Exception) {}
                try { proxyClientSocket.close() } catch (_: Exception) {}
            }
        }
        relayThread.start()

        clientSocket.getOutputStream().apply {
            write("GET /stalled HTTP/1.1\r\nHost: stalled.example.com\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            flush()
        }

        relayThread.join(3_000)
        assertFalse("Worker must terminate cleanly on SocketTimeoutException", relayThread.isAlive)
        assertTrue("Stalled upstream socket must be closed", closedUpstream.get())

        clientSocket.close()
        assertEquals(0, countAbsTempFiles())
    }
}
