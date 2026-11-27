package com.example.basicbrowser.proxy.chunked

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Shared codec and parser for HTTP/1.1 chunked transfer coding (RFC 9112 Section 7.1).
 *
 * Provides unified, standards-compliant parsing and streaming for:
 * - Chunk sizes, extensions (with BWS), and CRLF delimiters.
 * - Trailer headers validation (rejecting prohibited framing headers).
 * - Exact-byte forwarding of unmodified traffic.
 * - Bounded in-memory inspection (1 MB) with temporary-file spooling for large transfers.
 * - Strict line readers that reject partial-line EOF and oversize lines.
 */
object ChunkedTransferCodec {

    const val MAX_CAPTURE_SIZE = 1024 * 1024L // 1 MB
    const val BUFFER_SIZE = 16384 // 16 KB
    const val MAX_LINE_LENGTH = 8192 // 8 KB
    const val MAX_CHUNK_SIZE = 2L * 1024 * 1024 * 1024 - 1 // 2 GB - 1
    const val MAX_TRAILER_COUNT = 100
    const val MAX_TRAILER_SECTION_SIZE = 65536 // 64 KB

    private val PROHIBITED_TRAILERS = setOf(
        // Framing & routing
        "transfer-encoding",
        "content-length",
        "host",
        "trailer",
        // Request modifiers & auth
        "cache-control",
        "expect",
        "max-forwards",
        "pragma",
        "range",
        "te",
        "authorization",
        "proxy-authenticate",
        "proxy-authorization",
        "www-authenticate",
        // Payload metadata
        "content-encoding",
        "content-type",
        "content-range"
    )

    /**
     * Holds the captured chunked body for inspection/history, as well as the complete original
     * wire bytes (in memory or spooled to a temporary file) for byte-for-byte forwarding.
     */
    data class ChunkedCaptureResult(
        val displayBody: ByteArray,
        val isTruncated: Boolean,
        val fullBodyBytes: ByteArray?,
        val tempFile: File?,
        val totalRawBytes: Long,
        val totalDecodedBytes: Long,
        val trailers: List<String>
    ) : AutoCloseable {
        override fun close() {
            try {
                tempFile?.delete()
            } catch (_: Exception) {}
        }
    }

    /**
     * Reads a single line (terminated by \n, with optional preceding \r).
     *
     * Behavior:
     * - Returns null ONLY if EOF is reached on the very first byte with zero bytes read.
     * - Throws [EOFException] if EOF occurs mid-line before \n.
     * - Throws [IOException] if line exceeds [maxLen] bytes.
     */
    fun readStrictLine(input: InputStream, maxLen: Int = MAX_LINE_LENGTH): String? {
        val sb = StringBuilder()
        val first = input.read()
        if (first == -1) return null

        var b = first
        while (true) {
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') {
                    sb.deleteCharAt(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > maxLen) {
                throw IOException("Line length exceeds maximum limit of $maxLen bytes")
            }
            b = input.read()
            if (b == -1) {
                throw EOFException("Premature EOF: incomplete line without CRLF ('${sb.take(50)}')")
            }
        }
    }

    /**
     * Asserts that the bytes immediately following a chunk payload are strictly an empty CRLF (`\r\n`).
     * Throws [EOFException] on premature EOF or [IOException] on bare LF / unexpected bytes.
     */
    fun readAndVerifyChunkTerminatingCrlf(input: InputStream) {
        val b1 = input.read()
        if (b1 == -1) {
            throw EOFException("Premature EOF reading CRLF after chunk data")
        }
        if (b1 != '\r'.code) {
            throw IOException("Expected empty CRLF after chunk data, but received byte 0x${b1.toString(16)}")
        }
        val b2 = input.read()
        if (b2 == -1) {
            throw EOFException("Premature EOF reading LF of CRLF after chunk data")
        }
        if (b2 != '\n'.code) {
            throw IOException("Expected empty CRLF after chunk data, but received 0x0d followed by 0x${b2.toString(16)}")
        }
    }

    /**
     * Parses the chunk size from a chunk-size line (RFC 9112 Section 7.1.1).
     *
     * Format: chunk-size [ chunk-ext ]
     * - chunk-size = 1*HEXDIG
     * - chunk-ext = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )
     */
    fun parseChunkSize(chunkSizeLine: String): Long {
        val semiIdx = chunkSizeLine.indexOf(';')
        val sizePart = if (semiIdx != -1) chunkSizeLine.substring(0, semiIdx).trim() else chunkSizeLine.trim()
        if (sizePart.isEmpty()) {
            throw IOException("Malformed chunk size line: empty chunk size in '$chunkSizeLine'")
        }
        if (sizePart.startsWith("-") || sizePart.startsWith("+")) {
            throw IOException("Malformed chunk size: signs not allowed in '$sizePart'")
        }
        if (sizePart.startsWith("0x", ignoreCase = true)) {
            throw IOException("Malformed chunk size: hex prefix '0x' not allowed in '$sizePart'")
        }
        for (ch in sizePart) {
            if (!((ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F'))) {
                throw IOException("Malformed chunk size: non-hex character '$ch' in '$sizePart'")
            }
        }
        if (sizePart.length > 16) {
            throw IOException("Malformed chunk size: length ${sizePart.length} exceeds 64-bit integer limit")
        }
        val size = try {
            sizePart.toLong(16)
        } catch (e: Exception) {
            throw IOException("Malformed chunk size: failed to parse '$sizePart'", e)
        }
        if (size < 0) {
            throw IOException("Malformed chunk size: negative size $size")
        }
        if (size > MAX_CHUNK_SIZE) {
            throw IOException("Chunk size $size exceeds maximum allowable chunk size $MAX_CHUNK_SIZE")
        }
        return size
    }

    /**
     * Validates that a trailer line conforms to RFC 9112 Section 7.1.2:
     * - Must contain a colon with a non-empty token field name.
     * - Must not contain prohibited message framing, routing, or control fields.
     */
    fun validateChunkTrailer(trailerLine: String) {
        val colonIdx = trailerLine.indexOf(':')
        if (colonIdx == -1) {
            throw IOException("Malformed trailer line (missing colon): '$trailerLine'")
        }
        val rawFieldName = trailerLine.substring(0, colonIdx)
        if (rawFieldName.isEmpty()) {
            throw IOException("Malformed trailer line (empty field name): '$trailerLine'")
        }
        if (rawFieldName.last() == ' ' || rawFieldName.last() == '\t') {
            throw IOException("Whitespace precedes colon in trailer line: '$trailerLine'")
        }
        val fieldName = rawFieldName.trim()
        for (ch in fieldName) {
            if (ch <= ' ' || ch >= 127.toChar() || ch in "(),/;<=>?@[\\]{}\"") {
                throw IOException("Invalid character '$ch' in trailer field name: '$fieldName'")
            }
        }
        if (PROHIBITED_TRAILERS.contains(fieldName.lowercase())) {
            throw IOException("Prohibited field '$fieldName' in chunk trailer per RFC 9112 Section 7.1.2")
        }
        val fieldValue = trailerLine.substring(colonIdx + 1)
        for (ch in fieldValue) {
            val code = ch.code
            if (code == 0x00 || code == '\r'.code || code == '\n'.code || (code < 0x20 && code != 0x09) || code == 0x7F) {
                throw IOException("Invalid control character in trailer value: '$trailerLine'")
            }
        }
    }

    /**
     * Extracts all transfer-coding tokens from Transfer-Encoding headers in appearance order.
     */
    fun getTransferEncodings(headers: List<String>): List<String> {
        val encodings = mutableListOf<String>()
        for (h in headers) {
            if (h.startsWith("Transfer-Encoding:", ignoreCase = true)) {
                val value = h.substringAfter(":").trim()
                if (value.isNotEmpty()) {
                    val tokens = value.split(",")
                    for (tok in tokens) {
                        val trimmed = tok.trim().lowercase()
                        if (trimmed.isNotEmpty()) {
                            encodings.add(trimmed)
                        }
                    }
                }
            }
        }
        return encodings
    }

    /**
     * Checks if the message uses chunked transfer coding as its FINAL encoding (RFC 9112 Section 6.3).
     */
    fun isChunked(headers: List<String>): Boolean {
        val encodings = getTransferEncodings(headers)
        return encodings.isNotEmpty() && encodings.last() == "chunked"
    }

    /**
     * Returns true if any Transfer-Encoding header is present.
     */
    fun hasTransferEncoding(headers: List<String>): Boolean {
        return headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) }
    }

    /**
     * Validates client request Transfer-Encoding headers per RFC 9112 Section 6.3:
     * - If Transfer-Encoding is present, chunked MUST be the final transfer coding.
     * - Client request MUST NOT contain both Transfer-Encoding and Content-Length.
     *
     * Throws [IOException] if invalid.
     */
    fun validateRequestTransferEncoding(headers: List<String>) {
        if (!hasTransferEncoding(headers)) return
        val encodings = getTransferEncodings(headers)
        if (encodings.isEmpty() || encodings.last() != "chunked") {
            throw IOException("Invalid request Transfer-Encoding: chunked must be the final coding in $encodings")
        }
        val hasContentLength = headers.any { it.startsWith("Content-Length:", ignoreCase = true) }
        if (hasContentLength) {
            throw IOException("Conflicting Content-Length and Transfer-Encoding headers in client request per RFC 9112 Section 6.3")
        }
    }

    /**
     * Streams chunked data on-the-fly from [input] to [output] without full buffering.
     * Captures up to [maxCaptureSize] decoded bytes in [captureStream] for inspection.
     * Returns true if capture was truncated.
     */
    fun streamChunkedBody(
        input: InputStream,
        output: OutputStream,
        captureStream: ByteArrayOutputStream? = null,
        maxCaptureSize: Long = MAX_CAPTURE_SIZE
    ): Boolean {
        var totalCaptured = 0L
        var truncated = false
        val buffer = ByteArray(BUFFER_SIZE)

        while (true) {
            val chunkSizeLine = readStrictLine(input)
                ?: throw EOFException("Premature EOF: unexpected end of stream before terminal chunk")
            val chunkSize = parseChunkSize(chunkSizeLine)
            output.write("$chunkSizeLine\r\n".toByteArray(Charsets.US_ASCII))

            if (chunkSize == 0L) {
                // Terminal chunk: read, validate, and relay trailers
                var trailerCount = 0
                var totalTrailerBytes = 0L
                while (true) {
                    val trailerLine = readStrictLine(input)
                        ?: throw EOFException("Premature EOF reading chunk trailers")
                    if (trailerLine.isEmpty()) {
                        output.write("\r\n".toByteArray(Charsets.US_ASCII))
                        break
                    }

                    trailerCount++
                    if (trailerCount > MAX_TRAILER_COUNT) {
                        throw IOException("Trailer header count exceeds limit ($MAX_TRAILER_COUNT)")
                    }
                    totalTrailerBytes += trailerLine.length + 2
                    if (totalTrailerBytes > MAX_TRAILER_SECTION_SIZE) {
                        throw IOException("Trailer section size exceeds limit ($MAX_TRAILER_SECTION_SIZE bytes)")
                    }
                    validateChunkTrailer(trailerLine)
                    output.write("$trailerLine\r\n".toByteArray(Charsets.US_ASCII))
                }
                break
            }

            var chunkRemaining = chunkSize
            while (chunkRemaining > 0) {
                val toRead = minOf(chunkRemaining, buffer.size.toLong()).toInt()
                val read = input.read(buffer, 0, toRead)
                if (read == -1) {
                    throw EOFException("Premature EOF reading chunk data: missing $chunkRemaining bytes")
                }
                output.write(buffer, 0, read)

                if (captureStream != null && !truncated) {
                    val remainingAllowed = maxCaptureSize - totalCaptured
                    if (read <= remainingAllowed) {
                        captureStream.write(buffer, 0, read)
                        totalCaptured += read
                        if (totalCaptured >= maxCaptureSize) {
                            truncated = true
                        }
                    } else {
                        if (remainingAllowed > 0) {
                            captureStream.write(buffer, 0, remainingAllowed.toInt())
                            totalCaptured += remainingAllowed
                        }
                        truncated = true
                    }
                } else if (captureStream != null) {
                    truncated = true
                }

                chunkRemaining -= read
            }

            readAndVerifyChunkTerminatingCrlf(input)
            output.write("\r\n".toByteArray(Charsets.US_ASCII))
        }

        output.flush()
        return truncated
    }

    /**
     * Captures a complete chunked body from [input].
     *
     * Decoded bytes up to [maxCaptureSize] are stored in memory for UI/inspection.
     * Complete raw chunked stream is stored in memory (if <= [maxCaptureSize]) or
     * spooled to a temporary file (if > [maxCaptureSize]) to preserve original wire framing.
     */
    fun captureChunkedBody(
        input: InputStream,
        maxCaptureSize: Long = MAX_CAPTURE_SIZE,
        tempFilePrefix: String = "abs_chunked_"
    ): ChunkedCaptureResult {
        var tempFile: File? = null
        var fileOut: OutputStream? = null
        val rawChunkStream = ByteArrayOutputStream(minOf(maxCaptureSize.toInt(), 16384))
        val displayStream = ByteArrayOutputStream(minOf(maxCaptureSize.toInt(), 16384))
        val trailers = mutableListOf<String>()
        var totalDecoded = 0L
        var totalDisplayBytes = 0L
        var totalRawWritten = 0L
        var truncated = false

        fun writeRaw(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
            if (tempFile != null) {
                fileOut!!.write(bytes, offset, length)
            } else if (totalRawWritten + length <= maxCaptureSize) {
                rawChunkStream.write(bytes, offset, length)
            } else {
                tempFile = com.example.basicbrowser.proxy.ProxyResourceManager.createTempFile(tempFilePrefix)
                val fos = tempFile!!.outputStream().buffered()
                fileOut = fos
                rawChunkStream.writeTo(fos)
                fos.write(bytes, offset, length)
            }
            totalRawWritten += length
        }

        try {
            while (true) {
                val chunkSizeLine = readStrictLine(input)
                    ?: throw EOFException("Premature EOF: unexpected end of stream before terminal chunk")
                val chunkSize = parseChunkSize(chunkSizeLine)
                writeRaw("$chunkSizeLine\r\n".toByteArray(Charsets.US_ASCII))

                if (chunkSize == 0L) {
                    var trailerCount = 0
                    var totalTrailerBytes = 0L
                    while (true) {
                        val trailerLine = readStrictLine(input)
                            ?: throw EOFException("Premature EOF reading chunk trailers")
                        if (trailerLine.isEmpty()) {
                            writeRaw("\r\n".toByteArray(Charsets.US_ASCII))
                            break
                        }

                        trailerCount++
                        if (trailerCount > MAX_TRAILER_COUNT) {
                            throw IOException("Trailer header count exceeds limit ($MAX_TRAILER_COUNT)")
                        }
                        totalTrailerBytes += trailerLine.length + 2
                        if (totalTrailerBytes > MAX_TRAILER_SECTION_SIZE) {
                            throw IOException("Trailer section size exceeds limit ($MAX_TRAILER_SECTION_SIZE bytes)")
                        }
                        validateChunkTrailer(trailerLine)
                        trailers.add(trailerLine)
                        writeRaw("$trailerLine\r\n".toByteArray(Charsets.US_ASCII))
                    }
                    break
                }

                var chunkRemaining = chunkSize
                val buffer = ByteArray(BUFFER_SIZE)
                while (chunkRemaining > 0) {
                    val toRead = minOf(chunkRemaining, buffer.size.toLong()).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) {
                        throw EOFException("Premature EOF reading chunk data: expected $chunkRemaining more bytes")
                    }
                    writeRaw(buffer, 0, read)
                    totalDecoded += read

                    if (!truncated) {
                        val allowed = minOf(read.toLong(), maxCaptureSize - totalDisplayBytes).toInt()
                        if (allowed > 0) {
                            displayStream.write(buffer, 0, allowed)
                            totalDisplayBytes += allowed
                        }
                        if (totalDisplayBytes >= maxCaptureSize) {
                            truncated = true
                        }
                    } else {
                        truncated = true
                    }
                    chunkRemaining -= read
                }

                readAndVerifyChunkTerminatingCrlf(input)
                writeRaw("\r\n".toByteArray(Charsets.US_ASCII))
            }
        } catch (e: Exception) {
            try { fileOut?.flush() } catch (_: Exception) {}
            try { fileOut?.close() } catch (_: Exception) {}
            try { tempFile?.delete() } catch (_: Exception) {}
            throw e
        } finally {
            try { fileOut?.flush() } catch (_: Exception) {}
            try { fileOut?.close() } catch (_: Exception) {}
        }

        return if (tempFile != null) {
            ChunkedCaptureResult(
                displayBody = displayStream.toByteArray(),
                isTruncated = true,
                fullBodyBytes = null,
                tempFile = tempFile,
                totalRawBytes = totalRawWritten,
                totalDecodedBytes = totalDecoded,
                trailers = trailers
            )
        } else {
            ChunkedCaptureResult(
                displayBody = displayStream.toByteArray(),
                isTruncated = truncated,
                fullBodyBytes = rawChunkStream.toByteArray(),
                tempFile = null,
                totalRawBytes = totalRawWritten,
                totalDecodedBytes = totalDecoded,
                trailers = trailers
            )
        }
    }
}
