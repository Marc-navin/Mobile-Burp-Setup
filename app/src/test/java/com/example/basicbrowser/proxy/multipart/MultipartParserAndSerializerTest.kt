package com.example.basicbrowser.proxy.multipart

import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.StandardCharsets

class MultipartParserAndSerializerTest {

    private val sampleBoundary = "----WebKitFormBoundaryX9y8Z7w6V5"

    @Test
    fun testSingleFileMultipartRequest() {
        val boundary = "WebKitBoundary123"
        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"doc\"; filename=\"readme.txt\"\r\n" +
            "Content-Type: text/plain\r\n" +
            "\r\n" +
            "Hello World!\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val headers = listOf(
            "POST /upload HTTP/1.1",
            "Host: example.com",
            "Content-Type: multipart/form-data; boundary=$boundary",
            "Content-Length: ${rawBody.size}"
        )

        val parsed = MultipartParser.parse(headers, rawBody)
        assertNotNull(parsed)
        assertEquals(boundary, parsed!!.boundary)
        assertEquals(1, parsed.parts.size)
        assertEquals(1, parsed.fileCount)
        assertEquals(0, parsed.fieldCount)

        val part = parsed.parts[0]
        assertEquals("doc", part.name)
        assertEquals("readme.txt", part.filename)
        assertEquals("text/plain", part.contentType)
        assertTrue(part.isFile)
        assertFalse(part.isBinary)
        assertEquals("Hello World!", part.textValue)
        assertArrayEquals("Hello World!".toByteArray(StandardCharsets.UTF_8), part.body)
    }

    @Test
    fun testMultipleFileMultipartRequest() {
        val boundary = "MultipleFilesBoundary"
        val file1Bytes = "File 1 contents".toByteArray(StandardCharsets.UTF_8)
        val file2Bytes = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D, 0x31, 0x2E, 0x35) // %PDF-1.5

        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file1\"; filename=\"file1.txt\"\r\n" +
            "Content-Type: text/plain\r\n" +
            "\r\n" +
            "File 1 contents\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file2\"; filename=\"document.pdf\"\r\n" +
            "Content-Type: application/pdf\r\n" +
            "\r\n"
        ).toByteArray(StandardCharsets.UTF_8) + file2Bytes + "\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8)

        val headers = listOf("Content-Type: multipart/form-data; boundary=$boundary")
        val parsed = MultipartParser.parse(headers, rawBody)

        assertNotNull(parsed)
        assertEquals(2, parsed!!.parts.size)
        assertEquals(2, parsed.fileCount)

        val part1 = parsed.parts[0]
        assertEquals("file1", part1.name)
        assertEquals("file1.txt", part1.filename)
        assertArrayEquals(file1Bytes, part1.body)

        val part2 = parsed.parts[1]
        assertEquals("file2", part2.name)
        assertEquals("document.pdf", part2.filename)
        assertEquals("application/pdf", part2.contentType)
        assertTrue(part2.isFile)
        assertTrue(part2.isBinary)
        assertArrayEquals(file2Bytes, part2.body)
    }

    @Test
    fun testTextFieldsMixedWithBinaryParts() {
        val boundary = sampleBoundary
        val binaryImage = byteArrayOf(
            0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(), // PNG magic
            0x00, 0x01, 0x02, 0x00, 0xFF.toByte(), 0xFE.toByte()
        )

        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"username\"\r\n" +
            "\r\n" +
            "admin\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"avatar\"; filename=\"avatar.png\"\r\n" +
            "Content-Type: image/png\r\n" +
            "\r\n"
        ).toByteArray(StandardCharsets.UTF_8) +
            binaryImage +
            (
                "\r\n--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"csrf_token\"\r\n" +
                "\r\n" +
                "secret-token-1234\r\n" +
                "--$boundary--\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val headers = listOf("Content-Type: multipart/form-data; boundary=$boundary")
        val parsed = MultipartParser.parse(headers, rawBody)

        assertNotNull(parsed)
        assertEquals(3, parsed!!.parts.size)
        assertEquals(1, parsed.fileCount)
        assertEquals(2, parsed.fieldCount)

        // Part 1: text field
        val p1 = parsed.parts[0]
        assertEquals("username", p1.name)
        assertNull(p1.filename)
        assertFalse(p1.isFile)
        assertFalse(p1.isBinary)
        assertEquals("admin", p1.textValue)

        // Part 2: binary file
        val p2 = parsed.parts[1]
        assertEquals("avatar", p2.name)
        assertEquals("avatar.png", p2.filename)
        assertEquals("image/png", p2.contentType)
        assertTrue(p2.isFile)
        assertTrue(p2.isBinary)
        assertNull(p2.textValue)
        assertArrayEquals(binaryImage, p2.body)

        // Part 3: text field
        val p3 = parsed.parts[2]
        assertEquals("csrf_token", p3.name)
        assertEquals("secret-token-1234", p3.textValue)
        assertFalse(p3.isFile)
    }

    @Test
    fun testEmptyFile() {
        val boundary = "EmptyFileTest"
        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"empty_upload\"; filename=\"empty.txt\"\r\n" +
            "Content-Type: text/plain\r\n" +
            "\r\n" +
            "\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val headers = listOf("Content-Type: multipart/form-data; boundary=$boundary")
        val parsed = MultipartParser.parse(headers, rawBody)

        assertNotNull(parsed)
        assertEquals(1, parsed!!.parts.size)
        val part = parsed.parts[0]
        assertTrue(part.isFile)
        assertEquals("empty.txt", part.filename)
        assertEquals(0, part.size)
        assertArrayEquals(ByteArray(0), part.body)
    }

    @Test
    fun testBinaryBytesWithZeroAndInvalidUtf8() {
        val boundary = "BinaryArbitraryTest"
        val arbitraryBinary = byteArrayOf(
            0x00, 0x00, 0x01, 0x02, 0xFF.toByte(), 0xFE.toByte(), 0xC0.toByte(),
            0x80.toByte(), 0x00, 0x7F, 0x1A, 0x00
        )

        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"payload\"; filename=\"data.bin\"\r\n" +
            "Content-Type: application/octet-stream\r\n" +
            "\r\n"
        ).toByteArray(StandardCharsets.UTF_8) + arbitraryBinary + "\r\n--$boundary--\r\n".toByteArray(StandardCharsets.UTF_8)

        val headers = listOf("Content-Type: multipart/form-data; boundary=\"$boundary\"")
        val parsed = MultipartParser.parse(headers, rawBody)

        assertNotNull(parsed)
        val part = parsed!!.parts[0]
        assertTrue(part.isBinary)
        assertNull(part.textValue)
        assertArrayEquals(arbitraryBinary, part.body)
    }

    @Test
    fun testBoundaryCorrectness_delimiterInsideFileContentAsOrdinaryData() {
        val boundary = "StrictBoundaryCheck123"

        // File 1 contains the boundary string directly inside text without delimiter line-breaks
        // and also contains a false boundary line with trailing junk: \r\n--StrictBoundaryCheck123NotReal\r\n
        val fileWithEmbeddedBoundary = (
            "Line 1: Here is an embedded --StrictBoundaryCheck123 in the middle of a line.\n" +
            "Line 2: Another fake boundary: \r\n--StrictBoundaryCheck123Junk\r\n" +
            "Line 3: Real content continues safely."
        ).toByteArray(StandardCharsets.UTF_8)

        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"tricky_file\"; filename=\"tricky.txt\"\r\n" +
            "Content-Type: text/plain\r\n" +
            "\r\n"
        ).toByteArray(StandardCharsets.UTF_8) +
            fileWithEmbeddedBoundary +
            (
                "\r\n--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"second_field\"\r\n" +
                "\r\n" +
                "completed\r\n" +
                "--$boundary--\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val headers = listOf("Content-Type: multipart/form-data; boundary=$boundary")
        val parsed = MultipartParser.parse(headers, rawBody)

        assertNotNull(parsed)
        assertEquals(2, parsed!!.parts.size)

        // Part 1 should contain the full fileWithEmbeddedBoundary intact without splitting!
        val part1 = parsed.parts[0]
        assertEquals("tricky_file", part1.name)
        assertArrayEquals(fileWithEmbeddedBoundary, part1.body)

        val part2 = parsed.parts[1]
        assertEquals("second_field", part2.name)
        assertEquals("completed", part2.textValue)
    }

    @Test
    fun testBoundaryCorrectness_lfFramingAndClosingWithoutCrlf() {
        val boundary = "LfBoundary"
        // Valid RFC framing using LF only (\n) and closing boundary without trailing CRLF
        val rawBody = (
            "--$boundary\n" +
            "Content-Disposition: form-data; name=\"field1\"\n\n" +
            "value1\n" +
            "--$boundary-- " // trailing whitespace and no newline
        ).toByteArray(StandardCharsets.UTF_8)

        val headers = listOf("Content-Type: multipart/form-data; boundary=$boundary")
        val parsed = MultipartParser.parse(headers, rawBody)

        assertNotNull(parsed)
        assertEquals(1, parsed!!.parts.size)
        assertEquals("field1", parsed.parts[0].name)
        assertEquals("value1", parsed.parts[0].textValue)
    }

    @Test
    fun testContentDisposition_quotedFilenamesWithSpaces() {
        val boundary = "SpaceBoundary"
        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"doc\"; filename=\"annual report (2026) final.pdf\"\r\n" +
            "Content-Type: application/pdf\r\n" +
            "\r\n" +
            "PDF-DATA\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val parsed = MultipartParser.parse(listOf("Content-Type: multipart/form-data; boundary=$boundary"), rawBody)
        assertNotNull(parsed)
        assertEquals("annual report (2026) final.pdf", parsed!!.parts[0].filename)
    }

    @Test
    fun testContentDisposition_escapedQuotesInFilename() {
        val boundary = "EscapedQuoteBoundary"
        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"my \\\"quoted\\\" document.txt\"\r\n" +
            "Content-Type: text/plain\r\n" +
            "\r\n" +
            "content\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val parsed = MultipartParser.parse(listOf("Content-Type: multipart/form-data; boundary=$boundary"), rawBody)
        assertNotNull(parsed)
        assertEquals("my \"quoted\" document.txt", parsed!!.parts[0].filename)
    }

    @Test
    fun testContentDisposition_utf8Filenames() {
        val boundary = "Utf8FilenameBoundary"
        val utf8Filename = "rapport_d'activité_日本語.docx"
        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"$utf8Filename\"\r\n" +
            "Content-Type: application/vnd.openxmlformats-officedocument.wordprocessingml.document\r\n" +
            "\r\n" +
            "binary-doc\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val parsed = MultipartParser.parse(listOf("Content-Type: multipart/form-data; boundary=$boundary"), rawBody)
        assertNotNull(parsed)
        assertEquals(utf8Filename, parsed!!.parts[0].filename)
    }

    @Test
    fun testContentDisposition_filenameStarWithPercentEncodingAndPrecedence() {
        val boundary = "StarBoundary"
        // Both filename and filename* present: filename* MUST take precedence (RFC 6266 §4.3)
        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"upload\"; filename=\"fallback.pdf\"; filename*=UTF-8''%E2%9C%93_report%20final.pdf\r\n" +
            "Content-Type: application/pdf\r\n" +
            "\r\n" +
            "DATA\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val parsed = MultipartParser.parse(listOf("Content-Type: multipart/form-data; boundary=$boundary"), rawBody)
        assertNotNull(parsed)
        assertEquals("✓_report final.pdf", parsed!!.parts[0].filename)
    }

    @Test
    fun testContentDisposition_repeatedFieldNamesAndMultipleFiles() {
        val boundary = "RepeatedBoundary"
        val rawBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"tag\"\r\n\r\nalpha\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"tag\"\r\n\r\nbeta\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"files\"; filename=\"file1.txt\"\r\n\r\ncontent1\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"files\"; filename=\"file2.txt\"\r\n\r\ncontent2\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val parsed = MultipartParser.parse(listOf("Content-Type: multipart/form-data; boundary=$boundary"), rawBody)
        assertNotNull(parsed)
        assertEquals(4, parsed!!.parts.size)

        assertEquals("tag", parsed.parts[0].name)
        assertEquals("alpha", parsed.parts[0].textValue)

        assertEquals("tag", parsed.parts[1].name)
        assertEquals("beta", parsed.parts[1].textValue)

        assertEquals("files", parsed.parts[2].name)
        assertEquals("file1.txt", parsed.parts[2].filename)

        assertEquals("files", parsed.parts[3].name)
        assertEquals("file2.txt", parsed.parts[3].filename)
    }

    @Test
    fun testCaptureLimitBehavior_truncatedMultipartBody() {
        val boundary = "TruncatedBoundary"
        val completePart1 = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"field1\"\r\n\r\nvalue1\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"cut_off_file\"; filename=\"large.bin\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n" +
            "prefix_of_cut_off_data" // Cut off here, no closing boundary
        ).toByteArray(StandardCharsets.UTF_8)

        val parsed = MultipartParser.parse(
            headers = listOf("Content-Type: multipart/form-data; boundary=$boundary"),
            body = completePart1,
            isTruncated = true
        )

        assertNotNull(parsed)
        assertTrue(parsed!!.isTruncated)
        assertEquals(2, parsed.parts.size)

        // First part is complete
        assertFalse(parsed.parts[0].isTruncated)
        assertEquals("field1", parsed.parts[0].name)

        // Second part is truncated
        val truncatedPart = parsed.parts[1]
        assertTrue(truncatedPart.isTruncated)
        assertEquals("cut_off_file", truncatedPart.name)
        assertEquals("large.bin", truncatedPart.filename)
        assertArrayEquals("prefix_of_cut_off_data".toByteArray(StandardCharsets.UTF_8), truncatedPart.body)
    }

    @Test
    fun testGenuineReconstructedSerialization() {
        val boundary = "ReconstructBoundary456"

        // 1. Build initial request
        val initialBody = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"comment\"\r\n" +
            "\r\n" +
            "Original Comment\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"test.txt\"\r\n" +
            "Content-Type: text/plain\r\n" +
            "\r\n" +
            "Original File Content\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val parsed = MultipartParser.parse(listOf("Content-Type: multipart/form-data; boundary=$boundary"), initialBody)
        assertNotNull(parsed)

        // 2. Modify/Reconstruct parts (simulate an edited form field and an added part)
        val editedParts = mutableListOf<MultipartPart>()

        // Updated comment
        val newCommentBytes = "Updated Modified Comment".toByteArray(StandardCharsets.UTF_8)
        editedParts.add(
            parsed!!.parts[0].copy(
                body = newCommentBytes,
                textValue = "Updated Modified Comment"
            )
        )

        // Keep file part
        editedParts.add(parsed.parts[1])

        // Add a 3rd part
        val newPartBody = "new-part-data".toByteArray(StandardCharsets.UTF_8)
        editedParts.add(
            MultipartPart(
                headers = listOf("Content-Disposition: form-data; name=\"extra\""),
                name = "extra",
                filename = null,
                contentType = null,
                contentDisposition = "form-data; name=\"extra\"",
                body = newPartBody,
                isFile = false,
                isBinary = false,
                textValue = "new-part-data"
            )
        )

        // 3. Serialize reconstructed request
        val serialized = MultipartSerializer.serialize(boundary, editedParts)

        // 4. Expected wire bytes
        val expectedWireBytes = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"comment\"\r\n" +
            "\r\n" +
            "Updated Modified Comment\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"file\"; filename=\"test.txt\"\r\n" +
            "Content-Type: text/plain\r\n" +
            "\r\n" +
            "Original File Content\r\n" +
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"extra\"\r\n" +
            "\r\n" +
            "new-part-data\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        assertArrayEquals(expectedWireBytes, serialized)

        // 5. Verify round-trip parsing of the serialized wire bytes
        val reParsed = MultipartParser.parse(listOf("Content-Type: multipart/form-data; boundary=$boundary"), serialized)
        assertNotNull(reParsed)
        assertEquals(3, reParsed!!.parts.size)
        assertEquals("Updated Modified Comment", reParsed.parts[0].textValue)
        assertEquals("test.txt", reParsed.parts[1].filename)
        assertEquals("new-part-data", reParsed.parts[2].textValue)
    }

    @Test
    fun testUntouchedRequestBytePreservation() {
        val boundary = "UntouchedBoundary789"
        val rawOriginal = (
            "--$boundary\r\n" +
            "Content-Disposition: form-data; name=\"item\"\r\n\r\nval\r\n" +
            "--$boundary--\r\n"
        ).toByteArray(StandardCharsets.UTF_8)

        val parsed = MultipartParser.parse(listOf("Content-Type: multipart/form-data; boundary=$boundary"), rawOriginal)
        assertNotNull(parsed)
        // Untouched body must return exact byte reference/array
        assertArrayEquals(rawOriginal, parsed!!.toByteArray())
    }

    @Test
    fun testMultipartBoundariesAndHeaders() {
        val ct1 = "multipart/form-data; boundary=\"WebKit123\""
        assertEquals("WebKit123", MultipartParser.extractBoundary(ct1))

        val ct2 = "multipart/form-data; boundary=CustomBoundary987; charset=utf-8"
        assertEquals("CustomBoundary987", MultipartParser.extractBoundary(ct2))

        val ct3 = "multipart/form-data; charset=utf-8; boundary=ParamBeforeBoundary"
        assertEquals("ParamBeforeBoundary", MultipartParser.extractBoundary(ct3))

        assertTrue(MultipartParser.isMultipart("multipart/form-data; boundary=xyz"))
        assertTrue(MultipartParser.isMultipart("multipart/mixed; boundary=xyz"))
        assertFalse(MultipartParser.isMultipart("application/json"))
        assertFalse(MultipartParser.isMultipart("application/x-www-form-urlencoded"))
        assertFalse(MultipartParser.isMultipart(null))
    }

    @Test
    fun testContentLengthCorrectnessAndFramingNormalization() {
        val originalHeaders = listOf(
            "POST /submit HTTP/1.1",
            "Host: test.com",
            "Content-Type: multipart/form-data; boundary=abc",
            "Content-Length: 999", // stale
            "Transfer-Encoding: chunked"
        )
        val body = "1234567890".toByteArray(StandardCharsets.UTF_8) // 10 bytes

        val normalized = MultipartSerializer.normalizeFramingForForwarding(originalHeaders, body)

        assertTrue(normalized.any { it == "Content-Length: 10" })
        assertFalse(normalized.any { it.contains("999") })
        assertFalse(normalized.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) })
        assertTrue(normalized.any { it.startsWith("Host:", ignoreCase = true) })

        val untouched = MultipartSerializer.normalizeFramingForForwarding(originalHeaders, null)
        assertEquals(originalHeaders, untouched)
    }

    @Test
    fun testExistingOrdinaryHttpRequestCompatibility() {
        val jsonBody = """{"key":"value","count":42}""".toByteArray(StandardCharsets.UTF_8)
        val headers = listOf(
            "POST /api/v1 HTTP/1.1",
            "Host: api.example.com",
            "Content-Type: application/json",
            "Content-Length: ${jsonBody.size}"
        )

        assertFalse(MultipartParser.isMultipart(headers.find { it.startsWith("Content-Type:") }))
        val parsed = MultipartParser.parse(headers, jsonBody)
        assertNull(parsed)

        val reqData = com.example.basicbrowser.proxy.intercept.HttpRequestData(
            method = "POST",
            url = "http://api.example.com/api/v1",
            headers = headers,
            body = jsonBody,
            multipartData = parsed
        )

        assertEquals("POST", reqData.method)
        assertNull(reqData.multipartData)
        assertArrayEquals(jsonBody, reqData.body)
    }
}
