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
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Locale

/**
 * Keeps the `notams` table in step with NMS: a full load when there's none
 * yet, when the last change poll is too long ago for NMS to fill the gap, or
 * every [fullLoadInterval]; otherwise only the changes since the last poll.
 * Each run then removes NOTAMs that have ended.
 *
 * The regular full load also catches anything change polls might miss, such
 * as a NOTAM cancelled in a way they don't show.
 *
 * NMS allows a full load at most once a day, so one is never tried within
 * [MIN_FULL_LOAD_SPACING] of the last that worked, nor of the last tried,
 * even one that failed: a failed one may count against the limit too. Only
 * while no NOTAMs have ever been loaded is a failed one tried again sooner,
 * after [FULL_LOAD_RETRY]. Each try is noted in the database before NMS is
 * asked, so a restart remembers it. If change polls stopped for longer than NMS keeps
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

    /** What a run does: load everything, take the changes since a time, or nothing yet. */
    private sealed interface Plan {
        data class Full(val reason: String) : Plan
        data class Changes(val since: Instant, val warning: String? = null) : Plan
        data class Wait(val reason: String) : Plan
    }

    /**
     * One sync, logged as a line that says what it did, what it removed,
     * how many NOTAMs are held after it and how long it took. At debug
     * level, each NOTAM changed, left out or removed is logged too.
     */
    fun runOnce() {
        val started = System.nanoTime()
        val startedAt = clock.instant()
        val done = when (val plan = plan(store.syncState(), startedAt)) {
            is Plan.Full -> "Full load (${plan.reason}): " + fullLoad(startedAt)
            is Plan.Changes -> {
                plan.warning?.let { log.warn(it) }
                "Changes since ${plan.since}: " + changesSince(plan.since, startedAt)
            }
            is Plan.Wait -> {
                log.warn(plan.reason)
                "Nothing synced"
            }
        }
        val ended = store.deleteOld(clock.instant())
        logRemoved("ended", ended)
        // Those stored before a location was skipped
        val skipped = if (skipLocations.isEmpty()) emptyList() else store.deleteAt(skipLocations)
        logRemoved("at a skipped location", skipped)

        val removed = "removed ${count(ended.size)} ended" +
            if (skipped.isNotEmpty()) " and ${count(skipped.size)} at skipped locations" else ""
        log.info("{}; {}; {} held; took {}", done, removed, count(store.count()), seconds(System.nanoTime() - started))
    }

    private fun logRemoved(why: String, removed: List<NotamStore.Removed>) {
        if (log.isDebugEnabled) removed.forEach { log.debug("Removed, {}: {} at {}", why, it.notamId, it.location) }
    }

    private fun isSkipped(notam: Notam) =
        notam.location?.uppercase() in skipLocations || notam.icaoLocation?.uppercase() in skipLocations

    private fun plan(state: NotamStore.SyncState, now: Instant): Plan {
        val lastFull = state.lastFullLoad
        val lastPoll = state.lastPoll
        val attempt = state.lastFullLoadAttempt
        // NMS's limit, after the last that worked and the last tried; sooner
        // after a failed try only while there are no NOTAMs at all
        val retry = if (lastFull == null) FULL_LOAD_RETRY else MIN_FULL_LOAD_SPACING
        val mayLoad = (lastFull == null || Duration.between(lastFull, now) >= MIN_FULL_LOAD_SPACING)
            && (attempt == null || Duration.between(attempt, now) >= retry)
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
        maxOf(lastFull.plus(MIN_FULL_LOAD_SPACING), attempt?.plus(MIN_FULL_LOAD_SPACING) ?: Instant.EPOCH)

    // Never more often than NMS allows
    private val interval: Duration = maxOf(fullLoadInterval, MIN_FULL_LOAD_SPACING)

    /** Says what it stored */
    private fun fullLoad(startedAt: Instant): String {
        store.saveFullLoadAttempt(startedAt)
        var unreadable = 0
        var leftOut = 0
        // How much of the detail the full load gives, which its sample didn't show
        var withQLine = 0
        var withIcaoText = 0
        val stored = client.fullLoad().use { input ->
            store.replaceAll({ sink ->
                unreadable = aixm.parse(input) { notam ->
                    if (isSkipped(notam)) {
                        leftOut++
                    } else {
                        if (notam.qLine.code != null) withQLine++
                        if (notam.icaoText != null) withIcaoText++
                        sink(notam)
                    }
                }
            }, startedAt, clock.instant())
        }
        return "${count(stored)} stored (${count(withQLine)} with a Q-line, ${count(withIcaoText)} with ICAO text)" +
            (if (unreadable > 0) ", ${count(unreadable)} unreadable" else "") +
            (if (leftOut > 0) ", ${count(leftOut)} left out at skipped locations" else "")
    }

    /** Says what it stored */
    private fun changesSince(since: Instant, startedAt: Instant): String {
        // A little overlap, so a NOTAM updated as the last poll ran isn't missed;
        // seeing one twice does no harm. NMS suggests a minute.
        val (leftOut, notams) = geoJson.parse(client.changesSince(since.minus(OVERLAP))).partition(::isSkipped)
        if (log.isDebugEnabled) {
            notams.forEach {
                log.debug("Changed: {} at {}, updated {}{}", it.notamId, it.location, it.updated,
                    if (it.status == Notam.Status.CANCELLED) ", cancelling" else "")
            }
            leftOut.forEach { log.debug("Left out: {} at {}", it.notamId, it.location) }
        }
        val stored = store.upsert(notams, startedAt, clock.instant())
        // Change polls don't link a domestic NOTAM to its ICAO twin, as the full load does
        val paired = store.pairCrossOvers()
        val fromTwins = store.copyTwinQLines()
        return "${count(notams.size)} changed, ${count(stored)} stored" +
            (if (paired > 0) ", ${count(paired)} paired with ICAO twins" else "") +
            (if (fromTwins > 0) ", ${count(fromTwins)} given their ICAO twin's Q-line" else "") +
            (if (leftOut.isNotEmpty()) ", ${count(leftOut.size)} left out at skipped locations" else "")
    }

    private fun count(n: Int) = String.format(Locale.US, "%,d", n)

    private fun seconds(nanos: Long) = String.format(Locale.US, "%.1f s", nanos / 1e9)

    companion object {
        /**
         * NMS gives changes for the last 24 hours; past this, load everything
         * again, or take what it keeps.
         */
        val MAX_CHANGE_GAP: Duration = Duration.ofHours(23)
        /** NMS allows a full load at most once a day. */
        val MIN_FULL_LOAD_SPACING: Duration = Duration.ofHours(24)
        /** How long a failed full load waits before it's tried again, while no NOTAMs have been loaded. */
        val FULL_LOAD_RETRY: Duration = Duration.ofHours(1)
        private val OVERLAP = Duration.ofMinutes(1)
    }
}
