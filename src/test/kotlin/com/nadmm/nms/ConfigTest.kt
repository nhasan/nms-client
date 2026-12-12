/*
 * FlightIntel for Pilots
 *
 * Copyright 2026 Nadeem Hasan <nhasan@nadmm.com>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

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
        assertEquals(14, defaults.logKeepDays)
        assertEquals(7, Config.fromEnvironment(required + ("NMS_LOG_KEEP_DAYS" to "7")).logKeepDays)
        assertEquals(1, Config.fromEnvironment(required + ("NMS_LOG_KEEP_DAYS" to "0")).logKeepDays)
        assertFailsWith<IllegalStateException> {
            Config.fromEnvironment(required + ("NMS_LOG_LEVEL" to "verbose"))
        }
    }
}
