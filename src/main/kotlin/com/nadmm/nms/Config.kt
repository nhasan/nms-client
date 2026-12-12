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

/**
 * Settings, from environment variables so the same image runs anywhere:
 *
 * - `NMS_BASE_URL`: the NMS API host, production by default
 * - `NMS_CLIENT_ID`, `NMS_CLIENT_SECRET`: the FAA-issued API credentials
 * - `NMS_POLL_MINUTES`: how often to ask for changes, 5 by default and at
 *   least 3, as often as NMS production allows
 * - `NMS_FULL_LOAD_HOURS`: how often to reload every NOTAM, 24 by default and
 *   at least 24, as NMS allows
 * - `DB_URL`, `DB_USER`, `DB_PASSWORD`: the Postgres holding the `notams` table
 */
data class Config(
    val baseUrl: String,
    val clientId: String,
    val clientSecret: String,
    val pollInterval: Duration,
    val fullLoadInterval: Duration,
    val dbUrl: String,
    val dbUser: String,
    val dbPassword: String,
    /**
     * Locations, FAA or ICAO, whose NOTAMs are left out, such as staging's
     * test airports, whose NOTAMs aren't real.
     */
    val skipLocations: Set<String> = emptySet(),
    /** TRACE, DEBUG, INFO, WARN or ERROR */
    val logLevel: String = "INFO",
    /** Where to write log files as well as to the console, or null for the console only */
    val logDir: Path? = null,
    /** How many days of rotated log files to keep */
    val logKeepDays: Int = DEFAULT_LOG_KEEP_DAYS,
) {
    override fun toString() =
        "Config(baseUrl=$baseUrl, clientId=${clientId.take(4)}…, pollInterval=$pollInterval, " +
            "fullLoadInterval=$fullLoadInterval, dbUrl=$dbUrl, dbUser=$dbUser, skipLocations=$skipLocations, " +
            "logLevel=$logLevel, logDir=$logDir, logKeepDays=$logKeepDays)"

    companion object {
        const val PRODUCTION_URL = "https://api-nms.aim.faa.gov"
        const val STAGING_URL = "https://api-staging.cgifederal-aim.com"
        // NMS production's limits: a change poll every 3 minutes, a full load a day
        private const val MIN_POLL_MINUTES = 3L
        private const val MIN_FULL_LOAD_HOURS = 24L
        const val DEFAULT_LOG_KEEP_DAYS = 14
        private val LOG_LEVELS = listOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR")

        fun fromEnvironment(env: Map<String, String> = System.getenv()): Config {
            fun required(name: String) = env[name]?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Set the $name environment variable")
            return Config(
                baseUrl = env["NMS_BASE_URL"]?.trimEnd('/') ?: PRODUCTION_URL,
                clientId = required("NMS_CLIENT_ID"),
                clientSecret = required("NMS_CLIENT_SECRET"),
                pollInterval = Duration.ofMinutes(
                    (env["NMS_POLL_MINUTES"]?.toLongOrNull() ?: 5).coerceAtLeast(MIN_POLL_MINUTES)),
                fullLoadInterval = Duration.ofHours(
                    (env["NMS_FULL_LOAD_HOURS"]?.toLongOrNull() ?: 24).coerceAtLeast(MIN_FULL_LOAD_HOURS)),
                dbUrl = env["DB_URL"] ?: "jdbc:postgresql://postgres:5432/postgres",
                dbUser = env["DB_USER"] ?: "postgres",
                dbPassword = required("DB_PASSWORD"),
                skipLocations = env["NMS_SKIP_LOCATIONS"].orEmpty()
                    .split(',', ' ')
                    .map { it.trim().uppercase() }
                    .filter { it.isNotEmpty() }
                    .toSet(),
                logLevel = (env["NMS_LOG_LEVEL"]?.trim()?.uppercase()?.ifEmpty { null } ?: "INFO").also {
                    check(it in LOG_LEVELS) { "Set NMS_LOG_LEVEL to one of ${LOG_LEVELS.joinToString()}, not $it" }
                },
                logDir = env["NMS_LOG_DIR"]?.trim()?.ifEmpty { null }?.let { Path.of(it) },
                logKeepDays = (env["NMS_LOG_KEEP_DAYS"]?.trim()?.toIntOrNull() ?: DEFAULT_LOG_KEEP_DAYS)
                    .coerceAtLeast(1),
            )
        }
    }
}
