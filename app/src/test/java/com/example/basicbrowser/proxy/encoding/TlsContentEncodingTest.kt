package com.example.basicbrowser.proxy.encoding

import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.filter.data.TrafficFilterRepository
import com.example.basicbrowser.proxy.intercept.InterceptManager
import com.example.basicbrowser.proxy.tls.TlsInterceptor
import com.example.basicbrowser.scope.data.ScopeRepository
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.Date
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class TlsContentEncodingTest {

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

    @Test
    fun realSslSocket_untouchedGzipChunkedResponse_preservesWireAndDecodesHistory() {
        interceptManager.setEnabled(false)
        val session = createRealTlsRelaySession()
        try {
            val bOut = session.browserClientSocket.getOutputStream()
            val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
            val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
            val uOut = session.upstreamServerSocket.getOutputStream()

            val plain = "Secure HTTPS gzipped chunked payload".toByteArray(StandardCharsets.UTF_8)
            val gz = gzip(plain)

            bOut.write("GET /tls-gz HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            bOut.flush()
            while (true) {
                val line = readLine(uIn) ?: break
                if (line.isEmpty()) break
            }

            val chunkWire = ByteArrayOutputStream().apply {
                write("${Integer.toHexString(gz.size)}\r\n".toByteArray(StandardCharsets.US_ASCII))
                write(gz)
                write("\r\n0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            }.toByteArray()

            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Encoding: gzip\r\n" +
                "Transfer-Encoding: chunked\r\n" +
                "Connection: close\r\n\r\n"
            uOut.write(headers.toByteArray(StandardCharsets.US_ASCII))
            uOut.write(chunkWire)
            uOut.flush()

            val (resHeaders, resBody) = readSslHttpResponse(bIn)
            assertTrue(resHeaders.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
            assertTrue(resHeaders.any { it.equals("Transfer-Encoding: chunked", ignoreCase = true) })
            assertArrayEquals(chunkWire, resBody)

            session.relayThread.join(3000)
            val item = historyRepo.history.value.first()
            assertEquals("gzip", item.responseContentEncoding)
            assertTrue(item.responseBodyDecoded)
            assertNull(item.responseDecodingError)
            assertArrayEquals(plain, item.responseBody)
        } finally {
            session.close()
        }
    }

    @Test
    fun realSslSocket_interceptedGzipResponse_editedByUser_reencodesCleanly() {
        interceptManager.setEnabled(true)
        val session = createRealTlsRelaySession()
        try {
            val bOut = session.browserClientSocket.getOutputStream()
            val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
            val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
            val uOut = session.upstreamServerSocket.getOutputStream()

            val originalPlain = "{\"balance\":100}".toByteArray(StandardCharsets.UTF_8)
            val editedPlain = "{\"balance\":999999}".toByteArray(StandardCharsets.UTF_8)
            val gzOriginal = gzip(originalPlain)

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
                        assertTrue(res.originalResponse.isBodyDecoded)
                        assertEquals("gzip", res.originalResponse.contentEncoding)
                        interceptManager.forwardResponse(res.id, res.originalResponse.copy(body = editedPlain))
                        break
                    }
                    Thread.sleep(30)
                }
            }
            interceptWorker.start()

            bOut.write("GET /tls-edit HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            bOut.flush()
            while (true) {
                val line = readLine(uIn) ?: break
                if (line.isEmpty()) break
            }

            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Encoding: gzip\r\n" +
                "Vary: Accept-Encoding\r\n" +
                "Content-Length: ${gzOriginal.size}\r\n" +
                "Connection: close\r\n\r\n"
            uOut.write(headers.toByteArray(StandardCharsets.US_ASCII))
            uOut.write(gzOriginal)
            uOut.flush()

            interceptWorker.join(4000)

            val (resHeaders, resBody) = readSslHttpResponse(bIn)
            assertTrue(resHeaders.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
            assertTrue(resHeaders.any { it.equals("Vary: Accept-Encoding", ignoreCase = true) })
            assertTrue(resHeaders.any { it == "Content-Length: ${resBody.size}" })

            val decoded = ContentEncodingCodec.decodeForInspection(resBody, resHeaders)
            assertTrue(decoded.isDecoded)
            assertArrayEquals(editedPlain, decoded.decodedBytes)
        } finally {
            session.close()
        }
    }

    @Test
    fun realSslSocket_interceptedBrotliResponse_editedByUser_stripsContentEncoding() {
        interceptManager.setEnabled(true)
        val session = createRealTlsRelaySession()
        try {
            val bOut = session.browserClientSocket.getOutputStream()
            val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
            val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
            val uOut = session.upstreamServerSocket.getOutputStream()

            val originalPlain = "Original HTTPS Brotli".toByteArray(StandardCharsets.UTF_8)
            val editedPlain = "Modified HTTPS Plain".toByteArray(StandardCharsets.UTF_8)
            val brOriginal = brotliUncompressed(originalPlain)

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
                        interceptManager.forwardResponse(res.id, res.originalResponse.copy(body = editedPlain))
                        break
                    }
                    Thread.sleep(30)
                }
            }
            interceptWorker.start()

            bOut.write("GET /tls-br HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            bOut.flush()
            while (true) {
                val line = readLine(uIn) ?: break
                if (line.isEmpty()) break
            }

            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Encoding: br\r\n" +
                "Content-Length: ${brOriginal.size}\r\n" +
                "Connection: close\r\n\r\n"
            uOut.write(headers.toByteArray(StandardCharsets.US_ASCII))
            uOut.write(brOriginal)
            uOut.flush()

            interceptWorker.join(4000)

            val (resHeaders, resBody) = readSslHttpResponse(bIn)
            assertFalse(resHeaders.any { it.startsWith("Content-Encoding:", ignoreCase = true) })
            assertTrue(resHeaders.any { it == "Content-Length: ${editedPlain.size}" })
            assertArrayEquals(editedPlain, resBody)
        } finally {
            session.close()
        }
    }

    @Test
    fun realSslSocket_corruptGzipResponse_doesNotCrashAndReportsError() {
        interceptManager.setEnabled(false)
        val session = createRealTlsRelaySession()
        try {
            val bOut = session.browserClientSocket.getOutputStream()
            val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
            val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
            val uOut = session.upstreamServerSocket.getOutputStream()

            val corrupt = byteArrayOf(0x1F, 0x8B.toByte(), 0x00, 0x01, 0x02)

            bOut.write("GET /tls-bad-gz HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            bOut.flush()
            while (true) {
                val line = readLine(uIn) ?: break
                if (line.isEmpty()) break
            }

            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Encoding: gzip\r\n" +
                "Content-Length: ${corrupt.size}\r\n" +
                "Connection: close\r\n\r\n"
            uOut.write(headers.toByteArray(StandardCharsets.US_ASCII))
            uOut.write(corrupt)
            uOut.flush()

            val (_, resBody) = readSslHttpResponse(bIn)
            assertArrayEquals(corrupt, resBody)

            session.relayThread.join(3000)
            val item = historyRepo.history.value.first()
            assertEquals("gzip", item.responseContentEncoding)
            assertFalse(item.responseBodyDecoded)
            assertNotNull(item.responseDecodingError)
        } finally {
            session.close()
        }
    }

    @Test
    fun realSslSocket_deflateResponse_zlibWrapped_forwardedAndDecodedAccurately() {
        interceptManager.setEnabled(false)
        val session1 = createRealTlsRelaySession()
        try {
            val bOut = session1.browserClientSocket.getOutputStream()
            val bIn = BufferedInputStream(session1.browserClientSocket.getInputStream())
            val uIn = BufferedInputStream(session1.upstreamServerSocket.getInputStream())
            val uOut = session1.upstreamServerSocket.getOutputStream()

            val plainZlib = "HTTPS TLS zlib-wrapped deflate RFC 1950 payload".toByteArray(StandardCharsets.UTF_8)
            val zlibBytes = deflateZlib(plainZlib)

            bOut.write("GET /tls-zlib HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            bOut.flush()
            while (true) {
                val line = readLine(uIn) ?: break
                if (line.isEmpty()) break
            }

            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Encoding: deflate\r\n" +
                "Content-Length: ${zlibBytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            uOut.write(headers.toByteArray(StandardCharsets.US_ASCII))
            uOut.write(zlibBytes)
            uOut.flush()

            val (resHeaders, resBody) = readSslHttpResponse(bIn)
            assertTrue(resHeaders.any { it.equals("Content-Encoding: deflate", ignoreCase = true) })
            assertArrayEquals("Zlib-wrapped deflate wire bytes must be relayed verbatim over TLS", zlibBytes, resBody)

            session1.relayThread.join(3000)
            val item1 = historyRepo.history.value.first()
            assertEquals("deflate", item1.responseContentEncoding)
            assertTrue(item1.responseBodyDecoded)
            assertNull(item1.responseDecodingError)
            assertArrayEquals(plainZlib, item1.responseBody)
        } finally {
            session1.close()
        }
    }

    @Test
    fun realSslSocket_deflateResponse_rawRfc1951_forwardedAndDecodedAccurately() {
        interceptManager.setEnabled(false)
        val session2 = createRealTlsRelaySession()
        try {
            val bOut = session2.browserClientSocket.getOutputStream()
            val bIn = BufferedInputStream(session2.browserClientSocket.getInputStream())
            val uIn = BufferedInputStream(session2.upstreamServerSocket.getInputStream())
            val uOut = session2.upstreamServerSocket.getOutputStream()

            val plainRaw = "HTTPS TLS raw RFC 1951 deflate payload without zlib header".toByteArray(StandardCharsets.UTF_8)
            val rawBytes = deflateRaw(plainRaw)

            bOut.write("GET /tls-raw-deflate HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            bOut.flush()
            while (true) {
                val line = readLine(uIn) ?: break
                if (line.isEmpty()) break
            }

            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Encoding: deflate\r\n" +
                "Content-Length: ${rawBytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            uOut.write(headers.toByteArray(StandardCharsets.US_ASCII))
            uOut.write(rawBytes)
            uOut.flush()

            val (resHeaders, resBody) = readSslHttpResponse(bIn)
            assertTrue(resHeaders.any { it.equals("Content-Encoding: deflate", ignoreCase = true) })
            assertArrayEquals("Raw RFC 1951 deflate wire bytes must be relayed verbatim over TLS", rawBytes, resBody)

            session2.relayThread.join(3000)
            val item2 = historyRepo.history.value.first()
            assertEquals("deflate", item2.responseContentEncoding)
            assertTrue(item2.responseBodyDecoded)
            assertNull(item2.responseDecodingError)
            assertArrayEquals(plainRaw, item2.responseBody)
        } finally {
            session2.close()
        }
    }

    @Test
    fun realSslSocket_largeCompressedResponse_spooledToTempFile_preservesWireBytesAndBoundsDecodedInspection() {
        interceptManager.setEnabled(true)

        val random = Random(42)
        val plain = ByteArray(1024 * 1024 + 10_000)
        random.nextBytes(plain)
        val gz = gzip(plain)
        assertTrue("Compressed wire size must exceed 1 MB to trigger temp file spooling", gz.size > 1024 * 1024)

        val tempDir = File(System.getProperty("java.io.tmpdir"))
        val initialTempFiles = tempDir.listFiles { _, name -> name?.startsWith("abs_https_res_body_") == true }?.toSet() ?: emptySet()

        val session = createRealTlsRelaySession()
        try {
            val bOut = session.browserClientSocket.getOutputStream()
            val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
            val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
            val uOut = session.upstreamServerSocket.getOutputStream()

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
            }
            interceptWorker.start()

            bOut.write("GET /tls-large-gz HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            bOut.flush()
            while (true) {
                val line = readLine(uIn) ?: break
                if (line.isEmpty()) break
            }

            val readFuture = CompletableFuture.supplyAsync {
                readSslHttpResponse(bIn)
            }

            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/octet-stream\r\n" +
                "Content-Encoding: gzip\r\n" +
                "Content-Length: ${gz.size}\r\n" +
                "Connection: close\r\n\r\n"
            uOut.write(headers.toByteArray(StandardCharsets.US_ASCII))
            var written = 0
            val chunkSize = 16384
            while (written < gz.size) {
                val len = minOf(chunkSize, gz.size - written)
                uOut.write(gz, written, len)
                written += len
            }
            uOut.flush()

            interceptWorker.join(5000)

            val (resHeaders, resBody) = readFuture.get(10, TimeUnit.SECONDS)
            assertTrue(resHeaders.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
            assertEquals(gz.size, resBody.size)
            assertArrayEquals("Exact large compressed wire bytes must be forwarded over TLS", gz, resBody)

            session.relayThread.join(3000)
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

            val remainingTempFiles = tempDir.listFiles { _, name -> name?.startsWith("abs_https_res_body_") == true }?.toSet() ?: emptySet()
            val leakedFiles = remainingTempFiles - initialTempFiles
            assertTrue("All temporary response spool files must be deleted on completion, found leaked: $leakedFiles", leakedFiles.isEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun realSslSocket_unmodifiedInterceptedGzipResponse_withHeaderEdits_preservesOriginalWireBytes() {
        interceptManager.setEnabled(true)
        val session = createRealTlsRelaySession()
        try {
            val bOut = session.browserClientSocket.getOutputStream()
            val bIn = BufferedInputStream(session.browserClientSocket.getInputStream())
            val uIn = BufferedInputStream(session.upstreamServerSocket.getInputStream())
            val uOut = session.upstreamServerSocket.getOutputStream()

            val plain = "{\"status\":\"tls_ok\",\"service\":\"payments\"}".toByteArray(StandardCharsets.UTF_8)
            val gzOriginal = gzip(plain)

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
                        val updatedHeaders = res.originalResponse.headers + "X-Audit-Tls: verified-unmodified"
                        interceptManager.forwardResponse(res.id, res.originalResponse.copy(headers = updatedHeaders))
                        break
                    }
                    Thread.sleep(30)
                }
            }
            interceptWorker.start()

            bOut.write("GET /tls-unmodified-gz HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            bOut.flush()
            while (true) {
                val line = readLine(uIn) ?: break
                if (line.isEmpty()) break
            }

            val headers = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json\r\n" +
                "Content-Encoding: gzip\r\n" +
                "Vary: Accept-Encoding\r\n" +
                "Content-Length: ${gzOriginal.size}\r\n" +
                "Connection: close\r\n\r\n"
            uOut.write(headers.toByteArray(StandardCharsets.US_ASCII))
            uOut.write(gzOriginal)
            uOut.flush()

            interceptWorker.join(4000)

            val (resHeaders, resBody) = readSslHttpResponse(bIn)
            assertTrue("Added header must be present in response", resHeaders.any { it.equals("X-Audit-Tls: verified-unmodified", ignoreCase = true) })
            assertTrue("Content-Encoding: gzip must be preserved", resHeaders.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
            assertTrue("Content-Length must match original gzipped wire size", resHeaders.any { it == "Content-Length: ${gzOriginal.size}" })
            assertArrayEquals("Original gzip wire bytes must be relayed verbatim", gzOriginal, resBody)

            session.relayThread.join(3000)
            val item = historyRepo.history.value.first()
            assertEquals("gzip", item.responseContentEncoding)
            assertTrue(item.responseBodyDecoded)
            assertArrayEquals(plain, item.responseBody)
            assertTrue(item.responseHeaders.any { it.contains("X-Audit-Tls: verified-unmodified") })
        } finally {
            session.close()
        }
    }

    // -------------------------------------------------------------------------
    // SSL Socket Pair Harness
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
        val upstreamFuture = CompletableFuture<SSLSocket>()
        Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamFuture.complete(s)
            } catch (e: Exception) {
                upstreamFuture.completeExceptionally(e)
            }
        }.start()

        val proxyListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyListener.localPort
        val proxyFuture = CompletableFuture<SSLSocket>()
        Thread {
            try {
                val s = proxyListener.accept() as SSLSocket
                s.startHandshake()
                proxyFuture.complete(s)
            } catch (e: Exception) {
                proxyFuture.completeExceptionally(e)
            }
        }.start()

        val browserClientSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserClientSocket.soTimeout = 10_000
        browserClientSocket.startHandshake()
        val proxyBrowserSocket = proxyFuture.get(5, TimeUnit.SECONDS)
        proxyListener.close()

        val proxyUpstreamSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        proxyUpstreamSocket.startHandshake()
        val upstreamServerSocket = upstreamFuture.get(5, TimeUnit.SECONDS)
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
                try { proxyBrowserSocket.close() } catch (_: Exception) {}
                try { proxyUpstreamSocket.close() } catch (_: Exception) {}
            }
        }
        relayThread.start()

        return TlsRelaySession(browserClientSocket, upstreamServerSocket, proxyBrowserSocket, proxyUpstreamSocket, relayThread)
    }

    private fun readSslHttpResponse(ins: InputStream): Pair<List<String>, ByteArray> {
        val headers = mutableListOf<String>()
        while (true) {
            val line = readLine(ins) ?: break
            if (line.isEmpty()) break
            headers.add(line)
        }
        val body = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val r = ins.read(buf)
            if (r == -1) break
            body.write(buf, 0, r)
        }
        return Pair(headers, body.toByteArray())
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

    companion object {
        private val cachedSslContexts: Pair<SSLContext, SSLContext> by lazy {
            val keyGen = KeyPairGenerator.getInstance("RSA")
            keyGen.initialize(2048, SecureRandom())
            val keyPair = keyGen.generateKeyPair()

            val now = Date(System.currentTimeMillis() - 60_000)
            val notAfter = Date(System.currentTimeMillis() + 3600_000)
            val subject = X500Name("CN=127.0.0.1")
            val certBuilder = JcaX509v3CertificateBuilder(
                subject, BigInteger.valueOf(1), now, notAfter, subject, keyPair.public
            )
            val sans = GeneralNames(arrayOf(GeneralName(GeneralName.iPAddress, "127.0.0.1")))
            certBuilder.addExtension(Extension.subjectAlternativeName, false, sans)
            val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
            val cert = JcaX509CertificateConverter().getCertificate(certBuilder.build(signer))

            val serverKs = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("key", keyPair.private, "pass".toCharArray(), arrayOf<Certificate>(cert))
            }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(serverKs, "pass".toCharArray())
            }
            val serverCtx = SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, SecureRandom())
            }

            val clientKs = KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setCertificateEntry("cert", cert)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(clientKs)
            }
            val clientCtx = SSLContext.getInstance("TLS").apply {
                init(null, tmf.trustManagers, SecureRandom())
            }

            Pair(serverCtx, clientCtx)
        }
    }
}
