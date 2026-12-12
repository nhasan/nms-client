package com.nadmm.nms

import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ConfigTest {
    private val required = mapOf("NMS_CLIENT_ID" to "id", "NMS_CLIENT_SECRET" to "secret", "DB_PASSWORD" to "pw")

    @Test
    fun defaults() {
        val config = Config.fromEnvironment(required)
        assertEquals(Config.PRODUCTION_URL, config.baseUrl)
        assertEquals(Duration.ofMinutes(5), config.pollInterval)
        assertEquals(Duration.ofHours(24), config.fullLoadInterval)
    }

    @Test
    fun keepsToNmsLimits() {
        // Production allows a change poll every 3 minutes and a full load a day
        val config = Config.fromEnvironment(required + mapOf("NMS_POLL_MINUTES" to "1", "NMS_FULL_LOAD_HOURS" to "6"))
        assertEquals(Duration.ofMinutes(3), config.pollInterval)
        assertEquals(Duration.ofHours(24), config.fullLoadInterval)
    }

    @Test
    fun staging() {
        val config = Config.fromEnvironment(required + ("NMS_BASE_URL" to Config.STAGING_URL + "/"))
        assertEquals("https://api-staging.cgifederal-aim.com", config.baseUrl)
    }

    @Test
    fun skipLocations() {
        assertEquals(emptySet(), Config.fromEnvironment(required).skipLocations)
        val config = Config.fromEnvironment(required + ("NMS_SKIP_LOCATIONS" to "jfk, PHX,,KZAB "))
        assertEquals(setOf("JFK", "PHX", "KZAB"), config.skipLocations)
    }

    @Test
    fun logging() {
        val defaults = Config.fromEnvironment(required)
        assertEquals("INFO", defaults.logLevel)
        assertNull(defaults.logDir)
        val config = Config.fromEnvironment(required + mapOf("NMS_LOG_LEVEL" to " debug", "NMS_LOG_DIR" to "/app/logs"))
        assertEquals("DEBUG", config.logLevel)
        assertEquals(Path.of("/app/logs"), config.logDir)
        assertFailsWith<IllegalStateException> {
            Config.fromEnvironment(required + ("NMS_LOG_LEVEL" to "verbose"))
        }
    }
}
