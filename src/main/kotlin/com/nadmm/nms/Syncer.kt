package com.nadmm.nms

import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Keeps the `notams` table in step with NMS: a full load when there's none
 * yet, when the last change poll is too long ago for NMS to fill the gap, or
 * every [fullLoadInterval]; otherwise only the changes since the last poll.
 * Each run then removes NOTAMs that have ended.
 *
 * The regular full load also catches anything change polls might miss, such
 * as a NOTAM cancelled in a way they don't show.
 *
 * NMS allows a full load at most once a day, so one never follows another
 * within [MIN_FULL_LOAD_SPACING], and a failed one waits [FULL_LOAD_RETRY]
 * before it's tried again. If change polls stopped for longer than NMS keeps
 * changes, but the last full load is too recent to repeat, the changes it
 * does keep are taken, and the next full load fills in the rest.
 */
class Syncer(
    private val client: NmsClient,
    private val store: NotamStore,
    private val fullLoadInterval: Duration,
    private val clock: Clock = Clock.systemUTC(),
    /** Locations, FAA or ICAO, whose NOTAMs are left out */
    private val skipLocations: Set<String> = emptySet(),
) {
    private val log = LoggerFactory.getLogger(Syncer::class.java)
    private val aixm = AixmParser()
    private val geoJson = GeoJsonParser()
    // When a full load was last tried, whether or not it worked
    private var lastFullLoadAttempt: Instant? = null

    /** What a run does: load everything, take the changes since a time, or nothing yet. */
    private sealed interface Plan {
        data class Full(val reason: String) : Plan
        data class Changes(val since: Instant, val warning: String? = null) : Plan
        data class Wait(val reason: String) : Plan
    }

    fun runOnce() {
        val startedAt = clock.instant()
        when (val plan = plan(store.syncState(), startedAt)) {
            is Plan.Full -> {
                log.info("Full load: {}", plan.reason)
                fullLoad(startedAt)
            }
            is Plan.Changes -> {
                plan.warning?.let { log.warn(it) }
                changesSince(plan.since, startedAt)
            }
            is Plan.Wait -> log.warn(plan.reason)
        }
        val removed = store.deleteOld(clock.instant())
        if (removed > 0) log.info("Removed {} ended NOTAMs", removed)
        // Those stored before a location was skipped
        if (skipLocations.isNotEmpty()) {
            val skipped = store.deleteAt(skipLocations)
            if (skipped > 0) log.info("Removed {} NOTAMs at skipped locations", skipped)
        }
    }

    private fun isSkipped(notam: Notam) =
        notam.location?.uppercase() in skipLocations || notam.icaoLocation?.uppercase() in skipLocations

    private fun plan(state: NotamStore.SyncState, now: Instant): Plan {
        val lastFull = state.lastFullLoad
        val lastPoll = state.lastPoll
        val attempt = lastFullLoadAttempt
        // NMS's limit, and a pause after a failed try
        val mayLoad = (lastFull == null || Duration.between(lastFull, now) >= MIN_FULL_LOAD_SPACING)
            && (attempt == null || Duration.between(attempt, now) >= FULL_LOAD_RETRY)
        return when {
            lastFull == null || lastPoll == null ->
                if (mayLoad) Plan.Full("none yet")
                else Plan.Wait("No NOTAMs loaded yet; the full load tried at $attempt is retried after ${attempt!!.plus(FULL_LOAD_RETRY)}")
            mayLoad && Duration.between(lastFull, now) >= interval -> Plan.Full("last full load was $lastFull")
            Duration.between(lastPoll, now) > MAX_CHANGE_GAP ->
                if (mayLoad) Plan.Full("last poll $lastPoll is too long ago")
                else now.minus(MAX_CHANGE_GAP).let { since ->
                    Plan.Changes(since, "Last poll $lastPoll is longer ago than NMS keeps changes, and a full load " +
                        "can't come before ${nextFullLoad(lastFull, attempt)}; changes before $since may be missing until then")
                }
            else -> Plan.Changes(lastPoll)
        }
    }

    private fun nextFullLoad(lastFull: Instant, attempt: Instant?): Instant =
        maxOf(lastFull.plus(MIN_FULL_LOAD_SPACING), attempt?.plus(FULL_LOAD_RETRY) ?: Instant.EPOCH)

    // Never more often than NMS allows
    private val interval: Duration = maxOf(fullLoadInterval, MIN_FULL_LOAD_SPACING)

    private fun fullLoad(startedAt: Instant) {
        lastFullLoadAttempt = startedAt
        var unreadable = 0
        var leftOut = 0
        val count = client.fullLoad().use { input ->
            store.replaceAll({ sink ->
                unreadable = aixm.parse(input) { notam -> if (isSkipped(notam)) leftOut++ else sink(notam) }
            }, startedAt, clock.instant())
        }
        log.info("Full load stored {} NOTAMs{}{}", count,
            if (unreadable > 0) ", skipped $unreadable unreadable" else "",
            if (leftOut > 0) ", left out $leftOut at skipped locations" else "")
    }

    private fun changesSince(since: Instant, startedAt: Instant) {
        // A little overlap, so a NOTAM updated as the last poll ran isn't missed;
        // seeing one twice does no harm. NMS suggests a minute.
        val notams = geoJson.parse(client.changesSince(since.minus(OVERLAP))).filterNot(::isSkipped)
        val changed = store.upsert(notams, startedAt, clock.instant())
        log.info("{} changed NOTAMs since {}, {} stored", notams.size, since, changed)
    }

    companion object {
        /**
         * NMS gives changes for the last 24 hours; past this, load everything
         * again, or take what it keeps.
         */
        val MAX_CHANGE_GAP: Duration = Duration.ofHours(23)
        /** NMS allows a full load at most once a day. */
        val MIN_FULL_LOAD_SPACING: Duration = Duration.ofHours(24)
        /** How long a failed full load waits before it's tried again. */
        val FULL_LOAD_RETRY: Duration = Duration.ofHours(1)
        private val OVERLAP = Duration.ofMinutes(1)
    }
}
