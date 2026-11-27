package com.example.basicbrowser.proxy.intercept

import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * Represents a paused HTTP or HTTPS response awaiting user action in Intercept mode.
 */
data class InterceptedResponse(
    val id: String = UUID.randomUUID().toString(),
    val requestId: String,
    val originalResponse: HttpResponseData,
    val requestUrl: String,
    val requestMethod: String,
    val isHttps: Boolean,
    val hostname: String,
    val createdAt: Long = System.currentTimeMillis(),
    val timeoutSeconds: Long = InterceptManager.DEFAULT_TIMEOUT_SECONDS,
    val future: CompletableFuture<ResponseInterceptAction> = CompletableFuture()
)
