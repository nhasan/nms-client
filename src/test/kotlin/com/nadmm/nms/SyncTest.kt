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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.zip.GZIPOutputStream
import org.slf4j.LoggerFactory
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The whole sync, against a fake NMS and a real Postgres. */
class SyncTest {
    /** A clock the test moves on. */
    private class TestClock(var now: Instant) : Clock() {
        override fun instant() = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?) = this
    }

    /** A stand-in for NMS, serving what the test sets and noting what it's asked. */
    private class FakeNms {
        var fullLoad: ByteArray = ByteArray(0)
        var changes: String = """{"status":"Success","data":{"geojson":[]}}"""
        var rejectNextData = false
        var tokensIssued = 0
        var fullLoads = 0
        val changeQueries = ArrayList<String>()
        var downloadSawAuthorization: Boolean? = null
        var contentSawToken: Boolean? = null
        /** How the full load is handed over, as NMS may do it. */
        enum class Handover { CONTENT_REDIRECT, CONTENT_JSON, OTHER_HOST_REDIRECT }
        var handover = Handover.CONTENT_REDIRECT
        private var currentToken = ""

        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/auth/token") { ex ->
                val expected = "Basic " + Base64.getEncoder().encodeToString("id:secret".toByteArray())
                if (ex.requestMethod != "POST" || ex.requestHeaders.getFirst("Authorization") != expected) {
                    reply(ex, 401, "bad credentials")
                } else {
                    currentToken = "token-${++tokensIssued}"
                    reply(ex, 200, """{"access_token":"$currentToken","token_type":"Bearer","expires_in":"1799"}""")
                }
            }
            createContext("/nmsapi/v1/notams") { ex ->
                if (ex.requestHeaders.getFirst("Authorization") != "Bearer $currentToken" || rejectNextData) {
                    rejectNextData = false
                    reply(ex, 401, "token expired")
                } else if (ex.requestURI.path.endsWith("/il")) {
                    fullLoads++
                    when (handover) {
                        // As NMS does now: its own content endpoint, which needs the token
                        Handover.CONTENT_REDIRECT -> redirect(ex, "/nmsapi/v1/content/il-token")
                        // As its OpenAPI shows: a relative URL from the API's base
                        Handover.CONTENT_JSON -> {
                            ex.responseHeaders.add("Content-Type", "application/json")
                            reply(ex, 200, """{"status":"Success","data":{"url":"/v1/content/il-token"}}""")
                        }
                        // A signed URL on another host, which mustn't see the token
                        Handover.OTHER_HOST_REDIRECT ->
                            redirect(ex, "http://localhost:${server.address.port}/download/il.xml.gz")
                    }
                } else {
                    changeQueries += URLDecoder.decode(ex.requestURI.rawQuery, Charsets.UTF_8)
                    reply(ex, 200, changes)
                }
            }
            createContext("/nmsapi/v1/content") { ex ->
                contentSawToken = ex.requestHeaders.getFirst("Authorization") == "Bearer $currentToken"
                if (contentSawToken == true) reply(ex, 200, gzip(fullLoad)) else reply(ex, 401, "no token")
            }
            createContext("/download") { ex ->
                downloadSawAuthorization = ex.requestHeaders.containsKey("Authorization")
                reply(ex, 200, gzip(fullLoad))
            }
            start()
        }

        val url get() = "http://127.0.0.1:${server.address.port}"

        private fun redirect(ex: HttpExchange, location: String) {
            ex.responseHeaders.add("Location", location)
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }

        private fun reply(ex: HttpExchange, status: Int, body: String) = reply(ex, status, body.toByteArray())

        private fun reply(ex: HttpExchange, status: Int, body: ByteArray) {
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }

        private fun gzip(bytes: ByteArray) =
            ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
    }

    private lateinit var pg: EmbeddedPostgres
    private lateinit var nms: FakeNms
    private lateinit var clock: TestClock
    private lateinit var store: NotamStore
    private lateinit var syncer: Syncer

    private fun connection(): Connection = pg.postgresDatabase.connection
    private fun resource(name: String) = javaClass.getResourceAsStream("/nms/$name")!!.readBytes()

    @BeforeTest
    fun setUp() {
        pg = EmbeddedPostgres.start()
        nms = FakeNms()
        // When the real sample was taken, so its NOTAMs are current
        clock = TestClock(Instant.parse("2025-09-12T17:30:00Z"))
        store = NotamStore(::connection)
        store.ensureSchema()
        val client = NmsClient(nms.url, "id", "secret", clock, Duration.ZERO, Duration.ofMillis(10))
        syncer = Syncer(client, store, Duration.ofHours(24), clock)
    }

    @AfterTest
    fun tearDown() {
        nms.server.stop(0)
        pg.close()
    }

    /** FlightIntel-api's query for a location, with its NOW() as the test's time. */
    private fun apiNotams(location: String): List<Map<String, Any?>> = connection().use { conn ->
        conn.prepareStatement(
            "select classification, notamid as \"notamID\", xovernotamid as \"xoverNotamID\", " +
                "locationdesignator as \"location\", notamtext as text, " +
                "validfromtimestamp as \"effectiveStart\", validtotimestamp as \"effectiveEnd\", " +
                "validtoestimated as \"estimatedEnd\", issuedtimestamp as issued " +
                "from notams where " +
                "((locationdesignator = ? and ((classification in ('DOM', 'FDC') " +
                "and xovernotamid is not null) or xovernotamid is null)) " +
                "or (locationdesignator <> ? and xovernotamaccountability is not null " +
                "and xovernotamaccountability = (select max(icaoLocation) from notams where locationdesignator = ?))) " +
                "and (validtotimestamp is null or validtotimestamp AT TIME ZONE 'UTC' > ?) " +
                "and notamtext not like '%NOTAMC%' and status = 'ACTIVE' " +
                "order by validtotimestamp desc, notamid asc"
        ).use { ps ->
            repeat(3) { ps.setString(it + 1, location) }
            ps.setObject(4, OffsetDateTime.ofInstant(clock.now, ZoneOffset.UTC))
            ps.executeQuery().use { rs ->
                val rows = ArrayList<Map<String, Any?>>()
                while (rs.next()) {
                    rows += (1..rs.metaData.columnCount).associate { rs.metaData.getColumnLabel(it) to rs.getObject(it) }
                }
                rows
            }
        }
    }

    private fun text(fnsId: Long): String? = connection().use { conn ->
        conn.prepareStatement("select notamtext from notams where fnsid = ?").use { ps ->
            ps.setLong(1, fnsId)
            ps.executeQuery().use { if (it.next()) it.getString(1) else null }
        }
    }

    /** The real GeoJSON sample with the first NOTAM's text and update time changed. */
    private fun changedGeoJson(text: String, lastUpdated: String) = resource("nms-geojson-response.json").decodeToString()
        .replace("\"text\": \"RWY 20 RWY END ID LGT U/S\"", "\"text\": \"$text\"")
        .replaceFirst("\"lastUpdated\": \"2025-08-21T02:34:00.000Z\"", "\"lastUpdated\": \"$lastUpdated\"")

    @Test
    fun fullLoadThenChanges() {
        // A stale NOTAM fns-client left, which the full load replaces
        connection().use { conn ->
            conn.createStatement().execute(
                "insert into notams (fnsid, notamtext, status, locationdesignator) values (81774091, 'OLD', 'ACTIVE', 'EWR')"
            )
        }
        nms.fullLoad = resource("nms-aixm-initial-load.xml")

        syncer.runOnce()
        assertEquals(1, nms.fullLoads)
        assertEquals(true, nms.contentSawToken, "NMS's content endpoint didn't get the token")
        assertEquals(2, store.count())
        assertNull(text(81774091))
        assertEquals(clock.now, store.syncState().lastFullLoad)

        val rows = apiNotams("8WC")
        assertEquals(1, rows.size)
        assertEquals("08/430", rows[0]["notamID"])
        assertEquals("RWY 20 RWY END ID LGT U/S", rows[0]["text"])
        assertEquals("N", rows[0]["estimatedEnd"])

        // Five minutes on: only the changes, since a minute before the last poll
        val firstPoll = clock.now
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        nms.changes = changedGeoJson("RWY 20 RWY END ID LGT OTS", "2025-09-12T17:33:00.000Z")
        syncer.runOnce()
        assertEquals(1, nms.fullLoads)
        assertEquals("lastUpdatedDate=${firstPoll.minus(Duration.ofMinutes(1))}", nms.changeQueries.single())
        assertEquals("RWY 20 RWY END ID LGT OTS", text(1757609538792382))
        assertEquals(clock.now, store.syncState().lastPoll)

        // An older copy of a NOTAM doesn't overwrite a newer one
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        nms.changes = changedGeoJson("STALE COPY", "2025-08-21T02:34:00.000Z")
        syncer.runOnce()
        assertEquals("RWY 20 RWY END ID LGT OTS", text(1757609538792382))

        // A rejected token is replaced once, and the poll still succeeds
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        nms.rejectNextData = true
        syncer.runOnce()
        assertEquals(2, nms.tokensIssued)
        // The three polls that were answered; the rejected try isn't counted
        assertEquals(3, nms.changeQueries.size)
    }

    @Test
    fun skippedLocationsAreLeftOut() {
        // Skipped by its ICAO location, as ZBW is here, or its FAA one, as JFK
        val client = NmsClient(nms.url, "id", "secret", clock, Duration.ZERO, Duration.ofMillis(10))
        val skipping = Syncer(client, store, Duration.ofHours(24), clock, skipLocations = setOf("KZBW", "JFK"))
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        skipping.runOnce()
        assertEquals(1, store.count())
        assertTrue(apiNotams("ZBW").isEmpty())
        assertEquals(1, apiNotams("8WC").size)

        // One stored before its location was skipped goes at the next run
        connection().use { conn ->
            conn.createStatement().execute(
                "insert into notams (fnsid, notamtext, status, locationdesignator) values (1, 'TEST', 'ACTIVE', 'JFK')"
            )
        }
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        skipping.runOnce()
        assertNull(text(1))

        // Nor are changes at a skipped location stored
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        nms.changes = resource("nms-geojson-response.json").decodeToString()
        skipping.runOnce()
        assertTrue(apiNotams("ZBW").isEmpty())
        assertEquals(1, store.count())
    }

    @Test
    fun eachRunLogsASummaryAndAtDebugEachNotam() {
        val logger = LoggerFactory.getLogger(Syncer::class.java) as Logger
        val events = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(events)
        try {
            nms.fullLoad = resource("nms-aixm-initial-load.xml")
            syncer.runOnce()
            val full = events.list.single { it.level == Level.INFO }.formattedMessage
            assertTrue(Regex("""^Full load \(none yet\): 2 stored \(0 with a Q-line, 0 with ICAO text\); removed 0 ended; 2 held; took \d+\.\d s$""").matches(full), full)

            // At debug level, the NOTAMs a change poll brings
            events.list.clear()
            logger.level = Level.DEBUG
            clock.now = clock.now.plus(Duration.ofMinutes(5))
            nms.changes = resource("nms-geojson-response.json").decodeToString()
            syncer.runOnce()
            val changed = events.list.filter { it.level == Level.DEBUG }.map { it.formattedMessage }
            assertTrue(changed.any { it.startsWith("Changed: 08/430 at 8WC, updated ") }, changed.toString())
            val poll = events.list.single { it.level == Level.INFO }.formattedMessage
            assertTrue(poll.startsWith("Changes since ") && poll.contains(": 2 changed, "), poll)
        } finally {
            logger.detachAppender(events)
            logger.level = null
        }
    }

    /** A full load, then a change poll bringing [changes], as NMS staging sent ORD's on 2026-12-12 */
    private fun pollAfterFullLoad(changes: String) {
        clock.now = Instant.parse("2026-12-12T06:20:00Z")
        nms.fullLoad = resource("synthetic-aixm.xml")
        syncer.runOnce()
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        nms.changes = changes
        syncer.runOnce()
    }

    @Test
    fun changePollsPairDomesticNotamsWithTheirIcaoTwins() {
        pollAfterFullLoad(resource("staging-crossover-sample.json").decodeToString())
        // Each closure once, as the domestic NOTAM naming its ICAO twin
        val rows = apiNotams("ORD").map { it["notamID"] to it["xoverNotamID"] }.toSet()
        assertEquals(setOf("12/324" to "A5420/26", "12/325" to "A5421/26"), rows)
        // And the twin names it back, with the accountability each gives
        connection().use { conn ->
            conn.createStatement().executeQuery(
                "select notamid, xovernotamid, xovernotamaccountability from notams where notamid in ('12/325', 'A5421/26') order by notamid"
            ).use { rs ->
                assertTrue(rs.next()); assertEquals(listOf("12/325", "A5421/26", "KORD"), (1..3).map(rs::getString))
                assertTrue(rs.next()); assertEquals(listOf("A5421/26", "12/325", "ORD"), (1..3).map(rs::getString))
            }
        }
    }

    @Test
    fun detailsAreStored() {
        pollAfterFullLoad(resource("staging-crossover-sample.json").decodeToString())
        connection().use { conn ->
            conn.createStatement().executeQuery(
                "select selectioncode, traffic, minimumfl, maximumfl, radius, icaotext from notams where notamid = '12/325'"
            ).use { rs ->
                assertTrue(rs.next())
                assertEquals(listOf("QMRLC", "IV", "000", "999", "5"), (1..5).map(rs::getString))
                assertTrue(rs.getString(6).startsWith("12/325 NOTAMN\nQ) KZAU/QMRLC"))
            }
        }
    }

    @Test
    fun anOlderTableGainsTheDetailColumns() {
        connection().use { conn ->
            conn.createStatement().execute("ALTER TABLE notams DROP COLUMN schedule, DROP COLUMN icaotext")
        }
        store.ensureSchema()
        connection().use { conn ->
            conn.createStatement().executeQuery(
                "select count(*) from information_schema.columns where table_name = 'notams' and column_name in ('schedule', 'icaotext')"
            ).use { rs -> rs.next(); assertEquals(2, rs.getInt(1)) }
        }
    }

    @Test
    fun notamsThatOnlyLookAlikeAreNotPaired() {
        // A second domestic NOTAM with the same text and times as 12/325
        val sample = resource("staging-crossover-sample.json").decodeToString()
        val features = Json.parseToJsonElement(sample).jsonObject["data"]!!.jsonObject["geojson"]!!.jsonArray
        val twin = features.single { "\"12/325\"" in it.toString() }.toString()
            .replace("\"12/325\"", "\"12/326\"").replace("NMS_ID_", "NMS_ID_9")
        pollAfterFullLoad(sample.replaceFirst("\"geojson\": [", "\"geojson\": [$twin,"))
        val rows = apiNotams("ORD").map { it["notamID"] to it["xoverNotamID"] }.toSet()
        // 12/324 and A5420/26 still pair; neither 12/325 nor 12/326 takes A5421/26
        assertEquals(setOf("12/324" to "A5420/26", "12/325" to null, "12/326" to null, "A5421/26" to null), rows)
    }

    @Test
    fun fullLoadAgainAfterAGapOrADay() {
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        syncer.runOnce()
        clock.now = clock.now.plus(Duration.ofHours(20))
        syncer.runOnce()
        assertEquals(1, nms.fullLoads, "a change poll was enough")
        clock.now = clock.now.plus(Duration.ofHours(4))
        syncer.runOnce()
        assertEquals(2, nms.fullLoads, "a day since the last full load")
    }

    @Test
    fun endedAndCancelledNotamsAreRemoved() {
        clock.now = Instant.parse("2026-12-01T12:00:00Z")
        nms.fullLoad = resource("synthetic-aixm.xml")
        syncer.runOnce()
        // The cancelling NOTAM goes; the FDC one and the permanent one stay
        assertEquals(2, store.count())
        val ttn = apiNotams("TTN").single()
        assertEquals("6/3003", ttn["notamID"])
        assertEquals("Y", ttn["estimatedEnd"])
        assertEquals("A1234/26", ttn["xoverNotamID"])
        assertNotNull(apiNotams("EGLL").single()["notamID"])

        // Past the FDC NOTAM's end
        clock.now = Instant.parse("2027-01-16T00:00:00Z")
        syncer.runOnce()
        assertTrue(apiNotams("TTN").isEmpty())
        assertEquals(1, store.count())
    }

    @Test
    fun brokenFullLoadKeepsTheNotamsHeld() {
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        syncer.runOnce()
        val state = store.syncState()

        // A day on, NMS sends an empty load
        clock.now = clock.now.plus(Duration.ofHours(25))
        nms.fullLoad = """<?xml version="1.0"?><FeatureCollection/>""".toByteArray()
        assertFails { syncer.runOnce() }
        assertEquals(2, store.count())
        assertEquals(state.copy(lastFullLoadAttempt = clock.now), store.syncState())

        // And, a day later, one cut off part way
        clock.now = clock.now.plus(Syncer.MIN_FULL_LOAD_SPACING)
        nms.fullLoad = resource("nms-aixm-initial-load.xml").let { it.copyOf(it.size / 2) }
        assertFails { syncer.runOnce() }
        assertEquals(2, store.count())
        assertFalse(apiNotams("8WC").isEmpty())
    }

    @Test
    fun theTokenGoesOnlyToNmsItself() {
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        // A reply naming the file, from the API's base
        nms.handover = FakeNms.Handover.CONTENT_JSON
        syncer.runOnce()
        assertEquals(true, nms.contentSawToken)
        assertEquals(2, store.count())

        // A day on, a signed URL on another host
        clock.now = clock.now.plus(Duration.ofHours(24))
        nms.handover = FakeNms.Handover.OTHER_HOST_REDIRECT
        syncer.runOnce()
        assertEquals(2, nms.fullLoads)
        assertEquals(false, nms.downloadSawAuthorization, "the token went to another host")
    }

    @Test
    fun atMostOneFullLoadADay() {
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        syncer.runOnce()
        val firstLoad = clock.now

        // Down for 23.5 hours: too long for changes alone, too soon for a full load,
        // so it takes the changes NMS keeps
        clock.now = firstLoad.plus(Duration.ofMinutes(23 * 60 + 30))
        syncer.runOnce()
        assertEquals(1, nms.fullLoads)
        val since = clock.now.minus(Syncer.MAX_CHANGE_GAP).minus(Duration.ofMinutes(1))
        assertEquals("lastUpdatedDate=$since", nms.changeQueries.single())

        // A day after the first, the next full load
        clock.now = firstLoad.plus(Duration.ofHours(24))
        syncer.runOnce()
        assertEquals(2, nms.fullLoads)
    }

    @Test
    fun aFailedFullLoadWaitsAnHour() {
        // The first ever fails
        nms.fullLoad = """<?xml version="1.0"?><FeatureCollection/>""".toByteArray()
        assertFails { syncer.runOnce() }
        assertEquals(1, nms.fullLoads)

        // Five minutes on, it isn't tried again
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        syncer.runOnce()
        assertEquals(1, nms.fullLoads)

        // An hour after the failure, it is
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        clock.now = clock.now.plus(Duration.ofMinutes(55))
        syncer.runOnce()
        assertEquals(2, nms.fullLoads)
        assertEquals(2, store.count())
    }

    @Test
    fun aFailedFullLoadWaitsADayOnceNotamsAreHeld() {
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        syncer.runOnce()
        // A day on, the full load fails
        clock.now = clock.now.plus(Duration.ofHours(24))
        val failedAt = clock.now
        nms.fullLoad = """<?xml version="1.0"?><FeatureCollection/>""".toByteArray()
        assertFails { syncer.runOnce() }
        assertEquals(2, nms.fullLoads)

        // Not again within the day, as it may have counted against NMS's limit:
        // change polls go on meanwhile, even across a restart
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        for (hours in listOf(1L, 5L, 23L)) {
            clock.now = failedAt.plus(Duration.ofHours(hours))
            Syncer(NmsClient(nms.url, "id", "secret", clock, Duration.ZERO, Duration.ofMillis(10)), store,
                Duration.ofHours(24), clock).runOnce()
        }
        assertEquals(2, nms.fullLoads)
        assertEquals(3, nms.changeQueries.size)

        // A day after the failed one
        clock.now = failedAt.plus(Duration.ofHours(24))
        syncer.runOnce()
        assertEquals(3, nms.fullLoads)
    }

    @Test
    fun aRestartRemembersTheFullLoad() {
        nms.fullLoad = resource("nms-aixm-initial-load.xml")
        syncer.runOnce()
        // Restarted ten minutes on: a change poll, not another full load
        clock.now = clock.now.plus(Duration.ofMinutes(10))
        Syncer(NmsClient(nms.url, "id", "secret", clock, Duration.ZERO, Duration.ofMillis(10)), store,
            Duration.ofHours(24), clock).runOnce()
        assertEquals(1, nms.fullLoads)
        assertEquals(1, nms.changeQueries.size)
    }

    private fun notam(fnsId: Long, number: String, classification: String, text: String, twin: String? = null,
                      twinAccountability: String? = null, qLine: Notam.QLine = Notam.QLine(), icaoText: String? = null) =
        Notam(
            fnsId = fnsId, issued = clock.now, updated = clock.now, validFrom = clock.now,
            validTo = clock.now.plus(Duration.ofDays(2)), validToEstimated = false, classification = classification,
            location = "HLN", accountability = if (classification == "INTL") "KHLN" else "HLN", text = text,
            notamId = number, xoverNotamId = twin, xoverAccountability = twinAccountability, icaoLocation = "KHLN",
            status = Notam.Status.ACTIVE, qLine = qLine, icaoText = icaoText,
        )

    private fun details(number: String): List<String?> = connection().use { conn ->
        conn.prepareStatement("select selectioncode, coordinates, icaotext from notams where notamid = ?").use { ps ->
            ps.setString(1, number)
            ps.executeQuery().use { rs -> rs.next(); listOf(rs.getString(1), rs.getString(2), rs.getString(3)) }
        }
    }

    @Test
    fun anIcaoTwinLedByTheLocationIsPaired() {
        // As NMS writes many ICAO twins: the location, then the domestic text
        store.upsert(
            listOf(
                notam(1, "12/310", "DOM", "NAV ILS RWY 07R CAT II NA"),
                notam(2, "A8144/26", "INTL", "HLN NAV ILS RWY 07R CAT II NA"),
                // Led by another location, it isn't a twin
                notam(3, "12/311", "DOM", "NAV VOR U/S"),
                notam(4, "A8145/26", "INTL", "BZN NAV VOR U/S"),
            ),
            clock.now, clock.now,
        )
        assertEquals(1, store.pairCrossOvers())
        connection().use { conn ->
            conn.createStatement().executeQuery(
                "select notamid, xovernotamid from notams order by fnsid"
            ).use { rs ->
                val rows = buildList { while (rs.next()) add(rs.getString(1) to rs.getString(2)) }
                assertEquals(
                    listOf("12/310" to "A8144/26", "A8144/26" to "12/310", "12/311" to null, "A8145/26" to null),
                    rows,
                )
            }
        }
    }

    @Test
    fun aFullLoadKeepsDetailsChangePollsStored() {
        val qLine = Notam.QLine(code = "QMRLC", coordinates = "4636N11158W", radius = "005")
        val icao = "12/110 NOTAMN\nQ) KZLC/QMRLC/IV/NBO/A/000/999/4636N11158W005\nE) RWY 10/28 CLSD"
        // As a change poll stored them: the details, and ICAO text
        store.upsert(
            listOf(
                notam(1, "12/110", "DOM", "RWY 10/28 CLSD", qLine = qLine, icaoText = icao),
                notam(2, "12/111", "DOM", "TWY A CLSD", qLine = qLine, icaoText = icao),
            ),
            clock.now, clock.now,
        )
        // The full load has neither, and 12/111's text has changed since
        store.replaceAll({ sink ->
            sink(notam(1, "12/110", "DOM", "RWY 10/28 CLSD"))
            sink(notam(2, "12/111", "DOM", "TWY A AND B CLSD"))
        }, clock.now, clock.now)
        assertEquals(listOf("QMRLC", "4636N11158W", icao), details("12/110"))
        // Details of another version aren't kept
        assertEquals(listOf<String?>(null, null, null), details("12/111"))
    }

    @Test
    fun aDomesticNotamTakesItsIcaoTwinsQLine() {
        val qLine = Notam.QLine(fir = "KZLC", code = "QMRLC", traffic = "IV", coordinates = "4636N11158W", radius = "005")
        // As the full load gives them: the Q-line only on the ICAO twin
        store.replaceAll({ sink ->
            sink(notam(1, "12/110", "DOM", "RWY 10/28 CLSD", twin = "A4056/26", twinAccountability = "KHLN"))
            sink(notam(2, "A4056/26", "INTL", "RWY 10/28 CLSD", twin = "12/110", twinAccountability = "HLN", qLine = qLine))
            // One naming a twin that isn't there
            sink(notam(3, "12/120", "DOM", "TWY A CLSD", twin = "A9999/26", twinAccountability = "KHLN"))
        }, clock.now, clock.now)
        assertEquals(listOf("QMRLC", "4636N11158W", null), details("12/110"))
        assertEquals(listOf<String?>(null, null, null), details("12/120"))
        // And after a change poll, for one changed since without a Q-line
        store.upsert(listOf(notam(1, "12/110", "DOM", "RWY 10/28 CLSD", twin = "A4056/26", twinAccountability = "KHLN")),
            clock.now, clock.now)
        assertEquals(null, details("12/110")[0])
        assertEquals(1, store.copyTwinQLines())
        assertEquals("QMRLC", details("12/110")[0])
    }

    @Test
    fun changesKeepCrossOversAndDropCanceledNotams() {
        // The full load gives the FDC NOTAM a cross-over NOTAM
        clock.now = Instant.parse("2026-12-01T12:00:00Z")
        nms.fullLoad = resource("synthetic-aixm.xml")
        syncer.runOnce()
        assertEquals("A1234/26", apiNotams("TTN").single()["xoverNotamID"])

        // A change poll updates it, without a cross-over NOTAM, as NMS sends them
        fun change(text: String, extra: String = "") = """{"status":"Success","data":{"geojson":[{"type":"Feature",
            "properties":{"coreNOTAMData":{"notam":{"id":"NMS_ID_1796329120632893","number":"6/3003","year":"2026",
            "issued":"2026-11-20T13:55:00Z","location":"TTN","effectiveStart":"2026-11-20T14:00:00Z",
            "effectiveEnd":"2027-01-15T23:59:00Z","text":"$text","classification":"FDC","accountId":"FDC",
            "lastUpdated":"${clock.now}","icaoLocation":"KTTN"$extra}}}}]}}"""
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        nms.changes = change("IAP TRENTON MERCER, TRENTON, NJ. AMDT 3")
        syncer.runOnce()
        val updated = apiNotams("TTN").single()
        assertEquals("IAP TRENTON MERCER, TRENTON, NJ. AMDT 3", updated["text"])
        assertEquals("A1234/26", updated["xoverNotamID"], "a change poll blanked the cross-over NOTAM")

        // Then it's canceled, and goes
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        nms.changes = change("IAP TRENTON MERCER, TRENTON, NJ. AMDT 3",
            ",\"cancelationDate\":\"${clock.now.minus(Duration.ofMinutes(1))}\"")
        syncer.runOnce()
        assertTrue(apiNotams("TTN").isEmpty())
    }
}
