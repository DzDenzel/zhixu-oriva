package com.planlock.app.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ConnectionProbeTest {
    @Test
    fun parsesHealthInstanceLabelAndDeploymentFlags() {
        val result = ConnectionProbe.parseHealth(
            """{"status":"UP","version":"2.4.0","initialized":true,"instanceLabel":"  书房空间  ","deploymentEnabled":true}"""
        )
        assertTrue(result.reachable)
        assertTrue(result.healthy)
        assertEquals("书房空间", result.instanceLabel)
        assertEquals(true, result.initialized)
        assertEquals(true, result.deploymentEnabled)
    }

    @Test
    fun probeHealthRejectsControlLabelAndDegradesSafelyOnFailure() {
        val config = ConnectionConfig.parseUserInput("http://192.168.1.5:18080")
        val withBadLabel = ConnectionProbe.probeHealth(config) { _, url ->
            assertEquals("http://192.168.1.5:18080/api/v1/health", url)
            """{"status":"UP","initialized":true,"instanceLabel":"bad\nlabel"}""".toByteArray()
        }
        assertTrue(withBadLabel.reachable)
        assertNull(withBadLabel.instanceLabel)

        val offline = ConnectionProbe.probeHealth(config) { _, _ -> throw IOException("unreachable") }
        assertFalse(offline.reachable)
        assertFalse(offline.healthy)
        assertNull(offline.instanceLabel)
    }
}
