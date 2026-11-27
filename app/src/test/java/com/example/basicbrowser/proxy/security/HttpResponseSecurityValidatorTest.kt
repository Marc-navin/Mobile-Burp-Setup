package com.example.basicbrowser.proxy.security

import com.example.basicbrowser.proxy.chunked.ChunkedTransferCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets

class HttpResponseSecurityValidatorTest {

    // =========================================================================
    // 1. readLineStrict Tests
    // =========================================================================

    @Test
    fun readLineStrict_validCrlf_returnsLine() {
        val input = ByteArrayInputStream("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        assertEquals("HTTP/1.1 200 OK", HttpResponseSecurityValidator.readLineStrict(input))
        assertEquals("Content-Type: text/plain", HttpResponseSecurityValidator.readLineStrict(input))
        assertEquals("", HttpResponseSecurityValidator.readLineStrict(input))
    }

    @Test
    fun readLineStrict_bareLf_returnsLine() {
        val input = ByteArrayInputStream("HTTP/1.1 200 OK\nContent-Length: 0\n\n".toByteArray(StandardCharsets.US_ASCII))
        assertEquals("HTTP/1.1 200 OK", HttpResponseSecurityValidator.readLineStrict(input))
        assertEquals("Content-Length: 0", HttpResponseSecurityValidator.readLineStrict(input))
        assertEquals("", HttpResponseSecurityValidator.readLineStrict(input))
    }

    @Test
    fun readLineStrict_bareCrWithoutLf_throwsSecurityException() {
        val input = ByteArrayInputStream("HTTP/1.1 200 OK\rInjected-Header: evil\r\n".toByteArray(StandardCharsets.US_ASCII))
        try {
            HttpResponseSecurityValidator.readLineStrict(input)
            fail("Expected SecurityValidationException on bare CR")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Bare CR detected"))
        }
    }

    @Test
    fun readLineStrict_nulByte_throwsSecurityException() {
        val raw = byteArrayOf('H'.code.toByte(), 'T'.code.toByte(), 0x00, '\r'.code.toByte(), '\n'.code.toByte())
        val input = ByteArrayInputStream(raw)
        try {
            HttpResponseSecurityValidator.readLineStrict(input)
            fail("Expected SecurityValidationException on NUL byte")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("NUL"))
        }
    }

    @Test
    fun readLineStrict_lineExceedsMaxLimit_throwsSecurityException() {
        val longLine = "A".repeat(8193) + "\r\n"
        val input = ByteArrayInputStream(longLine.toByteArray(StandardCharsets.US_ASCII))
        try {
            HttpResponseSecurityValidator.readLineStrict(input)
            fail("Expected SecurityValidationException on oversized line")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("exceeded maximum length"))
        }
    }

    @Test
    fun readLineStrict_prematureEofMidLine_throwsSecurityException() {
        val input = ByteArrayInputStream("Incomplete Line Without Delimiter".toByteArray(StandardCharsets.US_ASCII))
        try {
            HttpResponseSecurityValidator.readLineStrict(input)
            fail("Expected SecurityValidationException on premature EOF")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Premature EOF"))
        }
    }

    @Test
    fun readLineStrict_emptyStream_returnsNull() {
        val input = ByteArrayInputStream(ByteArray(0))
        assertNull(HttpResponseSecurityValidator.readLineStrict(input))
    }

    // =========================================================================
    // 2. validateStatusLine Tests
    // =========================================================================

    @Test
    fun validateStatusLine_validHttp11AndHttp10() {
        val s1 = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")
        assertEquals("HTTP/1.1", s1.httpVersion)
        assertEquals(200, s1.statusCode)
        assertEquals("OK", s1.reasonPhrase)

        val s2 = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.0 404 Not Found")
        assertEquals("HTTP/1.0", s2.httpVersion)
        assertEquals(404, s2.statusCode)
        assertEquals("Not Found", s2.reasonPhrase)

        val s3 = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 204 ")
        assertEquals(204, s3.statusCode)
        assertEquals("", s3.reasonPhrase)

        val s4 = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 204")
        assertEquals(204, s4.statusCode)
        assertEquals("", s4.reasonPhrase)
    }

    @Test
    fun validateStatusLine_invalidHttpVersion_throwsSecurityException() {
        val invalidVersions = listOf("HTTP/2.0 200 OK", "HTTP/0.9 200 OK", "http/1.1 200 OK", "CUSTOM/1.1 200 OK")
        for (v in invalidVersions) {
            try {
                HttpResponseSecurityValidator.validateStatusLine(v)
                fail("Expected SecurityValidationException for version: $v")
            } catch (e: SecurityValidationException) {
                assertTrue(e.message!!.contains("Invalid HTTP version"))
            }
        }
    }

    @Test
    fun validateStatusLine_invalidStatusCode_throwsSecurityException() {
        val invalidCodes = listOf(
            "HTTP/1.1 20 OK",
            "HTTP/1.1 2000 OK",
            "HTTP/1.1 20a OK",
            "HTTP/1.1 -20 OK",
            "HTTP/1.1 +200 OK",
            "HTTP/1.1 0x10 OK",
            "HTTP/1.1 099 OutOfRange",
            "HTTP/1.1 600 OutOfRange"
        )
        for (line in invalidCodes) {
            try {
                HttpResponseSecurityValidator.validateStatusLine(line)
                fail("Expected SecurityValidationException for status code in: $line")
            } catch (e: SecurityValidationException) {
                // pass
            }
        }
    }

    @Test
    fun validateStatusLine_disallowedControlCharactersInReasonPhrase() {
        val badLine = "HTTP/1.1 200 OK\u0001Bad"
        try {
            HttpResponseSecurityValidator.validateStatusLine(badLine)
            fail("Expected SecurityValidationException on control character in reason phrase")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("control character"))
        }
    }

    // =========================================================================
    // 3. validateHeaderLine Tests
    // =========================================================================

    @Test
    fun validateHeaderLine_validHeaders() {
        HttpResponseSecurityValidator.validateHeaderLine("Content-Type: text/html; charset=utf-8")
        HttpResponseSecurityValidator.validateHeaderLine("X-Custom_Token!#$%&'*+-.^_`|~: ValidValue123")
        HttpResponseSecurityValidator.validateHeaderLine("Server: Apache/2.4.41 (Ubuntu)")
    }

    @Test
    fun validateHeaderLine_obsFold_rejected() {
        try {
            HttpResponseSecurityValidator.validateHeaderLine(" Continuation line with leading SP")
            fail("Expected obs-fold rejection")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Obs-fold"))
        }

        try {
            HttpResponseSecurityValidator.validateHeaderLine("\tContinuation line with leading HTAB")
            fail("Expected obs-fold rejection")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Obs-fold"))
        }
    }

    @Test
    fun validateHeaderLine_whitespaceBeforeColon_rejected() {
        try {
            HttpResponseSecurityValidator.validateHeaderLine("Content-Length : 10")
            fail("Expected whitespace-before-colon rejection")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Whitespace precedes colon"))
        }

        try {
            HttpResponseSecurityValidator.validateHeaderLine("Transfer-Encoding\t: chunked")
            fail("Expected whitespace-before-colon rejection")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Whitespace precedes colon"))
        }
    }

    @Test
    fun validateHeaderLine_missingColonOrEmptyFieldName_rejected() {
        try {
            HttpResponseSecurityValidator.validateHeaderLine("NoColonInThisLine")
            fail("Expected missing colon rejection")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("missing colon"))
        }

        try {
            HttpResponseSecurityValidator.validateHeaderLine(": EmptyFieldName")
            fail("Expected empty field name rejection")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Empty header field name"))
        }
    }

    @Test
    fun validateHeaderLine_invalidFieldNameCharacters_rejected() {
        val badNames = listOf("Header@Name: val", "Header[1]: val", "Header/Name: val", "Header=Name: val")
        for (line in badNames) {
            try {
                HttpResponseSecurityValidator.validateHeaderLine(line)
                fail("Expected rejection for: $line")
            } catch (e: SecurityValidationException) {
                assertTrue(e.message!!.contains("Invalid character"))
            }
        }
    }

    @Test
    fun validateHeaderLine_controlCharsInFieldValue_rejected() {
        try {
            HttpResponseSecurityValidator.validateHeaderLine("X-Test: Value\u0000Null")
            fail("Expected NUL byte rejection")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("NUL byte"))
        }

        try {
            HttpResponseSecurityValidator.validateHeaderLine("X-Test: Value\u0007Bell")
            fail("Expected control char rejection")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("control character"))
        }
    }

    // =========================================================================
    // 4. validateResponse: Content-Length & Transfer-Encoding Tests
    // =========================================================================

    @Test
    fun validateResponse_maxHeaderCount_enforced() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")
        val headers = (1..101).map { "X-Header-$it: value" }
        try {
            HttpResponseSecurityValidator.validateResponse(statusLine, headers, isHeadRequest = false)
            fail("Expected max header count exceeded exception")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("exceeds maximum limit"))
        }
    }

    @Test
    fun validateResponse_duplicateIdenticalContentLength_deduplicatedCleanly() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")
        val headers = listOf(
            "Server: Test",
            "Content-Length: 42",
            "Content-Type: text/plain",
            "Content-Length: 42"
        )
        val validated = HttpResponseSecurityValidator.validateResponse(statusLine, headers, isHeadRequest = false)
        assertEquals(42L, validated.contentLength)
        val clCount = validated.headers.count { it.startsWith("Content-Length:", ignoreCase = true) }
        assertEquals("Duplicate Content-Length headers must be collapsed to exactly 1", 1, clCount)
        assertTrue(validated.headers.contains("Content-Length: 42"))
    }

    @Test
    fun validateResponse_commaSeparatedIdenticalContentLength_deduplicatedCleanly() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")
        val headers = listOf(
            "Content-Length: 100, 100",
            "Content-Type: text/plain"
        )
        val validated = HttpResponseSecurityValidator.validateResponse(statusLine, headers, isHeadRequest = false)
        assertEquals(100L, validated.contentLength)
        val clCount = validated.headers.count { it.startsWith("Content-Length:", ignoreCase = true) }
        assertEquals(1, clCount)
        assertTrue(validated.headers.contains("Content-Length: 100"))
    }

    @Test
    fun validateResponse_conflictingContentLength_rejectedWith502() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")
        val headers = listOf(
            "Content-Length: 10",
            "Content-Length: 20"
        )
        try {
            HttpResponseSecurityValidator.validateResponse(statusLine, headers, isHeadRequest = false)
            fail("Expected rejection on conflicting Content-Length")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Conflicting Content-Length"))
        }

        val commaConflicting = listOf("Content-Length: 10, 20")
        try {
            HttpResponseSecurityValidator.validateResponse(statusLine, commaConflicting, isHeadRequest = false)
            fail("Expected rejection on comma-separated conflicting Content-Length")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Conflicting Content-Length"))
        }
    }

    @Test
    fun validateResponse_invalidContentLengthValues_rejected() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")
        val invalidValues = listOf(
            "Content-Length: -5",
            "Content-Length: +5",
            "Content-Length: 0x10",
            "Content-Length: ten",
            "Content-Length: 1 0",
            "Content-Length: 99999999999999999999999999999",
            "Content-Length: ,"
        )
        for (h in invalidValues) {
            try {
                HttpResponseSecurityValidator.validateResponse(statusLine, listOf(h), isHeadRequest = false)
                fail("Expected rejection for invalid Content-Length: $h")
            } catch (e: SecurityValidationException) {
                // pass
            }
        }
    }

    @Test
    fun validateResponse_transferEncodingValidation_validAndInvalidCodings() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")

        // Valid single chunked
        val valid1 = HttpResponseSecurityValidator.validateResponse(
            statusLine, listOf("Transfer-Encoding: chunked"), isHeadRequest = false
        )
        assertTrue(valid1.isChunked)

        // Valid chain ending with chunked
        val valid2 = HttpResponseSecurityValidator.validateResponse(
            statusLine, listOf("Transfer-Encoding: gzip, chunked"), isHeadRequest = false
        )
        assertTrue(valid2.isChunked)

        // Invalid: non-final chunked
        try {
            HttpResponseSecurityValidator.validateResponse(
                statusLine, listOf("Transfer-Encoding: chunked, gzip"), isHeadRequest = false
            )
            fail("Expected rejection for non-final chunked")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("must have 'chunked' as final coding"))
        }

        // Invalid: unsupported coding
        try {
            HttpResponseSecurityValidator.validateResponse(
                statusLine, listOf("Transfer-Encoding: custom_coding, chunked"), isHeadRequest = false
            )
            fail("Expected rejection for unsupported coding")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Unsupported or invalid transfer-coding"))
        }

        // Invalid: empty token
        try {
            HttpResponseSecurityValidator.validateResponse(
                statusLine, listOf("Transfer-Encoding: , chunked"), isHeadRequest = false
            )
            fail("Expected rejection for empty token")
        } catch (e: SecurityValidationException) {
            assertTrue(e.message!!.contains("Empty transfer-coding token"))
        }
    }

    @Test
    fun validateResponse_conflictingChunkedAndContentLength_stripsContentLengthAndForcesClose() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")
        val headers = listOf(
            "Transfer-Encoding: chunked",
            "Content-Length: 100",
            "Content-Type: text/plain"
        )
        val validated = HttpResponseSecurityValidator.validateResponse(statusLine, headers, isHeadRequest = false)
        assertTrue(validated.isChunked)
        assertFalse("Content-Length must be stripped per RFC 9112 §6.3", validated.headers.any { it.startsWith("Content-Length:", ignoreCase = true) })
        assertTrue("forceCloseUpstream must be set to prevent persistent connection poisoning", validated.forceCloseUpstream)
        assertTrue("upstreamConnectionClose must be true", validated.upstreamConnectionClose)
    }

    // =========================================================================
    // 5. No-Body Status Code Framing Rules
    // =========================================================================

    @Test
    fun validateResponse_204NoContent_stripsContentLengthAndTransferEncoding() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 204 No Content")
        val headers = listOf(
            "Content-Length: 50",
            "Transfer-Encoding: chunked",
            "X-Server: ABS"
        )
        val validated = HttpResponseSecurityValidator.validateResponse(statusLine, headers, isHeadRequest = false)
        assertTrue(validated.isNoBody)
        assertFalse(validated.isChunked)
        assertFalse(validated.headers.any { it.startsWith("Content-Length:", ignoreCase = true) })
        assertFalse(validated.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertFalse("204 with stale headers does not force close upstream", validated.forceCloseUpstream)
    }

    @Test
    fun validateResponse_205ResetContent_normalizesToContentLength0() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 205 Reset Content")
        val headers = listOf(
            "Content-Length: 50",
            "Transfer-Encoding: chunked",
            "X-Server: ABS"
        )
        val validated = HttpResponseSecurityValidator.validateResponse(statusLine, headers, isHeadRequest = false)
        assertTrue(validated.isNoBody)
        assertEquals(0L, validated.contentLength)
        assertFalse(validated.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertTrue(validated.headers.contains("Content-Length: 0"))
        assertFalse("205 does not force close upstream", validated.forceCloseUpstream)
    }

    @Test
    fun validateResponse_headAnd304_preservesContentLengthMetadataAndStripsConflictingChunked() {
        val statusLine = HttpResponseSecurityValidator.validateStatusLine("HTTP/1.1 200 OK")
        val headHeaders = listOf(
            "Content-Length: 1024",
            "Transfer-Encoding: chunked",
            "Content-Type: text/plain"
        )
        val validated = HttpResponseSecurityValidator.validateResponse(statusLine, headHeaders, isHeadRequest = true)
        assertTrue(validated.isNoBody)
        assertFalse(validated.isChunked)
        assertEquals(1024L, validated.contentLength)
        assertTrue(validated.headers.contains("Content-Length: 1024"))
        assertFalse("Conflicting Transfer-Encoding must be stripped on HEAD", validated.headers.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertFalse("HEAD with metadata does not force close upstream", validated.forceCloseUpstream)
    }

    // =========================================================================
    // 6. Prohibited Trailer Fields Validation (RFC 9112 §7.1.2)
    // =========================================================================

    @Test
    fun validateChunkTrailer_allowedTrailersPass() {
        ChunkedTransferCodec.validateChunkTrailer("ETag: \"12345\"")
        ChunkedTransferCodec.validateChunkTrailer("Expires: Wed, 21 Oct 2026 07:28:00 GMT")
        ChunkedTransferCodec.validateChunkTrailer("Server-Timing: miss, db;dur=53")
        ChunkedTransferCodec.validateChunkTrailer("X-Checksum: a1b2c3d4")
        ChunkedTransferCodec.validateChunkTrailer("X-Trailer: Allowed")
        ChunkedTransferCodec.validateChunkTrailer("TLS-Trailer: Secure")
    }

    @Test
    fun validateChunkTrailer_prohibitedTrailersRejected() {
        val prohibited = listOf(
            "Transfer-Encoding: chunked",
            "Content-Length: 10",
            "Host: example.com",
            "Trailer: X-Checksum",
            "Cache-Control: no-cache",
            "Expect: 100-continue",
            "Max-Forwards: 10",
            "Pragma: no-cache",
            "Range: bytes=0-10",
            "TE: trailers",
            "Authorization: Bearer secret",
            "Proxy-Authenticate: Basic",
            "Proxy-Authorization: Basic",
            "WWW-Authenticate: Basic",
            "Content-Encoding: gzip",
            "Content-Type: text/plain",
            "Content-Range: bytes 0-10/20"
        )
        for (t in prohibited) {
            try {
                ChunkedTransferCodec.validateChunkTrailer(t)
                fail("Expected rejection for prohibited trailer: $t")
            } catch (e: IOException) {
                assertTrue("Must mention prohibited field: ${e.message}", e.message!!.contains("Prohibited field"))
            }
        }
    }
}
