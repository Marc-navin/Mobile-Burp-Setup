package com.example.basicbrowser.proxy.encoding

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream

class ContentEncodingCodecTest {

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun deflateZlib(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun deflateRaw(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        DeflaterOutputStream(out, deflater).use { it.write(bytes) }
        deflater.end()
        return out.toByteArray()
    }

    /**
     * Wraps [bytes] into a valid RFC 7932 Brotli uncompressed meta-block stream.
     * Supports any length up to 65,536 bytes per block.
     */
    private fun brotliUncompressed(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        if (bytes.isEmpty()) {
            // WBITS=16 (0), ISLAST=1 (1), ISLASTEMPTY=1 (1) => 0b0000_0110 = 0x06
            out.write(0x06)
            return out.toByteArray()
        }
        val mlenMinus1 = bytes.size - 1
        require(mlenMinus1 in 0..65535)
        // Bits LSB-first:
        // bit 0: 0 (WBITS=16)
        // bit 1: 0 (ISLAST=0)
        // bits 2..3: 00 (MNIBBLES=4)
        // bits 4..19: mlenMinus1 (16 bits)
        // bit 20: 1 (ISUNCOMPRESSED=1)
        // bits 21..23: 000 (padding to byte boundary)
        val b0 = (mlenMinus1 and 0x0F) shl 4
        val b1 = (mlenMinus1 ushr 4) and 0xFF
        val b2 = ((mlenMinus1 ushr 12) and 0x0F) or 0x10
        out.write(b0)
        out.write(b1)
        out.write(b2)
        out.write(bytes)
        // Final empty meta-block: ISLAST=1, ISLASTEMPTY=1 => 0x03
        out.write(0x03)
        return out.toByteArray()
    }

    // -------------------------------------------------------------------------
    // 1. Header Parsing Tests
    // -------------------------------------------------------------------------

    @Test
    fun getContentEncodings_parsesSingleStackedAndIdentity() {
        assertEquals(emptyList<String>(), ContentEncodingCodec.getContentEncodings(listOf("Content-Type: text/plain")))
        assertEquals(emptyList<String>(), ContentEncodingCodec.getContentEncodings(listOf("Content-Encoding: identity")))
        assertEquals(listOf("gzip"), ContentEncodingCodec.getContentEncodings(listOf("Content-Encoding: GZIP")))
        assertEquals(
            listOf("deflate", "gzip"),
            ContentEncodingCodec.getContentEncodings(listOf("Content-Encoding: deflate, identity, gzip"))
        )
        assertEquals(
            listOf("br", "gzip"),
            ContentEncodingCodec.getContentEncodings(listOf("Content-Encoding: br", "Content-Encoding: gzip"))
        )
    }

    // -------------------------------------------------------------------------
    // 2. Gzip, Deflate (zlib + raw), Brotli, Identity, Stacked Decoding
    // -------------------------------------------------------------------------

    @Test
    fun decodeForInspection_gzip_decodesAccurately() {
        val plain = "{\"status\":\"ok\",\"message\":\"Hello Gzip!\"}".toByteArray(StandardCharsets.UTF_8)
        val compressed = gzip(plain)
        val result = ContentEncodingCodec.decodeForInspection(
            encodedBytes = compressed,
            headers = listOf("Content-Encoding: gzip", "Content-Type: application/json")
        )

        assertTrue(result.isEncoded)
        assertTrue(result.isDecoded)
        assertFalse(result.isTruncated)
        assertFalse(result.isBombDetected)
        assertNull(result.error)
        assertEquals("gzip", result.encodingLabel)
        assertArrayEquals(plain, result.decodedBytes)
    }

    @Test
    fun decodeForInspection_deflateZlibAndRaw_decodesBothAccurately() {
        val plain = "Hello Deflate World — zlib and raw RFC 1951!".toByteArray(StandardCharsets.UTF_8)

        val zlibResult = ContentEncodingCodec.decodeForInspection(
            encodedBytes = deflateZlib(plain),
            headers = listOf("Content-Encoding: deflate")
        )
        assertTrue(zlibResult.isDecoded)
        assertNull(zlibResult.error)
        assertArrayEquals(plain, zlibResult.decodedBytes)

        val rawResult = ContentEncodingCodec.decodeForInspection(
            encodedBytes = deflateRaw(plain),
            headers = listOf("Content-Encoding: deflate")
        )
        assertTrue("Raw RFC 1951 deflate fallback must succeed", rawResult.isDecoded)
        assertNull(rawResult.error)
        assertArrayEquals(plain, rawResult.decodedBytes)
    }

    @Test
    fun decodeForInspection_brotli_decodesAccurately() {
        val plain = "Hello Brotli Compression!".toByteArray(StandardCharsets.UTF_8)
        val compressed = brotliUncompressed(plain)

        val result = ContentEncodingCodec.decodeForInspection(
            encodedBytes = compressed,
            headers = listOf("Content-Encoding: br", "Content-Type: text/plain")
        )

        assertTrue(result.isEncoded)
        assertTrue("Brotli stream must decode cleanly", result.isDecoded)
        assertNull(result.error)
        assertEquals("br", result.encodingLabel)
        assertArrayEquals(plain, result.decodedBytes)
    }

    @Test
    fun decodeForInspection_identityAndNoEncoding_passesThroughUnchanged() {
        val plain = "Plain identity payload".toByteArray(StandardCharsets.UTF_8)

        val noEnc = ContentEncodingCodec.decodeForInspection(plain, listOf("Content-Type: text/plain"))
        assertFalse(noEnc.isEncoded)
        assertFalse(noEnc.isDecoded)
        assertArrayEquals(plain, noEnc.decodedBytes)

        val identity = ContentEncodingCodec.decodeForInspection(plain, listOf("Content-Encoding: identity"))
        assertFalse(identity.isEncoded)
        assertFalse(identity.isDecoded)
        assertArrayEquals(plain, identity.decodedBytes)
    }

    @Test
    fun decodeForInspection_stackedEncodings_decodesInReverseOrder() {
        val plain = "Stacked deflate then gzip payload".toByteArray(StandardCharsets.UTF_8)
        val encoded = gzip(deflateZlib(plain)) // Content-Encoding: deflate, gzip

        val result = ContentEncodingCodec.decodeForInspection(
            encodedBytes = encoded,
            headers = listOf("Content-Encoding: deflate, gzip")
        )

        assertTrue(result.isEncoded)
        assertTrue(result.isDecoded)
        assertNull(result.error)
        assertEquals("deflate, gzip", result.encodingLabel)
        assertArrayEquals(plain, result.decodedBytes)
    }

    // -------------------------------------------------------------------------
    // 3. Corrupt, Truncated, Unsupported Streams & Decompression Bomb Guards
    // -------------------------------------------------------------------------

    @Test
    fun decodeForInspection_corruptAndTruncatedStreams_reportedSafelyWithoutCrashing() {
        val garbage = byteArrayOf(0x00, 0x01, 0x02, 0x03, 0x04, 0x05)

        val badGzip = ContentEncodingCodec.decodeForInspection(garbage, listOf("Content-Encoding: gzip"))
        assertTrue(badGzip.isEncoded)
        assertFalse(badGzip.isDecoded)
        assertNull(badGzip.decodedBytes)
        assertNotNull(badGzip.error)

        val badDeflate = ContentEncodingCodec.decodeForInspection(garbage, listOf("Content-Encoding: deflate"))
        assertFalse(badDeflate.isDecoded)
        assertNotNull(badDeflate.error)

        val badBrotli = ContentEncodingCodec.decodeForInspection(
            byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            listOf("Content-Encoding: br")
        )
        assertFalse(badBrotli.isDecoded)
        assertNotNull(badBrotli.error)

        // Truncated valid gzip
        val validGzip = gzip("This is a valid payload that will be truncated mid-stream".toByteArray())
        val truncatedGzip = validGzip.copyOf(validGzip.size / 2)
        val truncResult = ContentEncodingCodec.decodeForInspection(truncatedGzip, listOf("Content-Encoding: gzip"))
        assertFalse(truncResult.isDecoded)
        assertNotNull(truncResult.error)

        // Unsupported encoding
        val unknown = ContentEncodingCodec.decodeForInspection(garbage, listOf("Content-Encoding: zstd"))
        assertFalse(unknown.isDecoded)
        assertTrue(unknown.error!!.contains("Unsupported Content-Encoding"))
    }

    @Test
    fun decodeForInspection_decompressionBomb_detectedAndAbortedSafely() {
        // 512 KB of zeros compresses with gzip to ~550 bytes (ratio ~950x >> 50x limit)
        val bombPlain = ByteArray(512 * 1024)
        val bombCompressed = gzip(bombPlain)
        assertTrue("Compressed bomb should be tiny", bombCompressed.size < 2048)

        val result = ContentEncodingCodec.decodeForInspection(
            encodedBytes = bombCompressed,
            headers = listOf("Content-Encoding: gzip"),
            maxDecodedSize = 1024 * 1024L,
            maxExpansionRatio = 50L
        )

        assertTrue(result.isEncoded)
        assertFalse("Bomb must not be marked decoded", result.isDecoded)
        assertTrue("Bomb must be flagged", result.isBombDetected)
        assertNull("Bomb must not retain decoded bytes", result.decodedBytes)
        assertTrue(result.error!!.contains("Decompression bomb detected"))
    }

    // -------------------------------------------------------------------------
    // 4. Large Compressed Bodies (Spooled Temp File & Chunked Temp File)
    // -------------------------------------------------------------------------

    @Test
    fun decodeFromTempFileForInspection_largeCompressedChunkedBody_boundedTo1Mb() {
        // Random-ish compressible text (> 1.2 MB decoded, low ratio ~2x so not a bomb)
        val rnd = Random(12345)
        val sb = StringBuilder(1_300_000)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 \n"
        repeat(1_300_000) {
            sb.append(alphabet[rnd.nextInt(alphabet.length)])
        }
        val plainBytes = sb.toString().toByteArray(StandardCharsets.US_ASCII)
        val gzipBytes = gzip(plainBytes)

        // Wrap gzipBytes in chunked framing and spool to temp file
        val tempFile = File.createTempFile("test_stage6_chunked_gzip_", ".tmp")
        try {
            tempFile.outputStream().buffered().use { out ->
                val chunkSize = 32768
                var off = 0
                while (off < gzipBytes.size) {
                    val len = minOf(chunkSize, gzipBytes.size - off)
                    out.write("${Integer.toHexString(len)}\r\n".toByteArray(StandardCharsets.US_ASCII))
                    out.write(gzipBytes, off, len)
                    out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                    off += len
                }
                out.write("0\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            }

            val result = ContentEncodingCodec.decodeFromTempFileForInspection(
                tempFile = tempFile,
                isChunked = true,
                headers = listOf("Content-Encoding: gzip", "Transfer-Encoding: chunked"),
                maxDecodedSize = ContentEncodingCodec.MAX_DECODED_INSPECTION_SIZE
            )

            assertTrue(result.isEncoded)
            assertTrue(result.isDecoded)
            assertTrue("Decoded inspection must be marked truncated at 1 MB cap", result.isTruncated)
            assertFalse(result.isBombDetected)
            assertEquals(ContentEncodingCodec.MAX_DECODED_INSPECTION_SIZE.toInt(), result.decodedBytes!!.size)
            assertArrayEquals(
                plainBytes.copyOf(ContentEncodingCodec.MAX_DECODED_INSPECTION_SIZE.toInt()),
                result.decodedBytes
            )
        } finally {
            tempFile.delete()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Modified Body Forwarding Normalization
    // -------------------------------------------------------------------------

    @Test
    fun prepareModifiedBodyForForwarding_gzipReencodesAndPreservesMetadataHeaders() {
        val headers = listOf(
            "Content-Type: application/json; charset=utf-8",
            "Content-Encoding: gzip",
            "Vary: Accept-Encoding",
            "Transfer-Encoding: chunked",
            "Trailer: X-Sig"
        )
        val editedBody = "{\"edited\":true}".toByteArray(StandardCharsets.UTF_8)

        val prepared = ContentEncodingCodec.prepareModifiedBodyForForwarding(headers, editedBody)

        assertTrue(prepared.wasReencoded)
        assertNotNull(prepared.wireBytes)
        assertTrue(prepared.normalizedHeaders.any { it.equals("Content-Encoding: gzip", ignoreCase = true) })
        assertTrue(prepared.normalizedHeaders.any { it.equals("Content-Type: application/json; charset=utf-8", ignoreCase = true) })
        assertTrue(prepared.normalizedHeaders.any { it.equals("Vary: Accept-Encoding", ignoreCase = true) })
        assertTrue(prepared.normalizedHeaders.any { it == "Content-Length: ${prepared.wireBytes!!.size}" })
        assertFalse(prepared.normalizedHeaders.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertFalse(prepared.normalizedHeaders.any { it.startsWith("Trailer:", ignoreCase = true) })

        // Verify round-trip decode matches edited body
        val roundTrip = ContentEncodingCodec.decodeForInspection(prepared.wireBytes, prepared.normalizedHeaders)
        assertTrue(roundTrip.isDecoded)
        assertArrayEquals(editedBody, roundTrip.decodedBytes)
    }

    @Test
    fun prepareModifiedBodyForForwarding_brotliFallsBackToUncompressedAndStripsContentEncoding() {
        val headers = listOf(
            "Content-Type: text/html",
            "Content-Encoding: br",
            "Vary: Accept-Encoding",
            "Content-Length: 999"
        )
        val editedBody = "<html><body>Modified Brotli</body></html>".toByteArray(StandardCharsets.UTF_8)

        val prepared = ContentEncodingCodec.prepareModifiedBodyForForwarding(headers, editedBody)

        assertFalse("Brotli cannot be re-encoded by dec-only library", prepared.wasReencoded)
        assertArrayEquals(editedBody, prepared.wireBytes)
        assertFalse(prepared.normalizedHeaders.any { it.startsWith("Content-Encoding:", ignoreCase = true) })
        assertTrue(prepared.normalizedHeaders.any { it == "Content-Length: ${editedBody.size}" })
        assertTrue(prepared.normalizedHeaders.any { it.equals("Content-Type: text/html", ignoreCase = true) })
        assertTrue(prepared.normalizedHeaders.any { it.equals("Vary: Accept-Encoding", ignoreCase = true) })
    }
}
