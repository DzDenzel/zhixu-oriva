package com.oriva.app.api

import com.oriva.app.api.mock.MockApi
import com.oriva.core.api.BuildConfig
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/**
 * REST 客户端工厂。Debug 可选 mock；Release 构建固定为真实接口。
 */
object ApiClient {

    /** Public origin for non-Retrofit platform resources such as signed plugin catalogs. */
    val baseUrl: String get() = ConnectionStore.state.value.config?.apiBaseUrl ?: ConnectionConfig.default.apiBaseUrl

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    internal val wireJson = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
        explicitNulls = false
    }
    private val json get() = wireJson
    @Volatile private var cached: Pair<ConnectionState, OrivaApi>? = null
    private val activeClients = java.util.Collections.synchronizedSet(
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<OkHttpClient, Boolean>())
    )

    fun cancelAllRequests() {
        val snapshot = synchronized(activeClients) { activeClients.toList() }
        snapshot.forEach { client ->
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.connectionPool.evictAll() }
        }
        synchronized(this) { cached = null }
    }

    private fun bound(config: ConnectionConfig, snapshot: ConnectionState): OrivaApi = synchronized(this) {
        cached?.takeIf { it.first == snapshot }?.second ?: createBound(config, snapshot).also { cached = snapshot to it }
    }

    fun create(useMock: Boolean = BuildConfig.USE_MOCK): OrivaApi {
        if (useMock) {
            return MockApi()
        }
        // Existing screens and process-owned sync keep this façade; each invocation binds a snapshot.
        return java.lang.reflect.Proxy.newProxyInstance(OrivaApi::class.java.classLoader, arrayOf(OrivaApi::class.java)) { proxy, method, args ->
            if (method.declaringClass == Any::class.java) {
                when (method.name) { "toString" -> "RuntimeOrivaApi"; "hashCode" -> System.identityHashCode(proxy); "equals" -> proxy === args?.get(0); else -> null }
            } else {
                val snapshot = ConnectionStore.state.value
                val config = snapshot.config ?: ConnectionConfig.default
                try { method.invoke(bound(config, snapshot), *(args ?: emptyArray())) }
                catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }
            }
        } as OrivaApi
    }

    private fun createBound(config: ConnectionConfig, snapshot: ConnectionState): OrivaApi {
        val logging = HttpLoggingInterceptor().apply {
            level = HttpLoggingInterceptor.Level.BASIC
            redactHeader("Authorization")
        }
        val transport = ConnectionHttp.client(config)
        val client = transport.newBuilder()
            .apply { interceptors().clear() }
            .addInterceptor { chain ->
                if (snapshot.config == null) throw java.io.IOException("仅本地使用，尚未连接后端")
                if (snapshot != ConnectionStore.state.value) throw java.io.IOException("连接已切换，请重试")
                val request = authorizedRequest(chain.request())
                chain.proceed(request).also {
                    if (snapshot != ConnectionStore.state.value) { it.close(); throw java.io.IOException("连接已切换，旧响应已忽略") }
                    observeAuthResponse(request, it)
                }
            }
            .addInterceptor(logging)
            .apply { transport.interceptors.forEach { addInterceptor(it) } }
            .build()
        activeClients += client

        return Retrofit.Builder()
            .baseUrl(config.apiBaseUrl)
            .client(client)
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
            .create(OrivaApi::class.java)
    }
}

internal fun authorizedRequest(request: Request): Request {
    val authState = TokenStore.state.value
    if (authState.ownershipMismatch && !publicAuthRequest(request)) {
        throw java.io.IOException("本机数据属于原账号，网络写入已暂停，请登录原账号")
    }
    if (authState.provisional && !provisionalPermittedRequest(request)) {
        throw java.io.IOException("实例密码学身份校验尚未完成，已阻止同步或数据请求")
    }
    val token = authState.session.token.takeUnless { authState.signedOut }
    return if (token.isNullOrBlank() || request.header("Authorization") != null || (authState.provisional && publicAuthRequest(request))) {
        request
    } else {
        request.newBuilder().header("Authorization", "Bearer $token").build()
    }
}

/** Observe the existing exchange; never retry or consume the response body. */
internal fun observeAuthResponse(request: Request, response: Response) {
    if (publicAuthRequest(request)) return
    val requestToken = request.header("Authorization")?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer ")
    if (requestToken.isNullOrBlank()) return
    val code = try {
        Json.parseToJsonElement(response.peekBody(65_536).string()).jsonObject["code"]?.jsonPrimitive?.intOrNull
    } catch (_: Exception) { null }
    TokenStore.observeResponse(requestToken, response.code, code)
}

private val PUBLIC_AUTH_ROUTES = setOf(
    "auth/device",
    "auth/login",
    "auth/login/challenge",
    "auth/register",
    "auth/code/send",
)

private val PROVISIONAL_GET_ROUTES = setOf(
    "instance/identity",
    "auth/me",
    "me",
)

private fun relativeApiRoute(request: Request): String {
    val requestSegments = request.url.pathSegments.filter { it.isNotEmpty() }
    val configuredBaseSegments = ConnectionStore.state.value.config?.apiBaseUrl
        ?.toHttpUrlOrNull()
        ?.pathSegments
        ?.filter { it.isNotEmpty() }
        .orEmpty()
    val relativeSegments = when {
        configuredBaseSegments.isNotEmpty() &&
            requestSegments.size >= configuredBaseSegments.size &&
            requestSegments.subList(0, configuredBaseSegments.size) == configuredBaseSegments ->
            requestSegments.drop(configuredBaseSegments.size)
        requestSegments.size >= 2 && requestSegments[0] == "api" && requestSegments[1] == "v1" ->
            requestSegments.drop(2)
        else -> requestSegments
    }
    return relativeSegments.joinToString("/")
}

private fun provisionalPermittedRequest(request: Request): Boolean {
    if (publicAuthRequest(request)) return true
    return request.method.equals("GET", ignoreCase = true) && relativeApiRoute(request) in PROVISIONAL_GET_ROUTES
}

private fun publicAuthRequest(request: Request): Boolean {
    if (!request.method.equals("POST", ignoreCase = true)) return false
    return relativeApiRoute(request) in PUBLIC_AUTH_ROUTES
}
