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

import org.slf4j.LoggerFactory
import kotlin.system.exitProcess

/**
 * Keeps the `notams` table up to date from the FAA NMS API, for FlightIntel-api
 * to serve. Runs until stopped, syncing every poll interval; with `--once` it
 * syncs once and exits, failing if the sync does.
 */
fun main(args: Array<String>) {
    val log = LoggerFactory.getLogger("nms-client")
    val config = try {
        Config.fromEnvironment()
    } catch (e: IllegalStateException) {
        log.error(e.message)
        exitProcess(2)
    }
    Logging.configure(config.logLevel, config.logDir, config.logKeepDays)
    log.info("Starting with {}", config)

    val store = NotamStore(config.dbUrl, config.dbUser, config.dbPassword)
    store.ensureSchema()
    val syncer = Syncer(
        NmsClient(config.baseUrl, config.clientId, config.clientSecret),
        store,
        config.fullLoadInterval,
        skipLocations = config.skipLocations,
    )

    if ("--once" in args) {
        syncer.runOnce()
        log.info("{} NOTAMs held", store.count())
        return
    }

    while (true) {
        try {
            syncer.runOnce()
        } catch (e: Exception) {
            // The next run tries again; a full load if it's been too long
            log.error("Sync failed: {}", e.toString(), e)
        }
        Thread.sleep(config.pollInterval.toMillis())
    }
}
