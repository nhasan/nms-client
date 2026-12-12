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
    Logging.configure(config.logLevel, config.logDir)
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
