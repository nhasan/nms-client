package com.nadmm.nms

import java.time.Duration

/**
 * Settings, from environment variables so the same image runs anywhere:
 *
 * - `NMS_BASE_URL`: the NMS API host, production by default
 * - `NMS_CLIENT_ID`, `NMS_CLIENT_SECRET`: the FAA-issued API credentials
 * - `NMS_POLL_MINUTES`: how often to ask for changes, 5 by default
 * - `NMS_FULL_LOAD_HOURS`: how often to reload every NOTAM, 24 by default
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
) {
    override fun toString() =
        "Config(baseUrl=$baseUrl, clientId=${clientId.take(4)}…, pollInterval=$pollInterval, " +
            "fullLoadInterval=$fullLoadInterval, dbUrl=$dbUrl, dbUser=$dbUser)"

    companion object {
        const val PRODUCTION_URL = "https://api-nms.aim.faa.gov"

        fun fromEnvironment(env: Map<String, String> = System.getenv()): Config {
            fun required(name: String) = env[name]?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Set the $name environment variable")
            return Config(
                baseUrl = env["NMS_BASE_URL"]?.trimEnd('/') ?: PRODUCTION_URL,
                clientId = required("NMS_CLIENT_ID"),
                clientSecret = required("NMS_CLIENT_SECRET"),
                pollInterval = Duration.ofMinutes(env["NMS_POLL_MINUTES"]?.toLong() ?: 5),
                fullLoadInterval = Duration.ofHours(env["NMS_FULL_LOAD_HOURS"]?.toLong() ?: 24),
                dbUrl = env["DB_URL"] ?: "jdbc:postgresql://postgres:5432/postgres",
                dbUser = env["DB_USER"] ?: "postgres",
                dbPassword = required("DB_PASSWORD"),
            )
        }
    }
}
