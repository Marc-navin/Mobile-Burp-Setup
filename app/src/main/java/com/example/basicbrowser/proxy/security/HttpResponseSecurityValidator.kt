package com.example.basicbrowser.proxy.security

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

class SecurityValidationException(message: String) : IOException(message)

/**
 * Shared security and protocol compliance validator for HTTP/1.1 and HTTP/1.0 responses
 * per RFC 9110 and RFC 9112.
 *
 * Core Security Principle: The proxy must never interpret an HTTP response boundary
 * differently from the browser. Any ambiguous, malformed, or potentially smuggled
 * upstream response must be rejected or aborted.
 */
object HttpResponseSecurityValidator {

    const val MAX_HEADER_COUNT = 100
    const val MAX_HEADER_LINE_LENGTH = 8192

    private val VALID_TRANSFER_CODINGS = setOf(
        "chunked", "gzip", "x-gzip", "deflate", "compress", "identity"
    )

    data class ParsedStatusLine(
        val httpVersion: String,
        val statusCode: Int,
        val reasonPhrase: String,
        val rawLine: String
    )

    data class ValidatedResponseHeaders(
        val statusLine: ParsedStatusLine,
        val headers: List<String>,
        val contentLength: Long,
        val isChunked: Boolean,
        val isNoBody: Boolean,
        val forceCloseUpstream: Boolean,
        val upstreamConnectionClose: Boolean,
        val transferCodings: List<String>
    )

    /**
     * Reads a line strictly from [input] enforcing CRLF or bare LF, rejecting bare CR and NUL bytes.
     * Enforces [maxLineLength] to prevent unbounded memory consumption.
     * Returns the line string without delimiter, or null if EOF on the very first byte.
     */
    fun readLineStrict(input: InputStream, maxLineLength: Int = MAX_HEADER_LINE_LENGTH): String? {
        val sb = StringBuilder()
        var hasReadAny = false
        while (true) {
            val b = input.read()
            if (b == -1) {
                if (!hasReadAny) return null
                throw SecurityValidationException("Premature EOF in HTTP line without terminator")
            }
            hasReadAny = true
            if (b == 0x00) {
                throw SecurityValidationException("NUL (0x00) byte detected in HTTP line")
            }
            if (b == '\r'.code) {
                val next = input.read()
                if (next == -1) {
                    throw SecurityValidationException("Premature EOF after CR without LF")
                }
                if (next != '\n'.code) {
                    throw SecurityValidationException("Bare CR detected without immediately following LF")
                }
                return sb.toString()
            }
            if (b == '\n'.code) {
                return sb.toString()
            }
            if (sb.length >= maxLineLength) {
                throw SecurityValidationException("HTTP line exceeded maximum length of $maxLineLength bytes")
            }
            sb.append(b.toChar())
        }
    }

    /**
     * Validates an HTTP response status line per RFC 9112 §4:
     * `status-line = HTTP-version SP status-code SP [ reason-phrase ]`
     */
    fun validateStatusLine(line: String): ParsedStatusLine {
        if (line.isEmpty()) {
            throw SecurityValidationException("Empty status line")
        }
        val firstSpace = line.indexOf(' ')
        if (firstSpace == -1) {
            throw SecurityValidationException("Malformed status line (missing SP separator): '$line'")
        }
        val version = line.substring(0, firstSpace)
        if (version != "HTTP/1.1" && version != "HTTP/1.0") {
            throw SecurityValidationException("Invalid HTTP version '$version' (strictly HTTP/1.0 or HTTP/1.1 required)")
        }

        val rest = line.substring(firstSpace + 1)
        if (rest.isEmpty()) {
            throw SecurityValidationException("Missing status code in status line: '$line'")
        }
        val secondSpace = rest.indexOf(' ')
        val codeStr = if (secondSpace == -1) rest else rest.substring(0, secondSpace)
        val reasonPhrase = if (secondSpace == -1) "" else rest.substring(secondSpace + 1)

        if (codeStr.length != 3 || !codeStr.all { it in '0'..'9' }) {
            throw SecurityValidationException("Invalid status code '$codeStr' (must be exactly 3 digits)")
        }
        val statusCode = codeStr.toInt()
        if (statusCode !in 100..599) {
            throw SecurityValidationException("Status code $statusCode out of range (100..599)")
        }

        for (ch in reasonPhrase) {
            val code = ch.code
            if (code == 0x00) {
                throw SecurityValidationException("NUL byte in reason phrase: '$reasonPhrase'")
            }
            if (code == '\r'.code || code == '\n'.code) {
                throw SecurityValidationException("CR or LF in reason phrase: '$reasonPhrase'")
            }
            if ((code < 0x20 && code != 0x09) || code == 0x7F) {
                throw SecurityValidationException("Disallowed control character (0x${code.toString(16)}) in reason phrase: '$reasonPhrase'")
            }
        }

        return ParsedStatusLine(
            httpVersion = version,
            statusCode = statusCode,
            reasonPhrase = reasonPhrase,
            rawLine = line
        )
    }

    /**
     * Validates a single header line per RFC 9112 §5, §5.1, §5.2 and RFC 9110 §5.1, §5.5:
     * - Rejects obs-fold (starts with SP or HTAB).
     * - Requires `:` separator.
     * - Rejects whitespace before `:`.
     * - Validates field-name is non-empty and consists solely of RFC 9110 tchars.
     * - Validates field-value does not contain NUL, bare CR, LF, or disallowed control characters.
     */
    fun validateHeaderLine(line: String) {
        if (line.isEmpty()) return
        if (line.startsWith(' ') || line.startsWith('\t')) {
            throw SecurityValidationException("Obs-fold (line continuation) rejected per RFC 9112 Section 5.2: '$line'")
        }
        val colonIdx = line.indexOf(':')
        if (colonIdx == -1) {
            throw SecurityValidationException("Header line missing colon separator: '$line'")
        }
        val fieldName = line.substring(0, colonIdx)
        if (fieldName.isEmpty()) {
            throw SecurityValidationException("Empty header field name: '$line'")
        }
        if (fieldName.last() == ' ' || fieldName.last() == '\t') {
            throw SecurityValidationException("Whitespace precedes colon in header '$fieldName:' (smuggling risk)")
        }
        for (ch in fieldName) {
            if (!isTchar(ch)) {
                throw SecurityValidationException("Invalid character '$ch' in header name: '$fieldName'")
            }
        }
        val fieldValue = line.substring(colonIdx + 1)
        for (ch in fieldValue) {
            val code = ch.code
            if (code == 0x00) {
                throw SecurityValidationException("NUL byte in header value for '$fieldName'")
            }
            if (code == '\r'.code || code == '\n'.code) {
                throw SecurityValidationException("CR or LF in header value for '$fieldName'")
            }
            if ((code < 0x20 && code != 0x09) || code == 0x7F) {
                throw SecurityValidationException("Disallowed control character (0x${code.toString(16)}) in header value for '$fieldName'")
            }
        }
    }

    /**
     * RFC 9110 §5.6.2 tchar definition.
     */
    fun isTchar(ch: Char): Boolean {
        return (ch in 'a'..'z') ||
               (ch in 'A'..'Z') ||
               (ch in '0'..'9') ||
               ch in "!#$%&'*+-.^_`|~"
    }

    /**
     * Validates and normalizes all response headers per RFC 9110 & RFC 9112:
     * - Validates syntax of each header line.
     * - Validates and deduplicates Content-Length (rejects conflicting or invalid values).
     * - Validates Transfer-Encoding chains (rejects non-final chunked or invalid codings).
     * - Strips Content-Length when final Transfer-Encoding is chunked and forces upstream close.
     * - Applies no-body framing rules for HEAD, 204, 205, 304, 1xx.
     */
    fun validateResponse(
        statusLine: ParsedStatusLine,
        rawHeaders: List<String>,
        isHeadRequest: Boolean
    ): ValidatedResponseHeaders {
        if (rawHeaders.size > MAX_HEADER_COUNT) {
            throw SecurityValidationException("Header count (${rawHeaders.size}) exceeds maximum limit of $MAX_HEADER_COUNT")
        }

        for (h in rawHeaders) {
            validateHeaderLine(h)
        }

        val statusCode = statusLine.statusCode
        val isHttp10 = statusLine.httpVersion.equals("HTTP/1.0", ignoreCase = true)
        val isInformational = statusCode in 100..199
        val isNoBody = isHeadRequest || statusCode == 204 || statusCode == 205 || statusCode == 304 || (statusCode in 100..199)

        // 1. Content-Length validation and duplicate consolidation
        val clHeaders = rawHeaders.filter { it.startsWith("Content-Length:", ignoreCase = true) }
        val parsedClValues = mutableListOf<Long>()
        for (h in clHeaders) {
            val valStr = h.substringAfter(':')
            val tokens = valStr.split(',')
            for (token in tokens) {
                val trimmed = token.trim { it == ' ' || it == '\t' }
                if (trimmed.isEmpty()) {
                    throw SecurityValidationException("Empty token in Content-Length: '$valStr'")
                }
                if (!trimmed.all { it in '0'..'9' }) {
                    throw SecurityValidationException("Invalid non-digit character in Content-Length: '$trimmed'")
                }
                val parsed = trimmed.toLongOrNull()
                    ?: throw SecurityValidationException("Content-Length value exceeds Long.MAX_VALUE: '$trimmed'")
                parsedClValues.add(parsed)
            }
        }

        if (parsedClValues.distinct().size > 1) {
            throw SecurityValidationException("Conflicting Content-Length values detected: $parsedClValues")
        }

        val resolvedContentLength: Long? = parsedClValues.firstOrNull()

        // 2. Transfer-Encoding validation
        val teHeaders = rawHeaders.filter { it.startsWith("Transfer-Encoding:", ignoreCase = true) }
        val transferCodings = mutableListOf<String>()
        for (h in teHeaders) {
            val valStr = h.substringAfter(':')
            val tokens = valStr.split(',')
            for (token in tokens) {
                val trimmed = token.trim { it == ' ' || it == '\t' }
                if (trimmed.isEmpty()) {
                    throw SecurityValidationException("Empty transfer-coding token in Transfer-Encoding: '$h'")
                }
                val lower = trimmed.lowercase()
                if (lower !in VALID_TRANSFER_CODINGS) {
                    throw SecurityValidationException("Unsupported or invalid transfer-coding: '$trimmed'")
                }
                transferCodings.add(lower)
            }
        }

        var isChunked = false
        if (transferCodings.isNotEmpty()) {
            if (!isNoBody && transferCodings.last() != "chunked") {
                throw SecurityValidationException("Transfer-Encoding must have 'chunked' as final coding, got: $transferCodings")
            }
            if (!isNoBody && transferCodings.last() == "chunked") {
                isChunked = true
            }
        }

        var forceCloseUpstream = false
        var workingHeaders = rawHeaders.toMutableList()

        // Handle duplicate Content-Length headers (collapse into single header)
        if (clHeaders.isNotEmpty() && resolvedContentLength != null) {
            var firstClIndex = -1
            val nonCl = mutableListOf<String>()
            for (i in workingHeaders.indices) {
                val h = workingHeaders[i]
                if (h.startsWith("Content-Length:", ignoreCase = true)) {
                    if (firstClIndex == -1) {
                        firstClIndex = nonCl.size
                    }
                } else {
                    nonCl.add(h)
                }
            }
            if (firstClIndex != -1) {
                nonCl.add(firstClIndex, "Content-Length: $resolvedContentLength")
            }
            workingHeaders = nonCl
        }

        // Handle conflicting Transfer-Encoding: chunked + Content-Length per RFC 9112 §6.3
        if (!isNoBody && isChunked && clHeaders.isNotEmpty()) {
            // Strip all Content-Length headers so downstream frames strictly by chunked
            workingHeaders.removeAll { it.startsWith("Content-Length:", ignoreCase = true) }
            // Force upstream connection close so ambiguous state cannot poison persistent connection
            forceCloseUpstream = true
        }

        // 3. No-body status code framing adjustments
        val normalizedHeaders = when {
            statusCode == 204 || isInformational -> {
                workingHeaders.filterNot {
                    it.startsWith("Content-Length:", ignoreCase = true) ||
                    it.startsWith("Transfer-Encoding:", ignoreCase = true)
                }
            }
            statusCode == 205 -> {
                workingHeaders.filterNot {
                    it.startsWith("Content-Length:", ignoreCase = true) ||
                    it.startsWith("Transfer-Encoding:", ignoreCase = true)
                }.toMutableList().apply {
                    add("Content-Length: 0")
                }
            }
            isNoBody -> {
                val hasCl = workingHeaders.any { it.startsWith("Content-Length:", ignoreCase = true) }
                val hasTe = workingHeaders.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) }
                if (hasCl && hasTe) {
                    workingHeaders.filterNot { it.startsWith("Transfer-Encoding:", ignoreCase = true) }
                } else {
                    workingHeaders
                }
            }
            isChunked -> {
                workingHeaders.filterNot { it.startsWith("Content-Length:", ignoreCase = true) }
            }
            else -> workingHeaders
        }

        val effectiveCl = if (isChunked) {
            -1L
        } else if (statusCode == 205) {
            0L
        } else {
            resolvedContentLength ?: -1L
        }

        val clientConnectionClose = isHttp10 || normalizedHeaders.any {
            it.startsWith("Connection:", ignoreCase = true) && it.contains("close", ignoreCase = true)
        }
        val eofFramed = !isNoBody && !isChunked && resolvedContentLength == null
        val upstreamConnectionClose = isHttp10 || forceCloseUpstream || clientConnectionClose || eofFramed

        return ValidatedResponseHeaders(
            statusLine = statusLine,
            headers = normalizedHeaders,
            contentLength = effectiveCl,
            isChunked = isChunked && !isNoBody,
            isNoBody = isNoBody,
            forceCloseUpstream = forceCloseUpstream,
            upstreamConnectionClose = upstreamConnectionClose,
            transferCodings = transferCodings
        )
    }
}
