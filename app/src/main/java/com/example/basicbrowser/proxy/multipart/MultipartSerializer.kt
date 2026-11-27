package com.example.basicbrowser.proxy.multipart

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Serializer for multipart/form-data HTTP requests.
 *
 * Guarantees:
 * - Emits standards-compliant RFC 7578 / RFC 2046 multipart bodies with CRLF framing.
 * - Preserves binary bytes of parts without conversion.
 * - Recalculates and updates Content-Length accurately.
 * - Prevents stale Content-Length or invalid chunked transfer framing.
 */
object MultipartSerializer {

    private val CRLF = "\r\n".toByteArray(StandardCharsets.US_ASCII)

    /**
     * Serializes a list of [MultipartPart] into a raw byte array delimited by [boundary].
     */
    fun serialize(boundary: String, parts: List<MultipartPart>): ByteArray {
        val out = ByteArrayOutputStream()
        val boundaryBytes = "--$boundary".toByteArray(StandardCharsets.US_ASCII)
        val closingBoundaryBytes = "--$boundary--".toByteArray(StandardCharsets.US_ASCII)

        for (part in parts) {
            out.write(boundaryBytes)
            out.write(CRLF)
            for (header in part.headers) {
                out.write(header.toByteArray(StandardCharsets.UTF_8))
                out.write(CRLF)
            }
            out.write(CRLF)
            out.write(part.body)
            out.write(CRLF)
        }

        out.write(closingBoundaryBytes)
        out.write(CRLF)

        return out.toByteArray()
    }

    /**
     * Normalizes HTTP headers for forwarding a request with body [body].
     *
     * Rules:
     * - If [body] is non-null:
     *   - Replaces or adds `Content-Length: ${body.size}`.
     *   - Strips `Transfer-Encoding: chunked` (since the forwarded body is already buffered/unchunked).
     * - If [body] is null:
     *   - Leaves existing headers unchanged.
     */
    fun normalizeFramingForForwarding(
        headers: List<String>,
        body: ByteArray?
    ): List<String> {
        if (body == null) return headers

        val normalized = mutableListOf<String>()
        var contentLengthSet = false

        for (header in headers) {
            val trimmed = header.trim()
            if (trimmed.isEmpty()) continue

            // Strip existing Content-Length and Transfer-Encoding to prevent stale framing
            if (trimmed.startsWith("Content-Length:", ignoreCase = true)) {
                if (!contentLengthSet) {
                    normalized.add("Content-Length: ${body.size}")
                    contentLengthSet = true
                }
                continue
            }
            if (trimmed.startsWith("Transfer-Encoding:", ignoreCase = true)) {
                continue
            }

            normalized.add(trimmed)
        }

        if (!contentLengthSet) {
            normalized.add("Content-Length: ${body.size}")
        }

        return normalized
    }
}
