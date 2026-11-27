package com.example.basicbrowser.proxy.chunked

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Random

class ChunkedTransferCodecTest {

    // -------------------------------------------------------------------------
    // 1. readStrictLine tests
    // -------------------------------------------------------------------------

    @Test
    fun readStrictLine_cleanEof_returnsNull() {
        val input = ByteArrayInputStream(ByteArray(0))
        assertNull(ChunkedTransferCodec.readStrictLine(input))
    }

    @Test
    fun readStrictLine_validCrlf_returnsLineWithoutCrlf() {
        val input = ByteArrayInputStream("Hello World\r\nNext\r\n".toByteArray(StandardCharsets.US_ASCII))
        assertEquals("Hello World", ChunkedTransferCodec.readStrictLine(input))
        assertEquals("Next", ChunkedTransferCodec.readStrictLine(input))
        assertNull(ChunkedTransferCodec.readStrictLine(input))
    }

    @Test
    fun readStrictLine_validLfOnly_returnsLine() {
        val input = ByteArrayInputStream("Line 1\nLine 2\n".toByteArray(StandardCharsets.US_ASCII))
        assertEquals("Line 1", ChunkedTransferCodec.readStrictLine(input))
        assertEquals("Line 2", ChunkedTransferCodec.readStrictLine(input))
        assertNull(ChunkedTransferCodec.readStrictLine(input))
    }

    @Test
    fun readStrictLine_partialLineEof_throwsEOFException() {
        val input = ByteArrayInputStream("Incomplete line without newline".toByteArray(StandardCharsets.US_ASCII))
        try {
            ChunkedTransferCodec.readStrictLine(input)
            fail("Expected EOFException for line without terminal newline")
        } catch (e: EOFException) {
            assertTrue(e.message!!.contains("Premature EOF"))
        }
    }

    @Test
    fun readStrictLine_exceedsMaxLen_throwsIOException() {
        val longString = "A".repeat(100) + "\r\n"
        val input = ByteArrayInputStream(longString.toByteArray(StandardCharsets.US_ASCII))
        try {
            ChunkedTransferCodec.readStrictLine(input, maxLen = 50)
            fail("Expected IOException for line exceeding max length")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("exceeds maximum limit"))
        }
    }

    // -------------------------------------------------------------------------
    // 2. readAndVerifyChunkTerminatingCrlf tests
    // -------------------------------------------------------------------------

    @Test
    fun readAndVerifyChunkTerminatingCrlf_validCrlf_succeeds() {
        val input = ByteArrayInputStream("\r\n".toByteArray(StandardCharsets.US_ASCII))
        ChunkedTransferCodec.readAndVerifyChunkTerminatingCrlf(input)
    }

    @Test
    fun readAndVerifyChunkTerminatingCrlf_nonEmptyLine_throwsIOException() {
        val input = ByteArrayInputStream("EXTRA_DATA\r\n".toByteArray(StandardCharsets.US_ASCII))
        try {
            ChunkedTransferCodec.readAndVerifyChunkTerminatingCrlf(input)
            fail("Expected IOException for non-empty CRLF line")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Expected empty CRLF"))
        }
    }

    @Test
    fun readAndVerifyChunkTerminatingCrlf_eof_throwsEOFException() {
        val input = ByteArrayInputStream(ByteArray(0))
        try {
            ChunkedTransferCodec.readAndVerifyChunkTerminatingCrlf(input)
            fail("Expected EOFException on empty stream")
        } catch (e: EOFException) {
            assertTrue(e.message!!.contains("Premature EOF"))
        }
    }

    @Test
    fun readAndVerifyChunkTerminatingCrlf_bareLf_throwsIOException() {
        val input = ByteArrayInputStream("\n0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        try {
            ChunkedTransferCodec.readAndVerifyChunkTerminatingCrlf(input)
            fail("Expected IOException for bare LF after chunk data")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Expected empty CRLF"))
        }
    }

    // -------------------------------------------------------------------------
    // 3. parseChunkSize tests (RFC 9112 §7.1.1)
    // -------------------------------------------------------------------------

    @Test
    fun parseChunkSize_validHex() {
        assertEquals(0L, ChunkedTransferCodec.parseChunkSize("0"))
        assertEquals(5L, ChunkedTransferCodec.parseChunkSize("5"))
        assertEquals(10L, ChunkedTransferCodec.parseChunkSize("a"))
        assertEquals(10L, ChunkedTransferCodec.parseChunkSize("A"))
        assertEquals(15L, ChunkedTransferCodec.parseChunkSize("f"))
        assertEquals(16L, ChunkedTransferCodec.parseChunkSize("10"))
        assertEquals(255L, ChunkedTransferCodec.parseChunkSize("ff"))
        assertEquals(255L, ChunkedTransferCodec.parseChunkSize("FF"))
        assertEquals(1048576L, ChunkedTransferCodec.parseChunkSize("100000"))
    }

    @Test
    fun parseChunkSize_withExtensionsAndBws() {
        assertEquals(5L, ChunkedTransferCodec.parseChunkSize("5;ext=1"))
        assertEquals(5L, ChunkedTransferCodec.parseChunkSize("5 ;ext=1"))
        assertEquals(5L, ChunkedTransferCodec.parseChunkSize("5  \t  ;  ext=foo  ;  bar=baz"))
        assertEquals(10L, ChunkedTransferCodec.parseChunkSize("a;quoted=\"semicolon;in;quotes\""))
    }

    @Test
    fun parseChunkSize_invalidInputs_rejected() {
        val invalidSizes = listOf(
            "",
            "   ",
            ";ext=1",
            " -5",
            "+5",
            "0x10",
            "0x5",
            "G5",
            "123g",
            "FFFFFFFFFFFFFFFFF", // > 16 hex chars
            "80000000" // 2 GB, exceeds MAX_CHUNK_SIZE (2 GB - 1)
        )
        for (invalid in invalidSizes) {
            try {
                ChunkedTransferCodec.parseChunkSize(invalid)
                fail("Expected IOException for invalid chunk size: '$invalid'")
            } catch (e: IOException) {
                // Expected
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. validateChunkTrailer tests (RFC 9112 §7.1.2)
    // -------------------------------------------------------------------------

    @Test
    fun validateChunkTrailer_validTrailers() {
        ChunkedTransferCodec.validateChunkTrailer("X-Checksum: abc123def")
        ChunkedTransferCodec.validateChunkTrailer("ETag: \"33a64df551425fcc55e4d42a148795d9f25f89d4\"")
        ChunkedTransferCodec.validateChunkTrailer("Expires: Wed, 21 Oct 2026 07:28:00 GMT")
        ChunkedTransferCodec.validateChunkTrailer("Server-Timing: db;dur=53, app;dur=47.2")
    }

    @Test
    fun validateChunkTrailer_prohibitedTrailers_rejected() {
        val prohibited = listOf(
            "Transfer-Encoding: chunked",
            "Content-Length: 100",
            "Host: example.com"
        )
        for (trailer in prohibited) {
            try {
                ChunkedTransferCodec.validateChunkTrailer(trailer)
                fail("Expected IOException for prohibited trailer: '$trailer'")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("Prohibited field"))
            }
        }
    }

    @Test
    fun validateChunkTrailer_malformedTrailers_rejected() {
        val malformed = listOf(
            "NoColonInTrailer",
            ": emptyFieldName",
            "Invalid (Char): value",
            "Invalid/Token: value"
        )
        for (bad in malformed) {
            try {
                ChunkedTransferCodec.validateChunkTrailer(bad)
                fail("Expected IOException for malformed trailer: '$bad'")
            } catch (e: IOException) {
                // Expected
            }
        }
    }

    // -------------------------------------------------------------------------
    // 5. Transfer-Encoding token parsing & validation (RFC 9112 §6.3)
    // -------------------------------------------------------------------------

    @Test
    fun getTransferEncodings_parsesCorrectly() {
        assertEquals(listOf("chunked"), ChunkedTransferCodec.getTransferEncodings(listOf("Transfer-Encoding: chunked")))
        assertEquals(listOf("gzip", "chunked"), ChunkedTransferCodec.getTransferEncodings(listOf("Transfer-Encoding: gzip, chunked")))
        assertEquals(
            listOf("gzip", "chunked"),
            ChunkedTransferCodec.getTransferEncodings(listOf("Transfer-Encoding: gzip", "Transfer-Encoding: chunked"))
        )
    }

    @Test
    fun isChunked_strictlyChecksFinalCoding() {
        assertTrue(ChunkedTransferCodec.isChunked(listOf("Transfer-Encoding: chunked")))
        assertTrue(ChunkedTransferCodec.isChunked(listOf("Transfer-Encoding: gzip, chunked")))
        assertTrue(ChunkedTransferCodec.isChunked(listOf("Transfer-Encoding: gzip", "Transfer-Encoding: chunked")))
        assertFalse(ChunkedTransferCodec.isChunked(listOf("Transfer-Encoding: chunked, gzip")))
        assertFalse(ChunkedTransferCodec.isChunked(listOf("Transfer-Encoding: identity")))
        assertFalse(ChunkedTransferCodec.isChunked(listOf("Content-Type: text/plain")))
    }

    @Test
    fun validateRequestTransferEncoding_validChunked_succeeds() {
        ChunkedTransferCodec.validateRequestTransferEncoding(listOf("Host: example.com", "Transfer-Encoding: chunked"))
        ChunkedTransferCodec.validateRequestTransferEncoding(listOf("Host: example.com", "Transfer-Encoding: gzip, chunked"))
    }

    @Test
    fun validateRequestTransferEncoding_conflictingContentLength_rejected() {
        try {
            ChunkedTransferCodec.validateRequestTransferEncoding(
                listOf("Host: example.com", "Content-Length: 42", "Transfer-Encoding: chunked")
            )
            fail("Expected IOException for conflicting Content-Length and Transfer-Encoding")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Conflicting Content-Length and Transfer-Encoding"))
        }
    }

    @Test
    fun validateRequestTransferEncoding_nonFinalChunked_rejected() {
        try {
            ChunkedTransferCodec.validateRequestTransferEncoding(
                listOf("Host: example.com", "Transfer-Encoding: chunked, gzip")
            )
            fail("Expected IOException for non-final chunked encoding")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("chunked must be the final coding"))
        }
    }

    // -------------------------------------------------------------------------
    // 6. streamChunkedBody tests
    // -------------------------------------------------------------------------

    @Test
    fun streamChunkedBody_validChunksWithExtensionsAndTrailers_relayedExactly() {
        val rawWire = "5;ext=foo\r\nHello\r\n1;bar=baz\r\n \r\n6 ;bws=1\r\nWorld!\r\n0\r\nETag: \"test\"\r\n\r\n"
        val input = ByteArrayInputStream(rawWire.toByteArray(StandardCharsets.US_ASCII))
        val output = ByteArrayOutputStream()
        val capture = ByteArrayOutputStream()

        val truncated = ChunkedTransferCodec.streamChunkedBody(input, output, capture, maxCaptureSize = 1024)

        assertFalse(truncated)
        assertEquals(rawWire, output.toString(StandardCharsets.US_ASCII.name()))
        assertEquals("Hello World!", capture.toString(StandardCharsets.US_ASCII.name()))
    }

    @Test
    fun streamChunkedBody_rejectsPrematureEofInChunkData() {
        val rawWire = "10\r\nShort" // Expected 16 bytes, only got 5 before EOF
        val input = ByteArrayInputStream(rawWire.toByteArray(StandardCharsets.US_ASCII))
        val output = ByteArrayOutputStream()

        try {
            ChunkedTransferCodec.streamChunkedBody(input, output)
            fail("Expected EOFException on premature stream EOF")
        } catch (e: EOFException) {
            assertTrue(e.message!!.contains("Premature EOF"))
        }
    }

    @Test
    fun streamChunkedBody_rejectsMissingTrailingCrlf() {
        val rawWire = "5\r\nHelloEXTRA\r\n0\r\n\r\n"
        val input = ByteArrayInputStream(rawWire.toByteArray(StandardCharsets.US_ASCII))
        val output = ByteArrayOutputStream()

        try {
            ChunkedTransferCodec.streamChunkedBody(input, output)
            fail("Expected IOException for non-empty CRLF after chunk data")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Expected empty CRLF"))
        }
    }

    @Test
    fun streamChunkedBody_invalidChunkSize_nothingWrittenToOutput() {
        val rawWire = "NOT_HEX\r\n"
        val input = ByteArrayInputStream(rawWire.toByteArray(StandardCharsets.US_ASCII))
        val output = ByteArrayOutputStream()

        try {
            ChunkedTransferCodec.streamChunkedBody(input, output)
            fail("Expected IOException for malformed chunk size")
        } catch (e: IOException) {
            assertEquals("Malformed chunk size must not be written to output before validation", 0, output.size())
        }
    }

    @Test
    fun streamChunkedBody_prohibitedTrailer_notWrittenToOutput() {
        val rawWire = "5\r\nHello\r\n0\r\nContent-Length: 999\r\n\r\n"
        val input = ByteArrayInputStream(rawWire.toByteArray(StandardCharsets.US_ASCII))
        val output = ByteArrayOutputStream()

        try {
            ChunkedTransferCodec.streamChunkedBody(input, output)
            fail("Expected IOException for prohibited trailer")
        } catch (e: IOException) {
            val written = output.toString(StandardCharsets.US_ASCII.name())
            assertFalse("Prohibited trailer must not be relayed to output", written.contains("Content-Length"))
        }
    }

    // -------------------------------------------------------------------------
    // 7. captureChunkedBody tests (Memory vs Spooling & Cleanup)
    // -------------------------------------------------------------------------

    @Test
    fun captureChunkedBody_under1Mb_heldInMemory() {
        val rawWire = "5\r\nHello\r\n6\r\nWorld!\r\n0\r\nX-Checksum: 12345\r\n\r\n"
        val input = ByteArrayInputStream(rawWire.toByteArray(StandardCharsets.US_ASCII))

        val result = ChunkedTransferCodec.captureChunkedBody(input, maxCaptureSize = 1024 * 1024)
        try {
            assertFalse(result.isTruncated)
            assertNull(result.tempFile)
            assertNotNull(result.fullBodyBytes)
            assertEquals("HelloWorld!", String(result.displayBody, StandardCharsets.US_ASCII))
            assertEquals(rawWire, String(result.fullBodyBytes!!, StandardCharsets.US_ASCII))
            assertEquals(1, result.trailers.size)
            assertEquals("X-Checksum: 12345", result.trailers[0])
            assertEquals(rawWire.length.toLong(), result.totalRawBytes)
            assertEquals(11L, result.totalDecodedBytes)
        } finally {
            result.close()
        }
    }

    @Test
    fun captureChunkedBody_largeBodyExceeding1Mb_spoolsToTempFileAndCleansUp() {
        // Create 1.5 MB body split into 64 KB chunks
        val chunkSize = 65536
        val numChunks = 25
        val totalDecoded = (chunkSize * numChunks).toLong()

        val rnd = Random(42)
        val chunkData = ByteArray(chunkSize)
        rnd.nextBytes(chunkData)

        val wireStream = ByteArrayOutputStream()
        val hexSize = Integer.toHexString(chunkSize)
        for (i in 0 until numChunks) {
            wireStream.write("$hexSize\r\n".toByteArray(StandardCharsets.US_ASCII))
            wireStream.write(chunkData)
            wireStream.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
        wireStream.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        val allWireBytes = wireStream.toByteArray()

        val input = ByteArrayInputStream(allWireBytes)
        val result = ChunkedTransferCodec.captureChunkedBody(
            input = input,
            maxCaptureSize = 1024 * 1024,
            tempFilePrefix = "test_chunked_spool_"
        )

        var tempFileRef: java.io.File? = null
        try {
            assertTrue("Should be marked truncated for display", result.isTruncated)
            assertEquals("Display body should be capped at 1 MB", 1024 * 1024, result.displayBody.size)
            assertNull("fullBodyBytes must be null when spooled to temp file", result.fullBodyBytes)
            assertNotNull("Temp file must be created for body > 1 MB", result.tempFile)
            tempFileRef = result.tempFile
            assertTrue(tempFileRef!!.exists())
            assertEquals(allWireBytes.size.toLong(), tempFileRef.length())
            assertEquals(allWireBytes.size.toLong(), result.totalRawBytes)
            assertEquals(totalDecoded, result.totalDecodedBytes)

            // Verify file content matches raw wire bytes
            val fileBytes = tempFileRef.readBytes()
            assertArrayEquals(allWireBytes, fileBytes)
        } finally {
            result.close()
            assertFalse("Temp file must be deleted on close()", tempFileRef!!.exists())
        }
    }

    @Test
    fun captureChunkedBody_failureMidStream_deletesTempFile() {
        // Create a stream that fails after writing > 1 MB
        val chunkSize = 65536
        val hexSize = Integer.toHexString(chunkSize)
        val chunkData = ByteArray(chunkSize)

        val wireStream = ByteArrayOutputStream()
        // Write 20 chunks (1.3 MB)
        for (i in 0 until 20) {
            wireStream.write("$hexSize\r\n".toByteArray(StandardCharsets.US_ASCII))
            wireStream.write(chunkData)
            wireStream.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
        }
        // Then corrupt the stream with a malformed chunk size
        wireStream.write("NOT_HEX\r\n".toByteArray(StandardCharsets.US_ASCII))

        val input = ByteArrayInputStream(wireStream.toByteArray())
        try {
            ChunkedTransferCodec.captureChunkedBody(
                input = input,
                maxCaptureSize = 1024 * 1024,
                tempFilePrefix = "test_chunked_fail_"
            )
            fail("Expected IOException on malformed chunk size")
        } catch (e: IOException) {
            // Verify that no orphaned temp files starting with "test_chunked_fail_" exist
            val tempDir = java.io.File(System.getProperty("java.io.tmpdir"))
            val leaked = tempDir.listFiles { _, name -> name?.startsWith("test_chunked_fail_") == true }
            assertTrue("Temporary files must be deleted on exception", leaked == null || leaked.isEmpty())
        }
    }
}
