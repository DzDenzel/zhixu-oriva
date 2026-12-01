package com.planlock.app.api

import com.planlock.core.api.BuildConfig
import org.junit.Assert.*
import org.junit.Test

class ConnectionConfigTest {
    private val valid = """{"version":1,"instanceLabel":"我的后端","apiBaseUrl":"https://example.org/api/v1/","pluginsCatalogUrl":"https://plugins.example.org/catalog/","lanAllowed":false}"""

    @Test fun roundTripAndIndependentCatalog() {
        val config = ConnectionConfig.decode(valid)
        assertEquals("https://example.org/api/v1/", config.instanceId)
        assertEquals("https://plugins.example.org/catalog/official", config.catalogUrl("official"))
        assertEquals(config, ConnectionConfig.decode(config.encode()))
        assertEquals(config.instanceId, config.copy(instanceLabel = "新名称").instanceId)
    }

    @Test fun rejectsSecretsUnknownVersionsAndUrlCredentialsWithoutEchoingInput() {
        listOf(
            valid.replace("\"version\":1", "\"version\":2"),
            valid.dropLast(1) + ",\"secret\":\"DO_NOT_ECHO\"}",
            valid.replace("https://example.org", "https://" + "user:DO_NOT_ECHO@example.org"),
            valid.replace("api/v1/", "api/v1/?token=DO_NOT_ECHO"),
            valid.replace("https://example.org", "ftp://example.org"),
            valid.replace("\"lanAllowed\":false", "\"lanAllowed\":\"false\""),
            valid.replace("\"version\":1", "\"version\":\"1\""),
            valid.replace("\"instanceLabel\":\"我的后端\"", "\"instanceLabel\":\"\""),
            valid.replace("https://example.org", "http://example.org"),
        ).forEach { raw ->
            try { ConnectionConfig.decode(raw); fail("Invalid configuration accepted") }
            catch (e: IllegalArgumentException) { assertFalse(e.message.orEmpty().contains("DO_NOT_ECHO")) }
        }
    }

    @Test fun privateAddressRequiresExplicitLanPermissionAndPublicHttpIsNeverAllowed() {
        val privateConfig = valid.replace("https://example.org", "http://192.168.1.5:8080")
        try { ConnectionConfig.decode(privateConfig); fail("LAN permission required") } catch (_: IllegalArgumentException) { }
        val lan = ConnectionConfig.decode(privateConfig.replace("\"lanAllowed\":false", "\"lanAllowed\":true"))
        assertTrue(lan.lanAllowed)
        try { ConnectionConfig.decode(valid.replace("https://example.org", "http://example.org").replace("false", "true")); fail("Public cleartext accepted") }
        catch (_: IllegalArgumentException) { }
        if (BuildConfig.BUILD_TYPE == "release") {
            assertEquals("", BuildConfig.API_BASE_URL)
            assertNull(ConnectionConfig.initial)
        } else {
            assertEquals(BuildConfig.API_BASE_URL, ConnectionConfig.initial?.apiBaseUrl)
        }
    }

    @Test fun parsesPlainUrlsAndDeepLinksWithLanAndHttpsGuards() {
        val lanPlain = ConnectionConfig.parseUserInput("192.168.1.5:18080")
        assertEquals("http://192.168.1.5:18080/api/v1/", lanPlain.apiBaseUrl)
        assertEquals("http://192.168.1.5:18080/api/v1/plugins/catalog/", lanPlain.pluginsCatalogUrl)
        assertTrue(lanPlain.lanAllowed)
        assertEquals("我的知序", lanPlain.instanceLabel)

        val lanWithScheme = ConnectionConfig.decode("http://192.168.1.5:18080/api/v1")
        assertEquals("http://192.168.1.5:18080/api/v1/", lanWithScheme.apiBaseUrl)
        assertTrue(lanWithScheme.lanAllowed)

        val publicDomain = ConnectionConfig.parseUserInput("oriva.example.com")
        assertEquals("https://oriva.example.com/api/v1/", publicDomain.apiBaseUrl)
        assertEquals("https://oriva.example.com/api/v1/plugins/catalog/", publicDomain.pluginsCatalogUrl)
        assertFalse(publicDomain.lanAllowed)

        val publicHttps = ConnectionConfig.decode("https://oriva.example.com/api/v1/")
        assertEquals("https://oriva.example.com/api/v1/", publicHttps.apiBaseUrl)
        assertFalse(publicHttps.lanAllowed)

        val deepLink = ConnectionConfig.parseUserInput(
            "oriva://connect?url=http%3A%2F%2F192.168.1.5%3A18080&name=%E5%B0%8F%E5%AE%B6%E7%A9%BA%E9%97%B4"
        )
        assertEquals("小家空间", deepLink.instanceLabel)
        assertEquals("http://192.168.1.5:18080/api/v1/", deepLink.apiBaseUrl)
        assertEquals("http://192.168.1.5:18080/api/v1/plugins/catalog/", deepLink.pluginsCatalogUrl)
        assertTrue(deepLink.lanAllowed)

        val aliasDeepLink = ConnectionConfig.decode("oriva://connect?u=https%3A%2F%2Foriva.example.com&n=Cloud")
        assertEquals("Cloud", aliasDeepLink.instanceLabel)
        assertEquals("https://oriva.example.com/api/v1/", aliasDeepLink.apiBaseUrl)
        assertFalse(aliasDeepLink.lanAllowed)

        listOf(
            "http://oriva.example.com",
            "http://8.8.8.8",
            "https://" + "user:DO_NOT_ECHO@oriva.example.com",
            "https://oriva.example.com/?token=DO_NOT_ECHO",
            "oriva://connect?url=http%3A%2F%2Foriva.example.com",
            "oriva://connect?url=https%3A%2F%2Foriva.example.com&token=DO_NOT_ECHO",
            "oriva://other?url=https%3A%2F%2Foriva.example.com",
            "javascript:alert(1)",
            "",
        ).forEach { bad ->
            try {
                ConnectionConfig.parseUserInput(bad)
                fail("Accepted invalid input: $bad")
            } catch (e: IllegalArgumentException) {
                assertFalse(e.message.orEmpty().contains("DO_NOT_ECHO"))
            }
        }
        assertFalse(isLanHost("8.8.8.8"))
        assertTrue(isLanHost("2130706433"))
    }
}
