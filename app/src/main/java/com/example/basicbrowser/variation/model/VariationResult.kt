package com.example.basicbrowser.variation.model

/**
 * Result metadata and bounded response preview for a single executed variation request.
 *
 * Streams full responses up to 50 MB to count exact byte length while retaining at most
 * 64 KB of decoded/raw preview bytes per result under a repository memory budget.
 */
data class VariationResult(
    val index: Int,
    val payload: String,
    val statusCode: Int?,
    val responseSizeBytes: Long,
    val elapsedTimeMs: Long,
    val errorMessage: String? = null,
    val isTruncated: Boolean = false,
    val attackType: AttackType = AttackType.SNIPER,
    val positionPayloads: Map<String, String> = emptyMap(),
    val rawRequestText: String? = null,
    val activeInsertionPoint: InsertionPoint? = null,
    val statusLine: String? = null,
    val location: String? = null,
    val responseHeaders: List<String> = emptyList(),
    val payloadValues: List<String> = emptyList(),
    val timestampMs: Long = 0L,
    val responseReceivedMs: Long = 0L,
    val isTimeout: Boolean = false,
    val cookies: List<String> = emptyList(),
    val comment: String = "",
    val isBaseline: Boolean = false,
    val responseBody: ByteArray? = null,
    val isResponseBodyTruncated: Boolean = false,
    val responseContentEncoding: String? = null,
    val isResponseBodyDecoded: Boolean = false,
    val responseDecodingError: String? = null,
    val isResponseBinary: Boolean = false,
    val responseBinarySummary: String = ""
) {
    val hasError: Boolean
        get() = !isTimeout && (statusCode == null || (errorMessage != null && !isTruncated))

    val displayPayload: String
        get() = VariationSubstitution.truncateForDisplay(
            payload,
            VariationSubstitution.MAX_DISPLAY_PAYLOAD_LENGTH
        )

    val displayErrorMessage: String?
        get() = errorMessage?.let {
            VariationSubstitution.truncateForDisplay(
                it,
                VariationSubstitution.MAX_ERROR_MESSAGE_LENGTH
            )
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as VariationResult

        if (index != other.index) return false
        if (payload != other.payload) return false
        if (statusCode != other.statusCode) return false
        if (responseSizeBytes != other.responseSizeBytes) return false
        if (elapsedTimeMs != other.elapsedTimeMs) return false
        if (errorMessage != other.errorMessage) return false
        if (isTruncated != other.isTruncated) return false
        if (attackType != other.attackType) return false
        if (positionPayloads != other.positionPayloads) return false
        if (rawRequestText != other.rawRequestText) return false
        if (activeInsertionPoint != other.activeInsertionPoint) return false
        if (statusLine != other.statusLine) return false
        if (location != other.location) return false
        if (responseHeaders != other.responseHeaders) return false
        if (payloadValues != other.payloadValues) return false
        if (timestampMs != other.timestampMs) return false
        if (responseReceivedMs != other.responseReceivedMs) return false
        if (isTimeout != other.isTimeout) return false
        if (cookies != other.cookies) return false
        if (comment != other.comment) return false
        if (isBaseline != other.isBaseline) return false
        if (responseBody != null) {
            if (other.responseBody == null) return false
            if (!responseBody.contentEquals(other.responseBody)) return false
        } else if (other.responseBody != null) return false
        if (isResponseBodyTruncated != other.isResponseBodyTruncated) return false
        if (responseContentEncoding != other.responseContentEncoding) return false
        if (isResponseBodyDecoded != other.isResponseBodyDecoded) return false
        if (responseDecodingError != other.responseDecodingError) return false
        if (isResponseBinary != other.isResponseBinary) return false
        if (responseBinarySummary != other.responseBinarySummary) return false

        return true
    }

    override fun hashCode(): Int {
        var result = index
        result = 31 * result + payload.hashCode()
        result = 31 * result + (statusCode ?: 0)
        result = 31 * result + responseSizeBytes.hashCode()
        result = 31 * result + elapsedTimeMs.hashCode()
        result = 31 * result + (errorMessage?.hashCode() ?: 0)
        result = 31 * result + isTruncated.hashCode()
        result = 31 * result + attackType.hashCode()
        result = 31 * result + positionPayloads.hashCode()
        result = 31 * result + (rawRequestText?.hashCode() ?: 0)
        result = 31 * result + (activeInsertionPoint?.hashCode() ?: 0)
        result = 31 * result + (statusLine?.hashCode() ?: 0)
        result = 31 * result + (location?.hashCode() ?: 0)
        result = 31 * result + responseHeaders.hashCode()
        result = 31 * result + payloadValues.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + responseReceivedMs.hashCode()
        result = 31 * result + isTimeout.hashCode()
        result = 31 * result + cookies.hashCode()
        result = 31 * result + comment.hashCode()
        result = 31 * result + isBaseline.hashCode()
        result = 31 * result + (responseBody?.contentHashCode() ?: 0)
        result = 31 * result + isResponseBodyTruncated.hashCode()
        result = 31 * result + (responseContentEncoding?.hashCode() ?: 0)
        result = 31 * result + isResponseBodyDecoded.hashCode()
        result = 31 * result + (responseDecodingError?.hashCode() ?: 0)
        result = 31 * result + isResponseBinary.hashCode()
        result = 31 * result + responseBinarySummary.hashCode()
        return result
    }
}
