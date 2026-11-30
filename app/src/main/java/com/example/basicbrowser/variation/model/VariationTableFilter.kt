package com.example.basicbrowser.variation.model

import java.nio.charset.StandardCharsets
import java.util.regex.PatternSyntaxException

/**
 * Burp-style View Filter criteria for the Variation Lab Results Table.
 * All status groups default to visible; attribute filters and search default to inactive.
 */
data class VariationTableFilter(
    val searchQuery: String = "",
    val show2xx: Boolean = true,
    val show3xx: Boolean = true,
    val show4xx: Boolean = true,
    val show5xx: Boolean = true,
    val showOtherStatus: Boolean = true,
    val onlyWithErrors: Boolean = false,
    val onlyWithTimeouts: Boolean = false,
    val onlyWithCookies: Boolean = false,
    val onlyWithLocation: Boolean = false,
    val onlyWithComment: Boolean = false,
    val negativeSearch: Boolean = false,
    val useRegex: Boolean = false,
    val caseSensitive: Boolean = false
) {
    val isActive: Boolean
        get() = searchQuery.isNotEmpty() ||
            !show2xx ||
            !show3xx ||
            !show4xx ||
            !show5xx ||
            !showOtherStatus ||
            onlyWithErrors ||
            onlyWithTimeouts ||
            onlyWithCookies ||
            onlyWithLocation ||
            onlyWithComment
}

/**
 * Validates the search regex when [VariationTableFilter.useRegex] is enabled.
 * Returns `null` when valid or inactive, otherwise a concise syntax error message.
 */
fun validateFilterRegex(filter: VariationTableFilter): String? {
    if (!filter.useRegex || filter.searchQuery.isEmpty()) return null
    return try {
        if (filter.caseSensitive) {
            Regex(filter.searchQuery)
        } else {
            Regex(filter.searchQuery, RegexOption.IGNORE_CASE)
        }
        null
    } catch (e: PatternSyntaxException) {
        e.description ?: e.message ?: "Invalid regular expression"
    }
}

/**
 * Pure-JVM filter applied before [sortVariationResults] on Variation Lab results.
 */
fun filterVariationResults(
    results: List<VariationResult>,
    filter: VariationTableFilter
): List<VariationResult> {
    if (!filter.isActive || results.isEmpty()) return results

    val query = filter.searchQuery
    val hasQuery = query.isNotEmpty()
    var compiledRegex: Regex? = null
    var invalidRegex = false
    if (filter.useRegex && hasQuery) {
        compiledRegex = try {
            if (filter.caseSensitive) Regex(query) else Regex(query, RegexOption.IGNORE_CASE)
        } catch (_: PatternSyntaxException) {
            invalidRegex = true
            null
        }
    }

    val matcher: ((String) -> Boolean)? = if (hasQuery && !invalidRegex) {
        val regex = compiledRegex
        if (regex != null) {
            { text -> regex.containsMatchIn(text) }
        } else {
            { text -> text.contains(query, ignoreCase = !filter.caseSensitive) }
        }
    } else {
        null
    }

    return results.filter { item ->
        val code = item.statusCode
        val statusAllowed = when {
            code == null -> filter.showOtherStatus
            code in 200..299 -> filter.show2xx
            code in 300..399 -> filter.show3xx
            code in 400..499 -> filter.show4xx
            code in 500..599 -> filter.show5xx
            else -> filter.showOtherStatus
        }
        if (!statusAllowed) return@filter false

        if (filter.onlyWithErrors && !item.hasError) return@filter false
        if (filter.onlyWithTimeouts && !item.isTimeout) return@filter false
        if (filter.onlyWithCookies && item.cookies.isEmpty()) return@filter false
        if (filter.onlyWithLocation && item.location.isNullOrBlank()) return@filter false
        if (filter.onlyWithComment && item.comment.isBlank()) return@filter false

        if (matcher != null) {
            val matchesQuery = matcher(item.payload) ||
                item.payloadValues.any(matcher) ||
                matcher(item.location.orEmpty()) ||
                item.cookies.any(matcher) ||
                matcher(item.comment) ||
                matcher(item.statusLine.orEmpty()) ||
                item.responseHeaders.any(matcher) ||
                (item.responseHeaders.isNotEmpty() && matcher(
                    buildString {
                        if (!item.statusLine.isNullOrBlank()) {
                            append(item.statusLine).append('\n')
                        }
                        append(item.responseHeaders.joinToString("\n"))
                    }
                )) ||
                (item.responseBody != null && !item.isResponseBinary && matcher(String(item.responseBody, StandardCharsets.UTF_8))) ||
                matcher(item.errorMessage.orEmpty())

            if (filter.negativeSearch) !matchesQuery else matchesQuery
        } else {
            true
        }
    }
}

/**
 * Formats the summary string shown in the Results tab's View Filter bar.
 */
fun formatViewFilterSummary(
    filter: VariationTableFilter,
    visibleCount: Int,
    totalCount: Int
): String {
    if (!filter.isActive) {
        return if (totalCount == 0) {
            "View filter: Showing all items"
        } else {
            "View filter: Showing all items ($totalCount)"
        }
    }

    val tags = ArrayList<String>(4)
    if (filter.searchQuery.isNotEmpty()) {
        val core = if (filter.useRegex) "/${filter.searchQuery}/" else "\"${filter.searchQuery}\""
        val negPrefix = if (filter.negativeSearch) "-" else ""
        val caseSuffix = if (filter.caseSensitive) " [Aa]" else ""
        tags.add("$negPrefix$core$caseSuffix")
    }

    val hiddenGroups = ArrayList<String>(5)
    if (!filter.show2xx) hiddenGroups.add("2xx")
    if (!filter.show3xx) hiddenGroups.add("3xx")
    if (!filter.show4xx) hiddenGroups.add("4xx")
    if (!filter.show5xx) hiddenGroups.add("5xx")
    if (!filter.showOtherStatus) hiddenGroups.add("Other")
    if (hiddenGroups.isNotEmpty()) {
        tags.add("-${hiddenGroups.joinToString(",")}")
    }

    if (filter.onlyWithErrors) tags.add("Error")
    if (filter.onlyWithTimeouts) tags.add("Timeout")
    if (filter.onlyWithCookies) tags.add("Cookies")
    if (filter.onlyWithLocation) tags.add("Location")
    if (filter.onlyWithComment) tags.add("Comment")

    val base = "View filter: Showing $visibleCount of $totalCount items"
    return if (tags.isNotEmpty()) {
        val shownTags = tags.take(3).joinToString(", ")
        val suffix = if (tags.size > 3) ", …" else ""
        "$base ($shownTags$suffix)"
    } else {
        base
    }
}
