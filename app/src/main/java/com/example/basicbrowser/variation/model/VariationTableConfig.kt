package com.example.basicbrowser.variation.model

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Configurable Burp-style columns for the Variation Lab Results Table.
 */
enum class VariationTableColumn(val label: String, val defaultVisible: Boolean) {
    REQUEST("Request", true),
    STATUS_CODE("Status code", true),
    TIME_OF_DAY("Time of day", false),
    RESPONSE_RECEIVED("Response received", true),
    RESPONSE_COMPLETED("Response completed", false),
    ERROR("Error", true),
    TIMEOUT("Timeout", true),
    LENGTH("Length", true),
    COOKIES("Cookies", false),
    LOCATION("Location", false),
    COMMENT("Comment", true)
}

/**
 * Identifies either a fixed result column or a dynamic per-insertion-point payload column.
 */
sealed class TableColumnKey {
    data class Fixed(val column: VariationTableColumn) : TableColumnKey()
    data class Payload(val positionIndex: Int) : TableColumnKey()
}

enum class SortDirection {
    ASCENDING,
    DESCENDING
}

data class TableSortState(
    val column: TableColumnKey = TableColumnKey.Fixed(VariationTableColumn.REQUEST),
    val direction: SortDirection = SortDirection.ASCENDING
)

/**
 * Tracks column visibility for both fixed columns and dynamic payload positions.
 * Dynamic payload slots default to visible unless explicitly hidden in [hiddenPayloadIndices].
 */
data class VariationTableVisibilityState(
    val visibleFixedColumns: Set<VariationTableColumn> = defaultVisibleFixedColumns(),
    val hiddenPayloadIndices: Set<Int> = emptySet()
) {
    fun isVisible(key: TableColumnKey): Boolean = when (key) {
        is TableColumnKey.Fixed -> key.column in visibleFixedColumns
        is TableColumnKey.Payload -> key.positionIndex !in hiddenPayloadIndices
    }

    fun toggle(key: TableColumnKey): VariationTableVisibilityState = when (key) {
        is TableColumnKey.Fixed -> {
            val next = if (key.column in visibleFixedColumns) {
                visibleFixedColumns - key.column
            } else {
                visibleFixedColumns + key.column
            }
            copy(visibleFixedColumns = next)
        }
        is TableColumnKey.Payload -> {
            val next = if (key.positionIndex in hiddenPayloadIndices) {
                hiddenPayloadIndices - key.positionIndex
            } else {
                hiddenPayloadIndices + key.positionIndex
            }
            copy(hiddenPayloadIndices = next)
        }
    }

    companion object {
        fun defaultVisibleFixedColumns(): Set<VariationTableColumn> =
            VariationTableColumn.entries.filter { it.defaultVisible }.toSet()
    }
}

fun calculatePayloadColumnCount(results: List<VariationResult>): Int {
    return maxOf(1, results.maxOfOrNull { it.payloadValues.size } ?: 1)
}

fun buildAllTableColumnKeys(payloadColumnCount: Int): List<TableColumnKey> {
    val safeCount = maxOf(1, payloadColumnCount)
    val keys = ArrayList<TableColumnKey>(VariationTableColumn.entries.size + safeCount)
    keys.add(TableColumnKey.Fixed(VariationTableColumn.REQUEST))
    for (i in 0 until safeCount) {
        keys.add(TableColumnKey.Payload(i))
    }
    keys.add(TableColumnKey.Fixed(VariationTableColumn.STATUS_CODE))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.TIME_OF_DAY))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.RESPONSE_RECEIVED))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.RESPONSE_COMPLETED))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.ERROR))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.TIMEOUT))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.LENGTH))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.COOKIES))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.LOCATION))
    keys.add(TableColumnKey.Fixed(VariationTableColumn.COMMENT))
    return keys
}

fun tableColumnLabel(key: TableColumnKey): String = when (key) {
    is TableColumnKey.Fixed -> key.column.label
    is TableColumnKey.Payload -> "Payload ${key.positionIndex + 1}"
}

fun toggleTableSort(current: TableSortState, tappedColumn: TableColumnKey): TableSortState {
    return if (current.column == tappedColumn) {
        val nextDir = if (current.direction == SortDirection.ASCENDING) {
            SortDirection.DESCENDING
        } else {
            SortDirection.ASCENDING
        }
        current.copy(direction = nextDir)
    } else {
        TableSortState(column = tappedColumn, direction = SortDirection.ASCENDING)
    }
}

/**
 * Pure-JVM sorter supporting all fixed and dynamic payload columns, preserving request index order on ties.
 */
fun sortVariationResults(
    results: List<VariationResult>,
    sortState: TableSortState
): List<VariationResult> {
    if (results.size <= 1) return results

    val baseComparator: Comparator<VariationResult> = when (val col = sortState.column) {
        is TableColumnKey.Fixed -> when (col.column) {
            VariationTableColumn.REQUEST -> compareBy<VariationResult> { it.index }
            VariationTableColumn.STATUS_CODE -> compareBy<VariationResult> { it.statusCode ?: Int.MAX_VALUE }
            VariationTableColumn.TIME_OF_DAY -> compareBy<VariationResult> { it.timestampMs }
            VariationTableColumn.RESPONSE_RECEIVED -> compareBy<VariationResult> { it.responseReceivedMs }
            VariationTableColumn.RESPONSE_COMPLETED -> compareBy<VariationResult> { it.elapsedTimeMs }
            VariationTableColumn.ERROR -> compareBy<VariationResult> { it.hasError }
            VariationTableColumn.TIMEOUT -> compareBy<VariationResult> { it.isTimeout }
            VariationTableColumn.LENGTH -> compareBy<VariationResult> { it.responseSizeBytes }
            VariationTableColumn.COOKIES -> compareBy(String.CASE_INSENSITIVE_ORDER) {
                it.cookies.joinToString("; ")
            }
            VariationTableColumn.LOCATION -> compareBy(String.CASE_INSENSITIVE_ORDER) {
                it.location.orEmpty()
            }
            VariationTableColumn.COMMENT -> compareBy(String.CASE_INSENSITIVE_ORDER) {
                it.comment
            }
        }
        is TableColumnKey.Payload -> compareBy(String.CASE_INSENSITIVE_ORDER) { result ->
            result.payloadValues.getOrElse(col.positionIndex) {
                if (col.positionIndex == 0) result.payload else ""
            }
        }
    }

    val directed = if (sortState.direction == SortDirection.DESCENDING) {
        baseComparator.reversed()
    } else {
        baseComparator
    }

    return results.sortedWith(directed.thenBy { it.index })
}

/**
 * Formats an epoch timestamp as HH:mm:ss, or empty string when unset (<= 0L).
 */
fun formatTimeOfDay(timestampMs: Long): String {
    if (timestampMs <= 0L) return ""
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))
}
