package com.example.basicbrowser.proxy.multipart

/**
 * Represents a parsed multipart/form-data payload, retaining full binary fidelity
 * of original raw bytes and individual parts.
 */
data class ParsedMultipartBody(
    val boundary: String,
    val parts: List<MultipartPart>,
    val rawBytes: ByteArray,
    val isTruncated: Boolean = false
) {
    val fileCount: Int get() = parts.count { it.isFile }
    val fieldCount: Int get() = parts.count { !it.isFile }
    val totalSize: Int get() = rawBytes.size

    /**
     * Returns the exact raw bytes of this multipart payload.
     */
    fun toByteArray(): ByteArray = rawBytes

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as ParsedMultipartBody

        if (boundary != other.boundary) return false
        if (parts != other.parts) return false
        if (!rawBytes.contentEquals(other.rawBytes)) return false
        if (isTruncated != other.isTruncated) return false

        return true
    }

    override fun hashCode(): Int {
        var result = boundary.hashCode()
        result = 31 * result + parts.hashCode()
        result = 31 * result + rawBytes.contentHashCode()
        result = 31 * result + isTruncated.hashCode()
        return result
    }
}
