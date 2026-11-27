package com.example.basicbrowser.proxy.security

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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.nio.charset.StandardCharsets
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

class TlsResponseHardeningTest {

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

    private fun parseResponse(ins: InputStream): ParsedResponse {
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
    fun tls_malformedStatusLine_returns502BadGateway() {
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
            } catch (_: Exception) {}
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        // Browser sends request
        bOut.write("GET /malformed-status HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val reqLine = readLineFromStream(uIn)
        assertEquals("GET /malformed-status HTTP/1.1", reqLine)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        // Upstream sends malformed status line
        uOut.write("HTTP/2.0 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        val resp = parseResponse(bIn)
        assertEquals("Must return 502 Bad Gateway to browser on invalid HTTP version", 502, resp.statusCode)
        assertTrue(resp.headers["connection"]?.contains("close") == true)

        browserClientSocket.close()
        upstreamServerSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
        relayThread.join(3000)
    }

    @Test
    fun tls_whitespaceBeforeColon_returns502BadGateway() {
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
            } catch (_: Exception) {}
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        bOut.write("GET /whitespace-header HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val reqLine = readLineFromStream(uIn)
        assertEquals("GET /whitespace-header HTTP/1.1", reqLine)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        // Upstream sends header with whitespace before colon
        uOut.write("HTTP/1.1 200 OK\r\nContent-Length : 10\r\n\r\n0123456789".toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        val resp = parseResponse(bIn)
        assertEquals("Must return 502 Bad Gateway to browser on whitespace before colon", 502, resp.statusCode)

        browserClientSocket.close()
        upstreamServerSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
        relayThread.join(3000)
    }

    @Test
    fun tls_duplicateIdenticalContentLength_deduplicatedCleanly() {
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
            } catch (_: Exception) {}
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        val body = "TlsDuplicateCLPayload".toByteArray(StandardCharsets.UTF_8)
        bOut.write("GET /dedup HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val reqLine = readLineFromStream(uIn)
        assertEquals("GET /dedup HTTP/1.1", reqLine)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        // Upstream sends duplicate Content-Length headers
        uOut.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.write(body)
        uOut.flush()

        val resp = parseResponse(bIn)
        assertEquals(200, resp.statusCode)
        val clCount = resp.rawHeaders.count { it.startsWith("Content-Length:", ignoreCase = true) }
        assertEquals("Duplicate identical Content-Length headers must be deduplicated to 1", 1, clCount)
        assertEquals(body.size.toString(), resp.headers["content-length"])
        assertEquals("TlsDuplicateCLPayload", String(resp.body, StandardCharsets.UTF_8))

        browserClientSocket.close()
        upstreamServerSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
        relayThread.join(3000)
    }

    @Test
    fun tls_chunkedWithContentLength_stripsContentLengthAndForcesClose() {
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
            } catch (_: Exception) {}
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        bOut.write("GET /cl-te HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val reqLine = readLineFromStream(uIn)
        assertEquals("GET /cl-te HTTP/1.1", reqLine)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        // Server sends both Transfer-Encoding: chunked and Content-Length: 100
        val wireChunk = "4\r\nWiki\r\n0\r\n\r\n"
        uOut.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 100\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        uOut.write(wireChunk.toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        val resp = parseResponse(bIn)
        assertEquals(200, resp.statusCode)
        assertFalse("Content-Length must be stripped per RFC 9112 §6.3", resp.headers.containsKey("content-length"))
        assertTrue("Transfer-Encoding: chunked must be present", resp.headers["transfer-encoding"]?.contains("chunked") == true)
        assertEquals("Wiki", String(resp.body, StandardCharsets.UTF_8))

        browserClientSocket.close()
        upstreamServerSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
        relayThread.join(3000)
    }

    @Test
    fun tls_trailingBytesOnPersistentConnection_closesTlsConnection() {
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
            } catch (_: Exception) {}
        }
        relayThread.start()

        val bOut = browserClientSocket.getOutputStream()
        val bIn = BufferedInputStream(browserClientSocket.getInputStream())
        val uIn = BufferedInputStream(upstreamServerSocket.getInputStream())
        val uOut = upstreamServerSocket.getOutputStream()

        bOut.write("GET /trailing HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        bOut.flush()

        val reqLine = readLineFromStream(uIn)
        assertEquals("GET /trailing HTTP/1.1", reqLine)
        while (true) {
            val h = readLineFromStream(uIn) ?: break
            if (h.isEmpty()) break
        }

        // Upstream sends 200 with Content-Length: 5, followed by unexpected trailing bytes
        uOut.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nHelloEXTRA_POISON".toByteArray(StandardCharsets.US_ASCII))
        uOut.flush()

        val resp = parseResponse(bIn)
        assertEquals(200, resp.statusCode)
        assertEquals("Hello", String(resp.body, StandardCharsets.UTF_8))

        // Relay loop should terminate and close connection due to trailing bytes
        relayThread.join(3000)
        assertFalse("Relay thread must have exited due to upstream trailing bytes", relayThread.isAlive)

        browserClientSocket.close()
        upstreamServerSocket.close()
        proxyBrowserSocket.close()
        proxyUpstreamSocket.close()
    }
}
