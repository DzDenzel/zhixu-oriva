package com.planlock.app.api

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Classifies network, HTTP, and serialization errors from login/auth requests into honest,
 * user-actionable Chinese messages without leaking credentials or stack traces.
 */
fun classifyAuthError(error: Throwable): String {
    val cause = generateSequence(error) { it.cause }
        .take(5)
        .firstOrNull {
            it is HttpException ||
                it is SocketTimeoutException ||
                it is ConnectException ||
                it is UnknownHostException ||
                it is SSLException ||
                it is IOException
        } ?: error

    return when (cause) {
        is HttpException -> {
            val body = runCatching { cause.response()?.errorBody()?.string() }.getOrNull()
            classifyHttpStatusError(cause.code(), body)
        }
        is SocketTimeoutException,
        is ConnectException,
        is UnknownHostException,
        is SSLException,
        is IOException,
        -> NETWORK_UNREACHABLE_LOGIN_ERROR
        else -> "登录失败，请稍后重试"
    }
}

internal fun classifyHttpStatusError(code: Int, rawErrorBody: String?): String {
    val parsedMessage = extractServerErrorMessage(rawErrorBody)
    if (parsedMessage != null) return parsedMessage
    return when {
        code == 401 || code == 403 -> "账号或密码错误"
        code in 500..599 -> "服务器异常（HTTP $code），请稍后重试"
        else -> "请求失败（HTTP $code），请稍后重试"
    }
}

internal fun extractServerErrorMessage(rawErrorBody: String?): String? {
    val body = rawErrorBody?.trim()?.takeIf { it.isNotEmpty() && it.length <= 8_192 } ?: return null
    val msg = runCatching {
        Json.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()?.trim() ?: return null
    return msg.takeIf { it.isNotEmpty() && it.length <= 120 && it.none(Char::isISOControl) }
}

internal const val NETWORK_UNREACHABLE_LOGIN_ERROR =
    "无法连接服务器（网络超时或未在同一局域网），请检查网络与服务器地址"
