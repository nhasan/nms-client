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

    /** When the last change poll and the last full load began, or null if never. */
    data class SyncState(val lastPoll: Instant?, val lastFullLoad: Instant?)

    /** Creates the tables when missing; an existing `notams` table is left as it is. */
    fun ensureSchema() = connect().use { conn ->
        conn.createStatement().use { st ->
            st.execute(CREATE_NOTAMS)
            st.execute(
                "CREATE TABLE IF NOT EXISTS nms_sync_state (" +
                    "id smallint PRIMARY KEY DEFAULT 1 CHECK (id = 1), " +
                    "last_poll timestamptz, last_full_load timestamptz)"
            )
            st.execute(CREATE_UNAVAILABLE)
        }
    }

    /**
     * Records [locations] as those whose NOTAMs aren't held, in place of any
     * recorded before, so FlightIntel-api can say so rather than list none.
     */
    fun setUnavailable(locations: Set<String>) = connect().use { conn ->
        conn.autoCommit = false
        try {
            conn.createStatement().use { it.execute("DELETE FROM notam_unavailable_locations") }
            conn.prepareStatement("INSERT INTO notam_unavailable_locations (location) VALUES (?)").use { ps ->
                for (location in locations) {
                    ps.setString(1, location)
                    ps.addBatch()
                }
                ps.executeBatch()
            }
            conn.commit()
        } catch (e: Exception) {
            conn.rollback()
            throw e
        }
    }

    /** The locations recorded by [setUnavailable]. */
    fun unavailable(): Set<String> = connect().use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("SELECT location FROM notam_unavailable_locations").use { rs ->
                buildSet { while (rs.next()) add(rs.getString(1)) }
            }
        }
    }

    fun syncState(): SyncState = connect().use { conn ->
        conn.createStatement().use { st ->
            st.executeQuery("SELECT last_poll, last_full_load FROM nms_sync_state WHERE id = 1").use { rs ->
                if (!rs.next()) SyncState(null, null)
                else SyncState(rs.getTimestamp(1)?.toInstant(), rs.getTimestamp(2)?.toInstant())
            }
        }
    }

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
            conn.createStatement().use { st ->
                st.execute("DELETE FROM notams")
                st.execute("INSERT INTO notams SELECT * FROM notams_load")
            }
            saveState(conn, "last_full_load", startedAt)
            saveState(conn, "last_poll", startedAt)
            conn.commit()
            log.info("Full load replaced {} NOTAMs with {}", held, count)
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
    fun deleteOld(now: Instant): Int = connect().use { conn ->
        conn.prepareStatement("DELETE FROM notams WHERE validtotimestamp < ? OR status <> 'ACTIVE'").use { ps ->
            ps.setObject(1, utc(now))
            ps.executeUpdate()
        }
    }

    /** Removes the NOTAMs at [locations], FAA or ICAO, and says how many it removed. */
    fun deleteAt(locations: Set<String>): Int = connect().use { conn ->
        conn.prepareStatement(
            "DELETE FROM notams WHERE upper(locationdesignator) = ANY(?) OR upper(icaolocation) = ANY(?)"
        ).use { ps ->
            val array = conn.createArrayOf("text", locations.toTypedArray())
            ps.setArray(1, array)
            ps.setArray(2, array)
            ps.executeUpdate()
        }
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
            "xovernotamaccountability, icaolocation) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?, ?) " +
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

        private val UPDATED_COLUMNS = listOf(
            "correlationid", "updatedtimestamp", "validfromtimestamp", "validtotimestamp",
            "classification", "locationdesignator", "notamaccountability", "notamtext",
            "aixmnotammessage", "status", "validtoestimated", "notamid", "xovernotamid",
            "xovernotamaccountability", "icaolocation",
        )

        /** As fns-client creates it, with the FNS ID widened to bigint. */
        /** Locations whose NOTAMs aren't held, such as staging's test airports */
        const val CREATE_UNAVAILABLE = "CREATE TABLE IF NOT EXISTS notam_unavailable_locations (" +
            "location text PRIMARY KEY)"

        const val CREATE_NOTAMS = "CREATE TABLE IF NOT EXISTS notams (" +
            "fnsid bigint PRIMARY KEY, correlationid bigint, issuedtimestamp timestamp, " +
            "storedtimestamp timestamp, updatedtimestamp timestamp, validfromtimestamp timestamp, " +
            "validtotimestamp timestamp, classification varchar(4), locationdesignator varchar(12), " +
            "notamaccountability varchar(12), notamtext text, aixmnotammessage xml, status varchar(12), " +
            "validtoestimated varchar(1), notamid varchar(12), xovernotamid varchar(12), " +
            "xovernotamaccountability varchar(12), icaolocation varchar(12))"
    }
}
