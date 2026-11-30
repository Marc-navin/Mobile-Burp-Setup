package com.example.basicbrowser.variation

import com.example.basicbrowser.variation.model.SortDirection
import com.example.basicbrowser.variation.model.TableColumnKey
import com.example.basicbrowser.variation.model.TableSortState
import com.example.basicbrowser.variation.model.VariationResult
import com.example.basicbrowser.variation.model.VariationTableColumn
import com.example.basicbrowser.variation.model.VariationTableFilter
import com.example.basicbrowser.variation.model.filterVariationResults
import com.example.basicbrowser.variation.model.formatViewFilterSummary
import com.example.basicbrowser.variation.model.sortVariationResults
import com.example.basicbrowser.variation.model.validateFilterRegex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class VariationTableFilterTest {

    private val sampleResults = listOf(
        VariationResult(
            index = 1,
            payload = "admin",
            statusCode = 302,
            responseSizeBytes = 250L,
            elapsedTimeMs = 45L,
            statusLine = "HTTP/1.1 302 Found",
            location = "/Dashboard",
            payloadValues = listOf("admin", "pass123"),
            cookies = listOf("session=tok1"),
            comment = "valid login redirect"
        ),
        VariationResult(
            index = 2,
            payload = "guest",
            statusCode = 200,
            responseSizeBytes = 1400L,
            elapsedTimeMs = 30L,
            statusLine = "HTTP/1.1 200 OK",
            payloadValues = listOf("guest", "welcome"),
            cookies = emptyList(),
            comment = ""
        ),
        VariationResult(
            index = 3,
            payload = "locked",
            statusCode = 403,
            responseSizeBytes = 500L,
            elapsedTimeMs = 20L,
            statusLine = "HTTP/1.1 403 Forbidden",
            payloadValues = listOf("locked", "test"),
            cookies = listOf("csrf=xyz"),
            comment = "blocked account"
        ),
        VariationResult(
            index = 4,
            payload = "crash",
            statusCode = 500,
            responseSizeBytes = 900L,
            elapsedTimeMs = 80L,
            statusLine = "HTTP/1.1 500 Internal Server Error",
            payloadValues = listOf("crash", "boom")
        ),
        VariationResult(
            index = 5,
            payload = "timeout_val",
            statusCode = null,
            responseSizeBytes = 0L,
            elapsedTimeMs = 1500L,
            errorMessage = "Read timed out",
            isTimeout = true,
            payloadValues = listOf("timeout_val", "slow")
        ),
        VariationResult(
            index = 6,
            payload = "refused_val",
            statusCode = null,
            responseSizeBytes = 0L,
            elapsedTimeMs = 12L,
            errorMessage = "Connection refused",
            isTimeout = false,
            payloadValues = listOf("refused_val", "down")
        ),
        VariationResult(
            index = 7,
            payload = "early",
            statusCode = 103,
            responseSizeBytes = 0L,
            elapsedTimeMs = 10L,
            statusLine = "HTTP/1.1 103 Early Hints",
            payloadValues = listOf("early", "hint")
        )
    )

    @Test
    fun testDefaultFilter_returnsAllResultsAndIsInactive() {
        val defaultFilter = VariationTableFilter()
        assertFalse(defaultFilter.isActive)
        assertEquals(sampleResults, filterVariationResults(sampleResults, defaultFilter))
    }

    @Test
    fun testStatusGroupFiltering() {
        val only2xxAnd3xx = VariationTableFilter(
            show4xx = false,
            show5xx = false,
            showOtherStatus = false
        )
        assertTrue(only2xxAnd3xx.isActive)
        assertEquals(
            listOf(1, 2),
            filterVariationResults(sampleResults, only2xxAnd3xx).map { it.index }
        )

        val onlyOtherStatus = VariationTableFilter(
            show2xx = false,
            show3xx = false,
            show4xx = false,
            show5xx = false,
            showOtherStatus = true
        )
        assertEquals(
            listOf(5, 6, 7),
            filterVariationResults(sampleResults, onlyOtherStatus).map { it.index }
        )

        val only4xx5xx = VariationTableFilter(
            show2xx = false,
            show3xx = false,
            showOtherStatus = false
        )
        assertEquals(
            listOf(3, 4),
            filterVariationResults(sampleResults, only4xx5xx).map { it.index }
        )
    }

    @Test
    fun testAttributeFilters() {
        assertEquals(
            listOf(6),
            filterVariationResults(sampleResults, VariationTableFilter(onlyWithErrors = true)).map { it.index }
        )
        assertEquals(
            listOf(5),
            filterVariationResults(sampleResults, VariationTableFilter(onlyWithTimeouts = true)).map { it.index }
        )
        assertEquals(
            listOf(1, 3),
            filterVariationResults(sampleResults, VariationTableFilter(onlyWithCookies = true)).map { it.index }
        )
        assertEquals(
            listOf(1),
            filterVariationResults(sampleResults, VariationTableFilter(onlyWithLocation = true)).map { it.index }
        )
        assertEquals(
            listOf(1, 3),
            filterVariationResults(sampleResults, VariationTableFilter(onlyWithComment = true)).map { it.index }
        )
    }

    @Test
    fun testSearchQueryAcrossFields_andNegativeSearch() {
        // payload
        assertEquals(listOf(2), filterVariationResults(sampleResults, VariationTableFilter(searchQuery = "GUEST")).map { it.index })
        // payloadValues[1]
        assertEquals(listOf(1), filterVariationResults(sampleResults, VariationTableFilter(searchQuery = "PASS123")).map { it.index })
        // location
        assertEquals(listOf(1), filterVariationResults(sampleResults, VariationTableFilter(searchQuery = "dashBOARD")).map { it.index })
        // cookies
        assertEquals(listOf(3), filterVariationResults(sampleResults, VariationTableFilter(searchQuery = "csrf=XYZ")).map { it.index })
        // comment
        assertEquals(listOf(3), filterVariationResults(sampleResults, VariationTableFilter(searchQuery = "BLOCKED")).map { it.index })
        // statusLine & errorMessage
        assertEquals(listOf(4), filterVariationResults(sampleResults, VariationTableFilter(searchQuery = "Internal Server")).map { it.index })
        assertEquals(listOf(6), filterVariationResults(sampleResults, VariationTableFilter(searchQuery = "refused")).map { it.index })

        // Negative search excludes matching rows
        val negative = VariationTableFilter(searchQuery = "Found", negativeSearch = true)
        assertTrue(negative.isActive)
        val negIds = filterVariationResults(sampleResults, negative).map { it.index }
        assertFalse(negIds.contains(1))
        assertEquals(listOf(2, 3, 4, 5, 6, 7), negIds)
    }

    @Test
    fun testCombinedFilterAndSortPipeline() {
        val filter = VariationTableFilter(
            show4xx = false,
            show5xx = false,
            showOtherStatus = false
        )
        val filtered = filterVariationResults(sampleResults, filter)
        val sortedByLenDesc = sortVariationResults(
            filtered,
            TableSortState(TableColumnKey.Fixed(VariationTableColumn.LENGTH), SortDirection.DESCENDING)
        )
        assertEquals(listOf(2, 1), sortedByLenDesc.map { it.index })
    }

    @Test
    fun testFormatViewFilterSummary() {
        val defaultFilter = VariationTableFilter()
        assertEquals("View filter: Showing all items", formatViewFilterSummary(defaultFilter, 0, 0))
        assertEquals("View filter: Showing all items (12)", formatViewFilterSummary(defaultFilter, 12, 12))

        val active = VariationTableFilter(searchQuery = "admin", show4xx = false, onlyWithLocation = true)
        val summary = formatViewFilterSummary(active, 1, 7)
        assertTrue(summary.startsWith("View filter: Showing 1 of 7 items"))
        assertTrue(summary.contains("\"admin\""))

        val regexCaseSummary = formatViewFilterSummary(
            VariationTableFilter(searchQuery = "tok=[0-9]+", useRegex = true, caseSensitive = true, negativeSearch = true),
            2,
            7
        )
        assertTrue(regexCaseSummary.contains("-/tok=[0-9]+/ [Aa]"))
    }

    @Test
    fun testSearchInsideResponseBody_positiveAndNegativeSearch() {
        val bodyResults = listOf(
            VariationResult(
                index = 1,
                payload = "u1",
                statusCode = 200,
                responseSizeBytes = 64L,
                elapsedTimeMs = 20L,
                responseBody = """{"error":"Invalid username or password"}""".toByteArray(StandardCharsets.UTF_8)
            ),
            VariationResult(
                index = 2,
                payload = "u2",
                statusCode = 200,
                responseSizeBytes = 70L,
                elapsedTimeMs = 22L,
                responseBody = """{"status":"ok","welcome":"Hello admin","token":"abc123def"}""".toByteArray(StandardCharsets.UTF_8)
            )
        )

        val positive = filterVariationResults(bodyResults, VariationTableFilter(searchQuery = "hello admin"))
        assertEquals(listOf(2), positive.map { it.index })

        val excluded = filterVariationResults(
            bodyResults,
            VariationTableFilter(searchQuery = "Invalid username", negativeSearch = true)
        )
        assertEquals(listOf(2), excluded.map { it.index })
    }

    @Test
    fun testSearchInsideResponseHeaders_andMultilineRegex() {
        val headerResults = listOf(
            VariationResult(
                index = 1,
                payload = "a",
                statusCode = 200,
                responseSizeBytes = 0L,
                elapsedTimeMs = 10L,
                statusLine = "HTTP/1.1 200 OK",
                responseHeaders = listOf("Server: nginx/1.24", "X-Custom-Role: moderator")
            ),
            VariationResult(
                index = 2,
                payload = "b",
                statusCode = 200,
                responseSizeBytes = 0L,
                elapsedTimeMs = 10L,
                statusLine = "HTTP/1.1 200 OK",
                responseHeaders = listOf("Server: Apache", "X-Custom-Role: guest")
            )
        )

        assertEquals(
            listOf(1),
            filterVariationResults(headerResults, VariationTableFilter(searchQuery = "nginx")).map { it.index }
        )
        assertEquals(
            listOf(1),
            filterVariationResults(
                headerResults,
                VariationTableFilter(searchQuery = "200 OK\\nServer: nginx", useRegex = true)
            ).map { it.index }
        )
    }

    @Test
    fun testBinaryResponseBody_isSkippedWithoutCrashOrFalseMatch() {
        val binaryWithAscii = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00) +
            "secret_marker".toByteArray(StandardCharsets.UTF_8)
        val items = listOf(
            VariationResult(
                index = 1,
                payload = "img",
                statusCode = 200,
                responseSizeBytes = binaryWithAscii.size.toLong(),
                elapsedTimeMs = 15L,
                responseHeaders = listOf("Content-Type: image/png"),
                responseBody = binaryWithAscii,
                isResponseBinary = true,
                responseBinarySummary = "Binary Data (image/png)"
            )
        )

        val matched = filterVariationResults(items, VariationTableFilter(searchQuery = "secret_marker"))
        assertTrue("Binary response body must not false-match UTF-8 text search", matched.isEmpty())
    }

    @Test
    fun testCaseSensitiveToggle_onResponseBody() {
        val items = listOf(
            VariationResult(
                index = 1,
                payload = "x",
                statusCode = 200,
                responseSizeBytes = 12L,
                elapsedTimeMs = 10L,
                responseBody = "AdminPanel".toByteArray(StandardCharsets.UTF_8)
            ),
            VariationResult(
                index = 2,
                payload = "y",
                statusCode = 200,
                responseSizeBytes = 12L,
                elapsedTimeMs = 10L,
                responseBody = "adminpanel".toByteArray(StandardCharsets.UTF_8)
            )
        )

        assertEquals(
            listOf(1, 2),
            filterVariationResults(items, VariationTableFilter(searchQuery = "AdminPanel", caseSensitive = false)).map { it.index }
        )
        assertEquals(
            listOf(1),
            filterVariationResults(items, VariationTableFilter(searchQuery = "AdminPanel", caseSensitive = true)).map { it.index }
        )
    }

    @Test
    fun testRegexMatching_andInvalidRegexValidationSafety() {
        val items = listOf(
            VariationResult(
                index = 1,
                payload = "t1",
                statusCode = 200,
                responseSizeBytes = 20L,
                elapsedTimeMs = 10L,
                responseBody = "session token=deadbeef&ok=1".toByteArray(StandardCharsets.UTF_8)
            ),
            VariationResult(
                index = 2,
                payload = "t2",
                statusCode = 200,
                responseSizeBytes = 20L,
                elapsedTimeMs = 10L,
                responseBody = "session token=a1b2c3&ok=1".toByteArray(StandardCharsets.UTF_8)
            )
        )

        assertNull(validateFilterRegex(VariationTableFilter(searchQuery = "token=[a-f0-9]{6}&", useRegex = true)))
        assertEquals(
            listOf(2),
            filterVariationResults(items, VariationTableFilter(searchQuery = "token=[a-f0-9]{6}&", useRegex = true)).map { it.index }
        )

        val invalidFilter = VariationTableFilter(searchQuery = "[unclosed", useRegex = true)
        assertNotNull(validateFilterRegex(invalidFilter))
        // Must fail safely without throwing
        assertEquals(listOf(1, 2), filterVariationResults(items, invalidFilter).map { it.index })
    }

    @Test
    fun testModifiersWithEmptyQuery_areInactiveAndWhitespacePreserved() {
        val emptyWithModifiers = VariationTableFilter(
            searchQuery = "",
            negativeSearch = true,
            useRegex = true,
            caseSensitive = true
        )
        assertFalse(emptyWithModifiers.isActive)
        assertEquals(sampleResults, filterVariationResults(sampleResults, emptyWithModifiers))

        val whitespaceItems = listOf(
            VariationResult(
                index = 1,
                payload = "p1",
                statusCode = 200,
                responseSizeBytes = 15L,
                elapsedTimeMs = 10L,
                responseBody = "user admin login".toByteArray(StandardCharsets.UTF_8)
            ),
            VariationResult(
                index = 2,
                payload = "p2",
                statusCode = 200,
                responseSizeBytes = 15L,
                elapsedTimeMs = 10L,
                responseBody = "sysadmin login".toByteArray(StandardCharsets.UTF_8)
            )
        )
        assertEquals(
            listOf(1),
            filterVariationResults(whitespaceItems, VariationTableFilter(searchQuery = " admin ")).map { it.index }
        )
    }
}
