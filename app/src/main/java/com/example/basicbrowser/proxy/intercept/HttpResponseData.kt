package com.example.basicbrowser.proxy.intercept

data class HttpResponseData(
    val httpVersion: String = "HTTP/1.1",
    val statusCode: Int,
    val reasonPhrase: String,
    val headers: List<String>,
    val body: ByteArray? = null,
    val isBodyTruncated: Boolean = false,
    val contentEncoding: String? = null,
    val isBodyDecoded: Boolean = false,
    val decodingError: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as HttpResponseData

        if (httpVersion != other.httpVersion) return false
        if (statusCode != other.statusCode) return false
        if (reasonPhrase != other.reasonPhrase) return false
        if (headers != other.headers) return false
        if (body != null) {
            if (other.body == null) return false
            if (!body.contentEquals(other.body)) return false
        } else if (other.body != null) return false
        if (isBodyTruncated != other.isBodyTruncated) return false
        if (contentEncoding != other.contentEncoding) return false
        if (isBodyDecoded != other.isBodyDecoded) return false
        if (decodingError != other.decodingError) return false

        return true
    }

    override fun hashCode(): Int {
        var result = httpVersion.hashCode()
        result = 31 * result + statusCode.hashCode()
        result = 31 * result + reasonPhrase.hashCode()
        result = 31 * result + headers.hashCode()
        result = 31 * result + (body?.contentHashCode() ?: 0)
        result = 31 * result + isBodyTruncated.hashCode()
        result = 31 * result + (contentEncoding?.hashCode() ?: 0)
        result = 31 * result + isBodyDecoded.hashCode()
        result = 31 * result + (decodingError?.hashCode() ?: 0)
        return result
    }
}
