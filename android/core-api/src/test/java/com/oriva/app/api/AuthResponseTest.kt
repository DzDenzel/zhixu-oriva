package com.oriva.app.api

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class AuthResponseTest {
    @Test fun protectedResponsesRejectButPublicLoginFailureAndStaleResponsesDoNot() = runBlocking {
        val data = MutableStateFlow(emptyPreferences())
        val store = object : DataStore<Preferences> {
            override val data = data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        }
        importTestConnection(store)
        TokenStore.save(store, AuthSession("response-test-token", 42, 8, signedIn = true))
        fun response(path: String, status: Int, body: String, token: String = "response-test-token", isPost: Boolean = false) {
            val builder = Request.Builder().url("https://example.invalid/api/v1/$path")
                .header("Authorization", "Bearer $token")
            if (isPost) builder.post("{}".toRequestBody("application/json".toMediaType()))
            val request = builder.build()
            val result = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                .message("test").body(body.toResponseBody()).build()
            result.use {
                observeAuthResponse(request, it)
                assertEquals(body, it.body!!.string()) // Observation must not consume the Retrofit body.
            }
        }
        response("records/today", 200, "{\"code\":1001}")
        assertEquals(AuthValidity.REJECTED, TokenStore.state.value.validity)
        response("auth/login", 200, "{\"code\":0}", isPost = true)
        assertEquals(AuthValidity.REJECTED, TokenStore.state.value.validity)
        response("records/today", 200, "{\"code\":0}")
        assertEquals(AuthValidity.VALID, TokenStore.state.value.validity)
        response("auth/login", 401, "{\"code\":1001}", isPost = true)
        response("auth/device", 401, "{\"code\":1001}", isPost = true)
        response("me/backup-password/reset", 401, "{\"code\":1001}", isPost = true)
        response("records/today", 401, "", "old-token")
        response("records/today", 503, "unavailable")
        assertEquals(AuthValidity.VALID, TokenStore.state.value.validity)
        response("records/today", 401, "")
        assertEquals(AuthValidity.REJECTED, TokenStore.state.value.validity)
        TokenStore.save(store, AuthSession("account-b", 99, 9, signedIn = true))
        assertEquals("Bearer account-b", authorizedRequest(Request.Builder().url("https://example.invalid/api/v1/plans").build()).header("Authorization"))
        assertEquals(99L, TokenStore.localDataUserId)
        assertEquals(
            "Bearer account-b",
            authorizedRequest(
                Request.Builder().url("https://example.invalid/api/v1/auth/login")
                    .post("{}".toRequestBody("application/json".toMediaType())).build()
            ).header("Authorization"),
        )

        // Finding #3: provisional session blocks sync/mutation HTTP requests (including POST plugins/cache/sync)
        // while permitting public POST auth and GET identity/me routes across custom base paths!
        val customConfig = ConnectionConfig(
            instanceLabel = "Custom",
            apiBaseUrl = "https://example.invalid/custom/api/",
            pluginsCatalogUrl = "https://example.invalid/custom/api/plugins/catalog/",
            lanAllowed = false,
        )
        TokenStore.changeConnection(store, customConfig)
        TokenStore.save(store, AuthSession("prov-token", 99, 9, signedIn = true), provisional = true)
        assertTrue(runCatching {
            authorizedRequest(Request.Builder().url("https://example.invalid/custom/api/sync/push").build())
        }.exceptionOrNull() is java.io.IOException)
        assertTrue(runCatching {
            authorizedRequest(
                Request.Builder().url("https://example.invalid/custom/api/plugins/cache/sync")
                    .post("{}".toRequestBody("application/json".toMediaType())).build()
            )
        }.exceptionOrNull() is java.io.IOException)
        assertTrue(runCatching {
            authorizedRequest(
                Request.Builder().url("https://example.invalid/api/v1/plugins/cache/sync")
                    .post("{}".toRequestBody("application/json".toMediaType())).build()
            )
        }.exceptionOrNull() is java.io.IOException)
        assertTrue(runCatching {
            authorizedRequest(
                Request.Builder().url("https://example.invalid/custom/api/instance/identity")
                    .post("{}".toRequestBody("application/json".toMediaType())).build()
            )
        }.exceptionOrNull() is java.io.IOException)
        assertEquals(
            "Bearer prov-token",
            authorizedRequest(Request.Builder().url("https://example.invalid/custom/api/instance/identity?nonce=abc").build()).header("Authorization"),
        )
        assertEquals(
            "Bearer prov-token",
            authorizedRequest(Request.Builder().url("https://example.invalid/custom/api/me").build()).header("Authorization"),
        )
        assertNull(
            authorizedRequest(
                Request.Builder().url("https://example.invalid/custom/api/auth/login")
                    .post("{}".toRequestBody("application/json".toMediaType())).build()
            ).header("Authorization"),
        )
        TokenStore.clearProvisionalSession(store)
    }
}
