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
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Timestamp
import java.sql.Types
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * The `notams` table FlightIntel-api reads, with the same columns and meanings
 * fns-client gave it, and this service's own state in `nms_sync_state`.
 *
 * Times are stored as UTC in columns without a time zone, as fns-client did.
 */
class NotamStore(private val connect: () -> Connection) {
    private val log = LoggerFactory.getLogger(NotamStore::class.java)

    constructor(url: String, user: String, password: String) :
        this({ DriverManager.getConnection(url, user, password) })

    /**
     * When the last change poll and the last full load that worked began, and
     * when a full load was last tried, whether or not it worked; null if never.
     */
    data class SyncState(val lastPoll: Instant?, val lastFullLoad: Instant?, val lastFullLoadAttempt: Instant? = null)

    /** Creates the tables when missing; an existing `notams` table is left as it is. */
    fun ensureSchema() = connect().use { conn ->
        conn.createStatement().use { st ->
            st.execute(CREATE_NOTAMS)
            // Added since the table was first made, to one made before
            DETAIL_COLUMNS.forEach { st.execute("ALTER TABLE notams ADD COLUMN IF NOT EXISTS $it text") }
            st.execute(
                "CREATE TABLE IF NOT EXISTS nms_sync_state (" +
                    "id smallint PRIMARY KEY DEFAULT 1 CHECK (id = 1), " +
                    "last_poll timestamptz, last_full_load timestamptz)"
            )
            // Added since, so a restart remembers a full load tried
            st.execute("ALTER TABLE nms_sync_state ADD COLUMN IF NOT EXISTS last_full_load_attempt timestamptz")
        }
    }

    fun syncState(): SyncState = connect().use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery(
                "SELECT last_poll, last_full_load, last_full_load_attempt FROM nms_sync_state WHERE id = 1"
            ).use { rs ->
                if (!rs.next()) SyncState(null, null)
                else SyncState(
                    rs.getTimestamp(1)?.toInstant(), rs.getTimestamp(2)?.toInstant(), rs.getTimestamp(3)?.toInstant(),
                )
            }
        }
    }

    /** Notes that a full load is being tried, at [at], before anything is asked of NMS */
    fun saveFullLoadAttempt(at: Instant) = connect().use { saveState(it, "last_full_load_attempt", at) }

    private fun saveState(conn: Connection, column: String, value: Instant) {
        conn.prepareStatement(
            "INSERT INTO nms_sync_state (id, $column) VALUES (1, ?) " +
                "ON CONFLICT (id) DO UPDATE SET $column = EXCLUDED.$column"
        ).use { ps ->
            ps.setTimestamp(1, Timestamp.from(value))
            ps.executeUpdate()
        }
    }

    /**
     * Replaces every NOTAM with those [load] gives, from a full load that
     * began at [startedAt]. They're gathered in a staging table first, so the download
     * holds no locks and readers see the old NOTAMs until the swap commits.
     * Refuses a load with fewer than half the NOTAMs held, as a sign of a
     * broken download; returns how many were loaded.
     *
     * The full load gives no ICAO text, and a Q-line only for some, so a
     * NOTAM keeps any detail a change poll stored for it that the load lacks,
     * while its text is the same; and a domestic NOTAM without a Q-line gets
     * its ICAO twin's.
     */
    fun replaceAll(load: ((Notam) -> Unit) -> Unit, startedAt: Instant, now: Instant): Int = connect().use { conn ->
        conn.autoCommit = false
        try {
            conn.createStatement().use { st ->
                st.execute("CREATE TEMP TABLE notams_load (LIKE notams INCLUDING ALL) ON COMMIT DROP")
            }
            var count = 0
            conn.prepareStatement(upsertSql("notams_load", onlyNewer = false)).use { ps ->
                load { notam ->
                    bind(ps, notam, now)
                    ps.addBatch()
                    if (++count % BATCH_SIZE == 0) ps.executeBatch()
                }
                ps.executeBatch()
            }
            val held = conn.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM notams").use { it.next(); it.getInt(1) }
            }
            if (count == 0 || count < held / 2) {
                throw IllegalStateException("Full load has $count NOTAMs against $held held; keeping those held")
            }
            val staged = System.nanoTime()
            val kept: Int
            val fromTwins: Int
            conn.createStatement().use { st ->
                // A temp table is never analyzed by itself: without its row
                // counts the planner takes it for nearly empty and joins it to
                // itself by comparing every row with every other, which took a
                // 75,000-NOTAM load 12 minutes where it now takes a second.
                st.execute("ANALYZE notams_load")
                kept = st.executeUpdate(KEEP_DETAILS)
                fromTwins = st.executeUpdate(copyTwinQLinesSql("notams_load"))
                st.execute("DELETE FROM notams")
                st.execute("INSERT INTO notams SELECT * FROM notams_load")
            }
            saveState(conn, "last_full_load", startedAt)
            saveState(conn, "last_poll", startedAt)
            conn.commit()
            log.info("Full load replaced {} NOTAMs with {}; {} kept details stored before, {} took their ICAO twin's Q-line; " +
                "merged in {} s", held, count, kept, fromTwins, "%.1f".format((System.nanoTime() - staged) / 1e9))
            count
        } catch (e: Exception) {
            conn.rollback()
            throw e
        }
    }

    /**
     * Adds or updates the NOTAMs of a change poll, which began at [startedAt],
     * keeping any held copy that's newer. Returns how many rows changed.
     */
    fun upsert(notams: List<Notam>, startedAt: Instant, now: Instant): Int = connect().use { conn ->
        conn.autoCommit = false
        try {
            var changed = 0
            conn.prepareStatement(upsertSql("notams", onlyNewer = true)).use { ps ->
                for (chunk in notams.chunked(BATCH_SIZE)) {
                    for (notam in chunk) {
                        bind(ps, notam, now)
                        ps.addBatch()
                    }
                    changed += ps.executeBatch().sumOf { maxOf(it, 0) }
                }
            }
            saveState(conn, "last_poll", startedAt)
            conn.commit()
            changed
        } catch (e: Exception) {
            conn.rollback()
            throw e
        }
    }

    /** Removes NOTAMs that have ended by [now], or are cancelled or expired, as fns-client did. */
    /**
     * Pairs domestic NOTAMs with their ICAO twins where they aren't linked,
     * and returns how many pairs it made.
     *
     * A domestic NOTAM issued in ICAO form too is linked to its twin by
     * `xovernotamid` and `xovernotamaccountability`, each naming the other, as
     * the full load gives them; FlightIntel-api then shows the pair once. Change
     * polls don't give the link, so this makes it: a DOM and an INTL NOTAM at
     * the same location, with the same text, or the INTL one's led by the
     * location (as NMS writes many: ANC NAV ILS RWY 07R CAT II NA), the same
     * start and end, and neither linked yet. Only when each has exactly one such match, so NOTAMs
     * that merely look alike are never paired. NOTAMs from the full load are
     * linked already, or have no twin.
     */
    fun pairCrossOvers(): Int = connect().use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery(PAIR_CROSS_OVERS).use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
    }

    /**
     * Gives domestic NOTAMs without a Q-line their ICAO twin's, and returns how
     * many it gave one. The full load has Q-lines mostly for ICAO NOTAMs.
     */
    fun copyTwinQLines(): Int = connect().use { conn ->
        conn.createStatement().use { st -> st.executeUpdate(copyTwinQLinesSql("notams")) }
    }

    /** A NOTAM removed from the table, as pilots know it and where */
    data class Removed(val notamId: String?, val location: String?)

    /** Removes the NOTAMs that ended before [now], and cancelling ones; returns them. */
    fun deleteOld(now: Instant): List<Removed> = connect().use { conn ->
        conn.prepareStatement(
            "DELETE FROM notams WHERE validtotimestamp < ? OR status <> 'ACTIVE' $RETURNING"
        ).use { ps ->
            ps.setObject(1, utc(now))
            removed(ps)
        }
    }

    /** Removes the NOTAMs at [locations], FAA or ICAO, and returns them. */
    fun deleteAt(locations: Set<String>): List<Removed> = connect().use { conn ->
        conn.prepareStatement(
            "DELETE FROM notams WHERE upper(locationdesignator) = ANY(?) OR upper(icaolocation) = ANY(?) $RETURNING"
        ).use { ps ->
            val array = conn.createArrayOf("text", locations.toTypedArray())
            ps.setArray(1, array)
            ps.setArray(2, array)
            removed(ps)
        }
    }

    private fun removed(ps: PreparedStatement): List<Removed> = ps.executeQuery().use { rs ->
        buildList { while (rs.next()) add(Removed(rs.getString(1), rs.getString(2))) }
    }

    fun count(): Int = connect().use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("SELECT count(*) FROM notams").use { it.next(); it.getInt(1) }
        }
    }

    private fun upsertSql(table: String, onlyNewer: Boolean) =
        "INSERT INTO $table (fnsid, correlationid, issuedtimestamp, storedtimestamp, updatedtimestamp, " +
            "validfromtimestamp, validtotimestamp, classification, locationdesignator, notamaccountability, " +
            "notamtext, aixmnotammessage, status, validtoestimated, notamid, xovernotamid, " +
            "xovernotamaccountability, icaolocation, ${DETAIL_COLUMNS.joinToString(", ")}) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, " +
            DETAIL_COLUMNS.joinToString(", ") { "?" } + ") " +
            "ON CONFLICT (fnsid) DO UPDATE SET " +
            UPDATED_COLUMNS.joinToString(", ") { column ->
                // Change polls carry no cross-over NOTAM, which the full load
                // gave: keep it rather than blank it
                if (onlyNewer && column in KEPT_WHEN_MISSING) "$column = COALESCE(EXCLUDED.$column, $table.$column)"
                else "$column = EXCLUDED.$column"
            } +
            // A change poll may bring an update older than one held
            if (onlyNewer) " WHERE $table.updatedtimestamp IS NULL OR EXCLUDED.updatedtimestamp IS NULL " +
                "OR EXCLUDED.updatedtimestamp >= $table.updatedtimestamp" else ""

    private fun bind(ps: PreparedStatement, n: Notam, now: Instant) {
        var i = 0
        ps.setLong(++i, n.fnsId)
        // No SWIM correlation ID: fns-client stored -1 for NOTAMs from a full load too
        ps.setLong(++i, -1)
        ps.setObject(++i, utc(n.issued))
        ps.setObject(++i, utc(now))
        ps.setObject(++i, utc(n.updated))
        ps.setObject(++i, utc(n.validFrom))
        ps.setObject(++i, utc(n.validTo))
        ps.setText(++i, n.classification, 4)
        ps.setText(++i, n.location, 12)
        ps.setText(++i, n.accountability, 12)
        ps.setText(++i, n.text, null)
        ps.setText(++i, n.status.name, 12)
        ps.setText(++i, if (n.validToEstimated) "Y" else "N", 1)
        ps.setText(++i, n.notamId, 12)
        ps.setText(++i, n.xoverNotamId, 12)
        ps.setText(++i, n.xoverAccountability, 12)
        ps.setText(++i, n.icaoLocation, 12)
        // As DETAIL_COLUMNS lists them
        listOf(
            n.schedule, n.qLine.fir, n.qLine.code, n.qLine.traffic, n.qLine.purpose, n.qLine.scope,
            n.qLine.lowerFl, n.qLine.upperFl, n.qLine.coordinates, n.qLine.radius, n.icaoText,
        ).forEach { ps.setText(++i, it, null) }
    }

    /** Sets [value], cut to the column's [limit] so one odd value can't fail the batch. */
    private fun PreparedStatement.setText(index: Int, value: String?, limit: Int?) {
        if (value == null) {
            setNull(index, Types.VARCHAR)
            return
        }
        if (limit != null && value.length > limit) {
            log.warn("Cutting {} to {} characters for column {}", value, limit, index)
        }
        setString(index, if (limit != null) value.take(limit) else value)
    }

    private fun utc(instant: Instant?): LocalDateTime? = instant?.let { LocalDateTime.ofInstant(it, ZoneOffset.UTC) }

    companion object {
        private const val BATCH_SIZE = 500

        private val KEPT_WHEN_MISSING = setOf("xovernotamid", "xovernotamaccountability")

        /**
         * What NMS tells of a NOTAM beyond what fns-client stored: its schedule,
         * its Q-line and its ICAO text. All text; bound in this order.
         */
        private val DETAIL_COLUMNS = listOf(
            "schedule", "affectedfir", "selectioncode", "traffic", "purpose", "scope",
            "minimumfl", "maximumfl", "coordinates", "radius", "icaotext",
        )

        private val UPDATED_COLUMNS = listOf(
            "correlationid", "updatedtimestamp", "validfromtimestamp", "validtotimestamp",
            "classification", "locationdesignator", "notamaccountability", "notamtext",
            "aixmnotammessage", "status", "validtoestimated", "notamid", "xovernotamid",
            "xovernotamaccountability", "icaolocation",
        ) + DETAIL_COLUMNS

        /** The Q-line's columns, which an ICAO twin's give a domestic NOTAM */
        private val Q_LINE_COLUMNS = listOf(
            "affectedfir", "selectioncode", "traffic", "purpose", "scope", "minimumfl", "maximumfl", "coordinates", "radius",
        )

        /**
         * In the full load's staging table, each detail the load lacks from the
         * same NOTAM held, while its text is the same, as a change poll stored it
         */
        private val KEEP_DETAILS = "UPDATE notams_load l SET " +
            DETAIL_COLUMNS.joinToString(", ") { "$it = COALESCE(l.$it, n.$it)" } +
            " FROM notams n WHERE n.fnsid = l.fnsid AND n.notamtext IS NOT DISTINCT FROM l.notamtext AND (" +
            DETAIL_COLUMNS.joinToString(" OR ") { "(l.$it IS NULL AND n.$it IS NOT NULL)" } + ")"

        /** In [table], a domestic NOTAM's Q-line from the ICAO twin it names, when it has none */
        private fun copyTwinQLinesSql(table: String) = "UPDATE $table d SET " +
            Q_LINE_COLUMNS.joinToString(", ") { "$it = i.$it" } +
            " FROM $table i WHERE d.classification = 'DOM' AND d.selectioncode IS NULL" +
            " AND i.classification = 'INTL' AND i.selectioncode IS NOT NULL" +
            " AND i.notamid = d.xovernotamid AND i.notamaccountability = d.xovernotamaccountability"

        /** As fns-client creates it, with the FNS ID widened to bigint. */
        private const val RETURNING = "RETURNING notamid, locationdesignator"

        private const val PAIR_CROSS_OVERS = """
            WITH candidates AS (
                SELECT fnsid, notamid, notamaccountability, classification, locationdesignator,
                       notamtext, validfromtimestamp, validtotimestamp
                FROM notams
                WHERE xovernotamid IS NULL AND classification IN ('DOM', 'INTL')
            ),
            matches AS (
                SELECT d.fnsid AS dom, d.notamid AS dom_number, d.notamaccountability AS dom_account,
                       i.fnsid AS intl, i.notamid AS intl_number, i.notamaccountability AS intl_account
                FROM candidates d JOIN candidates i
                  ON d.classification = 'DOM' AND i.classification = 'INTL'
                 AND d.locationdesignator = i.locationdesignator
                 -- The same text, or the ICAO twin's led by the location: ANC NAV ILS RWY 07R CAT II NA
                 AND (d.notamtext = i.notamtext OR i.notamtext = d.locationdesignator || ' ' || d.notamtext)
                 AND d.validfromtimestamp IS NOT DISTINCT FROM i.validfromtimestamp
                 AND d.validtotimestamp IS NOT DISTINCT FROM i.validtotimestamp
            ),
            pairs AS (
                SELECT * FROM matches m
                WHERE (SELECT count(*) FROM matches o WHERE o.dom = m.dom) = 1
                  AND (SELECT count(*) FROM matches o WHERE o.intl = m.intl) = 1
            ),
            domestic AS (
                UPDATE notams n SET xovernotamid = p.intl_number, xovernotamaccountability = p.intl_account
                FROM pairs p WHERE n.fnsid = p.dom
                RETURNING 1
            ),
            international AS (
                UPDATE notams n SET xovernotamid = p.dom_number, xovernotamaccountability = p.dom_account
                FROM pairs p WHERE n.fnsid = p.intl
                RETURNING 1
            )
            SELECT (SELECT count(*) FROM domestic), (SELECT count(*) FROM international)
        """

        const val CREATE_NOTAMS = "CREATE TABLE IF NOT EXISTS notams (" +
            "fnsid bigint PRIMARY KEY, correlationid bigint, issuedtimestamp timestamp, " +
            "storedtimestamp timestamp, updatedtimestamp timestamp, validfromtimestamp timestamp, " +
            "validtotimestamp timestamp, classification varchar(4), locationdesignator varchar(12), " +
            "notamaccountability varchar(12), notamtext text, aixmnotammessage xml, status varchar(12), " +
            "validtoestimated varchar(1), notamid varchar(12), xovernotamid varchar(12), " +
            "xovernotamaccountability varchar(12), icaolocation varchar(12))"
    }
}
