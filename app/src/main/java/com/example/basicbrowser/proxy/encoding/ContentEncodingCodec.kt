package com.example.basicbrowser.proxy.encoding

import com.example.basicbrowser.proxy.chunked.ChunkedTransferCodec
import org.brotli.dec.BrotliInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException

/**
 * Shared HTTP Content-Encoding decoder, encoder, and representation helper (RFC 9110 Section 8.4).
 *
 * Supports:
 * - gzip / x-gzip
 * - deflate (zlib-wrapped with RFC 1951 raw deflate fallback)
 * - br (Brotli decode via org.brotli:dec)
 * - identity / absent encoding
 * - Stacked encodings (decoded in reverse order, encoded in forward order)
 *
 * Security & resource guardrails:
 * - Bounded decoded inspection output (default 1 MB).
 * - Decompression bomb detection via expansion ratio threshold.
 * - Streaming decompression from temporary files (including raw chunked temp files) without OOM.
 * - Safe failure reporting on invalid, corrupt, or truncated compressed streams.
 */
object ContentEncodingCodec {

    const val MAX_DECODED_INSPECTION_SIZE = 1024 * 1024L // 1 MB
    const val MAX_EXPANSION_RATIO = 50L
    const val MIN_BOMB_CHECK_DECODED_BYTES = 64 * 1024L // 64 KB grace floor for tiny compressible payloads
    private const val BUFFER_SIZE = 8192

    /**
     * Result of decoding a compressed HTTP payload for inspection/UI display.
     */
    data class DecodedContentResult(
        val decodedBytes: ByteArray?,
        val encodings: List<String>,
        val isEncoded: Boolean,
        val isDecoded: Boolean,
        val isTruncated: Boolean = false,
        val isBombDetected: Boolean = false,
        val error: String? = null
    ) {
        val encodingLabel: String?
            get() = encodings.takeIf { it.isNotEmpty() }?.joinToString(", ")

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (javaClass != other?.javaClass) return false
            other as DecodedContentResult
            if (decodedBytes != null) {
                if (other.decodedBytes == null || !decodedBytes.contentEquals(other.decodedBytes)) return false
            } else if (other.decodedBytes != null) return false
            return encodings == other.encodings &&
                isEncoded == other.isEncoded &&
                isDecoded == other.isDecoded &&
                isTruncated == other.isTruncated &&
                isBombDetected == other.isBombDetected &&
                error == other.error
        }

        override fun hashCode(): Int {
            var result = decodedBytes?.contentHashCode() ?: 0
            result = 31 * result + encodings.hashCode()
            result = 31 * result + isEncoded.hashCode()
            result = 31 * result + isDecoded.hashCode()
            result = 31 * result + isTruncated.hashCode()
            result = 31 * result + isBombDetected.hashCode()
            result = 31 * result + (error?.hashCode() ?: 0)
            return result
        }
    }

    /**
     * Result of preparing a user-modified decoded response body for wire forwarding.
     */
    data class ForwardPreparedBody(
        val wireBytes: ByteArray?,
        val normalizedHeaders: List<String>,
        val wasReencoded: Boolean
    )

    /**
     * Extracts all Content-Encoding tokens in appearance order, excluding "identity".
     */
    fun getContentEncodings(headers: List<String>): List<String> {
        val encodings = mutableListOf<String>()
        for (h in headers) {
            if (h.startsWith("Content-Encoding:", ignoreCase = true)) {
                val value = h.substringAfter(":").trim()
                if (value.isNotEmpty()) {
                    for (token in value.split(",")) {
                        val normalized = token.trim().lowercase()
                        if (normalized.isNotEmpty() && normalized != "identity") {
                            encodings.add(normalized)
                        }
                    }
                }
            }
        }
        return encodings
    }

    /**
     * Returns true if the headers declare any non-identity Content-Encoding.
     */
    fun hasContentEncoding(headers: List<String>): Boolean {
        return getContentEncodings(headers).isNotEmpty()
    }

    /**
     * Decodes an in-memory encoded response body for inspection/UI display.
     *
     * @param encodedBytes Raw (already de-chunked) body bytes, or null/empty.
     * @param headers Response headers containing Content-Encoding.
     * @param sourceTruncated True if [encodedBytes] is already a truncated prefix of a larger stream.
     * @param maxDecodedSize Maximum decoded bytes to capture into memory.
     * @param maxExpansionRatio Maximum allowed decoded/compressed ratio past [MIN_BOMB_CHECK_DECODED_BYTES].
     */
    fun decodeForInspection(
        encodedBytes: ByteArray?,
        headers: List<String>,
        sourceTruncated: Boolean = false,
        maxDecodedSize: Long = MAX_DECODED_INSPECTION_SIZE,
        maxExpansionRatio: Long = MAX_EXPANSION_RATIO
    ): DecodedContentResult {
        val encodings = getContentEncodings(headers)
        if (encodings.isEmpty()) {
            return DecodedContentResult(
                decodedBytes = encodedBytes,
                encodings = emptyList(),
                isEncoded = false,
                isDecoded = false,
                isTruncated = sourceTruncated
            )
        }
        if (encodedBytes == null || encodedBytes.isEmpty()) {
            return DecodedContentResult(
                decodedBytes = encodedBytes,
                encodings = encodings,
                isEncoded = true,
                isDecoded = true,
                isTruncated = sourceTruncated
            )
        }

        return decodeStreamInternal(
            streamSupplier = { ByteArrayInputStream(encodedBytes) },
            compressedSizeBytes = encodedBytes.size.toLong(),
            encodings = encodings,
            sourceTruncated = sourceTruncated,
            maxDecodedSize = maxDecodedSize,
            maxExpansionRatio = maxExpansionRatio
        )
    }

    /**
     * Decodes a response body spooled to a temporary file for bounded inspection.
     * If [isChunked] is true, the temp file is de-chunked on-the-fly before decompression,
     * ensuring constant memory usage regardless of response size.
     */
    fun decodeFromTempFileForInspection(
        tempFile: File,
        isChunked: Boolean,
        headers: List<String>,
        maxDecodedSize: Long = MAX_DECODED_INSPECTION_SIZE,
        maxExpansionRatio: Long = MAX_EXPANSION_RATIO
    ): DecodedContentResult {
        val encodings = getContentEncodings(headers)
        if (encodings.isEmpty()) {
            // Identity encoding on a >1MB temp file: read up to maxDecodedSize
            val out = ByteArrayOutputStream(minOf(maxDecodedSize.toInt(), 16384))
            var truncated = false
            try {
                openPayloadStream(tempFile, isChunked).use { input ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        val allowed = minOf(read.toLong(), maxDecodedSize - total).toInt()
                        if (allowed > 0) {
                            out.write(buf, 0, allowed)
                            total += allowed
                        }
                        if (total >= maxDecodedSize) {
                            truncated = true
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                return DecodedContentResult(
                    decodedBytes = out.toByteArray().takeIf { it.isNotEmpty() },
                    encodings = emptyList(),
                    isEncoded = false,
                    isDecoded = false,
                    isTruncated = true,
                    error = "Failed reading spooled response body: ${e.message}"
                )
            }
            return DecodedContentResult(
                decodedBytes = out.toByteArray(),
                encodings = emptyList(),
                isEncoded = false,
                isDecoded = false,
                isTruncated = truncated
            )
        }

        val compressedSize = tempFile.length()
        return decodeStreamInternal(
            streamSupplier = { openPayloadStream(tempFile, isChunked) },
            compressedSizeBytes = compressedSize,
            encodings = encodings,
            sourceTruncated = false,
            maxDecodedSize = maxDecodedSize,
            maxExpansionRatio = maxExpansionRatio
        )
    }

    /**
     * Encodes [decodedBytes] using the specified Content-Encoding tokens in forward order.
     * Returns null if any encoding token is not supported for re-encoding (e.g., "br" or unknown).
     */
    fun encode(decodedBytes: ByteArray, encodings: List<String>): ByteArray? {
        if (encodings.isEmpty()) return decodedBytes
        var current = decodedBytes
        for (enc in encodings) {
            current = when (enc.lowercase()) {
                "gzip", "x-gzip" -> gzipCompress(current)
                "deflate" -> deflateCompress(current)
                "identity" -> current
                else -> return null
            }
        }
        return current
    }

    /**
     * Prepares a user-edited decoded response body and its headers for wire forwarding.
     *
     * Rules:
     * - Preserves `Content-Type` and `Vary` headers.
     * - Strips `Transfer-Encoding` and `Trailer` (forwarded body uses exact `Content-Length`).
     * - If [reencodeIfSupported] is true and all `Content-Encoding` tokens can be re-encoded
     *   (`gzip`, `deflate`), re-encodes the body and keeps `Content-Encoding` with updated `Content-Length`.
     * - Otherwise (e.g., `br`, unsupported encoding, or `reencodeIfSupported == false`), forwards
     *   the decoded bytes uncompressed and strips `Content-Encoding` so the client is never corrupted.
     */
    fun prepareModifiedBodyForForwarding(
        headers: List<String>,
        modifiedDecodedBody: ByteArray?,
        reencodeIfSupported: Boolean = true
    ): ForwardPreparedBody {
        val encodings = getContentEncodings(headers)
        if (modifiedDecodedBody == null || modifiedDecodedBody.isEmpty()) {
            val cleaned = headers.filterNot { h ->
                h.startsWith("Content-Encoding:", ignoreCase = true) ||
                    h.startsWith("Transfer-Encoding:", ignoreCase = true) ||
                    h.startsWith("Trailer:", ignoreCase = true) ||
                    h.startsWith("Content-Length:", ignoreCase = true)
            }.toMutableList()
            cleaned.add("Content-Length: 0")
            return ForwardPreparedBody(
                wireBytes = modifiedDecodedBody,
                normalizedHeaders = cleaned,
                wasReencoded = false
            )
        }

        if (encodings.isNotEmpty() && reencodeIfSupported) {
            val reencoded = encode(modifiedDecodedBody, encodings)
            if (reencoded != null) {
                val updated = headers.filterNot { h ->
                    h.startsWith("Transfer-Encoding:", ignoreCase = true) ||
                        h.startsWith("Trailer:", ignoreCase = true) ||
                        h.startsWith("Content-Length:", ignoreCase = true)
                }.toMutableList()
                updated.add("Content-Length: ${reencoded.size}")
                return ForwardPreparedBody(
                    wireBytes = reencoded,
                    normalizedHeaders = updated,
                    wasReencoded = true
                )
            }
        }

        // Uncompressed normalized representation (also used for Brotli / unsupported encodings)
        val stripped = headers.filterNot { h ->
            h.startsWith("Content-Encoding:", ignoreCase = true) ||
                h.startsWith("Transfer-Encoding:", ignoreCase = true) ||
                h.startsWith("Trailer:", ignoreCase = true) ||
                h.startsWith("Content-Length:", ignoreCase = true)
        }.toMutableList()
        stripped.add("Content-Length: ${modifiedDecodedBody.size}")

        return ForwardPreparedBody(
            wireBytes = modifiedDecodedBody,
            normalizedHeaders = stripped,
            wasReencoded = false
        )
    }

    // -------------------------------------------------------------------------
    // Internal decoding helpers
    // -------------------------------------------------------------------------

    private fun openPayloadStream(tempFile: File, isChunked: Boolean): InputStream {
        val rawIn = tempFile.inputStream().buffered()
        return if (isChunked) ChunkedDecodingInputStream(rawIn) else rawIn
    }

    private fun decodeStreamInternal(
        streamSupplier: () -> InputStream,
        compressedSizeBytes: Long,
        encodings: List<String>,
        sourceTruncated: Boolean,
        maxDecodedSize: Long,
        maxExpansionRatio: Long
    ): DecodedContentResult {
        // Validate all tokens are known before attempting stream setup
        for (enc in encodings) {
            if (enc !in SUPPORTED_DECODE_ENCODINGS) {
                return DecodedContentResult(
                    decodedBytes = null,
                    encodings = encodings,
                    isEncoded = true,
                    isDecoded = false,
                    isTruncated = sourceTruncated,
                    error = "Unsupported Content-Encoding: $enc"
                )
            }
        }

        // Decode in reverse order (last applied encoding is decoded first)
        val decodeOrder = encodings.asReversed()

        // Try zlib-wrapped deflate first; if a deflate layer fails with ZipException/DataFormatException,
        // retry with raw RFC 1951 deflate (nowrap = true).
        val firstAttempt = executeDecodePipeline(
            streamSupplier = streamSupplier,
            decodeOrder = decodeOrder,
            rawDeflate = false,
            compressedSizeBytes = compressedSizeBytes,
            sourceTruncated = sourceTruncated,
            maxDecodedSize = maxDecodedSize,
            maxExpansionRatio = maxExpansionRatio,
            originalEncodings = encodings
        )

        if (!firstAttempt.isDecoded && !firstAttempt.isBombDetected && encodings.contains("deflate")) {
            val rawAttempt = executeDecodePipeline(
                streamSupplier = streamSupplier,
                decodeOrder = decodeOrder,
                rawDeflate = true,
                compressedSizeBytes = compressedSizeBytes,
                sourceTruncated = sourceTruncated,
                maxDecodedSize = maxDecodedSize,
                maxExpansionRatio = maxExpansionRatio,
                originalEncodings = encodings
            )
            if (rawAttempt.isDecoded || rawAttempt.isBombDetected) {
                return rawAttempt
            }
        }

        return firstAttempt
    }

    private fun executeDecodePipeline(
        streamSupplier: () -> InputStream,
        decodeOrder: List<String>,
        rawDeflate: Boolean,
        compressedSizeBytes: Long,
        sourceTruncated: Boolean,
        maxDecodedSize: Long,
        maxExpansionRatio: Long,
        originalEncodings: List<String>
    ): DecodedContentResult {
        val out = ByteArrayOutputStream(minOf(maxDecodedSize.toInt(), 16384))
        var totalDecoded = 0L
        var truncated = sourceTruncated
        val streamsToClose = mutableListOf<InputStream>()

        try {
            val baseStream = streamSupplier()
            streamsToClose.add(baseStream)
            var currentStream: InputStream = baseStream

            for (enc in decodeOrder) {
                val wrapped = wrapDecoderStream(currentStream, enc, rawDeflate)
                streamsToClose.add(wrapped)
                currentStream = wrapped
            }

            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = currentStream.read(buffer)
                if (read == -1) break

                totalDecoded += read

                // Decompression bomb guard: check expansion ratio once past grace floor
                if (compressedSizeBytes > 0 && totalDecoded > MIN_BOMB_CHECK_DECODED_BYTES) {
                    val ratio = totalDecoded / compressedSizeBytes
                    if (ratio > maxExpansionRatio) {
                        return DecodedContentResult(
                            decodedBytes = null,
                            encodings = originalEncodings,
                            isEncoded = true,
                            isDecoded = false,
                            isTruncated = true,
                            isBombDetected = true,
                            error = "Decompression bomb detected (expansion ratio ${ratio}x exceeds limit ${maxExpansionRatio}x)"
                        )
                    }
                }

                val remainingAllowed = maxDecodedSize - out.size()
                if (remainingAllowed > 0) {
                    val toWrite = minOf(read.toLong(), remainingAllowed).toInt()
                    out.write(buffer, 0, toWrite)
                }

                if (totalDecoded > maxDecodedSize) {
                    truncated = true
                    // Probe a small extra amount to still catch bombs whose compressed size is tiny
                    if (compressedSizeBytes > 0 && compressedSizeBytes * maxExpansionRatio < maxDecodedSize) {
                        val ratio = totalDecoded / compressedSizeBytes
                        if (ratio > maxExpansionRatio) {
                            return DecodedContentResult(
                                decodedBytes = null,
                                encodings = originalEncodings,
                                isEncoded = true,
                                isDecoded = false,
                                isTruncated = true,
                                isBombDetected = true,
                                error = "Decompression bomb detected (expansion ratio ${ratio}x exceeds limit ${maxExpansionRatio}x)"
                            )
                        }
                    }
                    break
                }
            }

            return DecodedContentResult(
                decodedBytes = out.toByteArray(),
                encodings = originalEncodings,
                isEncoded = true,
                isDecoded = true,
                isTruncated = truncated
            )
        } catch (e: Throwable) {
            // If the input was already a truncated streaming capture and we decoded usable bytes
            // before hitting EOF, return the partial decoded inspection safely.
            if (sourceTruncated && out.size() > 0 && (e is EOFException || e is IOException)) {
                return DecodedContentResult(
                    decodedBytes = out.toByteArray(),
                    encodings = originalEncodings,
                    isEncoded = true,
                    isDecoded = true,
                    isTruncated = true
                )
            }
            val reason = when (e) {
                is EOFException -> "Truncated ${originalEncodings.joinToString(", ")} stream"
                is ZipException -> "Corrupt ${originalEncodings.joinToString(", ")} stream: ${e.message}"
                else -> "Invalid ${originalEncodings.joinToString(", ")} stream: ${e.message ?: e.javaClass.simpleName}"
            }
            return DecodedContentResult(
                decodedBytes = null,
                encodings = originalEncodings,
                isEncoded = true,
                isDecoded = false,
                isTruncated = sourceTruncated,
                error = reason
            )
        } finally {
            for (s in streamsToClose.asReversed()) {
                try {
                    s.close()
                } catch (_: Exception) {}
            }
        }
    }

    private fun wrapDecoderStream(input: InputStream, encoding: String, rawDeflate: Boolean): InputStream {
        return when (encoding) {
            "gzip", "x-gzip" -> GZIPInputStream(input, BUFFER_SIZE)
            "deflate" -> InflaterInputStream(input, Inflater(rawDeflate), BUFFER_SIZE)
            "br" -> BrotliInputStream(input, BUFFER_SIZE)
            else -> throw IOException("Unsupported Content-Encoding: $encoding")
        }
    }

    private fun gzipCompress(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun deflateCompress(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private val SUPPORTED_DECODE_ENCODINGS = setOf("gzip", "x-gzip", "deflate", "br")

    /**
     * Streaming de-chunking InputStream used to feed raw chunked temp files directly into
     * decompression streams without buffering the full body in memory.
     */
    private class ChunkedDecodingInputStream(private val rawInput: InputStream) : InputStream() {
        private var chunkRemaining = 0L
        private var finished = false
        private val singleByte = ByteArray(1)

        override fun read(): Int {
            val n = read(singleByte, 0, 1)
            return if (n == -1) -1 else singleByte[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (finished) return -1
            if (len == 0) return 0

            while (chunkRemaining == 0L) {
                val sizeLine = ChunkedTransferCodec.readStrictLine(rawInput)
                    ?: throw EOFException("Premature EOF reading chunk size from spooled stream")
                val size = ChunkedTransferCodec.parseChunkSize(sizeLine)
                if (size == 0L) {
                    // Consume trailers up to terminal empty line
                    while (true) {
                        val trailer = ChunkedTransferCodec.readStrictLine(rawInput)
                            ?: throw EOFException("Premature EOF reading chunk trailers from spooled stream")
                        if (trailer.isEmpty()) break
                    }
                    finished = true
                    return -1
                }
                chunkRemaining = size
            }

            val toRead = minOf(chunkRemaining, len.toLong()).toInt()
            val read = rawInput.read(b, off, toRead)
            if (read == -1) {
                throw EOFException("Premature EOF reading chunk payload from spooled stream")
            }
            chunkRemaining -= read
            if (chunkRemaining == 0L) {
                ChunkedTransferCodec.readAndVerifyChunkTerminatingCrlf(rawInput)
            }
            return read
        }

        override fun close() {
            rawInput.close()
        }
    }
}
