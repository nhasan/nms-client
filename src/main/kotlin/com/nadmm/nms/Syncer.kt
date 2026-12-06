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
 */
class Syncer(
    private val client: NmsClient,
    private val store: NotamStore,
    private val fullLoadInterval: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(Syncer::class.java)
    private val aixm = AixmParser()
    private val geoJson = GeoJsonParser()

    fun runOnce() {
        val startedAt = clock.instant()
        val state = store.syncState()
        val reason = fullLoadReason(state, startedAt)
        if (reason != null) {
            log.info("Full load: {}", reason)
            fullLoad(startedAt)
        } else {
            changesSince(state.lastPoll!!, startedAt)
        }
        val removed = store.deleteOld(clock.instant())
        if (removed > 0) log.info("Removed {} ended NOTAMs", removed)
    }

    /** Why a full load is due, or null if only changes are. */
    private fun fullLoadReason(state: NotamStore.SyncState, now: Instant): String? = when {
        state.lastFullLoad == null || state.lastPoll == null -> "none yet"
        Duration.between(state.lastPoll, now) > MAX_CHANGE_GAP -> "last poll ${state.lastPoll} is too long ago"
        Duration.between(state.lastFullLoad, now) >= fullLoadInterval -> "last full load was ${state.lastFullLoad}"
        else -> null
    }

    private fun fullLoad(startedAt: Instant) {
        var skipped = 0
        val count = client.fullLoad().use { input ->
            store.replaceAll({ sink -> skipped = aixm.parse(input, sink) }, startedAt, clock.instant())
        }
        log.info("Full load stored {} NOTAMs{}", count, if (skipped > 0) ", skipped $skipped unreadable" else "")
    }

    private fun changesSince(lastPoll: Instant, startedAt: Instant) {
        // A little overlap, so a NOTAM updated as the last poll ran isn't missed;
        // seeing one twice does no harm
        val notams = geoJson.parse(client.changesSince(lastPoll.minus(OVERLAP)))
        val changed = store.upsert(notams, startedAt, clock.instant())
        log.info("{} changed NOTAMs since {}, {} stored", notams.size, lastPoll, changed)
    }

    companion object {
        /** NMS gives changes for about the last day; past that, load everything again. */
        val MAX_CHANGE_GAP: Duration = Duration.ofHours(23)
        private val OVERLAP = Duration.ofMinutes(1)
    }
}
