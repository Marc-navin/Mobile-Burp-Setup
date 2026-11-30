package com.example.basicbrowser.variation

import com.example.basicbrowser.variation.model.SortDirection
import com.example.basicbrowser.variation.model.TableColumnKey
import com.example.basicbrowser.variation.model.TableSortState
import com.example.basicbrowser.variation.model.VariationResult
import com.example.basicbrowser.variation.model.VariationTableColumn
import com.example.basicbrowser.variation.model.VariationTableVisibilityState
import com.example.basicbrowser.variation.model.buildAllTableColumnKeys
import com.example.basicbrowser.variation.model.calculatePayloadColumnCount
import com.example.basicbrowser.variation.model.formatTimeOfDay
import com.example.basicbrowser.variation.model.sortVariationResults
import com.example.basicbrowser.variation.model.toggleTableSort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VariationTableConfigTest {

    @Test
    fun testDefaultVisibility_matchesBurpDefaults() {
        val visibility = VariationTableVisibilityState()

        // Default visible fixed columns
        assertTrue(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.REQUEST)))
        assertTrue(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.STATUS_CODE)))
        assertTrue(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.RESPONSE_RECEIVED)))
        assertTrue(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.ERROR)))
        assertTrue(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.TIMEOUT)))
        assertTrue(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.LENGTH)))
        assertTrue(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.COMMENT)))

        // Default hidden fixed columns
        assertFalse(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.TIME_OF_DAY)))
        assertFalse(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.RESPONSE_COMPLETED)))
        assertFalse(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.COOKIES)))
        assertFalse(visibility.isVisible(TableColumnKey.Fixed(VariationTableColumn.LOCATION)))

        // Dynamic payload slots visible by default and toggleable
        assertTrue(visibility.isVisible(TableColumnKey.Payload(0)))
        assertTrue(visibility.isVisible(TableColumnKey.Payload(1)))
        val toggled = visibility.toggle(TableColumnKey.Payload(1)).toggle(TableColumnKey.Fixed(VariationTableColumn.LOCATION))
        assertFalse(toggled.isVisible(TableColumnKey.Payload(1)))
        assertTrue(toggled.isVisible(TableColumnKey.Fixed(VariationTableColumn.LOCATION)))
    }

    @Test
    fun testDynamicPayloadColumnCount_scalesForMultiPositionAttacks() {
        val singlePosResults = listOf(
            VariationResult(index = 1, payload = "a", statusCode = 200, responseSizeBytes = 10, elapsedTimeMs = 5, payloadValues = listOf("a"))
        )
        assertEquals(1, calculatePayloadColumnCount(singlePosResults))
        assertEquals(1, calculatePayloadColumnCount(emptyList()))

        val multiPosResults = listOf(
            VariationResult(index = 1, payload = "a / b", statusCode = 200, responseSizeBytes = 10, elapsedTimeMs = 5, payloadValues = listOf("a", "b")),
            VariationResult(index = 2, payload = "c / d / e", statusCode = 200, responseSizeBytes = 10, elapsedTimeMs = 5, payloadValues = listOf("c", "d", "e"))
        )
        assertEquals(3, calculatePayloadColumnCount(multiPosResults))
        val allCols = buildAllTableColumnKeys(3)
        assertEquals(
            listOf(
                TableColumnKey.Fixed(VariationTableColumn.REQUEST),
                TableColumnKey.Payload(0),
                TableColumnKey.Payload(1),
                TableColumnKey.Payload(2),
                TableColumnKey.Fixed(VariationTableColumn.STATUS_CODE)
            ),
            allCols.take(5)
        )
    }

    @Test
    fun testSortVariationResults_ascendingAndDescendingAcrossColumns() {
        val r1 = VariationResult(
            index = 1,
            payload = "charlie / z",
            statusCode = 302,
            responseSizeBytes = 500L,
            elapsedTimeMs = 120L,
            responseReceivedMs = 90L,
            timestampMs = 1700000003000L,
            payloadValues = listOf("charlie", "zeta"),
            cookies = listOf("b=2"),
            location = "/z",
            comment = "second note"
        )
        val r2 = VariationResult(
            index = 2,
            payload = "alpha / b",
            statusCode = 200,
            responseSizeBytes = 1500L,
            elapsedTimeMs = 50L,
            responseReceivedMs = 30L,
            timestampMs = 1700000001000L,
            payloadValues = listOf("alpha", "beta"),
            cookies = listOf("a=1"),
            location = "/a",
            comment = "alpha note"
        )
        val r3 = VariationResult(
            index = 3,
            payload = "bravo / c",
            statusCode = null,
            responseSizeBytes = 0L,
            elapsedTimeMs = 300L,
            responseReceivedMs = 0L,
            timestampMs = 1700000002000L,
            errorMessage = "Timed out",
            isTimeout = true,
            payloadValues = listOf("bravo", "alpha"),
            cookies = emptyList(),
            location = null,
            comment = ""
        )
        val r4 = VariationResult(
            index = 4,
            payload = "delta / d",
            statusCode = null,
            responseSizeBytes = 100L,
            elapsedTimeMs = 15L,
            responseReceivedMs = 0L,
            timestampMs = 1700000004000L,
            errorMessage = "Connection refused",
            isTimeout = false,
            payloadValues = listOf("delta", "gamma"),
            cookies = listOf("c=3"),
            location = "/m",
            comment = "err note"
        )
        val items = listOf(r3, r1, r4, r2)

        // REQUEST
        assertEquals(listOf(1, 2, 3, 4), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.REQUEST), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(4, 3, 2, 1), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.REQUEST), SortDirection.DESCENDING)).map { it.index })

        // Payload(0) & Payload(1)
        assertEquals(listOf(2, 3, 1, 4), sortVariationResults(items, TableSortState(TableColumnKey.Payload(0), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(4, 1, 3, 2), sortVariationResults(items, TableSortState(TableColumnKey.Payload(0), SortDirection.DESCENDING)).map { it.index })
        assertEquals(listOf(3, 2, 4, 1), sortVariationResults(items, TableSortState(TableColumnKey.Payload(1), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(1, 4, 2, 3), sortVariationResults(items, TableSortState(TableColumnKey.Payload(1), SortDirection.DESCENDING)).map { it.index })

        // STATUS_CODE (nulls last in ascending, first in descending)
        assertEquals(listOf(2, 1, 3, 4), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.STATUS_CODE), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(3, 4, 1, 2), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.STATUS_CODE), SortDirection.DESCENDING)).map { it.index })

        // LENGTH
        assertEquals(listOf(3, 4, 1, 2), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.LENGTH), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(2, 1, 4, 3), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.LENGTH), SortDirection.DESCENDING)).map { it.index })

        // RESPONSE_RECEIVED & RESPONSE_COMPLETED
        assertEquals(listOf(3, 4, 2, 1), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.RESPONSE_RECEIVED), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(1, 2, 3, 4), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.RESPONSE_RECEIVED), SortDirection.DESCENDING)).map { it.index })
        assertEquals(listOf(4, 2, 1, 3), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.RESPONSE_COMPLETED), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(3, 1, 2, 4), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.RESPONSE_COMPLETED), SortDirection.DESCENDING)).map { it.index })

        // ERROR & TIMEOUT (DESC puts true first)
        assertEquals(4, sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.ERROR), SortDirection.DESCENDING)).first().index)
        assertEquals(3, sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.TIMEOUT), SortDirection.DESCENDING)).first().index)

        // COOKIES, LOCATION, COMMENT
        assertEquals(listOf(3, 2, 1, 4), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.COOKIES), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(4, 1, 2, 3), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.COOKIES), SortDirection.DESCENDING)).map { it.index })
        assertEquals(listOf(3, 2, 4, 1), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.LOCATION), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(1, 4, 2, 3), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.LOCATION), SortDirection.DESCENDING)).map { it.index })
        assertEquals(listOf(3, 2, 4, 1), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.COMMENT), SortDirection.ASCENDING)).map { it.index })
        assertEquals(listOf(1, 4, 2, 3), sortVariationResults(items, TableSortState(TableColumnKey.Fixed(VariationTableColumn.COMMENT), SortDirection.DESCENDING)).map { it.index })
    }

    @Test
    fun testToggleTableSort_andFormatTimeOfDay() {
        val initial = TableSortState()
        val toggled = toggleTableSort(initial, TableColumnKey.Fixed(VariationTableColumn.REQUEST))
        assertEquals(SortDirection.DESCENDING, toggled.direction)
        val switched = toggleTableSort(toggled, TableColumnKey.Fixed(VariationTableColumn.LENGTH))
        assertEquals(TableColumnKey.Fixed(VariationTableColumn.LENGTH), switched.column)
        assertEquals(SortDirection.ASCENDING, switched.direction)

        assertEquals("", formatTimeOfDay(0L))
        assertEquals("", formatTimeOfDay(-500L))
        val formatted = formatTimeOfDay(1_700_000_000_000L)
        assertTrue("Expected HH:mm:ss format, got '$formatted'", formatted.matches(Regex("^\\d{2}:\\d{2}:\\d{2}$")))
    }
}
