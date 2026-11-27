package com.example.basicbrowser.proxy.multipart

/**
 * Represents an individual part of a multipart/form-data HTTP request.
 *
 * Binary fidelity is preserved by holding the raw body as a [ByteArray].
 * Text decoding into [textValue] is performed ONLY when the part is identified
 * as non-binary text.
 */
data class MultipartPart(
    val headers: List<String>,
    val name: String?,
    val filename: String?,
    val contentType: String?,
    val contentDisposition: String?,
    val body: ByteArray,
    val isFile: Boolean,
    val isBinary: Boolean,
    val textValue: String? = null,
    val isTruncated: Boolean = false
) {
    val size: Int get() = body.size

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as MultipartPart

        if (headers != other.headers) return false
        if (name != other.name) return false
        if (filename != other.filename) return false
        if (contentType != other.contentType) return false
        if (contentDisposition != other.contentDisposition) return false
        if (!body.contentEquals(other.body)) return false
        if (isFile != other.isFile) return false
        if (isBinary != other.isBinary) return false
        if (textValue != other.textValue) return false
        if (isTruncated != other.isTruncated) return false

        return true
    }

    override fun hashCode(): Int {
        var result = headers.hashCode()
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + (filename?.hashCode() ?: 0)
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + (contentDisposition?.hashCode() ?: 0)
        result = 31 * result + body.contentHashCode()
        result = 31 * result + isFile.hashCode()
        result = 31 * result + isBinary.hashCode()
        result = 31 * result + (textValue?.hashCode() ?: 0)
        result = 31 * result + isTruncated.hashCode()
        return result
    }
}
