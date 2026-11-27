package com.example.basicbrowser.proxy.reliability

import com.example.basicbrowser.data.model.HttpHistoryItem
import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.ProxyResourceManager
import com.example.basicbrowser.proxy.ProxyServer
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.Date
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class ProxyConcurrencyAndLeakTest {

    private lateinit var interceptManager: InterceptManager
    private lateinit var historyRepo: HttpHistoryRepository
    private lateinit var testTempDir: File
    private var startedProxy: ProxyServer? = null

    @Before
    fun setUp() {
        InterceptManager.resetInstance()
        HttpHistoryRepository.resetInstance()
        interceptManager = InterceptManager.getInstance()
        historyRepo = HttpHistoryRepository.getInstance()
        testTempDir = File(System.getProperty("java.io.tmpdir"), "abs_stage8_conc_${UUID.randomUUID()}")
        testTempDir.mkdirs()
        ProxyResourceManager.tempDir = testTempDir
        historyRepo.setTempFilesDir(testTempDir)
    }

    @After
    fun tearDown() {
        try { startedProxy?.stop() } catch (_: Exception) {}
        startedProxy = null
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

    private fun findFreePort(): Int {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { return it.localPort }
    }

    private fun connectWithRetry(host: String, port: Int): Socket {
        var lastEx: Exception? = null
        for (i in 0 until 50) {
            try {
                return Socket(host, port)
            } catch (e: IOException) {
                lastEx = e
                Thread.sleep(20)
            }
        }
        throw lastEx ?: IOException("Failed to connect to $host:$port")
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

    private fun sha256Pattern(seed: Int, size: Int): Pair<ByteArray, ByteArray> {
        val data = ByteArray(size) { ((it * 31 + seed * 17) and 0xFF).toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return Pair(data, digest)
    }

    private fun readHttpResponse(ins: InputStream): Pair<Int, ByteArray> {
        val statusLine = readLine(ins) ?: throw IOException("Empty response")
        val code = statusLine.split(" ", limit = 3).getOrNull(1)?.toIntOrNull() ?: 0
        var cl = -1
        while (true) {
            val h = readLine(ins) ?: break
            if (h.isEmpty()) break
            if (h.startsWith("Content-Length:", ignoreCase = true)) {
                cl = h.substringAfter(":").trim().toIntOrNull() ?: -1
            }
        }
        val body = if (cl > 0) {
            val buf = ByteArray(cl)
            var off = 0
            while (off < cl) {
                val r = ins.read(buf, off, cl - off)
                if (r == -1) throw IOException("Truncated body $off / $cl")
                off += r
            }
            buf
        } else {
            ByteArray(0)
        }
        return Pair(code, body)
    }

    // =========================================================================
    // Tests
    // =========================================================================

    @Test
    fun concurrentDownloads_10SimultaneousHttpStreams_zeroCrossCorruptionAndZeroLeaks() {
        interceptManager.setEnabled(false)
        val upstreamServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstreamServer.localPort

        // Upstream echoes requested seed size payload deterministically
        val upstreamAcceptThread = Thread {
            val pool = Executors.newCachedThreadPool()
            try {
                while (!upstreamServer.isClosed) {
                    val sock = try { upstreamServer.accept() } catch (_: IOException) { break }
                    pool.submit {
                        try {
                            sock.use { s ->
                                val ins = BufferedInputStream(s.getInputStream())
                                val reqLine = readLine(ins) ?: return@submit
                                val path = reqLine.split(" ").getOrNull(1) ?: "/0"
                                val seed = path.substringAfterLast("/").toIntOrNull() ?: 0
                                while (true) {
                                    val h = readLine(ins) ?: break
                                    if (h.isEmpty()) break
                                }
                                val (payload, _) = sha256Pattern(seed, 512 * 1024 + seed * 1024)
                                val outs = s.getOutputStream()
                                outs.write(
                                    "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                                        .toByteArray(StandardCharsets.US_ASCII)
                                )
                                outs.write(payload)
                                outs.flush()
                            }
                        } catch (_: Exception) {}
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }
        upstreamAcceptThread.start()

        val proxyPort = findFreePort()
        val proxy = ProxyServer.getInstance("127.0.0.1", proxyPort)
        startedProxy = proxy
        // Reset singleton port mismatch cleanly: construct or test on free port via reflection/fresh instance
        // Wait: ProxyServer is singleton; let's bind fresh ProxyServer via constructor or ensure stop first
        proxy.stop()
        val ctor = ProxyServer::class.java.getDeclaredConstructor(String::class.java, Int::class.javaPrimitiveType)
        ctor.isAccessible = true
        val localProxy = ctor.newInstance("127.0.0.1", proxyPort)
        startedProxy = localProxy
        localProxy.start(coreWorkers = 4, maxWorkers = 12, queueCapacity = 32)

        val concurrency = 10
        val executor = Executors.newFixedThreadPool(concurrency)
        val futures = (1..concurrency).map { seed ->
            executor.submit(Callable {
                Socket("127.0.0.1", proxyPort).use { client ->
                    val outs = client.getOutputStream()
                    outs.write(
                        "GET http://127.0.0.1:$upstreamPort/blob/$seed HTTP/1.1\r\nHost: 127.0.0.1:$upstreamPort\r\nConnection: close\r\n\r\n"
                            .toByteArray(StandardCharsets.US_ASCII)
                    )
                    outs.flush()
                    val (code, body) = readHttpResponse(BufferedInputStream(client.getInputStream()))
                    assertEquals(200, code)
                    val (_, expectedHash) = sha256Pattern(seed, 512 * 1024 + seed * 1024)
                    val actualHash = MessageDigest.getInstance("SHA-256").digest(body)
                    assertArrayEquals("Cross-connection corruption for seed $seed", expectedHash, actualHash)
                }
            })
        }

        futures.forEach { it.get(15, TimeUnit.SECONDS) }
        executor.shutdown()

        Thread.sleep(150)
        assertEquals("Active connection count must return to 0", 0, localProxy.getActiveConnectionCount())
        assertEquals("Tracked upstream sockets must be 0", 0, ProxyResourceManager.getTrackedUpstreamSocketCount())

        localProxy.stop()
        upstreamServer.close()
        upstreamAcceptThread.join(3_000)
        assertEquals(0, countAbsTempFiles())
    }

    @Test
    fun repeatedTlsHandshakesAndPersistentKeepAlive_noSocketOrThreadLeaks() {
        interceptManager.setEnabled(false)
        val (serverCtx, clientCtx) = createTestSslContexts()

        val initialThreads = Thread.activeCount()
        val iterations = 25

        for (i in 1..iterations) {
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

            val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            val proxyPort = proxyBrowserListener.localPort
            val proxyBrowserFuture = CompletableFuture<SSLSocket>()
            Thread {
                try {
                    val s = proxyBrowserListener.accept() as SSLSocket
                    s.startHandshake()
                    proxyBrowserFuture.complete(s)
                } catch (e: Exception) {
                    proxyBrowserFuture.completeExceptionally(e)
                }
            }.start()

            val browserClient = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
            browserClient.startHandshake()
            val proxyBrowser = proxyBrowserFuture.get(5, TimeUnit.SECONDS)
            proxyBrowserListener.close()

            val proxyUpstream = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
            proxyUpstream.startHandshake()
            val upstreamServer = upstreamFuture.get(5, TimeUnit.SECONDS)
            upstreamListener.close()

            val relayThread = Thread {
                try {
                    TlsInterceptor.relayLoop(
                        browserSocket = proxyBrowser,
                        upstreamSocket = proxyUpstream,
                        browserIn = BufferedInputStream(proxyBrowser.getInputStream()),
                        browserOut = proxyBrowser.getOutputStream(),
                        upstreamIn = BufferedInputStream(proxyUpstream.getInputStream()),
                        upstreamOut = proxyUpstream.getOutputStream(),
                        hostname = "127.0.0.1"
                    )
                } catch (_: Exception) {
                } finally {
                    try { proxyBrowser.close() } catch (_: Exception) {}
                    try { proxyUpstream.close() } catch (_: Exception) {}
                }
            }
            relayThread.start()

            val upstreamServerThread = Thread {
                try {
                    val uIn = BufferedInputStream(upstreamServer.getInputStream())
                    val uOut = upstreamServer.getOutputStream()
                    // 2 persistent requests per TLS session
                    for (seq in 1..2) {
                        val reqLine = readLine(uIn) ?: break
                        assertTrue(reqLine.contains("/iter-$i-seq-$seq"))
                        while (true) {
                            val h = readLine(uIn) ?: break
                            if (h.isEmpty()) break
                        }
                        val payload = "TLS-OK-$i-$seq".toByteArray(StandardCharsets.UTF_8)
                        val connHdr = if (seq == 2) "Connection: close\r\n" else ""
                        uOut.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\n$connHdr\r\n".toByteArray(StandardCharsets.US_ASCII))
                        uOut.write(payload)
                        uOut.flush()
                    }
                } catch (_: Exception) {
                } finally {
                    try { upstreamServer.close() } catch (_: Exception) {}
                }
            }
            upstreamServerThread.start()

            val bOut = browserClient.getOutputStream()
            val bIn = BufferedInputStream(browserClient.getInputStream())
            for (seq in 1..2) {
                val connHdr = if (seq == 2) "Connection: close\r\n" else ""
                bOut.write("GET /iter-$i-seq-$seq HTTP/1.1\r\nHost: 127.0.0.1\r\n$connHdr\r\n".toByteArray(StandardCharsets.US_ASCII))
                bOut.flush()
                val (code, body) = readHttpResponse(bIn)
                assertEquals(200, code)
                assertEquals("TLS-OK-$i-$seq", String(body, StandardCharsets.UTF_8))
            }

            browserClient.close()
            upstreamServerThread.join(3_000)
            relayThread.join(3_000)
        }

        Thread.sleep(100)
        val afterThreads = Thread.activeCount()
        assertTrue(
            "Thread count should not grow significantly across $iterations TLS sessions (before=$initialThreads, after=$afterThreads)",
            afterThreads - initialThreads <= 4
        )
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
        assertEquals(0, countAbsTempFiles())
    }

    @Test
    fun overload503Rejection_doesNotLeakActiveSockets() {
        val upstreamHoldLatch = CountDownLatch(1)
        val upstreamReadyLatch = CountDownLatch(2)
        val upstreamServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstreamServer.localPort

        val upstreamThread = Thread {
            val accepted = mutableListOf<Socket>()
            try {
                while (!upstreamServer.isClosed) {
                    val s = try { upstreamServer.accept() } catch (_: IOException) { break }
                    accepted.add(s)
                    upstreamReadyLatch.countDown()
                    Thread {
                        try {
                            upstreamHoldLatch.await(10, TimeUnit.SECONDS)
                            s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".toByteArray())
                            s.getOutputStream().flush()
                        } catch (_: Exception) {
                        } finally {
                            try { s.close() } catch (_: Exception) {}
                        }
                    }.start()
                }
            } finally {
                accepted.forEach { try { it.close() } catch (_: Exception) {} }
            }
        }
        upstreamThread.start()

        val proxyPort = findFreePort()
        val ctor = ProxyServer::class.java.getDeclaredConstructor(String::class.java, Int::class.javaPrimitiveType)
        ctor.isAccessible = true
        val proxy = ctor.newInstance("127.0.0.1", proxyPort)
        startedProxy = proxy
        // Small pool: 1 worker + 1 queue slot = max 2 in-flight before 503
        proxy.start(coreWorkers = 1, maxWorkers = 1, queueCapacity = 1)

        val clients = mutableListOf<Socket>()
        val results503 = AtomicInteger(0)
        val results200 = AtomicInteger(0)
        val clientDone = CountDownLatch(6)

        for (i in 1..6) {
            Thread {
                try {
                    val c = Socket("127.0.0.1", proxyPort)
                    synchronized(clients) { clients.add(c) }
                    c.getOutputStream().apply {
                        write("GET http://127.0.0.1:$upstreamPort/hold HTTP/1.1\r\nHost: 127.0.0.1:$upstreamPort\r\nConnection: close\r\n\r\n".toByteArray())
                        flush()
                    }
                    val (code, _) = readHttpResponse(BufferedInputStream(c.getInputStream()))
                    if (code == 503) results503.incrementAndGet()
                    else if (code == 200) results200.incrementAndGet()
                } catch (_: Exception) {
                } finally {
                    clientDone.countDown()
                }
            }.start()
            if (i <= 2) Thread.sleep(50) // Ensure first 2 fill worker + queue deterministically
        }

        // Release held upstreams after overload responses have been triggered
        Thread.sleep(300)
        upstreamHoldLatch.countDown()
        assertTrue("All clients must complete", clientDone.await(10, TimeUnit.SECONDS))

        Thread.sleep(200)
        assertTrue("At least one request must have received 503 Service Unavailable", results503.get() >= 1)
        assertEquals(
            "activeSockets MUST return to 0 after 503 overload rejections (no activeSockets leak)",
            0,
            proxy.getActiveConnectionCount()
        )
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())

        clients.forEach { try { it.close() } catch (_: Exception) {} }
        proxy.stop()
        upstreamServer.close()
        upstreamThread.join(3_000)
    }

    @Test
    fun proxyServerStopMidTransfer_unblocksWorkersClosesUpstreamAndSweepsTempFiles() {
        interceptManager.setEnabled(true)
        // Create an orphaned temp file in testTempDir to verify startup/shutdown sweep
        val orphan = File(testTempDir, "abs_orphan_crash_test.tmp").apply { writeText("stale") }
        assertTrue(orphan.exists())

        val upstreamServer = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstreamServer.localPort
        val upstreamConnected = CountDownLatch(1)
        val upstreamClosed = CountDownLatch(1)

        Thread {
            try {
                upstreamServer.accept().use { sock ->
                    upstreamConnected.countDown()
                    val ins = sock.getInputStream()
                    while (true) {
                        val b = ins.read()
                        if (b == -1) break
                    }
                }
            } catch (_: IOException) {
            } finally {
                upstreamClosed.countDown()
            }
        }.start()

        val proxyPort = findFreePort()
        val ctor = ProxyServer::class.java.getDeclaredConstructor(String::class.java, Int::class.javaPrimitiveType)
        ctor.isAccessible = true
        val proxy = ctor.newInstance("127.0.0.1", proxyPort)
        startedProxy = proxy
        proxy.start(coreWorkers = 2, maxWorkers = 4, queueCapacity = 8)

        assertFalse("Startup cleanup must remove orphaned abs_*.tmp file", orphan.exists())

        val client = connectWithRetry("127.0.0.1", proxyPort)
        client.getOutputStream().apply {
            write(
                "GET http://127.0.0.1:$upstreamPort/hang HTTP/1.1\r\nHost: 127.0.0.1:$upstreamPort\r\n\r\n"
                    .toByteArray(StandardCharsets.US_ASCII)
            )
            flush()
        }

        // Wait until request pauses in InterceptManager and then forward so worker blocks on silent upstream
        for (i in 0 until 50) {
            val paused = interceptManager.pausedRequests.value.firstOrNull()
            if (paused != null) {
                interceptManager.forward(paused.id, paused.originalRequest)
                break
            }
            Thread.sleep(20)
        }
        assertTrue("Upstream must connect before proxy.stop()", upstreamConnected.await(5, TimeUnit.SECONDS))

        // Calling stop() mid-transfer must immediately close both client & upstream sockets!
        proxy.stop()
        assertTrue("Upstream socket must close immediately when proxy.stop() runs", upstreamClosed.await(3, TimeUnit.SECONDS))
        assertEquals(0, proxy.getActiveConnectionCount())
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
        assertEquals(0, countAbsTempFiles())

        client.close()
        upstreamServer.close()
    }

    @Test
    fun httpHistoryRepository_totalBodyBudgetEnforcedWhilePreservingMetadata() {
        // Set aggregate body budget to 4 MB while keeping maxEntries = 200
        historyRepo.setMaxEntriesLimit(200)
        historyRepo.setMaxTotalBodyBytesLimit(4L * 1024 * 1024)

        // Insert 10 entries each with 1 MB response body (= 10 MB total payload)
        for (i in 1..10) {
            val body = ByteArray(1024 * 1024) { i.toByte() }
            val item = HttpHistoryItem(
                id = "budget-$i",
                method = "GET",
                url = "https://example.com/big/$i",
                requestHeaders = listOf("GET /big/$i HTTP/1.1"),
                statusCode = 200,
                responseHeaders = listOf("HTTP/1.1 200 OK"),
                responseBody = body
            )
            historyRepo.addOrUpdate(item)
        }

        assertEquals("All 10 metadata entries must be retained", 10, historyRepo.getItemCount())
        assertTrue(
            "Aggregate in-memory body bytes must stay <= 4 MB budget, got ${historyRepo.getTotalBodyBytes()}",
            historyRepo.getTotalBodyBytes() <= 4L * 1024 * 1024
        )

        // Oldest entries (1..6) should have had their bodies trimmed while retaining URL/status/headers
        val oldest = historyRepo.getById("budget-1")
        assertNotNull(oldest)
        assertNull("Oldest item's body payload must be trimmed under memory budget", oldest!!.responseBody)
        assertTrue("Trimmed item must be marked responseBodyTruncated", oldest.responseBodyTruncated)
        assertEquals("https://example.com/big/1", oldest.url)
        assertEquals(200, oldest.statusCode)

        // Newest entries (7..10) must retain their 1 MB bodies (4 x 1 MB = 4 MB)
        for (i in 7..10) {
            val recent = historyRepo.getById("budget-$i")
            assertNotNull(recent)
            assertNotNull("Recent entry budget-$i must keep its body", recent!!.responseBody)
            assertEquals(1024 * 1024, recent.responseBody!!.size)
        }
    }

    @Test
    fun concurrentDownloads_8SimultaneousHttpsStreams_zeroCrossCorruption() {
        interceptManager.setEnabled(false)
        val (serverCtx, clientCtx) = createTestSslContexts()
        val numStreams = 8
        val executor = Executors.newFixedThreadPool(numStreams)

        val futures = (1..numStreams).map { seed ->
            executor.submit(Callable {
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

                val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
                val proxyPort = proxyBrowserListener.localPort
                val proxyBrowserFuture = CompletableFuture<SSLSocket>()
                Thread {
                    try {
                        val s = proxyBrowserListener.accept() as SSLSocket
                        s.startHandshake()
                        proxyBrowserFuture.complete(s)
                    } catch (e: Exception) {
                        proxyBrowserFuture.completeExceptionally(e)
                    }
                }.start()

                val browserClient = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
                browserClient.startHandshake()
                val proxyBrowser = proxyBrowserFuture.get(5, TimeUnit.SECONDS)
                proxyBrowserListener.close()

                val proxyUpstream = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
                proxyUpstream.startHandshake()
                val upstreamServer = upstreamFuture.get(5, TimeUnit.SECONDS)
                upstreamListener.close()

                val relayThread = Thread {
                    try {
                        TlsInterceptor.relayLoop(
                            browserSocket = proxyBrowser,
                            upstreamSocket = proxyUpstream,
                            browserIn = BufferedInputStream(proxyBrowser.getInputStream()),
                            browserOut = proxyBrowser.getOutputStream(),
                            upstreamIn = BufferedInputStream(proxyUpstream.getInputStream()),
                            upstreamOut = proxyUpstream.getOutputStream(),
                            hostname = "127.0.0.1"
                        )
                    } catch (_: Exception) {
                    } finally {
                        try { proxyBrowser.close() } catch (_: Exception) {}
                        try { proxyUpstream.close() } catch (_: Exception) {}
                    }
                }
                relayThread.start()

                val (payload, expectedHash) = sha256Pattern(seed + 100, 1024 * 1024 + seed * 4096)
                val upstreamThread = Thread {
                    try {
                        val uIn = BufferedInputStream(upstreamServer.getInputStream())
                        while (true) {
                            val l = readLine(uIn) ?: break
                            if (l.isEmpty()) break
                        }
                        val uOut = upstreamServer.getOutputStream()
                        uOut.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                        uOut.write(payload)
                        uOut.flush()
                    } catch (_: Exception) {
                    } finally {
                        try { upstreamServer.close() } catch (_: Exception) {}
                    }
                }
                upstreamThread.start()

                browserClient.getOutputStream().apply {
                    write("GET /tls-concurrent/$seed HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    flush()
                }
                val (code, body) = readHttpResponse(BufferedInputStream(browserClient.getInputStream()))
                assertEquals(200, code)
                val actualHash = MessageDigest.getInstance("SHA-256").digest(body)
                assertArrayEquals("HTTPS cross-stream corruption on seed $seed", expectedHash, actualHash)

                browserClient.close()
                upstreamThread.join(5_000)
                relayThread.join(5_000)
            })
        }

        futures.forEach { it.get(20, TimeUnit.SECONDS) }
        executor.shutdown()
        assertEquals(0, ProxyResourceManager.getTrackedUpstreamSocketCount())
        assertEquals(0, countAbsTempFiles())
    }

    @Test
    fun persistentKeepAlive_4ConcurrentClients5SequentialRequests_strictlySynchronized() {
        interceptManager.setEnabled(false)
        val upstreamServer = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val upstreamPort = upstreamServer.localPort

        val upstreamThread = Thread {
            val pool = Executors.newCachedThreadPool()
            try {
                while (!upstreamServer.isClosed) {
                    val s = try { upstreamServer.accept() } catch (_: IOException) { break }
                    pool.submit {
                        try {
                            s.use { sock ->
                                val ins = BufferedInputStream(sock.getInputStream())
                                val outs = sock.getOutputStream()
                                while (true) {
                                    val reqLine = readLine(ins) ?: break
                                    val path = reqLine.split(" ").getOrNull(1) ?: "/"
                                    var cl = 0
                                    var connClose = false
                                    while (true) {
                                        val h = readLine(ins) ?: break
                                        if (h.isEmpty()) break
                                        if (h.startsWith("Content-Length:", true)) cl = h.substringAfter(":").trim().toIntOrNull() ?: 0
                                        if (h.startsWith("Connection:", true) && h.contains("close", true)) connClose = true
                                    }
                                    if (cl > 0) {
                                        val skipBuf = ByteArray(cl)
                                        var off = 0
                                        while (off < cl) {
                                            val r = ins.read(skipBuf, off, cl - off)
                                            if (r == -1) break
                                            off += r
                                        }
                                    }
                                    if (path.contains("no-body-204")) {
                                        outs.write("HTTP/1.1 204 No Content\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                                    } else {
                                        val body = "RESP:$path".toByteArray(StandardCharsets.UTF_8)
                                        val connHdr = if (connClose) "Connection: close\r\n" else ""
                                        outs.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n$connHdr\r\n".toByteArray(StandardCharsets.US_ASCII))
                                        outs.write(body)
                                    }
                                    outs.flush()
                                    if (connClose) break
                                }
                            }
                        } catch (_: Exception) {}
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }
        upstreamThread.start()

        val proxyPort = findFreePort()
        val ctor = ProxyServer::class.java.getDeclaredConstructor(String::class.java, Int::class.javaPrimitiveType)
        ctor.isAccessible = true
        val proxy = ctor.newInstance("127.0.0.1", proxyPort)
        startedProxy = proxy
        proxy.start(coreWorkers = 4, maxWorkers = 8, queueCapacity = 16)

        val executor = Executors.newFixedThreadPool(4)
        val futures = (1..4).map { clientId ->
            executor.submit(Callable {
                Socket("127.0.0.1", proxyPort).use { client ->
                    val outs = client.getOutputStream()
                    val ins = BufferedInputStream(client.getInputStream())
                    for (step in 1..5) {
                        val connHdr = if (step == 5) "Connection: close\r\n" else ""
                        if (step == 3) {
                            outs.write("GET http://127.0.0.1:$upstreamPort/c$clientId-no-body-204 HTTP/1.1\r\nHost: 127.0.0.1:$upstreamPort\r\n$connHdr\r\n".toByteArray(StandardCharsets.US_ASCII))
                            outs.flush()
                            val (code, body) = readHttpResponse(ins)
                            assertEquals(204, code)
                            assertEquals(0, body.size)
                        } else {
                            val expectedPath = "/c$clientId-step$step"
                            outs.write("GET http://127.0.0.1:$upstreamPort$expectedPath HTTP/1.1\r\nHost: 127.0.0.1:$upstreamPort\r\n$connHdr\r\n".toByteArray(StandardCharsets.US_ASCII))
                            outs.flush()
                            val (code, body) = readHttpResponse(ins)
                            assertEquals(200, code)
                            assertEquals("RESP:$expectedPath", String(body, StandardCharsets.UTF_8))
                        }
                    }
                }
            })
        }

        futures.forEach { it.get(15, TimeUnit.SECONDS) }
        executor.shutdown()
        Thread.sleep(100)
        assertEquals(0, proxy.getActiveConnectionCount())

        proxy.stop()
        upstreamServer.close()
        upstreamThread.join(3_000)
    }

    @Test
    fun interceptManager_queueBoundAndReleaseAll_unblocksAllWorkersCleanly() {
        interceptManager.setEnabled(true)
        interceptManager.maxPaused = 3
        interceptManager.timeoutSeconds = 30

        val pool = Executors.newFixedThreadPool(5)
        val blockedCount = AtomicInteger(0)
        val passThroughCount = AtomicInteger(0)
        val allDone = CountDownLatch(5)

        for (i in 1..5) {
            pool.submit {
                try {
                    val req = com.example.basicbrowser.proxy.intercept.HttpRequestData(
                        method = "GET",
                        url = "http://example.com/$i",
                        httpVersion = "HTTP/1.1",
                        headers = listOf("Host: example.com")
                    )
                    val start = System.currentTimeMillis()
                    interceptManager.interceptOrPass("req-$i", req, isHttps = false, hostname = "example.com")
                    val elapsed = System.currentTimeMillis() - start
                    if (elapsed < 50) passThroughCount.incrementAndGet() else blockedCount.incrementAndGet()
                } finally {
                    allDone.countDown()
                }
            }
        }

        // Wait for queue to fill to maxPaused = 3
        for (i in 0 until 50) {
            if (interceptManager.getPausedCount() == 3) break
            Thread.sleep(20)
        }
        assertEquals("Paused count must be strictly bounded at maxPaused=3", 3, interceptManager.getPausedCount())

        Thread.sleep(100)
        interceptManager.releaseAll("stage8_test")
        assertTrue("All blocked workers must unblock promptly on releaseAll", allDone.await(3, TimeUnit.SECONDS))
        assertEquals(0, interceptManager.getPausedCount())
        assertEquals(3, blockedCount.get())
        assertEquals(2, passThroughCount.get())
        pool.shutdown()
    }
}
