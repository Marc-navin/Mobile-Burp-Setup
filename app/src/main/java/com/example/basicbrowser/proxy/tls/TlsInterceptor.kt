package com.example.basicbrowser.proxy.tls

import android.util.Log
import com.example.basicbrowser.data.model.HttpHistoryItem
import com.example.basicbrowser.data.repository.HttpHistoryRepository
import com.example.basicbrowser.proxy.intercept.HttpRequestData
import com.example.basicbrowser.proxy.intercept.HttpResponseData
import com.example.basicbrowser.proxy.intercept.InterceptAction
import com.example.basicbrowser.proxy.intercept.InterceptManager
import com.example.basicbrowser.proxy.intercept.ResponseInterceptAction
import com.example.basicbrowser.proxy.multipart.MultipartParser
import com.example.basicbrowser.proxy.multipart.MultipartSerializer
import com.example.basicbrowser.proxy.ProxyResourceManager
import com.example.basicbrowser.proxy.chunked.ChunkedTransferCodec
import com.example.basicbrowser.proxy.encoding.ContentEncodingCodec
import com.example.basicbrowser.proxy.security.HttpResponseSecurityValidator
import com.example.basicbrowser.proxy.security.SecurityValidationException
import java.io.EOFException
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Performs HTTPS TLS interception (MITM) for the local proxy.
 *
 * ## Flow
 *
 * After [com.example.basicbrowser.proxy.ConnectHandler] has:
 * 1. Received `CONNECT host:port` from the WebView
 * 2. Opened a raw TCP connection to the destination
 * 3. Replied with `200 Connection Established`
 *
 * This interceptor:
 * 1. Wraps the **client socket** in an [SSLSocket] in **server mode**,
 *    presenting a per-host certificate signed by the Development CA.
 * 2. Wraps the **upstream socket** in an [SSLSocket] in **client mode**,
 *    using the Android system default trust store.
 * 3. Reads decrypted HTTP requests from the browser, forwards them to
 *    the upstream server, reads the response, and forwards it back.
 * 4. Records intercepted requests/responses in [HttpHistoryRepository].
 *
 * ## Security
 *
 * - **Browser-side**: Uses a per-host certificate from
 *   [CertificateGenerator], signed by the Development CA.
 *   The WebView trusts this via [DevCaSslErrorHandler].
 * - **Upstream-side**: Uses the system default [SSLSocketFactory],
 *   which validates the real server certificate against the Android
 *   system trust store. No trust-all TrustManagers are used. Hostname
 *   verification is NOT bypassed.
 * - Private keys are never logged or exposed.
 * - This interceptor is scoped to this development browser only.
 *
 * ## Keep-Alive
 *
 * The relay loop supports HTTP/1.1 keep-alive: after forwarding one
 * request-response pair, it loops to handle the next request on the
 * same TLS connection, until either side closes the connection.
 */
object TlsInterceptor {

    private const val TAG = "TlsInterceptor"
    private const val BUFFER_SIZE = 16384
    private const val MAX_CAPTURE_SIZE = 1024 * 1024L // 1 MB
    internal const val KEEP_ALIVE_IDLE_TIMEOUT_MS = 10_000
    private const val ACTIVE_READ_TIMEOUT_MS = 30_000

    private val historyRepo get() = HttpHistoryRepository.getInstance()

    /**
     * Performs TLS interception on an established CONNECT tunnel.
     *
     * This method blocks the calling thread until the connection is
     * closed by either side.
     *
     * @param clientSocket The raw TCP socket connected to the WebView.
     * @param clientIn The [BufferedInputStream] from the client socket
     *   (may contain bytes already buffered by the CONNECT handler).
     * @param clientOut The [OutputStream] to the client socket.
     * @param upstreamSocket The raw TCP socket connected to the
     *   destination server.
     * @param hostname The destination hostname (e.g. "example.com").
     */
    fun intercept(
        clientSocket: Socket,
        clientIn: BufferedInputStream,
        clientOut: OutputStream,
        upstreamSocket: Socket,
        hostname: String
    ) {
        var browserSslSocket: SSLSocket? = null
        var upstreamSslSocket: SSLSocket? = null
        ProxyResourceManager.trackUpstreamSocket(upstreamSocket)

        try {
            // 1. Generate (or retrieve cached) per-host certificate
            val hostCert = CertificateGenerator.getOrCreate(hostname)
            val serverSslContext = CertificateGenerator.createSslContext(hostCert)

            // 2. Browser-side TLS (server mode)
            //    Wrap the client socket so we present our per-host cert
            browserSslSocket = serverSslContext.socketFactory.createSocket(
                clientSocket,
                clientSocket.inetAddress?.hostAddress,
                clientSocket.port,
                /* autoClose = */ false
            ) as SSLSocket
            ProxyResourceManager.trackUpstreamSocket(browserSslSocket)
            browserSslSocket.soTimeout = ACTIVE_READ_TIMEOUT_MS
            browserSslSocket.useClientMode = false
            browserSslSocket.startHandshake()
            Log.i(TAG, "Browser-side TLS handshake completed for '$hostname'")

            // 3. Upstream-side TLS (client mode)
            //    Use the system default SSLSocketFactory which validates
            //    the real server's certificate against the Android trust store.
            //    Configure HTTPS endpoint identification algorithm to enforce
            //    strict RFC 2818/6125 hostname verification.
            val systemSslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
            upstreamSslSocket = systemSslFactory.createSocket(
                upstreamSocket,
                hostname,
                upstreamSocket.port,
                /* autoClose = */ false
            ) as SSLSocket
            ProxyResourceManager.trackUpstreamSocket(upstreamSslSocket)
            upstreamSslSocket.soTimeout = ACTIVE_READ_TIMEOUT_MS
            upstreamSslSocket.useClientMode = true

            val sslParams = upstreamSslSocket.sslParameters
            sslParams.endpointIdentificationAlgorithm = "HTTPS"
            upstreamSslSocket.sslParameters = sslParams

            upstreamSslSocket.startHandshake()
            Log.i(TAG, "Upstream TLS handshake completed for '$hostname' (hostname verification enabled)")

            // 4. HTTP relay loop (supports keep-alive)
            val browserIn = BufferedInputStream(browserSslSocket.inputStream)
            val browserOut = browserSslSocket.outputStream
            val upstreamIn = BufferedInputStream(upstreamSslSocket.inputStream)
            val upstreamOut = upstreamSslSocket.outputStream

            relayLoop(
                browserSslSocket,
                upstreamSslSocket,
                browserIn,
                browserOut,
                upstreamIn,
                upstreamOut,
                hostname
            )

        } catch (e: javax.net.ssl.SSLHandshakeException) {
            Log.w(TAG, "TLS handshake failed for '$hostname': ${e.message}")
        } catch (e: javax.net.ssl.SSLException) {
            Log.w(TAG, "TLS error for '$hostname': ${e.message}")
        } catch (e: java.net.SocketTimeoutException) {
            Log.w(TAG, "Socket timed out for '$hostname': ${e.message}")
        } catch (e: IOException) {
            // Normal — connection closed by browser or server
            Log.d(TAG, "Connection closed for '$hostname': ${e.message}")
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error intercepting '$hostname'", e)
        } finally {
            closeQuietly(browserSslSocket)
            closeQuietly(upstreamSslSocket)
            closeQuietly(clientSocket)
            closeQuietly(upstreamSocket)
            Log.d(TAG, "Interception ended for '$hostname'")
        }
    }

    // ------------------------------------------------------------------ //
    //  HTTP Relay
    // ------------------------------------------------------------------ //

    /**
     * Reads HTTP requests from the browser and relays them to the
     * upstream server, then reads the upstream response and relays
     * it back. Loops for HTTP/1.1 keep-alive connections.
     */
    internal fun relayLoop(
        browserSocket: Socket,
        upstreamSocket: Socket,
        browserIn: BufferedInputStream,
        browserOut: OutputStream,
        upstreamIn: BufferedInputStream,
        upstreamOut: OutputStream,
        hostname: String
    ) {
        relayLoop@ while (true) {
            // Set idle keep-alive timeout when waiting for a new request
            browserSocket.soTimeout = KEEP_ALIVE_IDLE_TIMEOUT_MS

            // --- Read request line ---
            val requestLine = try {
                readLine(browserIn)
            } catch (e: java.net.SocketTimeoutException) {
                Log.d(TAG, "Keep-alive idle connection timed out for $hostname")
                break
            } ?: break

            if (requestLine.isEmpty()) continue

            // An active request has begun — switch to active transfer timeout
            browserSocket.soTimeout = ACTIVE_READ_TIMEOUT_MS
            upstreamSocket.soTimeout = ACTIVE_READ_TIMEOUT_MS

            var bodyCapture: RequestBodyCapture? = null
            var resCapture: ResponseBodyCapture? = null
            var isBodyUserModified = false
            try {
                // --- Read request headers ---
                val requestHeaders = mutableListOf<String>()
                var reqContentLength: Long = -1
                var clientConnectionClose = false
                while (true) {
                    val headerLine = readLine(browserIn) ?: break
                    if (headerLine.isEmpty()) break
                    requestHeaders.add(headerLine)
                    if (headerLine.startsWith("Content-Length:", ignoreCase = true)) {
                        reqContentLength = headerLine.substringAfter(":").trim().toLongOrNull() ?: -1
                    }
                    if (headerLine.startsWith("Connection:", ignoreCase = true)) {
                        if (headerLine.contains("close", ignoreCase = true)) {
                            clientConnectionClose = true
                        }
                    }
                }

                // RFC 9112 Section 6.3: Client request Transfer-Encoding validation & conflict checking
                if (ChunkedTransferCodec.hasTransferEncoding(requestHeaders)) {
                    try {
                        ChunkedTransferCodec.validateRequestTransferEncoding(requestHeaders)
                    } catch (e: Exception) {
                        Log.w(TAG, "Rejecting invalid client HTTPS request Transfer-Encoding: ${e.message}")
                        val dropResponse = "HTTP/1.1 400 Bad Request\r\nContent-Type: text/plain\r\nContent-Length: ${e.message?.length ?: 11}\r\nConnection: close\r\n\r\n${e.message ?: "Bad Request"}"
                        try {
                            browserOut.write(dropResponse.toByteArray())
                            browserOut.flush()
                        } catch (_: Exception) {}
                        break@relayLoop
                    }
                }
                val reqIsChunked = ChunkedTransferCodec.isChunked(requestHeaders)

                // Parse method and URL for logging/history
                val parts = requestLine.split(" ", limit = 3)
                val method = if (parts.isNotEmpty()) parts[0] else "?"
                val path = if (parts.size > 1) parts[1] else "/"
                val httpVersion = if (parts.size > 2) parts[2] else "HTTP/1.1"
                val fullUrl = "https://$hostname$path"

                val isHttp10 = httpVersion.equals("HTTP/1.0", ignoreCase = true)
                // HTTP/1.0 defaults to close unless keep-alive is explicitly requested
                if (isHttp10 && !requestHeaders.any { it.startsWith("Connection:", ignoreCase = true) && it.contains("keep-alive", ignoreCase = true) }) {
                    clientConnectionClose = true
                }

                Log.i(TAG, "$method $fullUrl ($httpVersion)")

                // Create history item
                var historyItem = HttpHistoryItem(
                    method = method,
                    url = fullUrl,
                    requestHeaders = listOf(requestLine) + requestHeaders
                )
                historyRepo.addOrUpdate(historyItem)

                var finalMethod = method
                var finalPath = path
                var finalHttpVersion = if (parts.size > 2) parts[2] else "HTTP/1.1"
                var finalHeaders: List<String> = requestHeaders
                var finalBody: ByteArray? = null
                var finalBodyTruncated = false
                var interceptNextResponse = false

                // --- Check Intercept Mode ---------------------------------------
                val interceptManager = InterceptManager.getInstance()
                if (interceptManager.isEnabled()) {
                    val capture = readRequestBody(browserIn, reqContentLength, reqIsChunked)
                    bodyCapture = capture
                    finalBody = capture.displayBody.takeIf { it.isNotEmpty() }
                    finalBodyTruncated = capture.isTruncated

                    val isMultipartReq = MultipartParser.isMultipart(requestHeaders.firstOrNull { it.startsWith("Content-Type:", true) })
                    val parsedMultipart = if (isMultipartReq && finalBody != null) {
                        MultipartParser.parse(requestHeaders, finalBody, finalBodyTruncated)
                    } else null

                    val reqData = HttpRequestData(
                        method = method,
                        url = fullUrl,
                        httpVersion = finalHttpVersion,
                        headers = requestHeaders,
                        body = finalBody,
                        isBodyTruncated = finalBodyTruncated,
                        multipartData = parsedMultipart
                    )

                    val action = interceptManager.interceptOrPass(
                        id = historyItem.id,
                        request = reqData,
                        isHttps = true,
                        hostname = hostname
                    )

                    when (action) {
                        is InterceptAction.Drop -> {
                            Log.i(TAG, "HTTPS request dropped by user: $method $fullUrl")
                            val dropResponse = "HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: 32\r\nConnection: close\r\n\r\nRequest dropped by interceptor\r\n"
                            try {
                                browserOut.write(dropResponse.toByteArray())
                                browserOut.flush()
                            } catch (_: IOException) {}
                            historyRepo.addOrUpdate(
                                historyItem.copy(
                                    statusCode = 403,
                                    responseHeaders = listOf("HTTP/1.1 403 Forbidden", "Content-Type: text/plain", "X-Intercept-Status: Dropped")
                                )
                            )
                            break@relayLoop // End keep-alive connection
                        }
                        is InterceptAction.Forward -> {
                            interceptNextResponse = action.interceptResponse
                            val forwardedReq = action.request
                            finalMethod = forwardedReq.method
                            finalPath = try {
                                val parsed = java.net.URI(forwardedReq.url)
                                val p = if (parsed.rawPath.isNullOrEmpty()) "/" else parsed.rawPath
                                if (parsed.rawQuery != null) "$p?${parsed.rawQuery}" else p
                            } catch (_: Exception) {
                                if (forwardedReq.url.startsWith("/")) forwardedReq.url else path
                            }
                            finalHttpVersion = forwardedReq.httpVersion
                            finalHeaders = forwardedReq.headers

                            // Determine if the user actually modified the body.
                            // If the body was truncated in capture, the user could not have edited the entire body;
                            // truncated inspection buffers MUST NEVER be substituted for the original body.
                            isBodyUserModified = if (capture.isTruncated) {
                                false
                            } else {
                                if (forwardedReq.body == null) {
                                    capture.fullBodyBytes != null && capture.fullBodyBytes.isNotEmpty()
                                } else {
                                    !forwardedReq.body.contentEquals(capture.fullBodyBytes ?: ByteArray(0))
                                }
                            }

                            if (isBodyUserModified) {
                                finalBody = forwardedReq.body
                                finalBodyTruncated = false
                            } else {
                                finalBody = capture.displayBody.takeIf { it.isNotEmpty() }
                                finalBodyTruncated = capture.isTruncated
                            }

                            val fwdMultipart = forwardedReq.multipartData ?: if (
                                MultipartParser.isMultipart(finalHeaders.firstOrNull { it.startsWith("Content-Type:", true) }) &&
                                finalBody != null
                            ) {
                                MultipartParser.parse(finalHeaders, finalBody, finalBodyTruncated)
                            } else null

                            historyItem = historyItem.copy(
                                method = finalMethod,
                                url = forwardedReq.url,
                                requestHeaders = listOf("$finalMethod $finalPath $finalHttpVersion") + finalHeaders,
                                requestBody = finalBody,
                                requestBodyTruncated = finalBodyTruncated,
                                multipartData = fwdMultipart
                            )
                            historyRepo.addOrUpdate(historyItem)
                        }
                    }
                }

                // --- Forward request to upstream ---
                val headersToForward = if (isBodyUserModified) {
                    MultipartSerializer.normalizeFramingForForwarding(finalHeaders, finalBody)
                } else if (bodyCapture != null) {
                    normalizeHeadersForUnmodifiedForward(finalHeaders, reqContentLength, reqIsChunked, bodyCapture.totalBytes)
                } else {
                    finalHeaders
                }

                upstreamOut.write("$finalMethod $finalPath $finalHttpVersion\r\n".toByteArray())
                for (header in headersToForward) {
                    upstreamOut.write("$header\r\n".toByteArray())
                }
                upstreamOut.write("\r\n".toByteArray())

                // Forward request body (buffered if intercepted, or streamed if unchanged)
                if (isBodyUserModified) {
                    if (finalBody != null && finalBody.isNotEmpty()) {
                        upstreamOut.write(finalBody)
                    }
                    upstreamOut.flush()
                } else if (bodyCapture != null) {
                    if (bodyCapture.tempFile != null) {
                        bodyCapture.tempFile.inputStream().buffered().use { fileIn ->
                            val buffer = ByteArray(BUFFER_SIZE)
                            while (true) {
                                val read = fileIn.read(buffer)
                                if (read == -1) break
                                upstreamOut.write(buffer, 0, read)
                            }
                        }
                    } else if (bodyCapture.fullBodyBytes != null && bodyCapture.fullBodyBytes.isNotEmpty()) {
                        upstreamOut.write(bodyCapture.fullBodyBytes)
                    }
                    upstreamOut.flush()
                    bodyCapture.close()
                    bodyCapture = null
                } else if (reqContentLength > 0 || reqIsChunked) {
                    val initialCap = if (reqContentLength > 0 && !reqIsChunked) {
                        minOf(reqContentLength, MAX_CAPTURE_SIZE).toInt()
                    } else {
                        minOf(MAX_CAPTURE_SIZE.toInt(), 16384)
                    }
                    val reqBodyCapture = ByteArrayOutputStream(initialCap)
                    val reqTruncated = if (reqIsChunked) {
                        transferChunked(browserIn, upstreamOut, reqBodyCapture)
                    } else {
                        transfer(browserIn, upstreamOut, reqContentLength, reqBodyCapture)
                    }
                    upstreamOut.flush()

                    val captured = reqBodyCapture.toByteArray()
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
                    upstreamOut.flush()
                }

            // --- Read response from upstream ---
            val validatedRes: HttpResponseSecurityValidator.ValidatedResponseHeaders
            try {
                var rawStatusLine: String? = null
                var emptyLineCount = 0
                while (emptyLineCount < 5) {
                    val l = HttpResponseSecurityValidator.readLineStrict(upstreamIn) ?: break
                    if (l.isNotEmpty()) {
                        rawStatusLine = l
                        break
                    }
                    emptyLineCount++
                }
                if (rawStatusLine == null) break

                while (true) {
                    val parsedStatus = HttpResponseSecurityValidator.validateStatusLine(rawStatusLine!!)
                    val code = parsedStatus.statusCode

                    if (code in 100..199 && code != 101) {
                        // Interim informational response (e.g. 100 Continue, 102 Processing, 103 Early Hints)
                        // Relay directly to browser without intercepting and continue reading final response.
                        // Strip prohibited framing headers (Content-Length, Transfer-Encoding) per RFC 9110/9112.
                        val interimHeaders = mutableListOf<String>()
                        while (true) {
                            val headerLine = HttpResponseSecurityValidator.readLineStrict(upstreamIn)
                                ?: throw SecurityValidationException("Premature EOF reading interim response headers")
                            if (headerLine.isEmpty()) break
                            HttpResponseSecurityValidator.validateHeaderLine(headerLine)
                            if (!headerLine.startsWith("Content-Length:", ignoreCase = true) &&
                                !headerLine.startsWith("Transfer-Encoding:", ignoreCase = true)
                            ) {
                                interimHeaders.add(headerLine)
                            }
                        }
                        browserOut.write("${parsedStatus.rawLine}\r\n".toByteArray(Charsets.US_ASCII))
                        for (h in interimHeaders) {
                            browserOut.write("$h\r\n".toByteArray(Charsets.US_ASCII))
                        }
                        browserOut.write("\r\n".toByteArray(Charsets.US_ASCII))
                        browserOut.flush()

                        // Read next status line
                        var nextLine: String? = null
                        var nextEmptyCount = 0
                        while (nextEmptyCount < 5) {
                            val l = HttpResponseSecurityValidator.readLineStrict(upstreamIn) ?: break
                            if (l.isNotEmpty()) {
                                nextLine = l
                                break
                            }
                            nextEmptyCount++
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
                        val headerLine = HttpResponseSecurityValidator.readLineStrict(upstreamIn)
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
                Log.w(TAG, "Rejecting invalid upstream HTTPS response for $hostname: ${e.message}")
                val errMsg = e.message ?: "Protocol Security Violation"
                sendError(browserOut, 502, "Bad Gateway — $errMsg")
                historyItem = historyItem.copy(
                    statusCode = 502,
                    responseHeaders = listOf(
                        "HTTP/1.1 502 Bad Gateway",
                        "Content-Type: text/plain",
                        "Connection: close"
                    ),
                    responseBody = "502 Bad Gateway — $errMsg\r\n".toByteArray()
                )
                historyRepo.addOrUpdate(historyItem)
                break@relayLoop
            } catch (e: EOFException) {
                Log.w(TAG, "EOF reading upstream HTTPS response for $hostname: ${e.message}")
                sendError(browserOut, 502, "Bad Gateway — premature EOF")
                historyItem = historyItem.copy(
                    statusCode = 502,
                    responseHeaders = listOf("HTTP/1.1 502 Bad Gateway", "Connection: close")
                )
                historyRepo.addOrUpdate(historyItem)
                break@relayLoop
            }

            val statusCode = validatedRes.statusLine.statusCode
            val statusLine = validatedRes.statusLine.rawLine
            val resHttpVersion = validatedRes.statusLine.httpVersion
            val reasonPhrase = validatedRes.statusLine.reasonPhrase
            val responseHeaders = validatedRes.headers
            val resContentLength = validatedRes.contentLength
            val resIsChunked = validatedRes.isChunked
            val isNoBody = validatedRes.isNoBody
            var upstreamConnectionClose = validatedRes.upstreamConnectionClose || isHttp10
            val isHeadRequest = finalMethod.equals("HEAD", ignoreCase = true)
            Log.i(TAG, "Response: $statusCode for $fullUrl")

            if (interceptNextResponse) {
                // Buffer the response without streaming to browserOut
                val hasResponseBody = !isNoBody && (resContentLength > 0 || resIsChunked || resContentLength == -1L)

                val capture = if (hasResponseBody) {
                    try {
                        readResponseBody(upstreamIn, resContentLength, resIsChunked)
                    } catch (e: IOException) {
                        Log.w(TAG, "Upstream HTTPS body read failed before headers sent for $hostname: ${e.message}")
                        sendError(browserOut, 502, "Bad Gateway — incomplete upstream response")
                        historyItem = historyItem.copy(
                            statusCode = 502,
                            responseHeaders = listOf("HTTP/1.1 502 Bad Gateway", "Connection: close")
                        )
                        historyRepo.addOrUpdate(historyItem)
                        break@relayLoop
                    }
                } else {
                    ResponseBodyCapture(displayBody = null, isTruncated = false)
                }
                resCapture = capture

                // Check for unread trailing bytes on persistent connection immediately after body read
                if (!upstreamConnectionClose && upstreamIn.available() > 0) {
                    Log.w(TAG, "Unread trailing bytes detected on upstream persistent connection for $hostname; closing connection")
                    upstreamConnectionClose = true
                }
                val decodedInspection = if (hasResponseBody) {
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

                // Status line fields already parsed into validatedRes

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
                    requestUrl = fullUrl,
                    requestMethod = finalMethod,
                    isHttps = true,
                    hostname = hostname
                )

                when (resAction) {
                    is ResponseInterceptAction.Drop -> {
                        Log.i(TAG, "HTTPS response dropped by user: $finalMethod $fullUrl")
                        val dropResponse = "HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: 33\r\nConnection: close\r\n\r\nResponse dropped by interceptor\r\n"
                        try {
                            browserOut.write(dropResponse.toByteArray())
                            browserOut.flush()
                        } catch (_: Exception) {}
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
                        break // End keep-alive connection
                    }
                    is ResponseInterceptAction.Forward -> {
                        val forwardedRes = resAction.response
                        if (forwardedRes.statusCode == 101) {
                            val finalStatusLine = "${forwardedRes.httpVersion} ${forwardedRes.statusCode} ${forwardedRes.reasonPhrase}".trim()
                            browserOut.write("$finalStatusLine\r\n".toByteArray(Charsets.US_ASCII))
                            for (header in forwardedRes.headers) {
                                browserOut.write("$header\r\n".toByteArray(Charsets.US_ASCII))
                            }
                            browserOut.write("\r\n".toByteArray(Charsets.US_ASCII))
                            browserOut.flush()

                            historyItem = historyItem.copy(
                                statusCode = 101,
                                responseHeaders = listOf(finalStatusLine) + forwardedRes.headers
                            )
                            historyRepo.addOrUpdate(historyItem)

                            tunnelBidirectional(
                                in1 = browserIn,
                                out1 = browserOut,
                                in2 = upstreamIn,
                                out2 = upstreamOut,
                                onIn1Eof = {
                                    try {
                                        if (!upstreamSocket.isClosed && !upstreamSocket.isOutputShutdown) {
                                            upstreamSocket.shutdownOutput()
                                        }
                                    } catch (_: Exception) {}
                                },
                                onIn2Eof = {
                                    try {
                                        if (!browserSocket.isClosed && !browserSocket.isOutputShutdown) {
                                            browserSocket.shutdownOutput()
                                        }
                                    } catch (_: Exception) {}
                                },
                                sock1 = browserSocket,
                                sock2 = upstreamSocket
                            )
                            break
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
                            browserOut.write("$finalStatusLine\r\n".toByteArray(Charsets.US_ASCII))
                            for (header in finalHeadersToSend) {
                                browserOut.write("$header\r\n".toByteArray(Charsets.US_ASCII))
                            }
                            browserOut.write("\r\n".toByteArray(Charsets.US_ASCII))

                            val shouldSendBody = !isNoBody && finalWireBody != null && finalWireBody.isNotEmpty()
                            if (shouldSendBody) {
                                browserOut.write(finalWireBody)
                            }
                            browserOut.flush()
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

                            val connectionClose = clientConnectionClose || upstreamConnectionClose ||
                                finalHeadersToSend.any { it.startsWith("Connection:", ignoreCase = true) && it.contains("close", ignoreCase = true) }
                            if (connectionClose) {
                                Log.d(TAG, "Relay loop ending (connectionClose=$connectionClose, statusCode=$statusCode) for $hostname")
                                break@relayLoop
                            }
                        } else {
                            val headersToForward = normalizeResponseHeadersForUnmodifiedForward(
                                headers = forwardedRes.headers,
                                declaredContentLength = resContentLength,
                                isChunked = capture.isChunked,
                                actualTotalBytes = capture.totalBytes,
                                isNoBody = isNoBody,
                                statusCode = forwardedRes.statusCode
                            )
                            val finalStatusLine = "${forwardedRes.httpVersion} ${forwardedRes.statusCode} ${forwardedRes.reasonPhrase}".trim()
                            browserOut.write("$finalStatusLine\r\n".toByteArray(Charsets.US_ASCII))
                            for (header in headersToForward) {
                                browserOut.write("$header\r\n".toByteArray(Charsets.US_ASCII))
                            }
                            browserOut.write("\r\n".toByteArray(Charsets.US_ASCII))

                            val shouldSendBody = !isNoBody
                            if (shouldSendBody) {
                                if (capture.tempFile != null) {
                                    capture.tempFile.inputStream().buffered().use { fileIn ->
                                        val buffer = ByteArray(BUFFER_SIZE)
                                        while (true) {
                                            val read = fileIn.read(buffer)
                                            if (read == -1) break
                                            browserOut.write(buffer, 0, read)
                                        }
                                    }
                                } else if (capture.fullBodyBytes != null && capture.fullBodyBytes.isNotEmpty()) {
                                    browserOut.write(capture.fullBodyBytes)
                                }
                            }
                            browserOut.flush()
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

                            val connectionClose = clientConnectionClose || upstreamConnectionClose ||
                                headersToForward.any { it.startsWith("Connection:", ignoreCase = true) && it.contains("close", ignoreCase = true) }
                            if (connectionClose) {
                                Log.d(TAG, "Relay loop ending (connectionClose=$connectionClose, statusCode=$statusCode) for $hostname")
                                break@relayLoop
                            }
                        }
                    }
                }
            } else {
                // Normal streaming response path
                // Forward status line and headers to browser
                browserOut.write("$statusLine\r\n".toByteArray(Charsets.US_ASCII))
                for (header in responseHeaders) {
                    browserOut.write("$header\r\n".toByteArray(Charsets.US_ASCII))
                }
                browserOut.write("\r\n".toByteArray(Charsets.US_ASCII))
                browserOut.flush()

                historyItem = historyItem.copy(
                    statusCode = statusCode,
                    responseHeaders = listOf(statusLine) + responseHeaders
                )
                historyRepo.addOrUpdate(historyItem)

                val connectionClose = clientConnectionClose || upstreamConnectionClose ||
                    responseHeaders.any { it.startsWith("Connection:", ignoreCase = true) && it.contains("close", ignoreCase = true) }

                // Forward response body if applicable
                val hasResponseBody = !isNoBody && (resContentLength > 0 || resIsChunked || resContentLength == -1L)
                if (hasResponseBody) {
                    val initialCap = if (resContentLength > 0) {
                        minOf(resContentLength, MAX_CAPTURE_SIZE).toInt()
                    } else {
                        minOf(MAX_CAPTURE_SIZE.toInt(), 16384)
                    }
                    val resBodyCapture = ByteArrayOutputStream(initialCap)
                    val resTruncated = if (resIsChunked) {
                        transferChunked(upstreamIn, browserOut, resBodyCapture)
                    } else if (resContentLength > 0) {
                        transfer(upstreamIn, browserOut, resContentLength, resBodyCapture)
                    } else {
                        transferUntilEof(upstreamIn, browserOut, resBodyCapture)
                    }
                    browserOut.flush()

                    // Check for unread trailing bytes on persistent connection immediately after body read
                    if (!upstreamConnectionClose && upstreamIn.available() > 0) {
                        Log.w(TAG, "Unread trailing bytes detected on upstream persistent connection for $hostname; closing connection")
                        upstreamConnectionClose = true
                    }

                    val captured = resBodyCapture.toByteArray()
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
                    tunnelBidirectional(
                        in1 = browserIn,
                        out1 = browserOut,
                        in2 = upstreamIn,
                        out2 = upstreamOut,
                        onIn1Eof = {
                            try {
                                if (!upstreamSocket.isClosed && !upstreamSocket.isOutputShutdown) {
                                    upstreamSocket.shutdownOutput()
                                }
                            } catch (_: Exception) {}
                        },
                        onIn2Eof = {
                            try {
                                if (!browserSocket.isClosed && !browserSocket.isOutputShutdown) {
                                    browserSocket.shutdownOutput()
                                }
                            } catch (_: Exception) {}
                        },
                        sock1 = browserSocket,
                        sock2 = upstreamSocket
                    )
                    break
                }

                // Terminate keep-alive loop if either side requested close or response was unparseable
                if (connectionClose || upstreamConnectionClose) {
                    Log.d(TAG, "Relay loop ending (clientClose=$clientConnectionClose, upstreamClose=$upstreamConnectionClose, statusCode=$statusCode) for $hostname")
                    break
                }
            }
        } finally {
            bodyCapture?.close()
            resCapture?.close()
        }
    }
}

    /** Send a minimal HTTP error response to the browser. */
    private fun sendError(output: OutputStream, code: Int, message: String) {
        try {
            val body = "$code $message\r\n"
            val response = "HTTP/1.1 $code $message\r\n" +
                "Content-Type: text/plain\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "Connection: close\r\n" +
                "\r\n" +
                body
            output.write(response.toByteArray(Charsets.US_ASCII))
            output.flush()
        } catch (e: IOException) {
            Log.e(TAG, "Failed to send error response", e)
        }
    }

    // ------------------------------------------------------------------ //
    //  Stream Helpers (matching HttpProxyHandler patterns)
    // ------------------------------------------------------------------ //

    /**
     * Reads a single CRLF- or LF-terminated line from the stream.
     * Returns null on EOF.
     */
    internal fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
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

    /**
     * Transfers exactly [length] bytes from [input] to [output].
     * Optionally captures up to [MAX_CAPTURE_SIZE] bytes.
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
     * Transfers chunked-encoded data, relaying chunk framing as-is.
     * Preserves chunk extensions, trailers, and chunk structure byte-for-byte.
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
     * Transfers all remaining data until EOF.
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
     * Holds the captured request body for inspection/history, as well as the complete original body
     * (either in memory or backed by a temporary file) for forwarding.
     * Implements AutoCloseable to guarantee temporary files are cleanly deleted.
     */
    internal data class RequestBodyCapture(
        val displayBody: ByteArray = ByteArray(0),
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
     * Holds the captured response body for inspection/history, as well as the complete original body
     * (either in memory or backed by a temporary file) for forwarding.
     * Implements AutoCloseable to guarantee temporary files are cleanly deleted.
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
     * Reads the incoming request body into memory, bounded by [MAX_CAPTURE_SIZE] (1 MB).
     * If the body exceeds [MAX_CAPTURE_SIZE], the complete original body is spooled to a temporary file
     * to guarantee binary fidelity and prevent OutOfMemoryError.
     * Supports both Content-Length and chunked transfer encodings.
     */
    internal fun readRequestBody(
        input: InputStream,
        contentLength: Long,
        isChunked: Boolean
    ): RequestBodyCapture {
        if (contentLength <= 0 && !isChunked) {
            return RequestBodyCapture(displayBody = ByteArray(0), isTruncated = false)
        }

        if (isChunked) {
            val chunkCapture = ChunkedTransferCodec.captureChunkedBody(input, MAX_CAPTURE_SIZE, "abs_https_chunked_req_")
            return RequestBodyCapture(
                displayBody = chunkCapture.displayBody,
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
                    throw java.io.EOFException("Premature EOF reading request body: expected $contentLength bytes, got $offset")
                }
                val actualBytes = if (offset == buffer.size) buffer else buffer.copyOf(offset)
                return RequestBodyCapture(
                    displayBody = actualBytes,
                    isTruncated = false,
                    fullBodyBytes = actualBytes,
                    tempFile = null,
                    isChunked = false,
                    totalBytes = actualBytes.size.toLong()
                )
            } else {
                val tempFile = ProxyResourceManager.createTempFile("abs_https_req_body_")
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
                    displayBody = displayStream.toByteArray(),
                    isTruncated = true,
                    fullBodyBytes = null,
                    tempFile = tempFile,
                    isChunked = false,
                    totalBytes = totalWritten
                )
            }
        }

        return RequestBodyCapture(displayBody = ByteArray(0), isTruncated = false)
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
            val chunkCapture = ChunkedTransferCodec.captureChunkedBody(
                input = input,
                maxCaptureSize = MAX_CAPTURE_SIZE,
                tempFilePrefix = "abs_https_res_chunked_"
            )
            return ResponseBodyCapture(
                displayBody = chunkCapture.displayBody,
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
                val tempFile = ProxyResourceManager.createTempFile("abs_https_res_body_")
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
                        tempFile = ProxyResourceManager.createTempFile("abs_https_res_eof_")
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

            // Worker 1: in1 (browser/client) -> out2 (upstream)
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
            }, "ABS-TlsTunnel-1to2")
            t1.isDaemon = true
            t1.start()

            // Worker 2: in2 (upstream) -> out1 (browser/client)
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
            }, "ABS-TlsTunnel-2to1")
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

    private fun closeQuietly(socket: Socket?) {
        ProxyResourceManager.untrackUpstreamSocket(socket)
        try {
            socket?.close()
        } catch (_: IOException) {
        }
    }
}
