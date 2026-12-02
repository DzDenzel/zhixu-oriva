package com.oriva.app.api

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class ApiErrorsAndOwnershipTest {
    private class MemoryStore : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            transform(data.value).also { data.value = it }
    }

    @After
    fun resetConnection() = runBlocking {
        ConnectionStore.restore(MemoryStore())
    }

    @Test
    fun networkExceptionsMapToHonestReachabilityMessage() {
        val networkExceptions = listOf(
            SocketTimeoutException("timeout"),
            ConnectException("Connection refused"),
            UnknownHostException("host"),
            SSLException("handshake"),
            IOException("broken pipe"),
            RuntimeException("wrapped", SocketTimeoutException("inner")),
        )
        networkExceptions.forEach { error ->
            val msg = classifyAuthError(error)
            assertTrue("Expected network message for ${error.javaClass.simpleName}, got $msg", msg.contains("无法连接服务器"))
        }
    }

    @Test
    fun httpExceptionsDifferentiateServerJsonAuthAndServerErrors() {
        val json401 = HttpException(
            Response.error<Any>(
                401,
                """{"code":401,"message":"密码不正确，请核对后重试"}""".toResponseBody("application/json".toMediaType()),
            ),
        )
        assertEquals("密码不正确，请核对后重试", classifyAuthError(json401))

        val plain401 = HttpException(
            Response.error<Any>(401, "".toResponseBody("text/plain".toMediaType())),
        )
        assertEquals("账号或密码错误", classifyAuthError(plain401))

        val plain403 = HttpException(
            Response.error<Any>(403, "Forbidden".toResponseBody("text/plain".toMediaType())),
        )
        assertEquals("账号或密码错误", classifyAuthError(plain403))

        val plain502 = HttpException(
            Response.error<Any>(502, "Bad Gateway".toResponseBody("text/plain".toMediaType())),
        )
        assertEquals("服务器异常（HTTP 502），请稍后重试", classifyAuthError(plain502))
    }

    @Test
    fun hostApplicationOwnsNormalizesCaseWhitespaceAndQaVariants() {
        HostApplication.packageName = "com.oriva.app"
        assertTrue(HostApplication.owns("com.oriva.app"))
        assertTrue(HostApplication.owns(" COM.ORIVA.APP "))
        assertTrue(HostApplication.owns("com.oriva.req044.qa"))
        assertTrue(HostApplication.owns("com.oriva.app.qa"))
        assertTrue(HostApplication.owns("com.oriva.app.debug"))
        assertTrue(HostApplication.owns("com.planlock.app"))
        assertTrue(HostApplication.owns(" COM.PLANLOCK.APP "))
        assertTrue(HostApplication.owns("com.planlock.req044.qa"))
        assertTrue(HostApplication.owns("com.planlock.app.qa"))
        assertFalse(HostApplication.owns(null))
        assertFalse(HostApplication.owns("  "))
        assertFalse(HostApplication.owns("com.tencent.mm"))
        assertFalse(HostApplication.owns("com.oriva.other"))
    }

    @Test
    fun connectionReachabilityResetsWhenServerUrlChanges() = runBlocking {
        val store = MemoryStore()
        val cfgA = ConnectionConfig.parseUserInput("http://192.168.1.5:18080")
        val cfgB = ConnectionConfig.parseUserInput("http://192.168.1.6:18080")
        TokenStore.changeConnection(store, cfgA)
        assertNull(ConnectionStore.reachabilityFor(cfgA.apiBaseUrl))

        ConnectionStore.publishReachability(cfgA.apiBaseUrl, reachable = false, checkedAtMs = 100L)
        assertEquals(false, ConnectionStore.reachabilityFor(cfgA.apiBaseUrl))

        // Publishing for a stale/unrelated URL is ignored
        ConnectionStore.publishReachability(cfgB.apiBaseUrl, reachable = true, checkedAtMs = 200L)
        assertEquals(false, ConnectionStore.reachabilityFor(cfgA.apiBaseUrl))

        // Switching to a different server resets reachability back to null
        TokenStore.changeConnection(store, cfgB)
        assertNull(ConnectionStore.reachabilityFor(cfgB.apiBaseUrl))
    }
}
