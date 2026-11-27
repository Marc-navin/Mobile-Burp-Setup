package com.example.basicbrowser.proxy.multipart

import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Hardened, binary-safe parser and inspector for multipart/form-data HTTP requests.
 *
 * Guarantees:
 * - Precise delimiter detection: strictly matches valid RFC 2046 delimiters (boundary lines preceded by
 *   CRLF/LF and followed by optional linear whitespace and CRLF/LF or '--').
 * - Delimiters appearing within file contents as ordinary data without proper boundary line framing
 *   are NEVER misinterpreted as delimiters.
 * - Zero conversion of binary file payloads into strings.
 * - Accurate Content-Disposition parsing handling quoted filenames with spaces, escaped quotes,
 *   UTF-8 encodings, and RFC 5987 percent-encoded `filename*` parameters.
 * - Handles repeated form field names and multiple files sharing identical field names.
 * - Respects capture limits and accurately flags truncated payloads without corruption.
 */
object MultipartParser {

    private val BOUNDARY_PATTERN = Regex("""(?i)\bboundary\s*=\s*(?:"([^"]*)"|([^\s;]+))""")
    private val NAME_PATTERN = Regex("""(?i)\bname\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^\s;]+))""")
    private val FILENAME_PATTERN = Regex("""(?i)\bfilename\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^\s;]+))""")
    private val FILENAME_STAR_PATTERN = Regex("""(?i)\bfilename\*\s*=\s*(?:([A-Za-z0-9_-]+)\'([^\']*)\'([^\s;]+)|"([^"]*)")""")

    data class ContentDispositionInfo(
        val name: String?,
        val filename: String?
    )

    private data class BoundaryMatch(
        val partBodyEnd: Int,
        val nextPartStart: Int,
        val isClosing: Boolean
    )

    /**
     * Checks if the given Content-Type header string declares a multipart/form-data payload.
     */
    fun isMultipart(contentType: String?): Boolean {
        if (contentType.isNullOrBlank()) return false
        return contentType.contains("multipart/form-data", ignoreCase = true) ||
            contentType.contains("multipart/mixed", ignoreCase = true)
    }

    /**
     * Extracts the boundary string from request headers.
     */
    fun extractBoundary(headersOrContentType: List<String>): String? {
        val ctHeader = headersOrContentType.firstOrNull {
            it.startsWith("Content-Type:", ignoreCase = true)
        } ?: return null
        return extractBoundary(ctHeader)
    }

    /**
     * Extracts the boundary string from a Content-Type header line.
     */
    fun extractBoundary(contentTypeHeader: String): String? {
        val match = BOUNDARY_PATTERN.find(contentTypeHeader) ?: return null
        return match.groupValues[1].takeIf { it.isNotEmpty() } ?: match.groupValues[2]
    }

    /**
     * Parses a raw HTTP request body into a [ParsedMultipartBody] using the declared boundary.
     */
    fun parse(
        headers: List<String>,
        body: ByteArray?,
        isTruncated: Boolean = false
    ): ParsedMultipartBody? {
        if (body == null || body.isEmpty()) return null
        val boundary = extractBoundary(headers) ?: return null
        return parse(body, boundary, isTruncated)
    }

    /**
     * Parses raw body bytes given an explicit boundary string.
     */
    fun parse(
        body: ByteArray,
        boundary: String,
        isTruncated: Boolean = false
    ): ParsedMultipartBody? {
        if (boundary.isBlank() || body.isEmpty()) return null

        val boundaryBytes = boundary.toByteArray(StandardCharsets.US_ASCII)

        // Find initial boundary
        val firstMatch = findNextBoundaryDelimiter(body, boundaryBytes, 0) ?: return null
        var partStart = firstMatch.nextPartStart

        val parts = mutableListOf<MultipartPart>()

        while (partStart < body.size) {
            val match = findNextBoundaryDelimiter(body, boundaryBytes, partStart)
            if (match == null) {
                // If truncated, body was cut off before a final closing boundary
                if (isTruncated && partStart < body.size) {
                    val truncatedPart = parseSinglePart(body, partStart, body.size, isTruncatedPart = true)
                    if (truncatedPart != null) {
                        parts.add(truncatedPart)
                    }
                }
                break
            }

            val part = parseSinglePart(body, partStart, match.partBodyEnd, isTruncatedPart = false)
            if (part != null) {
                parts.add(part)
            }

            if (match.isClosing) {
                break
            }

            partStart = match.nextPartStart
        }

        return ParsedMultipartBody(
            boundary = boundary,
            parts = parts,
            rawBytes = body,
            isTruncated = isTruncated
        )
    }

    /**
     * Locates the next standards-compliant boundary delimiter line in [data] starting from [searchFrom].
     *
     * Valid delimiter line invariants (RFC 2046 §5.1.1):
     * 1. Must occur at the start of data (index 0) OR be immediately preceded by CRLF (\r\n) or LF (\n).
     * 2. Consists of '--' followed by the exact boundary bytes.
     * 3. Suffix must be either:
     *    - '--' followed by optional linear whitespace and optional line break (closing delimiter).
     *    - Optional linear whitespace followed by CRLF or LF (standard part delimiter).
     */
    private fun findNextBoundaryDelimiter(
        data: ByteArray,
        boundaryBytes: ByteArray,
        searchFrom: Int
    ): BoundaryMatch? {
        val boundaryPrefix = "--".toByteArray(StandardCharsets.US_ASCII) + boundaryBytes
        var p = searchFrom
        val maxSearch = data.size - boundaryPrefix.size

        while (p <= maxSearch) {
            val matchPos = findSubarray(data, boundaryPrefix, p)
            if (matchPos == -1) return null

            // 1. Verify preceding line break (or index 0 at start of body)
            val partBodyEnd: Int
            if (matchPos == 0) {
                partBodyEnd = 0
            } else if (matchPos >= 2 && data[matchPos - 2] == '\r'.code.toByte() && data[matchPos - 1] == '\n'.code.toByte()) {
                partBodyEnd = matchPos - 2
            } else if (matchPos >= 1 && data[matchPos - 1] == '\n'.code.toByte()) {
                partBodyEnd = matchPos - 1
            } else {
                // False positive: '--boundary' occurred within a line of data without leading line break
                p = matchPos + 1
                continue
            }

            // 2. Inspect suffix after '--boundary'
            val afterPrefix = matchPos + boundaryPrefix.size
            if (afterPrefix + 1 < data.size &&
                data[afterPrefix] == '-'.code.toByte() &&
                data[afterPrefix + 1] == '-'.code.toByte()
            ) {
                // Closing delimiter: '--boundary--'
                var next = afterPrefix + 2
                while (next < data.size && (data[next] == ' '.code.toByte() || data[next] == '\t'.code.toByte())) {
                    next++
                }
                if (next + 1 < data.size && data[next] == '\r'.code.toByte() && data[next + 1] == '\n'.code.toByte()) {
                    next += 2
                } else if (next < data.size && data[next] == '\n'.code.toByte()) {
                    next += 1
                }
                return BoundaryMatch(
                    partBodyEnd = partBodyEnd,
                    nextPartStart = next,
                    isClosing = true
                )
            }

            // Standard delimiter: must be followed by optional linear whitespace and a line break
            var next = afterPrefix
            while (next < data.size && (data[next] == ' '.code.toByte() || data[next] == '\t'.code.toByte())) {
                next++
            }

            if (next + 1 < data.size && data[next] == '\r'.code.toByte() && data[next + 1] == '\n'.code.toByte()) {
                return BoundaryMatch(
                    partBodyEnd = partBodyEnd,
                    nextPartStart = next + 2,
                    isClosing = false
                )
            } else if (next < data.size && data[next] == '\n'.code.toByte()) {
                return BoundaryMatch(
                    partBodyEnd = partBodyEnd,
                    nextPartStart = next + 1,
                    isClosing = false
                )
            } else {
                // False positive: characters immediately follow boundary name (e.g. '--boundaryXYZ')
                p = matchPos + 1
                continue
            }
        }
        return null
    }

    /**
     * Parses an individual part's headers and body slice.
     */
    private fun parseSinglePart(
        data: ByteArray,
        start: Int,
        end: Int,
        isTruncatedPart: Boolean = false
    ): MultipartPart? {
        if (start >= end) return null

        // Locate header/body separator: \r\n\r\n or \n\n
        var headerEnd = -1
        var bodyStart = -1

        var i = start
        while (i < end) {
            if (i + 3 < end &&
                data[i] == '\r'.code.toByte() &&
                data[i + 1] == '\n'.code.toByte() &&
                data[i + 2] == '\r'.code.toByte() &&
                data[i + 3] == '\n'.code.toByte()
            ) {
                headerEnd = i
                bodyStart = i + 4
                break
            } else if (i + 1 < end &&
                data[i] == '\n'.code.toByte() &&
                data[i + 1] == '\n'.code.toByte()
            ) {
                headerEnd = i
                bodyStart = i + 2
                break
            }
            i++
        }

        val headers = mutableListOf<String>()
        val partBody: ByteArray

        if (headerEnd != -1 && bodyStart != -1) {
            // Decode headers using UTF-8 (RFC 7578 allows UTF-8 in header parameters), falling back to ISO-8859-1
            val headerBytes = data.copyOfRange(start, headerEnd)
            val headerString = decodeHeadersString(headerBytes)
            headerString.split("\r\n", "\n").forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    headers.add(trimmed)
                }
            }
            val bodyLength = end - bodyStart
            partBody = if (bodyLength > 0) {
                data.copyOfRange(bodyStart, end)
            } else {
                ByteArray(0)
            }
        } else {
            // No header separator found (e.g. truncated during header transfer)
            partBody = data.copyOfRange(start, end)
        }

        // Extract metadata from headers
        var contentDisposition: String? = null
        var contentType: String? = null
        var name: String? = null
        var filename: String? = null

        for (header in headers) {
            if (header.startsWith("Content-Disposition:", ignoreCase = true)) {
                contentDisposition = header.substringAfter(":").trim()
                val parsed = parseContentDisposition(contentDisposition)
                name = parsed.name
                filename = parsed.filename
            } else if (header.startsWith("Content-Type:", ignoreCase = true)) {
                contentType = header.substringAfter(":").trim()
            }
        }

        val isFile = filename != null
        val isBinary = isBinaryContent(partBody, contentType, isFile)
        val textValue = if (!isBinary && partBody.isNotEmpty() && !isTruncatedPart) {
            try {
                String(partBody, StandardCharsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        } else null

        return MultipartPart(
            headers = headers,
            name = name,
            filename = filename,
            contentType = contentType,
            contentDisposition = contentDisposition,
            body = partBody,
            isFile = isFile,
            isBinary = isBinary,
            textValue = textValue,
            isTruncated = isTruncatedPart
        )
    }

    /**
     * Parses Content-Disposition header value extracting field name and filename.
     * Complies with RFC 6266 and RFC 5987, giving precedence to `filename*` over `filename`.
     */
    fun parseContentDisposition(disposition: String): ContentDispositionInfo {
        var name: String? = null
        var filename: String? = null

        // 1. Look for filename* parameter (RFC 5987 / RFC 6266)
        val fnStarMatch = FILENAME_STAR_PATTERN.find(disposition)
        if (fnStarMatch != null) {
            val charsetName = fnStarMatch.groupValues[1].ifEmpty { "UTF-8" }
            val encodedValue = fnStarMatch.groupValues[3].ifEmpty { fnStarMatch.groupValues[4] }
            try {
                filename = URLDecoder.decode(encodedValue, charsetName)
            } catch (_: Exception) {
                filename = encodedValue
            }
        }

        // 2. Look for regular filename parameter if filename* was not found or failed
        if (filename == null) {
            val fnMatch = FILENAME_PATTERN.find(disposition)
            if (fnMatch != null) {
                val rawVal = fnMatch.groupValues[1].ifEmpty { fnMatch.groupValues[2] }
                filename = unescapeQuotedString(rawVal)
            }
        }

        // 3. Look for name parameter
        val nameMatch = NAME_PATTERN.find(disposition)
        if (nameMatch != null) {
            val rawName = nameMatch.groupValues[1].ifEmpty { nameMatch.groupValues[2] }
            name = unescapeQuotedString(rawName)
        }

        return ContentDispositionInfo(name = name, filename = filename)
    }

    private fun unescapeQuotedString(str: String): String {
        if (!str.contains('\\')) return str
        val sb = StringBuilder(str.length)
        var i = 0
        while (i < str.length) {
            val c = str[i]
            if (c == '\\' && i + 1 < str.length) {
                sb.append(str[i + 1])
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    private fun decodeHeadersString(bytes: ByteArray): String {
        return try {
            val utf8 = String(bytes, StandardCharsets.UTF_8)
            // If UTF-8 contains replacement character and raw bytes do not contain EF BF BD
            if (utf8.contains('\uFFFD') && !containsSubarray(bytes, byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte()))) {
                String(bytes, StandardCharsets.ISO_8859_1)
            } else {
                utf8
            }
        } catch (_: Exception) {
            String(bytes, StandardCharsets.ISO_8859_1)
        }
    }

    private fun containsSubarray(source: ByteArray, target: ByteArray): Boolean {
        return findSubarray(source, target, 0) != -1
    }

    /**
     * Determines whether the given part body should be treated as binary data.
     */
    fun isBinaryContent(body: ByteArray, declaredContentType: String?, isFile: Boolean): Boolean {
        if (body.isEmpty()) return false

        // Check declared MIME type
        if (!declaredContentType.isNullOrBlank()) {
            val ct = declaredContentType.lowercase()
            if (ct.startsWith("image/") || ct.startsWith("video/") || ct.startsWith("audio/") ||
                ct.contains("octet-stream") || ct.contains("pdf") || ct.contains("zip") ||
                ct.contains("gzip") || ct.contains("tar") || ct.contains("wasm")
            ) {
                return true
            }
            if (ct.startsWith("text/") || ct.contains("json") || ct.contains("xml") ||
                ct.contains("javascript") || ct.contains("x-www-form-urlencoded")
            ) {
                return containsNullBytes(body, 512)
            }
        }

        // Direct byte inspection: any null byte is a definitive binary indicator
        if (containsNullBytes(body, 1024)) return true

        // Control byte ratio analysis
        val sampleLen = minOf(body.size, 1024)
        var controlBytes = 0
        for (i in 0 until sampleLen) {
            val b = body[i].toInt() and 0xFF
            if (b < 32 && b != 9 && b != 10 && b != 13) {
                controlBytes++
            }
        }
        return controlBytes > (sampleLen / 10)
    }

    private fun containsNullBytes(data: ByteArray, maxCheck: Int): Boolean {
        val limit = minOf(data.size, maxCheck)
        for (i in 0 until limit) {
            if (data[i] == 0.toByte()) return true
        }
        return false
    }

    private fun findSubarray(source: ByteArray, target: ByteArray, startIndex: Int): Int {
        if (target.isEmpty() || startIndex + target.size > source.size) return -1
        val maxStart = source.size - target.size
        for (i in startIndex..maxStart) {
            var match = true
            for (j in target.indices) {
                if (source[i + j] != target[j]) {
                    match = false
                    break
                }
            }
            if (match) return i
        }
        return -1
    }
}
