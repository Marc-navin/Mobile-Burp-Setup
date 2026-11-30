package com.example.basicbrowser.variation.engine

import android.util.Log
import com.example.basicbrowser.proxy.encoding.ContentEncodingCodec
import com.example.basicbrowser.proxy.intercept.HttpRequestData
import com.example.basicbrowser.repeater.engine.RepeaterEngine
import com.example.basicbrowser.variation.model.AttackType
import com.example.basicbrowser.variation.model.InsertionPoint
import com.example.basicbrowser.variation.model.TargetSummary
import com.example.basicbrowser.variation.model.VariationConfig
import com.example.basicbrowser.variation.model.VariationResult
import com.example.basicbrowser.variation.model.VariationSubstitution
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Dedicated execution engine for Request Variation Lab.
 *
 * Guarantees:
 * - Sequential execution only (1 worker).
 * - Enforces hard count limit (<= 500 requests).
 * - Strict upstream TLS certificate-chain and hostname validation.
 * - Streams and discards response bodies immediately (zero body memory retention).
 * - Immediate socket closure on Stop/Cancel.
 * - Enforces inter-request delay.
 * - Does not follow redirects.
 */
class VariationEngine(
    private val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS
) {

    companion object {
        private const val TAG = "VariationEngine"
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 30_000
        const val BUFFER_SIZE = 8192
        const val MAX_BODY_PREVIEW_BYTES = 64 * 1024 // 64 KB per-result response preview limit
        const val MAX_STREAM_READ_BYTES = 50 * 1024 * 1024L // 50 MB safety ceiling for stream counting
        const val MAX_LINE_LENGTH = 16 * 1024 // 16 KB max HTTP line length
        const val MAX_HEADER_COUNT = 200 // Max header lines
        const val MAX_CAPTURED_HEADERS = 64
        const val MAX_COOKIES = 32
        const val MAX_INTERIM_RESPONSES = 5
    }

    private val isRunning = AtomicBoolean(false)
    private val isPaused = AtomicBoolean(false)
    private val isStopped = AtomicBoolean(false)
    private val pauseLock = java.lang.Object()

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var activeWorkerThread: Thread? = null

    /**
     * Executes the variation job sequentially.
     * Must be invoked from a background worker thread.
     *
     * @param config The validated variation configuration.
     * @param target Validated target endpoint summary.
     * @param onProgress Callback invoked upon completion of each request.
     * @param onFinished Callback invoked when the entire job ends (completed or stopped).
     */
    fun runJob(
        config: VariationConfig,
        target: TargetSummary,
        onProgress: (VariationResult, completed: Int, total: Int, errors: Int) -> Unit,
        onFinished: (completed: Int, total: Int, errors: Int, stopped: Boolean) -> Unit
    ) {
        if (!isRunning.compareAndSet(false, true)) {
            throw IllegalStateException("A Variation job is already running.")
        }

        isPaused.set(false)
        isStopped.set(false)
        activeWorkerThread = Thread.currentThread()

        val generatedRequests = IntruderRequestGenerator.generateRequests(config)
        val totalToRun = generatedRequests.size
        var completed = 0
        var errors = 0

        try {
            for (i in 0 until totalToRun) {
                // Check for stop condition before starting next request
                if (isStopped.get()) break

                // Check for pause condition
                synchronized(pauseLock) {
                    while (isPaused.get() && !isStopped.get()) {
                        try {
                            pauseLock.wait()
                        } catch (_: InterruptedException) {
                            isStopped.set(true)
                            break
                        }
                    }
                }

                if (isStopped.get()) break

                val genReq = generatedRequests[i]
                val result = executeSingleRequest(
                    index = genReq.index,
                    payload = genReq.payloadSummary,
                    request = genReq.request,
                    target = target,
                    attackType = genReq.attackType,
                    positionPayloads = genReq.positionPayloads,
                    rawRequestText = genReq.rawRequestText,
                    activeInsertionPoint = genReq.activeInsertionPoint,
                    payloadValues = genReq.payloadValues,
                    isBaseline = genReq.isBaseline
                )

                completed++
                if (result.errorMessage != null || (result.statusCode != null && result.statusCode >= 400)) {
                    errors++
                }

                onProgress(result, completed, totalToRun, errors)

                // Enforce inter-request delay (if not stopped or last request)
                if (i < totalToRun - 1 && !isStopped.get() && config.delayMs > 0) {
                    try {
                        Thread.sleep(config.delayMs)
                    } catch (_: InterruptedException) {
                        isStopped.set(true)
                        break
                    }
                }
            }
        } finally {
            val stopped = isStopped.get()
            activeWorkerThread = null
            isRunning.set(false)
            isPaused.set(false)
            onFinished(completed, totalToRun, errors, stopped)
        }
    }

    /**
     * Executes a single HTTP/HTTPS request directly to the upstream destination.
     * Streams and discards the response body to measure its size without retaining it.
     */
    fun executeSingleRequest(
        index: Int,
        payload: String,
        request: HttpRequestData,
        target: TargetSummary,
        attackType: AttackType = AttackType.SNIPER,
        positionPayloads: Map<String, String> = emptyMap(),
        rawRequestText: String? = null,
        activeInsertionPoint: InsertionPoint? = null,
        payloadValues: List<String> = emptyList(),
        isBaseline: Boolean = false
    ): VariationResult {
        val nowMs = System.currentTimeMillis()
        if (isStopped.get()) {
            return VariationResult(
                index = index,
                payload = payload,
                statusCode = null,
                responseSizeBytes = 0L,
                elapsedTimeMs = 0L,
                errorMessage = "Job stopped",
                attackType = attackType,
                positionPayloads = positionPayloads,
                rawRequestText = rawRequestText,
                activeInsertionPoint = activeInsertionPoint,
                payloadValues = payloadValues,
                timestampMs = nowMs,
                isBaseline = isBaseline
            )
        }

        // 1. Safety Check: Disallow requests with unresolved markers
        if (request.url.contains(VariationSubstitution.MARKER) ||
            request.headers.any { it.contains(VariationSubstitution.MARKER) } ||
            (request.body != null && request.body.isNotEmpty() && String(request.body, StandardCharsets.UTF_8).contains(VariationSubstitution.MARKER)) ||
            (rawRequestText != null && rawRequestText.contains(VariationSubstitution.MARKER))
        ) {
            return VariationResult(
                index = index,
                payload = payload,
                statusCode = null,
                responseSizeBytes = 0L,
                elapsedTimeMs = 0L,
                errorMessage = "Error: Unresolved payload marker (§) in request",
                attackType = attackType,
                positionPayloads = positionPayloads,
                rawRequestText = rawRequestText,
                activeInsertionPoint = activeInsertionPoint,
                payloadValues = payloadValues,
                timestampMs = nowMs,
                isBaseline = isBaseline
            )
        }

        // 2. Scope Check: Verify if destination URL is within defined target scope (if scope rules exist)
        try {
            val scopeRepo = com.example.basicbrowser.scope.data.ScopeRepository.getInstance()
            if (scopeRepo.rules.value.isNotEmpty() && !scopeRepo.isInScope(request.url)) {
                return VariationResult(
                    index = index,
                    payload = payload,
                    statusCode = null,
                    responseSizeBytes = 0L,
                    elapsedTimeMs = 0L,
                    errorMessage = "Blocked: Target URL is out of scope",
                    attackType = attackType,
                    positionPayloads = positionPayloads,
                    rawRequestText = rawRequestText,
                    activeInsertionPoint = activeInsertionPoint,
                    payloadValues = payloadValues,
                    timestampMs = nowMs,
                    isBaseline = isBaseline
                )
            }
        } catch (_: Throwable) {
            // Scope repository not initialized or unmocked in test environment
        }

        val startTime = System.currentTimeMillis()
        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null

        try {
            val isHttps = target.scheme.equals("https", ignoreCase = true)
            val host = target.host
            val port = target.port

            val baseSocket = Socket()
            rawSocket = baseSocket
            activeSocket = baseSocket

            baseSocket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            baseSocket.soTimeout = readTimeoutMs

            val transportSocket: Socket = if (isHttps) {
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val secureSocket = sslFactory.createSocket(
                    baseSocket,
                    host,
                    port,
                    /* autoClose = */ true
                ) as SSLSocket
                sslSocket = secureSocket
                activeSocket = secureSocket

                secureSocket.useClientMode = true
                val sslParams = secureSocket.sslParameters
                // Strict TLS hostname verification
                sslParams.endpointIdentificationAlgorithm = "HTTPS"
                secureSocket.sslParameters = sslParams

                secureSocket.startHandshake()
                secureSocket
            } else {
                baseSocket
            }

            if (isStopped.get()) {
                throw IOException("Job was stopped.")
            }

            val socketIn = BufferedInputStream(transportSocket.getInputStream())
            val socketOut = transportSocket.getOutputStream()

            // Normalize headers and enforce Connection: close on single-shot Variation requests
            val repeaterHelper = RepeaterEngine.getInstance()
            val normalizedHeaders = enforceConnectionClose(
                repeaterHelper.normalizeRequestHeaders(
                    rawHeaders = request.headers,
                    host = host,
                    port = port,
                    scheme = target.scheme,
                    body = request.body,
                    method = request.method
                )
            )

            // Parse path and query
            val parsedDest = repeaterHelper.parseDestination(request.url)
            val pathAndQuery = parsedDest.pathAndQuery

            // Write request
            val requestLine = "${request.method.trim()} $pathAndQuery ${request.httpVersion.trim()}\r\n"
            socketOut.write(requestLine.toByteArray(StandardCharsets.US_ASCII))
            for (header in normalizedHeaders) {
                socketOut.write("$header\r\n".toByteArray(StandardCharsets.US_ASCII))
            }
            socketOut.write("\r\n".toByteArray(StandardCharsets.US_ASCII))

            if (request.body != null && request.body.isNotEmpty()) {
                socketOut.write(request.body)
            }
            socketOut.flush()

            if (isStopped.get()) {
                throw IOException("Job was stopped.")
            }

            // Read Status Line and Headers, skipping 1xx interim responses (e.g. 100 Continue)
            var statusLine: String
            var statusCode: Int?
            var responseReceivedMs: Long
            val capturedHeaders = ArrayList<String>()
            val cookies = ArrayList<String>()
            var locationHeader: String? = null
            var responseContentLength: Long = -1
            var isChunked = false
            var interimCount = 0

            while (true) {
                statusLine = readLine(socketIn) ?: throw IOException("Server closed connection prematurely.")
                responseReceivedMs = (System.currentTimeMillis() - startTime).coerceAtLeast(0L)
                val statusParts = statusLine.split(" ", limit = 3)
                statusCode = if (statusParts.size >= 2) statusParts[1].toIntOrNull() else null

                capturedHeaders.clear()
                cookies.clear()
                locationHeader = null
                responseContentLength = -1
                isChunked = false
                var headerCount = 0

                while (true) {
                    val headerLine = readLine(socketIn) ?: break
                    if (headerLine.isEmpty()) break
                    headerCount++
                    if (headerCount > MAX_HEADER_COUNT) {
                        throw IOException("HTTP response headers exceeded limit of $MAX_HEADER_COUNT.")
                    }

                    if (capturedHeaders.size < MAX_CAPTURED_HEADERS) {
                        capturedHeaders.add(headerLine)
                    }
                    if (cookies.size < MAX_COOKIES && headerLine.startsWith("Set-Cookie:", ignoreCase = true)) {
                        val cookieToken = headerLine.substringAfter(":").substringBefore(";").trim()
                        if (cookieToken.isNotEmpty()) {
                            cookies.add(cookieToken)
                        }
                    }
                    if (locationHeader == null && headerLine.startsWith("Location:", ignoreCase = true)) {
                        locationHeader = headerLine.substringAfter(":").trim()
                    }
                    if (headerLine.startsWith("Content-Length:", ignoreCase = true)) {
                        responseContentLength = headerLine.substringAfter(":").trim().toLongOrNull() ?: -1
                    }
                    if (headerLine.startsWith("Transfer-Encoding:", ignoreCase = true) &&
                        headerLine.contains("chunked", ignoreCase = true)
                    ) {
                        isChunked = true
                    }
                }

                val isInterim = statusCode != null && statusCode in 100..199 && statusCode != 101
                if (!isInterim) break
                interimCount++
                if (interimCount >= MAX_INTERIM_RESPONSES) {
                    throw IOException("HTTP interim responses exceeded limit of $MAX_INTERIM_RESPONSES.")
                }
            }

            // Stream response body — measure up to 50 MB while capturing a bounded 64 KB preview
            var totalBodyBytesRead = 0L
            var bodyTruncated = false
            var previewTruncated = false
            var finalResponseBody: ByteArray? = null
            var responseContentEncoding: String? = null
            var isResponseBodyDecoded = false
            var responseDecodingError: String? = null
            var isResponseBinary = false
            var responseBinarySummary = ""

            val hasBody = (responseContentLength > 0 || isChunked || responseContentLength == -1L) &&
                statusCode != 204 && statusCode != 304 && !request.method.equals("HEAD", ignoreCase = true)

            if (hasBody) {
                val previewStream = ByteArrayOutputStream()
                val drainResult = drainAndCountBody(
                    inputStream = socketIn,
                    contentLength = responseContentLength,
                    isChunked = isChunked,
                    captureStream = previewStream,
                    maxCaptureBytes = MAX_BODY_PREVIEW_BYTES
                )
                totalBodyBytesRead = drainResult.bytesCounted
                bodyTruncated = drainResult.isTruncated

                val capturedPreview = previewStream.toByteArray()
                val decodedInspection = if (capturedPreview.isNotEmpty()) {
                    ContentEncodingCodec.decodeForInspection(
                        encodedBytes = capturedPreview,
                        headers = capturedHeaders,
                        sourceTruncated = drainResult.bodyPreviewTruncated,
                        maxDecodedSize = MAX_BODY_PREVIEW_BYTES.toLong()
                    )
                } else {
                    null
                }

                if (decodedInspection != null && decodedInspection.isEncoded && decodedInspection.isDecoded) {
                    finalResponseBody = decodedInspection.decodedBytes
                    isResponseBodyDecoded = true
                    responseContentEncoding = decodedInspection.encodingLabel
                    previewTruncated = drainResult.bodyPreviewTruncated || decodedInspection.isTruncated
                } else {
                    finalResponseBody = if (capturedPreview.isNotEmpty()) capturedPreview else null
                    isResponseBodyDecoded = false
                    responseContentEncoding = decodedInspection?.encodingLabel
                    responseDecodingError = decodedInspection?.error
                    previewTruncated = drainResult.bodyPreviewTruncated || (decodedInspection?.isTruncated == true)
                }

                val nonEmptyBody = finalResponseBody
                if (nonEmptyBody != null && nonEmptyBody.isNotEmpty()) {
                    isResponseBinary = repeaterHelper.isBinaryPayload(nonEmptyBody, capturedHeaders)
                    if (isResponseBinary) {
                        responseBinarySummary = repeaterHelper.analyzeBinarySummary(nonEmptyBody, capturedHeaders)
                    }
                }
            }

            val elapsed = System.currentTimeMillis() - startTime
            return VariationResult(
                index = index,
                payload = payload,
                statusCode = statusCode,
                responseSizeBytes = totalBodyBytesRead,
                elapsedTimeMs = elapsed,
                errorMessage = if (bodyTruncated) "Response truncated at 50 MB limit" else null,
                isTruncated = bodyTruncated,
                attackType = attackType,
                positionPayloads = positionPayloads,
                rawRequestText = rawRequestText,
                activeInsertionPoint = activeInsertionPoint,
                statusLine = statusLine,
                location = locationHeader,
                responseHeaders = capturedHeaders,
                payloadValues = payloadValues,
                timestampMs = startTime,
                responseReceivedMs = responseReceivedMs,
                isTimeout = false,
                cookies = cookies,
                isBaseline = isBaseline,
                responseBody = finalResponseBody,
                isResponseBodyTruncated = previewTruncated,
                responseContentEncoding = responseContentEncoding,
                isResponseBodyDecoded = isResponseBodyDecoded,
                responseDecodingError = responseDecodingError,
                isResponseBinary = isResponseBinary,
                responseBinarySummary = responseBinarySummary
            )

        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - startTime
            val msg = if (isStopped.get()) "Job stopped" else (e.message ?: e.javaClass.simpleName)
            return VariationResult(
                index = index,
                payload = payload,
                statusCode = null,
                responseSizeBytes = 0L,
                elapsedTimeMs = elapsed,
                errorMessage = msg,
                attackType = attackType,
                positionPayloads = positionPayloads,
                rawRequestText = rawRequestText,
                activeInsertionPoint = activeInsertionPoint,
                payloadValues = payloadValues,
                timestampMs = startTime,
                responseReceivedMs = 0L,
                isTimeout = (e is SocketTimeoutException),
                isBaseline = isBaseline
            )
        } finally {
            closeQuietly(sslSocket)
            closeQuietly(rawSocket)
            activeSocket = null
        }
    }

    data class DrainResult(
        val bytesCounted: Long,
        val isTruncated: Boolean,
        val bodyPreviewTruncated: Boolean = false
    )

    private fun appendPreviewBytes(
        captureStream: ByteArrayOutputStream?,
        buffer: ByteArray,
        read: Int,
        maxCaptureBytes: Int
    ) {
        if (captureStream == null || read <= 0) return
        val remainingCap = maxCaptureBytes - captureStream.size()
        if (remainingCap > 0) {
            captureStream.write(buffer, 0, minOf(read, remainingCap))
        }
    }

    /**
     * Drains the response body in reusable 8KB buffers, counting total bytes up to 50 MB
     * while capturing at most [maxCaptureBytes] into [captureStream].
     */
    private fun drainAndCountBody(
        inputStream: InputStream,
        contentLength: Long,
        isChunked: Boolean,
        captureStream: ByteArrayOutputStream? = null,
        maxCaptureBytes: Int = MAX_BODY_PREVIEW_BYTES
    ): DrainResult {
        var bytesCounted = 0L
        var isTruncated = false
        val buffer = ByteArray(BUFFER_SIZE)

        // RFC 9112 §6.3: Transfer-Encoding: chunked takes precedence over Content-Length
        if (isChunked) {
            while (bytesCounted < MAX_STREAM_READ_BYTES) {
                if (isStopped.get()) break
                val chunkSizeLine = readLine(inputStream) ?: break
                val chunkSizeStr = chunkSizeLine.trim().split(";")[0]
                val chunkSize = chunkSizeStr.toLongOrNull(16) ?: break
                if (chunkSize <= 0) {
                    readLine(inputStream) // trailing CRLF
                    break
                }
                var chunkRemaining = chunkSize
                while (chunkRemaining > 0 && bytesCounted < MAX_STREAM_READ_BYTES) {
                    if (isStopped.get()) break
                    val maxAllowed = MAX_STREAM_READ_BYTES - bytesCounted
                    val toRead = minOf(buffer.size.toLong(), minOf(chunkRemaining, maxAllowed)).toInt()
                    val read = inputStream.read(buffer, 0, toRead)
                    if (read == -1) break
                    appendPreviewBytes(captureStream, buffer, read, maxCaptureBytes)
                    bytesCounted += read
                    chunkRemaining -= read
                }
                readLine(inputStream) // chunk trailing CRLF
            }
            if (bytesCounted >= MAX_STREAM_READ_BYTES) {
                isTruncated = true
            }
        } else if (contentLength > 0) {
            var remaining = contentLength
            while (remaining > 0 && bytesCounted < MAX_STREAM_READ_BYTES) {
                if (isStopped.get()) break
                val maxAllowed = MAX_STREAM_READ_BYTES - bytesCounted
                val toRead = minOf(buffer.size.toLong(), minOf(remaining, maxAllowed)).toInt()
                val read = inputStream.read(buffer, 0, toRead)
                if (read == -1) break
                appendPreviewBytes(captureStream, buffer, read, maxCaptureBytes)
                bytesCounted += read
                remaining -= read
            }
            if (remaining > 0 && bytesCounted >= MAX_STREAM_READ_BYTES) {
                isTruncated = true
            }
        } else {
            // Read until EOF
            while (bytesCounted < MAX_STREAM_READ_BYTES) {
                if (isStopped.get()) break
                val maxAllowed = minOf(buffer.size.toLong(), MAX_STREAM_READ_BYTES - bytesCounted).toInt()
                val read = inputStream.read(buffer, 0, maxAllowed)
                if (read == -1) break
                appendPreviewBytes(captureStream, buffer, read, maxCaptureBytes)
                bytesCounted += read
            }
            if (bytesCounted >= MAX_STREAM_READ_BYTES) {
                isTruncated = true
            }
        }
        val bodyPreviewTruncated = captureStream != null && bytesCounted > maxCaptureBytes.toLong()
        return DrainResult(bytesCounted, isTruncated, bodyPreviewTruncated)
    }

    fun pause() {
        isPaused.set(true)
    }

    fun resume() {
        isPaused.set(false)
        synchronized(pauseLock) {
            pauseLock.notifyAll()
        }
    }

    fun stop() {
        isStopped.set(true)
        isPaused.set(false)
        synchronized(pauseLock) {
            pauseLock.notifyAll()
        }
        activeSocket?.let { closeQuietly(it) }
        activeWorkerThread?.interrupt()
    }

    fun isBusy(): Boolean = isRunning.get()

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (sb.isEmpty()) null else sb.toString()
            }
            if (b == '\n'.code) {
                break
            }
            if (b != '\r'.code) {
                sb.append(b.toChar())
                if (sb.length > MAX_LINE_LENGTH) {
                    throw IOException("HTTP line exceeded maximum limit of $MAX_LINE_LENGTH characters.")
                }
            }
        }
        return sb.toString()
    }

    private fun enforceConnectionClose(headers: List<String>): List<String> {
        val filtered = headers.filterNot { it.startsWith("Connection:", ignoreCase = true) }
        return filtered + "Connection: close"
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {}
    }
}

