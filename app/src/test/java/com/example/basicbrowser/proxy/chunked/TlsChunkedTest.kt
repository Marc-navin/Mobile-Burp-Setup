package com.example.basicbrowser.proxy.chunked

import com.example.basicbrowser.data.repository.HttpHistoryRepository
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.MessageDigest
import java.util.Date
import java.util.Random
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class TlsChunkedTest {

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
    // 1. Client Request Validation in TLS Pipeline (RFC 9112 §6.3)
    // -------------------------------------------------------------------------

    @Test
    fun relayLoop_clientRequest_conflictingContentLengthAndTransferEncoding_rejectedWith400() {
        val req = "POST /api HTTP/1.1\r\n" +
            "Host: secure.example.com\r\n" +
            "Content-Length: 15\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            "f\r\nconflicting req\r\n0\r\n\r\n"

        val browserIn = BufferedInputStream(ByteArrayInputStream(req.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()
        val upstreamIn = BufferedInputStream(ByteArrayInputStream(ByteArray(0)))
        val upstreamOut = ByteArrayOutputStream()

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "secure.example.com"
        )

        val clientOutput = String(browserOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Must return 400 Bad Request", clientOutput.startsWith("HTTP/1.1 400 Bad Request"))
        assertTrue("Error message must mention conflicting headers", clientOutput.contains("Conflicting Content-Length and Transfer-Encoding"))
        assertEquals("Upstream must receive nothing", 0, upstreamOut.size())
    }

    @Test
    fun relayLoop_clientRequest_nonFinalChunked_rejectedWith400() {
        val req = "POST /api HTTP/1.1\r\n" +
            "Host: secure.example.com\r\n" +
            "Transfer-Encoding: chunked, gzip\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            "b\r\nhello world\r\n0\r\n\r\n"

        val browserIn = BufferedInputStream(ByteArrayInputStream(req.toByteArray(StandardCharsets.US_ASCII)))
        val browserOut = ByteArrayOutputStream()
        val upstreamIn = BufferedInputStream(ByteArrayInputStream(ByteArray(0)))
        val upstreamOut = ByteArrayOutputStream()

        TlsInterceptor.relayLoop(
            browserSocket = Socket(),
            upstreamSocket = Socket(),
            browserIn = browserIn,
            browserOut = browserOut,
            upstreamIn = upstreamIn,
            upstreamOut = upstreamOut,
            hostname = "secure.example.com"
        )

        val clientOutput = String(browserOut.toByteArray(), StandardCharsets.US_ASCII)
        assertTrue("Must return 400 Bad Request", clientOutput.startsWith("HTTP/1.1 400 Bad Request"))
        assertTrue("Error message must indicate chunked must be final", clientOutput.contains("chunked must be the final coding"))
        assertEquals("Upstream must receive nothing", 0, upstreamOut.size())
    }

    // -------------------------------------------------------------------------
    // 2. Real SSLSocket Tests: Precedence, Interception, and Large Streaming
    // -------------------------------------------------------------------------

    @Test
    fun realSslSocket_upstreamResponse_bothContentLengthAndChunked_prefersChunkedAndStripsContentLength() {
        interceptManager.setEnabled(false)
        val session = createRealTlsRelaySession()

        val bOut = session.browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
        val uOut = session.upstreamServerSocket.getOutputStream()

        // 1. Client sends request
        bOut.write("GET /chunked-test HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        // Upstream reads request
        while (true) {
            val line = readLineFromStream(uIn) ?: break
            if (line.isEmpty()) break
        }

        // Upstream sends response with both Transfer-Encoding: chunked and stale Content-Length
        val respWire = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: 9999\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            "5;ext=foo\r\nHello\r\n6 ;bws=1\r\n World\r\n0\r\nX-Trailer: verified\r\n\r\n"

        uOut.write(respWire.toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        val parsed = parseHttpResponse(bIn)
        assertEquals(200, parsed.statusCode)
        assertTrue("Transfer-Encoding: chunked must be preserved", parsed.headers.containsKey("transfer-encoding"))
        assertFalse("Content-Length must be stripped per RFC 9112 Section 6.3", parsed.headers.containsKey("content-length"))

        val wireBody = String(parsed.rawBody, StandardCharsets.US_ASCII)
        assertTrue(wireBody.contains("5;ext=foo\r\nHello\r\n"))
        assertTrue(wireBody.contains("6 ;bws=1\r\n World\r\n"))
        assertTrue(wireBody.contains("X-Trailer: verified\r\n"))

        session.close()
    }

    @Test
    fun realSslSocket_interceptedChunkedResponse_unmodified_preservesWireFraming() {
        interceptManager.setEnabled(true)
        val session = createRealTlsRelaySession()

        val bOut = session.browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
        val uOut = session.upstreamServerSocket.getOutputStream()

        val interceptWorker = Thread {
            for (i in 0 until 50) {
                val req = interceptManager.pausedRequests.value.firstOrNull()
                if (req != null) {
                    interceptManager.forward(req.id, req.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }

            for (i in 0 until 50) {
                val res = interceptManager.pausedResponses.value.firstOrNull()
                if (res != null) {
                    interceptManager.forwardResponse(res.id, res.originalResponse)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptWorker.start()

        bOut.write("GET /secure-chunked HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        while (true) {
            val line = readLineFromStream(uIn) ?: break
            if (line.isEmpty()) break
        }

        val respWire = "HTTP/1.1 200 OK\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            "b;ext=tls\r\nhello world\r\n0\r\nTLS-Trailer: true\r\n\r\n"

        uOut.write(respWire.toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        interceptWorker.join(4000)

        val parsed = parseHttpResponse(bIn)
        assertEquals(200, parsed.statusCode)
        assertTrue(parsed.headers.containsKey("transfer-encoding"))
        assertFalse(parsed.headers.containsKey("content-length"))

        val wireBody = String(parsed.rawBody, StandardCharsets.US_ASCII)
        assertTrue("Exact wire framing must be preserved", wireBody.contains("b;ext=tls\r\nhello world\r\n0\r\nTLS-Trailer: true\r\n\r\n"))

        session.close()
    }

    @Test
    fun realSslSocket_interceptedChunkedResponse_bodyModified_normalizesToContentLengthAndStripsTrailer() {
        interceptManager.setEnabled(true)
        val session = createRealTlsRelaySession()

        val bOut = session.browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
        val uOut = session.upstreamServerSocket.getOutputStream()

        val modifiedBody = "MODIFIED HTTPS BODY".toByteArray(StandardCharsets.UTF_8)
        val interceptWorker = Thread {
            for (i in 0 until 50) {
                val req = interceptManager.pausedRequests.value.firstOrNull()
                if (req != null) {
                    interceptManager.forward(req.id, req.originalRequest, interceptResponse = true)
                    break
                }
                Thread.sleep(50)
            }

            for (i in 0 until 50) {
                val res = interceptManager.pausedResponses.value.firstOrNull()
                if (res != null) {
                    val modRes = res.originalResponse.copy(body = modifiedBody)
                    interceptManager.forwardResponse(res.id, modRes)
                    break
                }
                Thread.sleep(50)
            }
        }
        interceptWorker.start()

        bOut.write("GET /modify-test HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        while (true) {
            val line = readLineFromStream(uIn) ?: break
            if (line.isEmpty()) break
        }

        val respWire = "HTTP/1.1 200 OK\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Trailer: X-Checksum\r\n" +
            "Connection: close\r\n" +
            "\r\n" +
            "5\r\nhello\r\n0\r\nX-Checksum: xyz\r\n\r\n"

        uOut.write(respWire.toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        interceptWorker.join(4000)

        val parsed = parseHttpResponse(bIn)
        assertEquals(200, parsed.statusCode)
        assertFalse("Must strip Transfer-Encoding", parsed.headers.containsKey("transfer-encoding"))
        assertFalse("Must strip Trailer header", parsed.headers.containsKey("trailer"))
        assertEquals("${modifiedBody.size}", parsed.headers["content-length"])
        assertArrayEquals(modifiedBody, parsed.rawBody)

        session.close()
    }

    @Test
    fun realSslSocket_largeChunkedResponse_exceeding1Mb_streamedWithExactFidelity() {
        interceptManager.setEnabled(false)
        val session = createRealTlsRelaySession()

        val bOut = session.browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
        val uOut = session.upstreamServerSocket.getOutputStream()

        val chunkSize = 65536
        val numChunks = 20
        val totalDecodedBytes = (chunkSize * numChunks) // 1,310,720 bytes (> 1 MB)
        val testPayload = ByteArray(totalDecodedBytes)
        val rnd = Random(888)
        rnd.nextBytes(testPayload)
        val expectedDigest = MessageDigest.getInstance("SHA-256").digest(testPayload)

        bOut.write("GET /large-tls-chunked HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        while (true) {
            val line = readLineFromStream(uIn) ?: break
            if (line.isEmpty()) break
        }

        val writeError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val upstreamWriter = Thread {
            try {
                uOut.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                val hexSize = Integer.toHexString(chunkSize)
                for (i in 0 until numChunks) {
                    uOut.write("$hexSize\r\n".toByteArray(StandardCharsets.US_ASCII))
                    uOut.write(testPayload, i * chunkSize, chunkSize)
                    uOut.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                    uOut.flush()
                }
                uOut.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                uOut.flush()
            } catch (t: Throwable) {
                writeError.set(t)
            }
        }
        upstreamWriter.start()

        val parsed = parseHttpResponse(bIn)
        upstreamWriter.join(10_000)
        assertFalse("Upstream writer thread did not finish in time", upstreamWriter.isAlive)
        writeError.get()?.let { throw AssertionError("Upstream writer failed", it) }
        assertEquals(200, parsed.statusCode)

        val decodedStream = ByteArrayOutputStream()
        ChunkedTransferCodec.streamChunkedBody(
            ByteArrayInputStream(parsed.rawBody),
            ByteArrayOutputStream(),
            decodedStream,
            maxCaptureSize = 2_000_000
        )

        assertArrayEquals(
            "Large TLS chunked body SHA-256 must match exactly across stream",
            expectedDigest,
            MessageDigest.getInstance("SHA-256").digest(decodedStream.toByteArray())
        )

        session.close()
    }

    // -------------------------------------------------------------------------
    // Helper structures and SSL socket pair setup
    // -------------------------------------------------------------------------

    private class TlsRelaySession(
        val browserClientSocket: SSLSocket,
        val upstreamServerSocket: SSLSocket,
        val proxyBrowserSocket: SSLSocket,
        val proxyUpstreamSocket: SSLSocket,
        val relayThread: Thread
    ) : AutoCloseable {
        override fun close() {
            try { browserClientSocket.close() } catch (_: Exception) {}
            try { upstreamServerSocket.close() } catch (_: Exception) {}
            try { proxyBrowserSocket.close() } catch (_: Exception) {}
            try { proxyUpstreamSocket.close() } catch (_: Exception) {}
            try { relayThread.join(2000) } catch (_: Exception) {}
        }
    }

    private fun createRealTlsRelaySession(): TlsRelaySession {
        val (serverCtx, clientCtx) = cachedSslContexts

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
        browserClientSocket.soTimeout = 10_000
        browserClientSocket.startHandshake()
        val proxyBrowserSocket = proxyBrowserSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        proxyBrowserListener.close()

        val proxyUpstreamSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        proxyUpstreamSocket.startHandshake()
        val upstreamServerSocket = upstreamServerSockFuture.get(5, java.util.concurrent.TimeUnit.SECONDS)
        upstreamServerSocket.soTimeout = 10_000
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

        return TlsRelaySession(
            browserClientSocket = browserClientSocket,
            upstreamServerSocket = upstreamServerSocket,
            proxyBrowserSocket = proxyBrowserSocket,
            proxyUpstreamSocket = proxyUpstreamSocket,
            relayThread = relayThread
        )
    }

    private data class ParsedHttpResponse(
        val statusCode: Int,
        val headers: Map<String, String>,
        val rawBody: ByteArray
    )

    private fun parseHttpResponse(ins: InputStream): ParsedHttpResponse {
        val statusLine = readLineFromStream(ins) ?: throw java.io.EOFException("Empty response")
        val statusParts = statusLine.split(" ")
        val statusCode = statusParts[1].toInt()

        val headers = mutableMapOf<String, String>()
        while (true) {
            val h = readLineFromStream(ins) ?: break
            if (h.isEmpty()) break
            val colon = h.indexOf(':')
            if (colon != -1) {
                headers[h.substring(0, colon).trim().lowercase()] = h.substring(colon + 1).trim()
            }
        }

        val bodyOut = ByteArrayOutputStream()
        val isChunked = headers["transfer-encoding"]?.contains("chunked") == true
        val cl = headers["content-length"]?.toIntOrNull()

        if (cl != null && cl > 0) {
            val buf = ByteArray(cl)
            var readTotal = 0
            while (readTotal < cl) {
                val r = ins.read(buf, readTotal, cl - readTotal)
                if (r == -1) break
                readTotal += r
            }
            bodyOut.write(buf, 0, readTotal)
        } else if (isChunked) {
            while (true) {
                val sizeLine = readLineFromStream(ins) ?: break
                bodyOut.write("$sizeLine\r\n".toByteArray(Charsets.US_ASCII))
                val size = sizeLine.split(";")[0].trim().toLong(16)
                if (size == 0L) {
                    while (true) {
                        val tLine = readLineFromStream(ins) ?: break
                        bodyOut.write("$tLine\r\n".toByteArray(Charsets.US_ASCII))
                        if (tLine.isEmpty()) break
                    }
                    break
                }
                val chunk = ByteArray(size.toInt())
                var rTotal = 0
                while (rTotal < size) {
                    val r = ins.read(chunk, rTotal, size.toInt() - rTotal)
                    if (r == -1) break
                    rTotal += r
                }
                bodyOut.write(chunk, 0, rTotal)
                ins.read() // \r
                ins.read() // \n
                bodyOut.write("\r\n".toByteArray(Charsets.US_ASCII))
            }
        }
        return ParsedHttpResponse(statusCode, headers, bodyOut.toByteArray())
    }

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

    companion object {
        private val cachedSslContexts: Pair<SSLContext, SSLContext> by lazy {
            createTestSslContexts()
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
    }
}
