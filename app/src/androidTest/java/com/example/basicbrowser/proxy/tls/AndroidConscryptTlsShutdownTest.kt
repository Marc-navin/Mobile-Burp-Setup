package com.example.basicbrowser.proxy.tls

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.Certificate
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

@RunWith(AndroidJUnit4::class)
class AndroidConscryptTlsShutdownTest {

    companion object {
        private const val TAG = "ConscryptShutdownTest"
    }

    private fun createAndroidSslContexts(): Pair<SSLContext, SSLContext> {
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

    @Test
    fun test01_verifyConscryptProviderAndShutdownOutputBehavior() {
        // 1. Report Device and Security Provider Information
        val defaultTlsCtx = SSLContext.getInstance("TLS")
        val provider = defaultTlsCtx.provider
        val providerName = provider.name
        val providerInfo = provider.info

        Log.i(TAG, "=========================================================")
        Log.i(TAG, "Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.PRODUCT})")
        Log.i(TAG, "Android Version: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        Log.i(TAG, "TLS Provider Name: $providerName")
        Log.i(TAG, "TLS Provider Info: $providerInfo")
        Log.i(TAG, "=========================================================")

        assertNotNull("SSLContext provider must not be null", provider)
        assertTrue(
            "Provider should be Android Conscrypt/OpenSSL (was: $providerName)",
            providerName.contains("Conscrypt", ignoreCase = true) ||
                providerName.contains("AndroidOpenSSL", ignoreCase = true) ||
                providerName.contains("OpenSSL", ignoreCase = true)
        )

        // 2. Setup local TLS client-server pair
        val (serverCtx, clientCtx) = createAndroidSslContexts()
        val serverListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val port = serverListener.localPort

        val serverFuture = CompletableFuture<SSLSocket>()
        val serverThread = Thread {
            try {
                val s = serverListener.accept() as SSLSocket
                s.startHandshake()
                serverFuture.complete(s)
            } catch (e: Exception) {
                serverFuture.completeExceptionally(e)
            }
        }
        serverThread.start()

        val clientSocket = clientCtx.socketFactory.createSocket("127.0.0.1", port) as SSLSocket
        clientSocket.startHandshake()
        val serverSocket = serverFuture.get(5, TimeUnit.SECONDS)
        serverListener.close()

        val clientIn = clientSocket.getInputStream()
        val clientOut = clientSocket.getOutputStream()
        val serverIn = serverSocket.getInputStream()
        val serverOut = serverSocket.getOutputStream()

        // 3. Bidirectional data transfer before shutdown
        val frame1 = "PING_CLIENT_TO_SERVER"
        clientOut.write(frame1.toByteArray(StandardCharsets.UTF_8))
        clientOut.flush()

        val buf1 = ByteArray(frame1.length)
        readFully(serverIn, buf1)
        assertEquals(frame1, String(buf1, StandardCharsets.UTF_8))

        val frame2 = "PONG_SERVER_TO_CLIENT"
        serverOut.write(frame2.toByteArray(StandardCharsets.UTF_8))
        serverOut.flush()

        val buf2 = ByteArray(frame2.length)
        readFully(clientIn, buf2)
        assertEquals(frame2, String(buf2, StandardCharsets.UTF_8))

        // 4. Test SSLSocket.shutdownOutput() behavior on Conscrypt
        var shutdownOutputThrewException = false
        var exceptionDetails = "none"
        try {
            clientSocket.shutdownOutput()
            Log.i(TAG, "clientSocket.shutdownOutput() completed WITHOUT throwing on $providerName")
        } catch (e: Throwable) {
            shutdownOutputThrewException = true
            exceptionDetails = "${e.javaClass.name}: ${e.message}"
            Log.i(TAG, "clientSocket.shutdownOutput() threw: $exceptionDetails")
        }

        // 5. Verify whether server observes clean close_notify (EOF -1)
        serverSocket.soTimeout = 2000
        var serverObservedEof = false
        if (!shutdownOutputThrewException) {
            try {
                val eofByte = serverIn.read()
                if (eofByte == -1) {
                    serverObservedEof = true
                    Log.i(TAG, "Server successfully observed clean EOF (-1) following client shutdownOutput() [close_notify delivered]")
                } else {
                    Log.w(TAG, "Server observed byte $eofByte instead of EOF")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Server timed out or threw reading EOF: ${e.message}")
            }
        } else {
            Log.i(TAG, "Skipping server EOF check because shutdownOutput() is unsupported on this provider")
        }

        // 6. Verify whether opposite direction (server -> client) remains usable
        val reverseFrame = "SERVER_REVERSE_TRAFFIC_AFTER_SHUTDOWN"
        var reverseDirectionUsable = false
        try {
            serverOut.write(reverseFrame.toByteArray(StandardCharsets.UTF_8))
            serverOut.flush()

            clientSocket.soTimeout = 2000
            val reverseBuf = ByteArray(reverseFrame.length)
            readFully(clientIn, reverseBuf)
            val received = String(reverseBuf, StandardCharsets.UTF_8)
            assertEquals(reverseFrame, received)
            reverseDirectionUsable = true
            Log.i(TAG, "Reverse direction is FULLY USABLE after client shutdownOutput()")
        } catch (e: Exception) {
            Log.w(TAG, "Reverse direction failed: ${e.javaClass.name}: ${e.message}")
        }

        Log.i(TAG, "--- Conscrypt Shutdown Verification Summary ---")
        Log.i(TAG, "Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})")
        Log.i(TAG, "Provider: $providerName")
        Log.i(TAG, "shutdownOutput throws: $shutdownOutputThrewException ($exceptionDetails)")
        Log.i(TAG, "close_notify observed: $serverObservedEof")
        Log.i(TAG, "reverse direction usable: $reverseDirectionUsable")
        Log.i(TAG, "------------------------------------------------")

        clientSocket.close()
        serverSocket.close()
    }

    @Test
    fun test02_verifyBidirectionalTunnelHalfCloseAndReverseTrafficOnConscrypt() {
        val (serverCtx, clientCtx) = createAndroidSslContexts()

        // 1. Upstream TLS Server
        val upstreamListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamListener.localPort
        val upstreamFuture = CompletableFuture<SSLSocket>()
        val upstreamThread = Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamFuture.complete(s)
            } catch (e: Exception) {
                upstreamFuture.completeExceptionally(e)
            }
        }
        upstreamThread.start()

        val upstreamSslSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        upstreamSslSocket.startHandshake()
        val upstreamPeerSslSocket = upstreamFuture.get(5, TimeUnit.SECONDS)
        upstreamListener.close()

        // 2. Proxy Browser Listener
        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort
        val browserFuture = CompletableFuture<SSLSocket>()
        val proxyBrowserThread = Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                browserFuture.complete(s)
            } catch (e: Exception) {
                browserFuture.completeExceptionally(e)
            }
        }
        proxyBrowserThread.start()

        val browserPeerSslSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserPeerSslSocket.startHandshake()
        val browserSslSocket = browserFuture.get(5, TimeUnit.SECONDS)
        proxyBrowserListener.close()

        // 3. Start tunnelBidirectional
        val tunnelThread = Thread {
            try {
                TlsInterceptor.tunnelBidirectional(
                    in1 = BufferedInputStream(browserSslSocket.getInputStream()),
                    out1 = browserSslSocket.getOutputStream(),
                    in2 = BufferedInputStream(upstreamSslSocket.getInputStream()),
                    out2 = upstreamSslSocket.getOutputStream(),
                    sock1 = browserSslSocket,
                    sock2 = upstreamSslSocket,
                    unsupportedHalfCloseLingerMs = 3000L
                )
            } catch (_: Exception) {}
        }
        tunnelThread.start()

        val bOut = browserPeerSslSocket.getOutputStream()
        val bIn = browserPeerSslSocket.getInputStream()
        val uOut = upstreamPeerSslSocket.getOutputStream()
        val uIn = upstreamPeerSslSocket.getInputStream()

        // A. Frame forwarding in both directions
        val msg1 = "ANDROID_TUNNEL_FRAME_1"
        bOut.write(msg1.toByteArray(StandardCharsets.UTF_8))
        bOut.flush()
        val rcv1 = ByteArray(msg1.length)
        readFully(uIn, rcv1)
        assertEquals(msg1, String(rcv1, StandardCharsets.UTF_8))

        val msg2 = "ANDROID_TUNNEL_FRAME_2"
        uOut.write(msg2.toByteArray(StandardCharsets.UTF_8))
        uOut.flush()
        val rcv2 = ByteArray(msg2.length)
        readFully(bIn, rcv2)
        assertEquals(msg2, String(rcv2, StandardCharsets.UTF_8))

        // B. Client shuts down its sending direction
        browserPeerSslSocket.shutdownOutput()

        // Upstream receives clean EOF (-1)
        val eofAtUpstream = uIn.read()
        assertEquals(-1, eofAtUpstream)

        // Reverse direction survives and delivers frames: Upstream -> Client
        val reverseMsg = "ANDROID_REVERSE_FRAME_AFTER_CLIENT_SHUTDOWN"
        uOut.write(reverseMsg.toByteArray(StandardCharsets.UTF_8))
        uOut.flush()

        val rcvReverse = ByteArray(reverseMsg.length)
        readFully(bIn, rcvReverse)
        assertEquals(reverseMsg, String(rcvReverse, StandardCharsets.UTF_8))

        // Upstream now shuts down its direction
        upstreamPeerSslSocket.shutdownOutput()

        // Tunnel thread must terminate cleanly and promptly
        tunnelThread.join(3000)
        assertFalse("Tunnel thread must terminate cleanly without hanging", tunnelThread.isAlive)
        assertTrue("Browser socket must be closed by tunnel cleanup", browserSslSocket.isClosed)
        assertTrue("Upstream socket must be closed by tunnel cleanup", upstreamSslSocket.isClosed)

        browserPeerSslSocket.close()
        upstreamPeerSslSocket.close()
    }

    @Test
    fun test03_verifyTunnelFallbackLingerTerminatesSafelyWhenHalfCloseUnsupported() {
        val (serverCtx, clientCtx) = createAndroidSslContexts()

        // 1. Upstream TLS Server
        val upstreamListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val upstreamPort = upstreamListener.localPort
        val upstreamFuture = CompletableFuture<SSLSocket>()
        val upstreamThread = Thread {
            try {
                val s = upstreamListener.accept() as SSLSocket
                s.startHandshake()
                upstreamFuture.complete(s)
            } catch (e: Exception) {
                upstreamFuture.completeExceptionally(e)
            }
        }
        upstreamThread.start()

        val upstreamSslSocket = clientCtx.socketFactory.createSocket("127.0.0.1", upstreamPort) as SSLSocket
        upstreamSslSocket.startHandshake()
        val upstreamPeerSslSocket = upstreamFuture.get(5, TimeUnit.SECONDS)
        upstreamListener.close()

        // 2. Proxy Browser Listener
        val proxyBrowserListener = serverCtx.serverSocketFactory.createServerSocket(0, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val proxyPort = proxyBrowserListener.localPort
        val browserFuture = CompletableFuture<SSLSocket>()
        val proxyBrowserThread = Thread {
            try {
                val s = proxyBrowserListener.accept() as SSLSocket
                s.startHandshake()
                browserFuture.complete(s)
            } catch (e: Exception) {
                browserFuture.completeExceptionally(e)
            }
        }
        proxyBrowserThread.start()

        val browserPeerSslSocket = clientCtx.socketFactory.createSocket("127.0.0.1", proxyPort) as SSLSocket
        browserPeerSslSocket.startHandshake()
        val browserSslSocket = browserFuture.get(5, TimeUnit.SECONDS)
        proxyBrowserListener.close()

        // Create a wrapper socket that simulates a TLS stack where shutdownOutput() throws UnsupportedOperationException
        val throwingSock2 = object : Socket() {
            override fun getInputStream() = upstreamSslSocket.getInputStream()
            override fun getOutputStream() = upstreamSslSocket.getOutputStream()
            override fun isClosed() = upstreamSslSocket.isClosed
            override fun isOutputShutdown() = upstreamSslSocket.isOutputShutdown
            override fun shutdownOutput() {
                throw UnsupportedOperationException("Half-close is unsupported on this TLS stack")
            }
            override fun close() {
                upstreamSslSocket.close()
            }
        }

        // 3. Start tunnelBidirectional with 1500ms fallback linger
        val startNs = System.nanoTime()
        val tunnelThread = Thread {
            try {
                TlsInterceptor.tunnelBidirectional(
                    in1 = BufferedInputStream(browserSslSocket.getInputStream()),
                    out1 = browserSslSocket.getOutputStream(),
                    in2 = BufferedInputStream(throwingSock2.getInputStream()),
                    out2 = throwingSock2.getOutputStream(),
                    sock1 = browserSslSocket,
                    sock2 = throwingSock2,
                    unsupportedHalfCloseLingerMs = 1500L
                )
            } catch (_: Exception) {}
        }
        tunnelThread.start()

        val bOut = browserPeerSslSocket.getOutputStream()
        val uIn = upstreamPeerSslSocket.getInputStream()

        // Exchange initial frame
        val frame = "INITIAL_FRAME"
        bOut.write(frame.toByteArray(StandardCharsets.UTF_8))
        bOut.flush()
        val rcv = ByteArray(frame.length)
        readFully(uIn, rcv)
        assertEquals(frame, String(rcv, StandardCharsets.UTF_8))

        // Browser closes its peer socket (EOF on in1)
        browserPeerSslSocket.close()

        // Tunnel hits EOF on in1 -> attempts throwingSock2.shutdownOutput() -> throws UnsupportedOperationException
        // Tunnel must wait ~1500ms linger and then invoke closeAll(), terminating the tunnel cleanly
        tunnelThread.join(4000)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000

        assertFalse("Tunnel thread must terminate cleanly via fallback linger", tunnelThread.isAlive)
        assertTrue("Elapsed time ($elapsedMs ms) must be at least the 1500ms linger window", elapsedMs >= 1400)
        assertTrue("Browser socket must be closed by fallback cleanup", browserSslSocket.isClosed)
        assertTrue("Upstream socket must be closed by fallback cleanup", upstreamSslSocket.isClosed)

        upstreamPeerSslSocket.close()
    }

    private fun readFully(ins: java.io.InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val r = ins.read(buf, offset, buf.size - offset)
            if (r == -1) throw java.io.EOFException("Unexpected EOF after $offset bytes, expected ${buf.size}")
            offset += r
        }
    }
}
