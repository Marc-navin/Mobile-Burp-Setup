package com.example.basicbrowser.proxy.intercept

sealed class ResponseInterceptAction {
    data class Forward(val response: HttpResponseData) : ResponseInterceptAction()
    object Drop : ResponseInterceptAction()
}
