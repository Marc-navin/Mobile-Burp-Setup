package com.example.basicbrowser.proxy.intercept

import android.util.Log
import com.example.basicbrowser.filter.data.TrafficFilterRepository
import com.example.basicbrowser.filter.engine.TrafficFilterEngine
import com.example.basicbrowser.filter.model.InterceptFilterSettings
import com.example.basicbrowser.scope.data.ScopeRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Coordinates HTTP and HTTPS request and response interception.
 *
 * When enabled, incoming HTTP/HTTPS requests (and designated upstream responses)
 * are paused before being forwarded. Users can inspect, edit, forward, or drop them.
 *
 * Designed with mobile resource constraints in mind:
 * - Hard maximum of [DEFAULT_MAX_PAUSED] simultaneously paused items.
 * - Configurable timeout [DEFAULT_TIMEOUT_SECONDS] (default 60s).
 * - Safe overload behavior: when full, items pass through without deadlocking.
 * - Clean resource release on drop, timeout, or shutdown.
 */
class InterceptManager internal constructor(
    var maxPaused: Int = DEFAULT_MAX_PAUSED,
    var timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    private val scopeRepositoryProvider: () -> ScopeRepository = { ScopeRepository.getInstance() },
    private val filterRepositoryProvider: () -> TrafficFilterRepository = { TrafficFilterRepository.getInstance() }
) {

    private val _isInterceptEnabled = MutableStateFlow(false)
    val isInterceptEnabled: StateFlow<Boolean> = _isInterceptEnabled.asStateFlow()

    private val _pausedRequests = MutableStateFlow<List<InterceptedRequest>>(emptyList())
    val pausedRequests: StateFlow<List<InterceptedRequest>> = _pausedRequests.asStateFlow()

    private val _pausedResponses = MutableStateFlow<List<InterceptedResponse>>(emptyList())
    val pausedResponses: StateFlow<List<InterceptedResponse>> = _pausedResponses.asStateFlow()

    private val pausedList = ArrayList<InterceptedRequest>()
    private val pausedResponseList = ArrayList<InterceptedResponse>()

    val filterSettings: StateFlow<InterceptFilterSettings>
        get() = filterRepositoryProvider().interceptFilterSettings

    fun updateFilterSettings(settings: InterceptFilterSettings) {
        filterRepositoryProvider().updateInterceptFilter(settings)
    }

    /**
     * Enables or disables intercept mode. When disabling, any currently paused
     * requests and responses are released/forwarded so proxy worker threads do not hang.
     */
    @Synchronized
    fun setEnabled(enabled: Boolean) {
        if (_isInterceptEnabled.value != enabled) {
            _isInterceptEnabled.value = enabled
            Log.i(TAG, "Intercept mode toggled: $enabled")
            if (!enabled) {
                forwardAll()
            }
        }
    }

    /**
     * Checks if interception is enabled.
     */
    fun isEnabled(): Boolean = _isInterceptEnabled.value

    /**
     * Pauses a request if intercept mode is enabled and queue capacity permits.
     * Blocks the calling proxy worker thread until the user takes action, timeout expires,
     * or the manager is shut down.
     */
    fun interceptOrPass(
        id: String,
        request: HttpRequestData,
        isHttps: Boolean,
        hostname: String
    ): InterceptAction {
        if (!isEnabled()) {
            return InterceptAction.Forward(request)
        }

        // Check Target Scope and Intercept Traffic Filters
        val scopeRepo = scopeRepositoryProvider()
        val currentFilters = filterRepositoryProvider().interceptFilterSettings.value
        if (!TrafficFilterEngine.shouldInterceptRequest(request, isHttps, hostname, scopeRepo, currentFilters)) {
            Log.d(TAG, "Request [$id] ${request.method} ${request.url} bypassed interception (scope/filters)")
            return InterceptAction.Forward(request)
        }

        val intercepted: InterceptedRequest
        synchronized(this) {
            if (pausedList.size + pausedResponseList.size >= maxPaused) {
                Log.w(TAG, "Intercept queue full (${pausedList.size + pausedResponseList.size}/$maxPaused) — passing through request to $hostname")
                return InterceptAction.Forward(request)
            }

            intercepted = InterceptedRequest(
                id = id,
                originalRequest = request,
                isHttps = isHttps,
                hostname = hostname,
                timeoutSeconds = timeoutSeconds
            )
            pausedList.add(intercepted)
            _pausedRequests.value = pausedList.toList()
            Log.i(TAG, "Paused request [${intercepted.id}] ${request.method} ${request.url} (queue: ${pausedList.size + pausedResponseList.size})")
        }

        return try {
            val action = intercepted.future.get(timeoutSeconds, TimeUnit.SECONDS)
            removePaused(intercepted.id)
            action
        } catch (_: TimeoutException) {
            Log.w(TAG, "Paused request [${intercepted.id}] timed out after ${timeoutSeconds}s — auto-forwarding")
            removePaused(intercepted.id)
            InterceptAction.Forward(request)
        } catch (_: Exception) {
            removePaused(intercepted.id)
            InterceptAction.Forward(request)
        }
    }

    /**
     * Pauses an upstream response if queue capacity permits.
     * Blocks the calling proxy worker thread until the user takes action, timeout expires,
     * or the manager is shut down.
     */
    fun interceptResponseOrPass(
        id: String,
        response: HttpResponseData,
        requestUrl: String,
        requestMethod: String,
        isHttps: Boolean,
        hostname: String
    ): ResponseInterceptAction {
        if (!isEnabled()) {
            return ResponseInterceptAction.Forward(response)
        }

        val intercepted: InterceptedResponse
        synchronized(this) {
            if (pausedList.size + pausedResponseList.size >= maxPaused) {
                Log.w(TAG, "Intercept queue full (${pausedList.size + pausedResponseList.size}/$maxPaused) — passing through response from $hostname")
                return ResponseInterceptAction.Forward(response)
            }

            intercepted = InterceptedResponse(
                id = id,
                requestId = id,
                originalResponse = response,
                requestUrl = requestUrl,
                requestMethod = requestMethod,
                isHttps = isHttps,
                hostname = hostname,
                timeoutSeconds = timeoutSeconds
            )
            pausedResponseList.add(intercepted)
            _pausedResponses.value = pausedResponseList.toList()
            Log.i(TAG, "Paused response [${intercepted.id}] ${response.statusCode} for $requestMethod $requestUrl (queue: ${pausedList.size + pausedResponseList.size})")
        }

        return try {
            val action = intercepted.future.get(timeoutSeconds, TimeUnit.SECONDS)
            removePausedResponse(intercepted.id)
            action
        } catch (_: TimeoutException) {
            Log.w(TAG, "Paused response [${intercepted.id}] timed out after ${timeoutSeconds}s — auto-forwarding")
            removePausedResponse(intercepted.id)
            ResponseInterceptAction.Forward(response)
        } catch (_: Exception) {
            removePausedResponse(intercepted.id)
            ResponseInterceptAction.Forward(response)
        }
    }

    /**
     * Forwards an intercepted request, optionally with user modifications and response-interception flag.
     * Normalizes framing headers (Content-Length / Transfer-Encoding) safely.
     */
    @Synchronized
    fun forward(requestId: String, editedRequest: HttpRequestData? = null, interceptResponse: Boolean = false) {
        val item = pausedList.find { it.id == requestId }
        if (item != null) {
            val finalRequest = if (editedRequest != null) {
                normalizeFramingHeaders(editedRequest)
            } else {
                item.originalRequest
            }
            item.future.complete(InterceptAction.Forward(finalRequest, interceptResponse = interceptResponse))
            removePaused(requestId)
            Log.i(TAG, "Forwarded request [$requestId] ${finalRequest.method} ${finalRequest.url} (interceptResponse=$interceptResponse)")
        }
    }

    /**
     * Forwards an intercepted response, optionally with user modifications.
     * Normalizes framing headers safely.
     */
    @Synchronized
    fun forwardResponse(responseId: String, editedResponse: HttpResponseData? = null) {
        val item = pausedResponseList.find { it.id == responseId }
        if (item != null) {
            val finalResponse = if (editedResponse != null) {
                normalizeResponseFramingHeaders(editedResponse, item.requestMethod)
            } else {
                item.originalResponse
            }
            item.future.complete(ResponseInterceptAction.Forward(finalResponse))
            removePausedResponse(responseId)
            Log.i(TAG, "Forwarded response [$responseId] ${finalResponse.statusCode} for ${item.requestMethod} ${item.requestUrl}")
        }
    }

    /**
     * Drops an intercepted request or response explicitly.
     */
    @Synchronized
    fun drop(id: String) {
        val reqItem = pausedList.find { it.id == id }
        if (reqItem != null) {
            reqItem.future.complete(InterceptAction.Drop)
            removePaused(id)
            Log.i(TAG, "Dropped request [$id] ${reqItem.originalRequest.method} ${reqItem.originalRequest.url}")
            return
        }

        val resItem = pausedResponseList.find { it.id == id }
        if (resItem != null) {
            resItem.future.complete(ResponseInterceptAction.Drop)
            removePausedResponse(id)
            Log.i(TAG, "Dropped response [$id] ${resItem.originalResponse.statusCode} for ${resItem.requestMethod} ${resItem.requestUrl}")
        }
    }

    /**
     * Drops an intercepted response explicitly.
     */
    @Synchronized
    fun dropResponse(responseId: String) {
        val item = pausedResponseList.find { it.id == responseId }
        if (item != null) {
            item.future.complete(ResponseInterceptAction.Drop)
            removePausedResponse(responseId)
            Log.i(TAG, "Dropped response [$responseId] ${item.originalResponse.statusCode} for ${item.requestMethod} ${item.requestUrl}")
        }
    }

    /**
     * Forwards all currently paused requests and responses unchanged and unblocks worker threads.
     */
    @Synchronized
    fun forwardAll() {
        val currentReq = ArrayList(pausedList)
        for (item in currentReq) {
            item.future.complete(InterceptAction.Forward(item.originalRequest))
        }
        pausedList.clear()
        _pausedRequests.value = emptyList()

        val currentRes = ArrayList(pausedResponseList)
        for (item in currentRes) {
            item.future.complete(ResponseInterceptAction.Forward(item.originalResponse))
        }
        pausedResponseList.clear()
        _pausedResponses.value = emptyList()

        Log.i(TAG, "Forwarded all paused requests (${currentReq.size}) and responses (${currentRes.size})")
    }

    /**
     * Drops all currently paused requests and responses and unblocks worker threads.
     */
    @Synchronized
    fun dropAll() {
        val currentReq = ArrayList(pausedList)
        for (item in currentReq) {
            item.future.complete(InterceptAction.Drop)
        }
        pausedList.clear()
        _pausedRequests.value = emptyList()

        val currentRes = ArrayList(pausedResponseList)
        for (item in currentRes) {
            item.future.complete(ResponseInterceptAction.Drop)
        }
        pausedResponseList.clear()
        _pausedResponses.value = emptyList()

        Log.i(TAG, "Dropped all paused requests (${currentReq.size}) and responses (${currentRes.size})")
    }

    /**
     * Releases all paused items upon app shutdown or proxy stop.
     */
    @Synchronized
    fun releaseAll(reason: String = "shutdown") {
        Log.i(TAG, "Releasing all paused items (reason: $reason)")
        forwardAll()
    }

    @Synchronized
    fun getPausedRequest(id: String): InterceptedRequest? {
        return pausedList.find { it.id == id }
    }

    @Synchronized
    fun getPausedResponse(id: String): InterceptedResponse? {
        return pausedResponseList.find { it.id == id }
    }

    @Synchronized
    fun getPausedCount(): Int = pausedList.size + pausedResponseList.size

    @Synchronized
    private fun removePaused(id: String) {
        val removed = pausedList.removeAll { it.id == id }
        if (removed) {
            _pausedRequests.value = pausedList.toList()
        }
    }

    @Synchronized
    private fun removePausedResponse(id: String) {
        val removed = pausedResponseList.removeAll { it.id == id }
        if (removed) {
            _pausedResponses.value = pausedResponseList.toList()
        }
    }

    companion object {
        private const val TAG = "InterceptManager"
        const val DEFAULT_MAX_PAUSED = 10
        const val DEFAULT_TIMEOUT_SECONDS = 60L

        @Volatile
        private var instance: InterceptManager? = null

        fun getInstance(): InterceptManager {
            return instance ?: synchronized(this) {
                instance ?: InterceptManager().also { instance = it }
            }
        }

        fun resetInstance() {
            synchronized(this) {
                instance?.releaseAll("reset")
                instance = null
            }
        }

        /**
         * Normalizes HTTP/1.1 framing headers after request line, headers, or body edits.
         * Ensures Content-Length matches the actual body size and removes conflicting
         * Transfer-Encoding headers to prevent request smuggling / connection desync.
         */
        fun normalizeFramingHeaders(request: HttpRequestData): HttpRequestData {
            val body = request.body
            val sanitized = request.headers.filterNot { header ->
                header.startsWith("Content-Length:", ignoreCase = true) ||
                header.startsWith("Transfer-Encoding:", ignoreCase = true) ||
                header.startsWith("Trailer:", ignoreCase = true)
            }.toMutableList()

            if (body != null && body.isNotEmpty()) {
                sanitized.add("Content-Length: ${body.size}")
            } else {
                val isBodyMethod = request.method.equals("POST", ignoreCase = true) ||
                    request.method.equals("PUT", ignoreCase = true) ||
                    request.method.equals("PATCH", ignoreCase = true)
                if (isBodyMethod) {
                    sanitized.add("Content-Length: 0")
                }
            }

            return request.copy(headers = sanitized)
        }

        /**
         * Normalizes HTTP/1.1 response framing headers after status line, headers, or body edits.
         * Strips stale Content-Length and Transfer-Encoding headers.
         * Recomputes Content-Length: ${body.size} for responses with a body,
         * while respecting no-body semantics for 204, 304, and HEAD requests.
         */
        fun normalizeResponseFramingHeaders(response: HttpResponseData, originalMethod: String): HttpResponseData {
            val isHead = originalMethod.equals("HEAD", ignoreCase = true)
            val is204 = response.statusCode == 204
            val is304 = response.statusCode == 304
            val is1xx = response.statusCode in 100..199
            val is205 = response.statusCode == 205
            val isNoBody = isHead || is204 || is205 || is304 || is1xx
            val body = response.body

            val hasContentLength = response.headers.any { it.startsWith("Content-Length:", ignoreCase = true) }
            val stripTe = if (isHead || is304) hasContentLength else true

            val sanitized = response.headers.filterNot { header ->
                (stripTe && header.startsWith("Transfer-Encoding:", ignoreCase = true)) ||
                (stripTe && header.startsWith("Trailer:", ignoreCase = true)) ||
                // 204 and 1xx must never have Content-Length; 205 is normalized to zero length.
                (is204 && header.startsWith("Content-Length:", ignoreCase = true)) ||
                (is205 && header.startsWith("Content-Length:", ignoreCase = true)) ||
                (is1xx && header.startsWith("Content-Length:", ignoreCase = true)) ||
                // Standard responses have Content-Length stripped so it can be recomputed from actual body size
                (!isNoBody && header.startsWith("Content-Length:", ignoreCase = true))
            }.toMutableList()

            if (is205) {
                // A persistent 205 response must explicitly frame its empty body.
                sanitized.add("Content-Length: 0")
            } else if (!isNoBody) {
                if (body != null && body.isNotEmpty()) {
                    sanitized.add("Content-Length: ${body.size}")
                } else {
                    sanitized.add("Content-Length: 0")
                }
            }

            return response.copy(headers = sanitized, body = if (isNoBody) null else response.body)
        }
    }
}
