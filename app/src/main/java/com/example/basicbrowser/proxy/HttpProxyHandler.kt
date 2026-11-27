package com.example.basicbrowser.proxy

import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URL

import com.example.basicbrowser.data.model.HttpHistoryItem
import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.intercept.HttpRequestData
import com.example.basicbrowser.proxy.intercept.HttpResponseData
import com.example.basicbrowser.proxy.intercept.InterceptAction
import com.example.basicbrowser.proxy.intercept.InterceptManager
import com.example.basicbrowser.proxy.intercept.ResponseInterceptAction
import com.example.basicbrowser.proxy.multipart.MultipartParser
import com.example.basicbrowser.proxy.multipart.MultipartSerializer
import com.example.basicbrowser.proxy.chunked.ChunkedTransferCodec
import com.example.basicbrowser.proxy.encoding.ContentEncodingCodec
import com.example.basicbrowser.proxy.security.HttpResponseSecurityValidator
import com.example.basicbrowser.proxy.security.SecurityValidationException
import java.io.EOFException
import java.io.ByteArrayOutputStream
import java.util.UUID

/**
 * Handles a single HTTP proxy request from a client socket.
 *
 * Responsibilities:
 * - Parse the HTTP request line and headers
 * - Determine the destination host and port
 * - Open a connection to the destination server
 * - Forward the HTTP request (converting absolute URI to relative)
 * - Relay the response back to the client
 * - Log method, host, port, path, and response status
 * - Record history of request and response
 *
 * This class is intentionally stateless — one instance per connection.
 * Future stages will hook into this pipeline for history, interception,
 * Repeater, and Intruder.
 */
class HttpProxyHandler(private val clientSocket: Socket) {

    companion object {
        private const val TAG = "PROXY"
        private const val BUFFER_SIZE = 16384
        const val MAX_CAPTURE_SIZE = 1024 * 1024L // 1MB
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val KEEP_ALIVE_IDLE_TIMEOUT_MS = 15_000
        private const val ACTIVE_READ_TIMEOUT_MS = 30_000

        /**
         * Read a single line (terminated by \r\n or \n) from the input stream.
         * Returns null on EOF.
         */
        internal fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) {
                    // Strip trailing \r if present
                    if (sb.isNotEmpty() && sb.last() == '\r') {
                        sb.deleteCharAt(sb.length - 1)
                    }
                    return sb.toString()
                }
                sb.append(b.toChar())
            }
        }

        /** 
         * Transfer exactly [length] bytes from [input] to [output]. 
         * Optionally records up to MAX_CAPTURE_SIZE bytes into [captureStream].
         * Returns true if capture was truncated.
         */
        internal fun transfer(
            input: InputStream, 
            output: OutputStream, 
            length: Long, 
            captureStream: ByteArrayOutputStream? = null
        ): Boolean {
            val buffer = ByteArray(BUFFER_SIZE)
            var remaining = length
            var captured = 0L
            var truncated = false
            
            while (remaining > 0) {
                val toRead = minOf(remaining.toInt(), buffer.size)
                val read = input.read(buffer, 0, toRead)
                if (read == -1) break
                output.write(buffer, 0, read)
                
                if (captureStream != null && !truncated) {
                    if (captured + read <= MAX_CAPTURE_SIZE) {
                        captureStream.write(buffer, 0, read)
                        captured += read
                    } else {
                        val allowed = (MAX_CAPTURE_SIZE - captured).toInt()
                        if (allowed > 0) captureStream.write(buffer, 0, allowed)
                        truncated = true
                    }
                }
                
                remaining -= read
            }
            if (remaining > 0) {
                throw java.io.EOFException("Premature EOF: expected $length bytes, read ${length - remaining}")
            }
            return truncated
        }

        /** 
         * Transfer chunked-encoded data, relaying chunk framing as-is. 
         * Correctly consumes and relays all trailer headers and terminating empty line (RFC 7230 §4.1).
         * Enforces a shared aggregate capture limit across ALL chunks (max [MAX_CAPTURE_SIZE] bytes).
         * Returns true if capture was truncated.
         */
        internal fun transferChunked(
            input: InputStream, 
            output: OutputStream,
            captureStream: ByteArrayOutputStream? = null
        ): Boolean {
            return ChunkedTransferCodec.streamChunkedBody(input, output, captureStream, MAX_CAPTURE_SIZE)
        }

        /** 
         * Transfer all remaining data until EOF. 
         * Returns true if capture was truncated.
         */
        internal fun transferUntilEof(
            input: InputStream, 
            output: OutputStream,
            captureStream: ByteArrayOutputStream? = null
        ): Boolean {
            val buffer = ByteArray(BUFFER_SIZE)
            var captured = 0L
            var truncated = false
            
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                output.write(buffer, 0, read)
                
                if (captureStream != null && !truncated) {
                    if (captured + read <= MAX_CAPTURE_SIZE) {
                        captureStream.write(buffer, 0, read)
                        captured += read
                    } else {
                        val allowed = (MAX_CAPTURE_SIZE - captured).toInt()
                        if (allowed > 0) captureStream.write(buffer, 0, allowed)
                        truncated = true
                    }
                }
            }
            return truncated
        }

        /**
         * Bidirectionally tunnels bytes between two pairs of streams (e.g. for 101 Switching Protocols / WebSocket upgrade).
         *
         * Shutdown and Termination Policy:
         * 1. Output Flush: When either forwarding worker reaches EOF on its inbound stream, the opposite outbound stream
         *    is flushed immediately so all in-flight bytes are delivered.
         * 2. Half-Close Attempt: The worker attempts socket-level output shutdown via `sock.shutdownOutput()`.
         *    - If supported (e.g. standard TCP sockets or modern JSSE SSLSockets), this transmits a TCP FIN or TLS close_notify
         *      alert to the remote peer, notifying it of EOF while keeping the reverse input direction open to receive
         *      further frames.
         *    - If `shutdownOutput()` throws `UnsupportedOperationException` (e.g. Android Conscrypt or TLS providers
         *      without one-direction shutdown support), genuine half-close is not supported.
         * 3. Graceful Drain / Linger on Unsupported Half-Close:
         *    When one direction finishes but socket half-close is unsupported, leaving the tunnel open indefinitely
         *    risks deadlocking if the remote peer is blocked waiting for EOF. To preserve reverse-direction traffic
         *    without hanging indefinitely, the tunnel starts a bounded drain window (`unsupportedHalfCloseLingerMs`, default 3,000ms).
         *    During this window, the reverse worker continues forwarding any in-flight or prompt responses from the peer.
         *    If the reverse worker terminates within the window, the tunnel completes normally; otherwise, `closeAll()`
         *    is invoked when the linger timer expires to cleanly terminate both workers and release resources.
         * 4. Resource Cleanup: On normal completion, timeout, cancellation, or error, `closeAll()` ensures both sockets
         *    are closed and both worker threads are cleanly joined, preventing thread and socket leaks.
         */
        internal fun tunnelBidirectional(
            in1: InputStream,
            out1: OutputStream,
            in2: InputStream,
            out2: OutputStream,
            onIn1Eof: () -> Unit = {},
            onIn2Eof: () -> Unit = {},
            sock1: Socket? = null,
            sock2: Socket? = null,
            unsupportedHalfCloseLingerMs: Long = 3000L
        ) {
            val forwardDone = java.util.concurrent.CountDownLatch(2)
            val firstWorkerDone = java.util.concurrent.CountDownLatch(1)
            val halfCloseFailed = java.util.concurrent.atomic.AtomicBoolean(false)
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)

            fun shutdownOutput(sock: Socket?, out: OutputStream, onEof: () -> Unit) {
                try {
                    out.flush()
                } catch (_: Exception) {}
                try {
                    onEof()
                } catch (_: Exception) {}
                if (sock != null && !sock.isClosed) {
                    try {
                        if (!sock.isOutputShutdown) {
                            sock.shutdownOutput()
                        }
                    } catch (_: UnsupportedOperationException) {
                        halfCloseFailed.set(true)
                    } catch (_: Exception) {
                        halfCloseFailed.set(true)
                    }
                }
            }

            fun closeAll() {
                if (closed.compareAndSet(false, true)) {
                    try { sock1?.close() } catch (_: Exception) {}
                    try { sock2?.close() } catch (_: Exception) {}
                }
            }

            try { sock1?.soTimeout = 0 } catch (_: Exception) {}
            try { sock2?.soTimeout = 0 } catch (_: Exception) {}

            // Worker 1: in1 (client/browser) -> out2 (upstream)
            val t1 = Thread({
                try {
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (!closed.get()) {
                        val read = in1.read(buffer)
                        if (read == -1) break
                        out2.write(buffer, 0, read)
                        out2.flush()
                    }
                    shutdownOutput(sock2, out2, onIn1Eof)
                } catch (_: Exception) {
                    closeAll()
                } finally {
                    firstWorkerDone.countDown()
                    forwardDone.countDown()
                }
            }, "ABS-Tunnel-1to2")
            t1.isDaemon = true
            t1.start()

            // Worker 2: in2 (upstream) -> out1 (client/browser)
            val t2 = Thread({
                try {
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (!closed.get()) {
                        val read = in2.read(buffer)
                        if (read == -1) break
                        out1.write(buffer, 0, read)
                        out1.flush()
                    }
                    shutdownOutput(sock1, out1, onIn2Eof)
                } catch (_: Exception) {
                    closeAll()
                } finally {
                    firstWorkerDone.countDown()
                    forwardDone.countDown()
                }
            }, "ABS-Tunnel-2to1")
            t2.isDaemon = true
            t2.start()

            try {
                firstWorkerDone.await()
                if (halfCloseFailed.get()) {
                    val finished = forwardDone.await(unsupportedHalfCloseLingerMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (!finished) {
                        closeAll()
                    }
                } else {
                    forwardDone.await()
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                closeAll()
            } finally {
                closeAll()
                try { t1.join(1000) } catch (_: Exception) {}
                try { t2.join(1000) } catch (_: Exception) {}
            }
        }
    }

    private val historyRepo = HttpHistoryRepository.getInstance()

    /**
     * Process the proxied HTTP request end-to-end.
     * Called from a worker thread — never from the UI thread.
     */
    fun handle() {
        var serverSocket: Socket? = null
        var serverIn: BufferedInputStream? = null
        var serverOut: OutputStream? = null
        var currentDestHost: String? = null
        var currentDestPort: Int = -1
        var bodyCapture: RequestBodyCapture? = null
        var resCapture: ResponseBodyCapture? = null
        try {
            val clientIn = BufferedInputStream(clientSocket.getInputStream())
            val clientOut = clientSocket.getOutputStream()

            while (true) {
                clientSocket.soTimeout = KEEP_ALIVE_IDLE_TIMEOUT_MS
                val requestLine = try {
                    readLine(clientIn)
                } catch (e: java.net.SocketTimeoutException) {
                    break
                } ?: break

                if (requestLine.isEmpty()) continue

                clientSocket.soTimeout = ACTIVE_READ_TIMEOUT_MS

                val parts = requestLine.split(" ")
                if (parts.size < 3) {
                    Log.w(TAG, "Malformed request line: $requestLine")
                    sendError(clientOut, 400, "Bad Request")
                    break
                }

                val method = parts[0]
                val rawUri = parts[1]
                val httpVersion = parts[2]
                val isHttp10 = httpVersion.equals("HTTP/1.0", ignoreCase = true)
                var clientConnectionClose = isHttp10

                // --- 2. Read client headers -------------------------------------
                val requestHeaders = mutableListOf<String>()
                var contentLength: Long = -1
                while (true) {
                    val headerLine = readLine(clientIn) ?: break
                    if (headerLine.isEmpty()) break  // End of headers
                    requestHeaders.add(headerLine)
                    // Track Content-Length for request body forwarding
                    if (headerLine.startsWith("Content-Length:", ignoreCase = true)) {
                        contentLength = headerLine.substringAfter(":").trim().toLongOrNull() ?: -1
                    }
                    if (headerLine.startsWith("Connection:", ignoreCase = true)) {
                        if (headerLine.contains("close", ignoreCase = true)) {
                            clientConnectionClose = true
                        } else if (headerLine.contains("keep-alive", ignoreCase = true) && isHttp10) {
                            clientConnectionClose = false
                        }
                    }
                }

                // RFC 9112 Section 6.3: Client request Transfer-Encoding validation & conflict checking
                if (ChunkedTransferCodec.hasTransferEncoding(requestHeaders)) {
                    try {
                        ChunkedTransferCodec.validateRequestTransferEncoding(requestHeaders)
                    } catch (e: Exception) {
                        Log.w(TAG, "Rejecting invalid client request Transfer-Encoding: ${e.message}")
                        sendError(clientOut, 400, "Bad Request — ${e.message}")
                        break
                    }
                }
                val reqIsChunked = ChunkedTransferCodec.isChunked(requestHeaders)

                // --- 3. Handle HTTPS CONNECT requests ---------------------------
                if (method.equals("CONNECT", ignoreCase = true)) {
                    ConnectHandler(clientSocket, clientIn, clientOut).handle(rawUri, httpVersion, requestHeaders)
                    return
                }

                // --- 4. Parse destination from the absolute URI -----------------
                val url: URL
                try {
                    url = URL(rawUri)
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot parse URI: $rawUri")
                    sendError(clientOut, 400, "Bad Request — invalid URI")
                    break
                }

            var destHost = url.host
            var destPort = if (url.port != -1) url.port else 80
            // Convert absolute URI → relative path for the upstream request
            var relativePath = if (url.path.isNullOrEmpty()) "/" else url.path +
                (if (url.query != null) "?${url.query}" else "")

            Log.i(TAG, "$method $rawUri")
            Log.i(TAG, "Connecting to $destHost:$destPort")

            var historyItem = HttpHistoryItem(
                method = method,
                url = rawUri,
                requestHeaders = listOf(requestLine) + requestHeaders
            )
            historyRepo.addOrUpdate(historyItem)

            var finalMethod = method
            var finalRawUri = rawUri
            var finalHttpVersion = httpVersion
            var finalHeaders: List<String> = requestHeaders
            var finalBody: ByteArray? = null
            var finalBodyTruncated = false
            var interceptNextResponse = false

            // --- 4B. Check Intercept Mode -----------------------------------
            val interceptManager = InterceptManager.getInstance()
            var isBodyUserModified = false

            if (interceptManager.isEnabled()) {
                val capture = readRequestBody(clientIn, contentLength, reqIsChunked)
                bodyCapture = capture
                finalBody = capture.displayBody
                finalBodyTruncated = capture.isTruncated

                val isMultipartReq = MultipartParser.isMultipart(requestHeaders.firstOrNull { it.startsWith("Content-Type:", true) })
                val parsedMultipart = if (isMultipartReq && finalBody != null) {
                    MultipartParser.parse(requestHeaders, finalBody, finalBodyTruncated)
                } else null

                val reqData = HttpRequestData(
                    method = method,
                    url = rawUri,
                    httpVersion = httpVersion,
                    headers = requestHeaders,
                    body = finalBody,
                    isBodyTruncated = finalBodyTruncated,
                    multipartData = parsedMultipart
                )

                val action = interceptManager.interceptOrPass(
                    id = historyItem.id,
                    request = reqData,
                    isHttps = false,
                    hostname = destHost
                )

                when (action) {
                    is InterceptAction.Drop -> {
                        bodyCapture.close()
                        Log.i(TAG, "HTTP request dropped by user: $method $rawUri")
                        sendError(clientOut, 403, "Forbidden — request dropped by interceptor")
                        historyRepo.addOrUpdate(
                            historyItem.copy(
                                statusCode = 403,
                                responseHeaders = listOf("HTTP/1.1 403 Forbidden", "Content-Type: text/html", "X-Intercept-Status: Dropped")
                            )
                        )
                        return
                    }
                    is InterceptAction.Forward -> {
                        interceptNextResponse = action.interceptResponse
                        val forwardedReq = action.request
                        finalMethod = forwardedReq.method
                        finalRawUri = forwardedReq.url
                        finalHttpVersion = forwardedReq.httpVersion
                        finalHeaders = forwardedReq.headers

                        // Determine if the user actually modified the body.
                        // If the body was truncated in capture, the user could not have edited the entire body;
                        // truncated inspection buffers MUST NEVER be substituted for the original body.
                        isBodyUserModified = if (capture.isTruncated) {
                            false
                        } else {
                            if (forwardedReq.body == null) {
                                capture.fullBodyBytes != null
                            } else {
                                !forwardedReq.body.contentEquals(capture.fullBodyBytes)
                            }
                        }

                        if (isBodyUserModified) {
                            finalBody = forwardedReq.body
                            finalBodyTruncated = false
                        } else {
                            finalBody = capture.displayBody
                            finalBodyTruncated = capture.isTruncated
                        }

                        val fwdMultipart = forwardedReq.multipartData ?: if (
                            MultipartParser.isMultipart(finalHeaders.firstOrNull { it.startsWith("Content-Type:", true) }) &&
                            finalBody != null
                        ) {
                            MultipartParser.parse(finalHeaders, finalBody, finalBodyTruncated)
                        } else null

                        try {
                            val newUrl = URL(finalRawUri)
                            destHost = newUrl.host
                            destPort = if (newUrl.port != -1) newUrl.port else 80
                            relativePath = if (newUrl.path.isNullOrEmpty()) "/" else newUrl.path +
                                (if (newUrl.query != null) "?${newUrl.query}" else "")
                        } catch (e: Exception) {
                            Log.w(TAG, "Cannot re-parse edited URI: $finalRawUri, keeping original host: $destHost")
                        }

                        historyItem = historyItem.copy(
                            method = finalMethod,
                            url = finalRawUri,
                            requestHeaders = listOf("$finalMethod $relativePath $finalHttpVersion") + finalHeaders,
                            requestBody = finalBody,
                            requestBodyTruncated = finalBodyTruncated,
                            multipartData = fwdMultipart
                        )
                        historyRepo.addOrUpdate(historyItem)
                    }
                }
            }

            // --- 4C. Connect or reuse connection to the destination server --
            val canReuseServer = serverSocket != null &&
                !serverSocket.isClosed &&
                serverSocket.isConnected &&
                destHost.equals(currentDestHost, ignoreCase = true) &&
                destPort == currentDestPort

            if (!canReuseServer) {
                closeQuietly(serverSocket)
                val targetSocket = Socket()
                try {
                    ProxyResourceManager.trackUpstreamSocket(targetSocket)
                    targetSocket.connect(java.net.InetSocketAddress(destHost, destPort), CONNECT_TIMEOUT_MS)
                    targetSocket.soTimeout = ACTIVE_READ_TIMEOUT_MS
                    serverSocket = targetSocket
                    serverIn = BufferedInputStream(targetSocket.getInputStream())
                    serverOut = targetSocket.getOutputStream()
                    currentDestHost = destHost
                    currentDestPort = destPort
                } catch (e: java.net.SocketTimeoutException) {
                    Log.e(TAG, "Connection timed out to $destHost:$destPort")
                    sendError(clientOut, 504, "Gateway Timeout — connection timed out to $destHost:$destPort")
                    closeQuietly(targetSocket)
                    break
                } catch (e: IOException) {
                    Log.e(TAG, "Cannot connect to $destHost:$destPort — ${e.message}")
                    sendError(clientOut, 502, "Bad Gateway — cannot reach $destHost:$destPort")
                    closeQuietly(targetSocket)
                    break
                }
            } else {
                serverSocket.soTimeout = ACTIVE_READ_TIMEOUT_MS
            }

            val curServerIn = serverIn!!
            val curServerOut = serverOut!!

            // --- 5. Forward the request to the destination ------------------
            val headersToForward = if (isBodyUserModified) {
                MultipartSerializer.normalizeFramingForForwarding(finalHeaders, finalBody)
            } else if (bodyCapture != null) {
                normalizeHeadersForUnmodifiedForward(finalHeaders, contentLength, reqIsChunked, bodyCapture.totalBytes)
            } else {
                finalHeaders
            }

            // Write reconstructed request line with relative path
            serverOut.write("$finalMethod $relativePath $finalHttpVersion\r\n".toByteArray())
            for (header in headersToForward) {
                serverOut.write("$header\r\n".toByteArray())
            }
            serverOut.write("\r\n".toByteArray())

            // Forward request body (buffered if intercepted, or streamed if unchanged)
            if (isBodyUserModified) {
                if (finalBody != null && finalBody.isNotEmpty()) {
                    serverOut.write(finalBody)
                }
                serverOut.flush()
            } else if (bodyCapture != null) {
                if (bodyCapture.tempFile != null) {
                    bodyCapture.tempFile.inputStream().buffered().use { fileIn ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        while (true) {
                            val read = fileIn.read(buffer)
                            if (read == -1) break
                            serverOut.write(buffer, 0, read)
                        }
                    }
                } else if (bodyCapture.fullBodyBytes != null && bodyCapture.fullBodyBytes.isNotEmpty()) {
                    serverOut.write(bodyCapture.fullBodyBytes)
                }
                serverOut.flush()
            } else if (contentLength > 0 || reqIsChunked) {
                val initialCap = if (contentLength > 0 && !reqIsChunked) minOf(contentLength, MAX_CAPTURE_SIZE).toInt() else 1024
                val reqBodyStream = ByteArrayOutputStream(initialCap)
                val reqTruncated = if (reqIsChunked) {
                    transferChunked(clientIn, serverOut, reqBodyStream)
                } else {
                    transfer(clientIn, serverOut, contentLength, reqBodyStream)
                }
                serverOut.flush()
                val captured = reqBodyStream.toByteArray()
                val capturedMultipart = if (
                    MultipartParser.isMultipart(finalHeaders.firstOrNull { it.startsWith("Content-Type:", true) }) &&
                    captured.isNotEmpty()
                ) {
                    MultipartParser.parse(finalHeaders, captured, reqTruncated)
                } else null

                historyItem = historyItem.copy(
                    requestBody = captured.takeIf { it.isNotEmpty() },
                    requestBodyTruncated = reqTruncated,
                    multipartData = capturedMultipart
                )
                historyRepo.addOrUpdate(historyItem)
            } else {
                serverOut.flush()
            }

            // --- 6. Read and relay the response -----------------------------
            val validatedRes: HttpResponseSecurityValidator.ValidatedResponseHeaders
            try {
                var rawStatusLine: String? = null
                var emptyLines = 0
                while (emptyLines < 5) {
                    val l = HttpResponseSecurityValidator.readLineStrict(serverIn) ?: break
                    if (l.isNotEmpty()) {
                        rawStatusLine = l
                        break
                    }
                    emptyLines++
                }
                if (rawStatusLine == null) {
                    Log.w(TAG, "No response from $destHost:$destPort")
                    sendError(clientOut, 502, "Bad Gateway — no response")
                    historyItem = historyItem.copy(
                        statusCode = 502,
                        responseHeaders = listOf("HTTP/1.1 502 Bad Gateway", "Connection: close")
                    )
                    historyRepo.addOrUpdate(historyItem)
                    return
                }

                while (true) {
                    val parsedStatus = HttpResponseSecurityValidator.validateStatusLine(rawStatusLine!!)
                    val code = parsedStatus.statusCode

                    if (code in 100..199 && code != 101) {
                        // Interim informational response (e.g. 100 Continue, 102 Processing, 103 Early Hints)
                        // Relay directly to client without intercepting and continue reading final response.
                        // Strip prohibited framing headers (Content-Length, Transfer-Encoding) per RFC 9110/9112.
                        val interimHeaders = mutableListOf<String>()
                        while (true) {
                            val headerLine = HttpResponseSecurityValidator.readLineStrict(serverIn)
                                ?: throw SecurityValidationException("Premature EOF reading interim response headers")
                            if (headerLine.isEmpty()) break
                            HttpResponseSecurityValidator.validateHeaderLine(headerLine)
                            if (!headerLine.startsWith("Content-Length:", ignoreCase = true) &&
                                !headerLine.startsWith("Transfer-Encoding:", ignoreCase = true)
                            ) {
                                interimHeaders.add(headerLine)
                            }
                        }
                        clientOut.write("${parsedStatus.rawLine}\r\n".toByteArray(Charsets.US_ASCII))
                        for (h in interimHeaders) {
                            clientOut.write("$h\r\n".toByteArray(Charsets.US_ASCII))
                        }
                        clientOut.write("\r\n".toByteArray(Charsets.US_ASCII))
                        clientOut.flush()

                        // Read next status line
                        var nextLine: String? = null
                        var nextEmptyLines = 0
                        while (nextEmptyLines < 5) {
                            val l = HttpResponseSecurityValidator.readLineStrict(serverIn) ?: break
                            if (l.isNotEmpty()) {
                                nextLine = l
                                break
                            }
                            nextEmptyLines++
                        }
                        if (nextLine == null) {
                            throw SecurityValidationException("Premature EOF waiting for final response after interim 1xx")
                        }
                        rawStatusLine = nextLine
                        continue
                    }

                    // Read headers for final response (or 101)
                    val rawHeaders = mutableListOf<String>()
                    while (true) {
                        val headerLine = HttpResponseSecurityValidator.readLineStrict(serverIn)
                            ?: throw SecurityValidationException("Premature EOF reading response headers")
                        if (headerLine.isEmpty()) break
                        rawHeaders.add(headerLine)
                    }

                    val isHeadRequest = finalMethod.equals("HEAD", ignoreCase = true)
                    validatedRes = HttpResponseSecurityValidator.validateResponse(
                        statusLine = parsedStatus,
                        rawHeaders = rawHeaders,
                        isHeadRequest = isHeadRequest
                    )
                    break
                }
            } catch (e: SecurityValidationException) {
                Log.w(TAG, "Rejecting invalid upstream HTTP response: ${e.message}")
                val errMsg = e.message ?: "Protocol Security Violation"
                sendError(clientOut, 502, "Bad Gateway — $errMsg")
                historyItem = historyItem.copy(
                    statusCode = 502,
                    responseHeaders = listOf(
                        "HTTP/1.1 502 Bad Gateway",
                        "Content-Type: text/html",
                        "Connection: close"
                    ),
                    responseBody = "<html><body><h1>502 Bad Gateway — $errMsg</h1></body></html>".toByteArray()
                )
                historyRepo.addOrUpdate(historyItem)
                return
            } catch (e: EOFException) {
                Log.w(TAG, "EOF reading upstream response: ${e.message}")
                sendError(clientOut, 502, "Bad Gateway — premature EOF")
                historyItem = historyItem.copy(
                    statusCode = 502,
                    responseHeaders = listOf("HTTP/1.1 502 Bad Gateway", "Connection: close")
                )
                historyRepo.addOrUpdate(historyItem)
                return
            }

            val statusLine = validatedRes.statusLine.rawLine
            val resHttpVersion = validatedRes.statusLine.httpVersion
            val statusCode = validatedRes.statusLine.statusCode
            val reasonPhrase = validatedRes.statusLine.reasonPhrase
            val responseHeaders = validatedRes.headers
            val responseContentLength = validatedRes.contentLength
            val isChunked = validatedRes.isChunked
            val isNoBody = validatedRes.isNoBody
            var upstreamConnectionClose = validatedRes.upstreamConnectionClose || isHttp10
            val isHeadRequest = finalMethod.equals("HEAD", ignoreCase = true)
            Log.i(TAG, "Response: $statusCode")

            if (interceptNextResponse) {
                // Buffer the response without streaming to clientOut
                val hasBody = !isNoBody && (responseContentLength > 0 || isChunked || responseContentLength == -1L)

                val capture = if (hasBody) {
                    try {
                        readResponseBody(serverIn, responseContentLength, isChunked)
                    } catch (e: IOException) {
                        Log.w(TAG, "Upstream body read failed before headers sent: ${e.message}")
                        sendError(clientOut, 502, "Bad Gateway — incomplete upstream response")
                        historyItem = historyItem.copy(
                            statusCode = 502,
                            responseHeaders = listOf("HTTP/1.1 502 Bad Gateway", "Connection: close")
                        )
                        historyRepo.addOrUpdate(historyItem)
                        return
                    }
                } else {
                    ResponseBodyCapture(displayBody = null, isTruncated = false)
                }
                resCapture = capture

                // Check for unread trailing bytes on persistent connection immediately after body read
                if (!upstreamConnectionClose && serverIn != null && serverIn.available() > 0) {
                    Log.w(TAG, "Unread trailing bytes detected on upstream persistent connection; closing socket")
                    upstreamConnectionClose = true
                }
                val decodedInspection = if (hasBody) {
                    if (capture.tempFile != null) {
                        ContentEncodingCodec.decodeFromTempFileForInspection(
                            tempFile = capture.tempFile,
                            isChunked = capture.isChunked,
                            headers = responseHeaders,
                            maxDecodedSize = MAX_CAPTURE_SIZE
                        )
                    } else {
                        ContentEncodingCodec.decodeForInspection(
                            encodedBytes = capture.displayBody,
                            headers = responseHeaders,
                            sourceTruncated = capture.isTruncated,
                            maxDecodedSize = MAX_CAPTURE_SIZE
                        )
                    }
                } else {
                    ContentEncodingCodec.DecodedContentResult(
                        decodedBytes = null,
                        encodings = emptyList(),
                        isEncoded = false,
                        isDecoded = false
                    )
                }
                val presentedBody = if (decodedInspection.isEncoded && decodedInspection.isDecoded) {
                    decodedInspection.decodedBytes
                } else {
                    capture.displayBody
                }
                val presentedTruncated = capture.isTruncated || decodedInspection.isTruncated

                val resData = HttpResponseData(
                    httpVersion = resHttpVersion,
                    statusCode = statusCode,
                    reasonPhrase = reasonPhrase,
                    headers = responseHeaders,
                    body = presentedBody,
                    isBodyTruncated = presentedTruncated,
                    contentEncoding = decodedInspection.encodingLabel,
                    isBodyDecoded = decodedInspection.isDecoded,
                    decodingError = decodedInspection.error
                )

                val resAction = interceptManager.interceptResponseOrPass(
                    id = historyItem.id,
                    response = resData,
                    requestUrl = finalRawUri,
                    requestMethod = finalMethod,
                    isHttps = false,
                    hostname = destHost
                )

                when (resAction) {
                    is ResponseInterceptAction.Drop -> {
                        Log.i(TAG, "HTTP response dropped by user: $finalMethod $finalRawUri")
                        val dropResponse = "HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: 33\r\nConnection: close\r\n\r\nResponse dropped by interceptor\r\n"
                        clientOut.write(dropResponse.toByteArray())
                        clientOut.flush()
                        historyItem = historyItem.copy(
                            statusCode = 403,
                            responseHeaders = listOf(
                                "HTTP/1.1 403 Forbidden",
                                "Content-Type: text/plain",
                                "Content-Length: 33",
                                "Connection: close",
                                "X-Intercept-Status: Response Dropped"
                            ),
                            responseBody = "Response dropped by interceptor\r\n".toByteArray()
                        )
                        historyRepo.addOrUpdate(historyItem)
                        return
                    }
                    is ResponseInterceptAction.Forward -> {
                        val forwardedRes = resAction.response
                        if (forwardedRes.statusCode == 101) {
                            val finalStatusLine = "${forwardedRes.httpVersion} ${forwardedRes.statusCode} ${forwardedRes.reasonPhrase}".trim()
                            clientOut.write("$finalStatusLine\r\n".toByteArray(Charsets.US_ASCII))
                            for (header in forwardedRes.headers) {
                                clientOut.write("$header\r\n".toByteArray(Charsets.US_ASCII))
                            }
                            clientOut.write("\r\n".toByteArray(Charsets.US_ASCII))
                            clientOut.flush()

                            historyItem = historyItem.copy(
                                statusCode = 101,
                                responseHeaders = listOf(finalStatusLine) + forwardedRes.headers
                            )
                            historyRepo.addOrUpdate(historyItem)

                            val curServerSock = serverSocket
                            tunnelBidirectional(
                                in1 = clientIn,
                                out1 = clientOut,
                                in2 = serverIn,
                                out2 = serverOut,
                                onIn1Eof = {
                                    try {
                                        if (curServerSock != null && !curServerSock.isClosed && !curServerSock.isOutputShutdown) {
                                            curServerSock.shutdownOutput()
                                        }
                                    } catch (_: Exception) {}
                                },
                                onIn2Eof = {
                                    try {
                                        if (!clientSocket.isClosed && !clientSocket.isOutputShutdown) {
                                            clientSocket.shutdownOutput()
                                        }
                                    } catch (_: Exception) {}
                                },
                                sock1 = clientSocket,
                                sock2 = curServerSock
                            )
                            return
                        }

                        val isBodyUserModified = if (presentedTruncated) {
                            false
                        } else {
                            val originalPresented = presentedBody ?: ByteArray(0)
                            val currentBody = forwardedRes.body ?: ByteArray(0)
                            !currentBody.contentEquals(originalPresented)
                        }

                        if (isBodyUserModified) {
                            val finalRes = InterceptManager.normalizeResponseFramingHeaders(forwardedRes, finalMethod)
                            val prepared = if (!isNoBody && ContentEncodingCodec.hasContentEncoding(finalRes.headers)) {
                                ContentEncodingCodec.prepareModifiedBodyForForwarding(
                                    headers = finalRes.headers,
                                    modifiedDecodedBody = finalRes.body,
                                    reencodeIfSupported = true
                                )
                            } else {
                                ContentEncodingCodec.ForwardPreparedBody(
                                    wireBytes = finalRes.body,
                                    normalizedHeaders = finalRes.headers,
                                    wasReencoded = false
                                )
                            }
                            val finalHeadersToSend = prepared.normalizedHeaders
                            val finalWireBody = prepared.wireBytes
                            val finalStatusLine = "${finalRes.httpVersion} ${finalRes.statusCode} ${finalRes.reasonPhrase}".trim()
                            clientOut.write("$finalStatusLine\r\n".toByteArray(Charsets.US_ASCII))
                            for (header in finalHeadersToSend) {
                                clientOut.write("$header\r\n".toByteArray(Charsets.US_ASCII))
                            }
                            clientOut.write("\r\n".toByteArray(Charsets.US_ASCII))

                            val shouldSendBody = !isNoBody && finalWireBody != null && finalWireBody.isNotEmpty()
                            if (shouldSendBody) {
                                clientOut.write(finalWireBody)
                            }
                            clientOut.flush()
                            capture.close()
                            resCapture = null

                            historyItem = historyItem.copy(
                                statusCode = finalRes.statusCode,
                                responseHeaders = listOf(finalStatusLine) + finalHeadersToSend,
                                responseBody = finalRes.body,
                                responseBodyTruncated = false,
                                responseContentEncoding = ContentEncodingCodec.getContentEncodings(finalHeadersToSend)
                                    .takeIf { it.isNotEmpty() }?.joinToString(", "),
                                responseBodyDecoded = prepared.wasReencoded,
                                responseDecodingError = null
                            )
                            historyRepo.addOrUpdate(historyItem)
                            val clientShouldClose = clientConnectionClose ||
                                finalHeadersToSend.any { it.startsWith("Connection:", ignoreCase = true) && it.contains("close", ignoreCase = true) }
                            if (upstreamConnectionClose) {
                                closeQuietly(serverSocket)
                                serverSocket = null
                                serverIn = null
                                serverOut = null
                                currentDestHost = null
                                currentDestPort = -1
                            }
                            if (clientShouldClose || finalRes.statusCode == 101) {
                                break
                            }
                        } else {
                            val headersToForward = normalizeResponseHeadersForUnmodifiedForward(
                                headers = forwardedRes.headers,
                                declaredContentLength = responseContentLength,
                                isChunked = capture.isChunked,
                                actualTotalBytes = capture.totalBytes,
                                isNoBody = isNoBody,
                                statusCode = forwardedRes.statusCode
                            )
                            val finalStatusLine = "${forwardedRes.httpVersion} ${forwardedRes.statusCode} ${forwardedRes.reasonPhrase}".trim()
                            clientOut.write("$finalStatusLine\r\n".toByteArray(Charsets.US_ASCII))
                            for (header in headersToForward) {
                                clientOut.write("$header\r\n".toByteArray(Charsets.US_ASCII))
                            }
                            clientOut.write("\r\n".toByteArray(Charsets.US_ASCII))

                            val shouldSendBody = !isNoBody
                            if (shouldSendBody) {
                                if (capture.tempFile != null) {
                                    capture.tempFile.inputStream().buffered().use { fileIn ->
                                        val buffer = ByteArray(BUFFER_SIZE)
                                        while (true) {
                                            val read = fileIn.read(buffer)
                                            if (read == -1) break
                                            clientOut.write(buffer, 0, read)
                                        }
                                    }
                                } else if (capture.fullBodyBytes != null && capture.fullBodyBytes.isNotEmpty()) {
                                    clientOut.write(capture.fullBodyBytes)
                                }
                            }
                            clientOut.flush()
                            capture.close()
                            resCapture = null

                            historyItem = historyItem.copy(
                                statusCode = forwardedRes.statusCode,
                                responseHeaders = listOf(finalStatusLine) + headersToForward,
                                responseBody = presentedBody,
                                responseBodyTruncated = presentedTruncated,
                                responseContentEncoding = decodedInspection.encodingLabel,
                                responseBodyDecoded = decodedInspection.isDecoded,
                                responseDecodingError = decodedInspection.error
                            )
                            historyRepo.addOrUpdate(historyItem)

                            val clientShouldClose = clientConnectionClose ||
                                headersToForward.any { it.startsWith("Connection:", ignoreCase = true) && it.contains("close", ignoreCase = true) }
                            if (upstreamConnectionClose) {
                                closeQuietly(serverSocket)
                                serverSocket = null
                                serverIn = null
                                serverOut = null
                                currentDestHost = null
                                currentDestPort = -1
                            }
                            if (clientShouldClose || forwardedRes.statusCode == 101) {
                                break
                            }
                        }
                    }
                }
            } else {
                // Normal streaming response path
                clientOut.write("$statusLine\r\n".toByteArray(Charsets.US_ASCII))
                for (header in responseHeaders) {
                    clientOut.write("$header\r\n".toByteArray(Charsets.US_ASCII))
                }
                clientOut.write("\r\n".toByteArray(Charsets.US_ASCII))
                clientOut.flush()

                historyItem = historyItem.copy(
                    statusCode = statusCode,
                    responseHeaders = listOf(statusLine) + responseHeaders
                )
                historyRepo.addOrUpdate(historyItem)

                // Forward response body if applicable
                val hasBody = !isNoBody && (responseContentLength > 0 || isChunked || responseContentLength == -1L)
                if (hasBody) {
                    val initialCap = if (responseContentLength > 0) {
                        minOf(responseContentLength, MAX_CAPTURE_SIZE).toInt()
                    } else {
                        minOf(MAX_CAPTURE_SIZE.toInt(), 16384)
                    }
                    val resBodyStream = ByteArrayOutputStream(initialCap)
                    val resTruncated = if (isChunked) {
                        transferChunked(serverIn, clientOut, resBodyStream)
                    } else if (responseContentLength > 0) {
                        transfer(serverIn, clientOut, responseContentLength, resBodyStream)
                    } else {
                        transferUntilEof(serverIn, clientOut, resBodyStream)
                    }
                    clientOut.flush()

                    // Check for unread trailing bytes on persistent connection immediately after body read
                    if (!upstreamConnectionClose && serverIn != null && serverIn.available() > 0) {
                        Log.w(TAG, "Unread trailing bytes detected on upstream persistent connection; closing socket")
                        upstreamConnectionClose = true
                    }

                    val captured = resBodyStream.toByteArray()
                    val decodedInspection = ContentEncodingCodec.decodeForInspection(
                        encodedBytes = captured,
                        headers = responseHeaders,
                        sourceTruncated = resTruncated,
                        maxDecodedSize = MAX_CAPTURE_SIZE
                    )
                    val historyBody = if (decodedInspection.isEncoded && decodedInspection.isDecoded) {
                        decodedInspection.decodedBytes?.takeIf { it.isNotEmpty() }
                    } else {
                        captured.takeIf { it.isNotEmpty() }
                    }
                    historyItem = historyItem.copy(
                        responseBody = historyBody,
                        responseBodyTruncated = resTruncated || decodedInspection.isTruncated,
                        responseContentEncoding = decodedInspection.encodingLabel,
                        responseBodyDecoded = decodedInspection.isDecoded,
                        responseDecodingError = decodedInspection.error
                    )
                    historyRepo.addOrUpdate(historyItem)
                }

                if (statusCode == 101) {
                    val curServerSock = serverSocket
                    tunnelBidirectional(
                        in1 = clientIn,
                        out1 = clientOut,
                        in2 = serverIn,
                        out2 = serverOut,
                        onIn1Eof = {
                            try {
                                if (curServerSock != null && !curServerSock.isClosed && !curServerSock.isOutputShutdown) {
                                    curServerSock.shutdownOutput()
                                }
                            } catch (_: Exception) {}
                        },
                        onIn2Eof = {
                            try {
                                if (!clientSocket.isClosed && !clientSocket.isOutputShutdown) {
                                    clientSocket.shutdownOutput()
                                }
                            } catch (_: Exception) {}
                        },
                        sock1 = clientSocket,
                        sock2 = curServerSock
                    )
                    return
                }

                val clientShouldClose = clientConnectionClose ||
                    responseHeaders.any { it.startsWith("Connection:", ignoreCase = true) && it.contains("close", ignoreCase = true) }
                if (upstreamConnectionClose) {
                    closeQuietly(serverSocket)
                    serverSocket = null
                    serverIn = null
                    serverOut = null
                    currentDestHost = null
                    currentDestPort = -1
                }
                if (clientShouldClose || statusCode == 101) {
                    break
                }
            }

            bodyCapture?.close()
            bodyCapture = null
            resCapture?.close()
            resCapture = null
        }

        } catch (e: java.net.SocketTimeoutException) {
            Log.w(TAG, "Socket read timed out: ${e.message}")
        } catch (e: IOException) {
            if (clientSocket.isClosed) {
                Log.d(TAG, "Client disconnected")
            } else {
                Log.e(TAG, "Error handling HTTP request: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error handling HTTP request", e)
        } finally {
            bodyCapture?.close()
            resCapture?.close()
            closeQuietly(serverSocket)
            closeQuietly(clientSocket)
        }
    }

    /**
     * Holds the captured request body for inspection/history, as well as the complete original body
     * (either in memory or backed by a temporary file) for forwarding.
     */
    internal data class RequestBodyCapture(
        val displayBody: ByteArray?,
        val isTruncated: Boolean,
        val fullBodyBytes: ByteArray? = null,
        val tempFile: File? = null,
        val isChunked: Boolean = false,
        val totalBytes: Long = 0L
    ) : AutoCloseable {
        override fun close() {
            try {
                tempFile?.delete()
            } catch (_: Exception) {}
        }
    }

    /**
     * Holds the captured response body for inspection/history, as well as the complete original body
     * (either in memory or backed by a temporary file) for forwarding.
     */
    internal data class ResponseBodyCapture(
        val displayBody: ByteArray? = null,
        val isTruncated: Boolean = false,
        val fullBodyBytes: ByteArray? = null,
        val tempFile: File? = null,
        val isChunked: Boolean = false,
        val totalBytes: Long = 0L
    ) : AutoCloseable {
        override fun close() {
            try {
                tempFile?.delete()
            } catch (_: Exception) {}
        }
    }

    /**
     * Reads the incoming request body from [input] when Intercept is enabled.
     * Bounded capture of at most [MAX_CAPTURE_SIZE] (1 MB) is kept in memory for UI display and history.
     * If the body exceeds [MAX_CAPTURE_SIZE], the complete original body is spooled to a temporary file
     * to guarantee binary fidelity and prevent OutOfMemoryError.
     * For chunked requests, preserves the entire raw chunked stream (framing, extensions, trailers)
     * while decoding chunk data into the display buffer.
     */
    internal fun readRequestBody(
        input: InputStream,
        contentLength: Long,
        isChunked: Boolean
    ): RequestBodyCapture {
        if (contentLength <= 0 && !isChunked) {
            return RequestBodyCapture(displayBody = null, isTruncated = false)
        }

        if (isChunked) {
            val chunkCapture = ChunkedTransferCodec.captureChunkedBody(input, MAX_CAPTURE_SIZE, "abs_chunked_req_")
            return RequestBodyCapture(
                displayBody = chunkCapture.displayBody.takeIf { it.isNotEmpty() },
                isTruncated = chunkCapture.isTruncated,
                fullBodyBytes = chunkCapture.fullBodyBytes,
                tempFile = chunkCapture.tempFile,
                isChunked = true,
                totalBytes = chunkCapture.totalRawBytes
            )
        } else if (contentLength > 0) {
            if (contentLength <= MAX_CAPTURE_SIZE) {
                // Entire body fits in memory
                val buffer = ByteArray(contentLength.toInt())
                var offset = 0
                while (offset < buffer.size) {
                    val read = input.read(buffer, offset, buffer.size - offset)
                    if (read == -1) break
                    offset += read
                }
                if (offset < buffer.size) {
                    throw java.io.EOFException("Premature EOF reading request body: expected $contentLength bytes, got $offset")
                }
                val actualBytes = if (offset == buffer.size) buffer else buffer.copyOf(offset)
                return RequestBodyCapture(
                    displayBody = actualBytes.takeIf { it.isNotEmpty() },
                    isTruncated = false,
                    fullBodyBytes = actualBytes,
                    tempFile = null,
                    isChunked = false,
                    totalBytes = actualBytes.size.toLong()
                )
            } else {
                // Large body exceeds MAX_CAPTURE_SIZE — stream to temp file while capturing first MAX_CAPTURE_SIZE
                val tempFile = ProxyResourceManager.createTempFile("abs_req_body_")
                val displayStream = ByteArrayOutputStream(MAX_CAPTURE_SIZE.toInt())
                var remaining = contentLength
                val buffer = ByteArray(BUFFER_SIZE)
                var captured = 0L
                var totalWritten = 0L

                try {
                    tempFile.outputStream().buffered().use { fileOut ->
                        while (remaining > 0) {
                            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                            val read = input.read(buffer, 0, toRead)
                            if (read == -1) break
                            fileOut.write(buffer, 0, read)
                            totalWritten += read

                            if (captured < MAX_CAPTURE_SIZE) {
                                val allowed = minOf(read.toLong(), MAX_CAPTURE_SIZE - captured).toInt()
                                displayStream.write(buffer, 0, allowed)
                                captured += allowed
                            }

                            remaining -= read
                        }
                        fileOut.flush()
                    }
                } catch (e: Exception) {
                    tempFile.delete()
                    throw e
                }

                if (totalWritten < contentLength) {
                    tempFile.delete()
                    throw java.io.EOFException("Premature EOF reading request body: expected $contentLength bytes, got $totalWritten")
                }

                return RequestBodyCapture(
                    displayBody = displayStream.toByteArray().takeIf { it.isNotEmpty() },
                    isTruncated = true,
                    fullBodyBytes = null,
                    tempFile = tempFile,
                    isChunked = false,
                    totalBytes = totalWritten
                )
            }
        }

        return RequestBodyCapture(displayBody = null, isTruncated = false)
    }

    /**
     * Ensures Content-Length or Transfer-Encoding: chunked headers accurately describe
     * the unmodified forwarded request body.
     */
    internal fun normalizeHeadersForUnmodifiedForward(
        headers: List<String>,
        originalContentLength: Long,
        isChunked: Boolean,
        actualTotalBytes: Long
    ): List<String> {
        val normalized = mutableListOf<String>()
        val targetLength = if (originalContentLength > 0) originalContentLength else actualTotalBytes

        if (isChunked) {
            var hasTe = false
            for (h in headers) {
                val trimmed = h.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("Content-Length:", ignoreCase = true)) continue
                if (trimmed.startsWith("Transfer-Encoding:", ignoreCase = true)) {
                    normalized.add(trimmed)
                    hasTe = true
                    continue
                }
                normalized.add(trimmed)
            }
            if (!hasTe) {
                normalized.add("Transfer-Encoding: chunked")
            }
        } else if (targetLength > 0) {
            var hasCl = false
            for (h in headers) {
                val trimmed = h.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("Transfer-Encoding:", ignoreCase = true)) continue
                if (trimmed.startsWith("Content-Length:", ignoreCase = true)) {
                    normalized.add("Content-Length: $targetLength")
                    hasCl = true
                    continue
                }
                normalized.add(trimmed)
            }
            if (!hasCl) {
                normalized.add("Content-Length: $targetLength")
            }
        } else {
            for (h in headers) {
                val trimmed = h.trim()
                if (trimmed.isEmpty()) continue
                normalized.add(trimmed)
            }
        }
        return normalized
    }

    /**
     * Reads an upstream response body into memory bounded by [MAX_CAPTURE_SIZE] (1 MB).
     * If the body exceeds [MAX_CAPTURE_SIZE], the complete original response is spooled to a temporary file
     * to guarantee binary fidelity and prevent OutOfMemoryError.
     * Supports Content-Length, Transfer-Encoding: chunked with trailers, and EOF framing.
     */
    internal fun readResponseBody(
        input: InputStream,
        contentLength: Long,
        isChunked: Boolean
    ): ResponseBodyCapture {
        if (contentLength <= 0 && !isChunked && contentLength != -1L) {
            return ResponseBodyCapture(displayBody = null, isTruncated = false)
        }

        if (isChunked) {
            val chunkCapture = ChunkedTransferCodec.captureChunkedBody(input, MAX_CAPTURE_SIZE, "abs_res_chunked_")
            return ResponseBodyCapture(
                displayBody = chunkCapture.displayBody.takeIf { it.isNotEmpty() },
                isTruncated = chunkCapture.isTruncated,
                fullBodyBytes = chunkCapture.fullBodyBytes,
                tempFile = chunkCapture.tempFile,
                isChunked = true,
                totalBytes = chunkCapture.totalRawBytes
            )
        } else if (contentLength > 0) {
            if (contentLength <= MAX_CAPTURE_SIZE) {
                val buffer = ByteArray(contentLength.toInt())
                var offset = 0
                while (offset < buffer.size) {
                    val read = input.read(buffer, offset, buffer.size - offset)
                    if (read == -1) break
                    offset += read
                }
                if (offset < buffer.size) {
                    throw java.io.EOFException("Premature EOF reading response body: expected $contentLength bytes, got $offset")
                }
                val actualBytes = buffer
                return ResponseBodyCapture(
                    displayBody = actualBytes,
                    isTruncated = false,
                    fullBodyBytes = actualBytes,
                    tempFile = null,
                    isChunked = false,
                    totalBytes = actualBytes.size.toLong()
                )
            } else {
                val tempFile = ProxyResourceManager.createTempFile("abs_res_body_")
                val displayStream = ByteArrayOutputStream(MAX_CAPTURE_SIZE.toInt())
                var remaining = contentLength
                val buffer = ByteArray(BUFFER_SIZE)
                var captured = 0L
                var totalWritten = 0L

                try {
                    tempFile.outputStream().buffered().use { fileOut ->
                        while (remaining > 0) {
                            val toRead = minOf(remaining, buffer.size.toLong()).toInt()
                            val read = input.read(buffer, 0, toRead)
                            if (read == -1) break
                            fileOut.write(buffer, 0, read)
                            totalWritten += read

                            if (captured < MAX_CAPTURE_SIZE) {
                                val allowed = minOf(read.toLong(), MAX_CAPTURE_SIZE - captured).toInt()
                                displayStream.write(buffer, 0, allowed)
                                captured += allowed
                            }

                            remaining -= read
                        }
                        fileOut.flush()
                    }
                } catch (e: Exception) {
                    tempFile.delete()
                    throw e
                }

                if (totalWritten < contentLength) {
                    tempFile.delete()
                    throw java.io.EOFException("Premature EOF reading response body: expected $contentLength bytes, got $totalWritten")
                }

                return ResponseBodyCapture(
                    displayBody = displayStream.toByteArray(),
                    isTruncated = true,
                    fullBodyBytes = null,
                    tempFile = tempFile,
                    isChunked = false,
                    totalBytes = totalWritten
                )
            }
        } else {
            // EOF framing (read until input.read() == -1)
            var tempFile: File? = null
            var fileOut: OutputStream? = null
            val memoryStream = ByteArrayOutputStream(minOf(MAX_CAPTURE_SIZE.toInt(), 16384))
            val displayStream = ByteArrayOutputStream(minOf(MAX_CAPTURE_SIZE.toInt(), 16384))
            var totalBytesRead = 0L
            var truncated = false
            val buffer = ByteArray(BUFFER_SIZE)

            try {
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break

                    if (tempFile != null) {
                        fileOut!!.write(buffer, 0, read)
                    } else if (totalBytesRead + read <= MAX_CAPTURE_SIZE) {
                        memoryStream.write(buffer, 0, read)
                    } else {
                        tempFile = ProxyResourceManager.createTempFile("abs_res_eof_")
                        val fos = tempFile!!.outputStream().buffered()
                        fileOut = fos
                        memoryStream.writeTo(fos)
                        fos.write(buffer, 0, read)
                    }

                    if (!truncated) {
                        val allowed = minOf(read.toLong(), MAX_CAPTURE_SIZE - totalBytesRead).toInt()
                        if (allowed > 0) {
                            displayStream.write(buffer, 0, allowed)
                        }
                        if (totalBytesRead + read >= MAX_CAPTURE_SIZE) {
                            truncated = true
                        }
                    }

                    totalBytesRead += read
                }
            } catch (e: Exception) {
                fileOut?.flush()
                fileOut?.close()
                tempFile?.delete()
                throw e
            } finally {
                fileOut?.flush()
                fileOut?.close()
            }

            return if (tempFile != null) {
                ResponseBodyCapture(
                    displayBody = displayStream.toByteArray(),
                    isTruncated = true,
                    fullBodyBytes = null,
                    tempFile = tempFile,
                    isChunked = false,
                    totalBytes = totalBytesRead
                )
            } else {
                val bytes = memoryStream.toByteArray()
                ResponseBodyCapture(
                    displayBody = bytes.takeIf { it.isNotEmpty() },
                    isTruncated = false,
                    fullBodyBytes = bytes,
                    tempFile = null,
                    isChunked = false,
                    totalBytes = totalBytesRead
                )
            }
        }
    }

    /**
     * Ensures Content-Length or Transfer-Encoding: chunked headers accurately describe
     * the unmodified forwarded response body.
     */
    internal fun normalizeResponseHeadersForUnmodifiedForward(
        headers: List<String>,
        declaredContentLength: Long,
        isChunked: Boolean,
        actualTotalBytes: Long,
        isNoBody: Boolean,
        statusCode: Int? = null
    ): List<String> {
        if (statusCode == 205) {
            val filtered = headers.filterNot {
                it.startsWith("Content-Length:", ignoreCase = true) ||
                it.startsWith("Transfer-Encoding:", ignoreCase = true)
            }.toMutableList()
            filtered.add("Content-Length: 0")
            return filtered
        }
        if (statusCode == 204 || (statusCode != null && statusCode in 100..199)) {
            return headers.filterNot {
                it.startsWith("Content-Length:", ignoreCase = true) ||
                it.startsWith("Transfer-Encoding:", ignoreCase = true)
            }
        }
        if (isNoBody) {
            val hasContentLength = headers.any { it.startsWith("Content-Length:", ignoreCase = true) }
            val hasTransferEncoding = headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) }
            return if (hasContentLength && hasTransferEncoding) {
                // Conflicting framing headers: preserve Content-Length metadata, strip conflicting Transfer-Encoding
                headers.filterNot { it.startsWith("Transfer-Encoding:", ignoreCase = true) }
            } else {
                // Preserve valid metadata (e.g. Transfer-Encoding only or Content-Length only for HEAD/304)
                headers
            }
        }
        val normalized = mutableListOf<String>()
        if (isChunked) {
            var hasTe = false
            for (h in headers) {
                val trimmed = h.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("Content-Length:", ignoreCase = true)) continue
                if (trimmed.startsWith("Transfer-Encoding:", ignoreCase = true)) {
                    normalized.add(trimmed)
                    hasTe = true
                    continue
                }
                normalized.add(trimmed)
            }
            if (!hasTe) {
                normalized.add("Transfer-Encoding: chunked")
            }
        } else if (declaredContentLength > 0 || actualTotalBytes > 0) {
            val targetLen = if (declaredContentLength > 0) declaredContentLength else actualTotalBytes
            var hasCl = false
            for (h in headers) {
                val trimmed = h.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("Transfer-Encoding:", ignoreCase = true)) continue
                if (trimmed.startsWith("Content-Length:", ignoreCase = true)) {
                    normalized.add("Content-Length: $targetLen")
                    hasCl = true
                    continue
                }
                normalized.add(trimmed)
            }
            if (!hasCl) {
                normalized.add("Content-Length: $targetLen")
            }
        } else {
            for (h in headers) {
                val trimmed = h.trim()
                if (trimmed.isEmpty()) continue
                normalized.add(trimmed)
            }
        }
        return normalized
    }

    /** Send a minimal HTTP error response to the client. */
    private fun sendError(output: OutputStream, code: Int, message: String) {
        try {
            val body = "<html><body><h1>$code $message</h1></body></html>"
            val response = "HTTP/1.1 $code $message\r\n" +
                "Content-Type: text/html\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                body
            output.write(response.toByteArray())
            output.flush()
        } catch (e: IOException) {
            Log.e(TAG, "Failed to send error response", e)
        }
    }

    private fun closeQuietly(socket: Socket?) {
        ProxyResourceManager.untrackUpstreamSocket(socket)
        try {
            socket?.close()
        } catch (_: IOException) {
            // ignore
        }
    }
}