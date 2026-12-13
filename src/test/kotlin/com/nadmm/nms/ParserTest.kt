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

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParserTest {
    private fun resource(name: String) = javaClass.getResourceAsStream("/nms/$name")!!

    @Test
    fun aixmFullLoad() {
        val notams = ArrayList<Notam>()
        val skipped = AixmParser().parse(resource("nms-aixm-initial-load.xml")) { notams += it }
        assertEquals(0, skipped)
        assertEquals(2, notams.size)

        val rwy = notams.first { it.fnsId == 1757609538792382 }
        assertEquals("RWY 20 RWY END ID LGT U/S", rwy.text)
        assertEquals("8WC", rwy.location)
        assertEquals("DOM", rwy.classification)
        assertEquals("STL", rwy.accountability)
        assertEquals("08/430", rwy.notamId)
        assertEquals(Instant.parse("2025-08-21T02:34:00Z"), rwy.issued)
        assertEquals(Instant.parse("2025-08-21T02:34:00Z"), rwy.validFrom)
        assertEquals(Instant.parse("2025-10-01T23:59:00Z"), rwy.validTo)
        assertFalse(rwy.validToEstimated)
        assertEquals(Notam.Status.ACTIVE, rwy.status)
    }

    @Test
    fun geoJsonChanges() {
        val body = resource("nms-geojson-response.json").readBytes().decodeToString()
        val notams = GeoJsonParser().parse(body)
        assertEquals(2, notams.size)

        val rwy = notams[0]
        assertEquals(1757609538792382, rwy.fnsId)
        assertEquals("08/430", rwy.notamId)
        assertEquals("K8WC", rwy.icaoLocation)
        assertEquals("RWY 20 RWY END ID LGT U/S", rwy.text)

        val uas = notams[1]
        assertEquals("04/221", uas.notamId)
        assertEquals("ZBW", uas.location)
        assertEquals("BDR", uas.accountability)
        assertEquals(Instant.parse("2025-11-02T00:01:00Z"), uas.validTo)
    }

    @Test
    fun characterReferencesAreDecoded() {
        // The full load's XML carries them escaped once more
        val xml = resource("nms-aixm-initial-load.xml").readBytes().decodeToString()
            .replace("<event:text>RWY 20 RWY END ID LGT U/S</event:text>",
                "<event:text>RWY 20 O&amp;apos;HARE CTC 405&amp;amp;#8209;681</event:text>")
        val fromAixm = ArrayList<Notam>()
        AixmParser().parse(xml.byteInputStream()) { fromAixm += it }
        assertEquals("RWY 20 O'HARE CTC 405\u2011681", fromAixm.single { it.fnsId == 1757609538792382 }.text)

        val json = resource("nms-geojson-response.json").readBytes().decodeToString()
            .replace("\"text\": \"RWY 20 RWY END ID LGT U/S\"", "\"text\": \"RWY 20 O&apos;HARE\"")
        assertEquals("RWY 20 O'HARE", GeoJsonParser().parse(json)[0].text)
    }

    @Test
    fun aixmDetails() {
        val notams = ArrayList<Notam>()
        AixmParser().parse(resource("nms-aixm-initial-load.xml")) { notams += it }
        assertEquals("Daily:1100-0001~DLY 1100-0001", notams.single { it.schedule != null }.schedule)
        // The FAA's sample has no Q-line, and only a LOCAL_FORMAT translation
        val rwy = notams.single { it.notamId == "08/430" }
        assertEquals(Notam.QLine(), rwy.qLine)
        assertNull(rwy.icaoText)
        // The Q-line as AIXM 5.1's NOTAM gives it, should the full load have it
        val xml = resource("nms-aixm-initial-load.xml").readBytes().decodeToString().replace(
            "<event:location>8WC</event:location>",
            "<event:affectedFIR>ZKC</event:affectedFIR><event:selectionCode>QMRLT</event:selectionCode>" +
                "<event:traffic>IV</event:traffic><event:purpose>BO</event:purpose><event:scope>A</event:scope>" +
                "<event:minimumFL>000</event:minimumFL><event:maximumFL>999</event:maximumFL>" +
                "<event:coordinates>3755N09044W</event:coordinates><event:radius>005</event:radius>" +
                "<event:location>8WC</event:location>",
        )
        val withQLine = ArrayList<Notam>()
        AixmParser().parse(xml.byteInputStream()) { withQLine += it }
        assertEquals(
            Notam.QLine("ZKC", "QMRLT", "IV", "BO", "A", "000", "999", "3755N09044W", "005"),
            withQLine.single { it.notamId == "08/430" }.qLine,
        )
    }

    @Test
    fun aixmIcaoText() {
        // The ICAO translation, as NMS gives it: CRLF line ends, spaces before them, references
        val xml = resource("nms-aixm-initial-load.xml").readBytes().decodeToString().replace(
            "<event:type>LOCAL_FORMAT</event:type><event:simpleText>!STL 08/430",
            "<event:type>ICAO</event:type><event:formattedText>08/430 NOTAMN \r\n" +
                "Q) STL/QMRLT/IV/BO/A/000/999/3792N09073W005 \r\nA) K8WC \r\n\r\nE) RWY 20 O&amp;apos;HARE</event:formattedText>" +
                "<event:simpleText>!STL 08/430",
        )
        val notams = ArrayList<Notam>()
        AixmParser().parse(xml.byteInputStream()) { notams += it }
        val rwy = notams.single { it.notamId == "08/430" }
        assertEquals("08/430 NOTAMN\nQ) STL/QMRLT/IV/BO/A/000/999/3792N09073W005\nA) K8WC\n\nE) RWY 20 O'HARE", rwy.icaoText)
        // Its Q-line, from the ICAO text's
        assertEquals(Notam.QLine("STL", "QMRLT", "IV", "BO", "A", "000", "999", "3792N09073W", "005"), rwy.qLine)
    }

    @Test
    fun aixmHtmlTranslation() {
        // An HTML translation's formattedText holds XHTML, which once failed the
        // whole full load; it's passed over, and the ICAO one still read
        val xml = resource("nms-aixm-initial-load.xml").readBytes().decodeToString().replace(
            "<event:type>LOCAL_FORMAT</event:type><event:simpleText>!STL 08/430",
            "<event:type>HTML</event:type><event:formattedText><div xmlns=\"http://www.w3.org/1999/xhtml\">" +
                "<p>RWY <b>20</b> CLSD</p></div></event:formattedText></event:NOTAMTranslation>" +
                "</event:translation><event:translation><event:NOTAMTranslation>" +
                "<event:type>ICAO</event:type><event:formattedText>08/430 NOTAMN\r\nE) RWY 20 CLSD</event:formattedText>" +
                "<event:simpleText>!STL 08/430",
        )
        val notams = ArrayList<Notam>()
        val skipped = AixmParser().parse(xml.byteInputStream()) { notams += it }
        assertEquals(0, skipped)
        val rwy = notams.single { it.notamId == "08/430" }
        assertEquals("08/430 NOTAMN\nE) RWY 20 CLSD", rwy.icaoText)
        // The rest of the file is read too
        var all = 0
        AixmParser().parse(resource("nms-aixm-initial-load.xml").readBytes().inputStream()) { all++ }
        assertEquals(all, notams.size)
    }

    @Test
    fun geoJsonDetails() {
        // ORD's runway closure, as NMS staging sent it on 2026-12-12
        val notams = GeoJsonParser().parse(resource("staging-crossover-sample.json").readBytes().decodeToString())
        val dom = notams.single { it.notamId == "12/325" }
        // NMS's fields give ZAU, the code, purpose, levels and radius; the
        // traffic, scope and centre come from the ICAO text's Q) line
        assertEquals(Notam.QLine("ZAU", "QMRLC", "IV", "NBO", "A", "000", "999", "4158N08754W", "5"), dom.qLine)
        assertEquals(
            "12/325 NOTAMN\nQ) KZAU/QMRLC/IV/NBO/A/000/999/4158N08754W005\nA) KORD\nB) 2612120610\n" +
                "C) 2612120900\n\nE) RWY 10L/28R CLSD",
            dom.icaoText,
        )
        // An empty part of the Q) line stays empty: the ICAO twin's gives no traffic
        val twin = notams.single { it.notamId == "A5421/26" }
        assertEquals("4158N08754W", twin.qLine.coordinates)
        assertNull(twin.qLine.traffic)
    }

    @Test
    fun bothFormatsAgree() {
        // The same NOTAM, from the full load and from a change poll
        val fromAixm = ArrayList<Notam>().also { list ->
            AixmParser().parse(resource("nms-aixm-initial-load.xml")) { list += it }
        }.associateBy { it.fnsId }
        val fromGeoJson = GeoJsonParser().parse(resource("nms-geojson-response.json").readBytes().decodeToString())
        for (g in fromGeoJson) {
            val a = fromAixm[g.fnsId] ?: continue
            // The AIXM sample has no ICAO location for one of them, and the
            // GeoJSON sample, older than NMS, none of the details
            assertEquals(g.copy(icaoLocation = a.icaoLocation, schedule = a.schedule, qLine = a.qLine, icaoText = a.icaoText), a)
        }
    }

    @Test
    fun aixmOtherCases() {
        val notams = ArrayList<Notam>()
        AixmParser().parse(resource("synthetic-aixm.xml")) { notams += it }
        assertEquals(3, notams.size)

        val fdc = notams[0]
        assertEquals("6/3003", fdc.notamId)
        assertEquals("FDC", fdc.classification)
        assertEquals("A1234/26", fdc.xoverNotamId)
        assertEquals("KTTN", fdc.xoverAccountability)
        assertTrue(fdc.validToEstimated)
        assertEquals(Instant.parse("2027-01-15T23:59:00Z"), fdc.validTo)
        // The translation's own type and text aren't the NOTAM's
        assertTrue(fdc.text!!.startsWith("IAP TRENTON MERCER"))

        val perm = notams[1]
        assertEquals("A0332/26", perm.notamId)
        assertNull(perm.validTo)
        assertFalse(perm.validToEstimated)
        assertNull(perm.updated)
        assertNull(perm.xoverNotamId)

        val cancel = notams[2]
        assertEquals(Notam.Status.CANCELLED, cancel.status)
    }

    @Test
    fun stagingChanges() {
        // Real NMS staging NOTAMs: formatted numbers, estimated ends, cancellations
        val notams = GeoJsonParser().parse(resource("staging-changes-sample.json").readBytes().decodeToString())
            .associateBy { it.fnsId }
        assertEquals(6, notams.size)

        // Canceled before its end: it ends when it was canceled
        val canceled = notams.getValue(1796145672011000)
        assertEquals("A8455/26", canceled.notamId)
        assertEquals("INTL", canceled.classification)
        assertEquals(Instant.parse("2026-12-07T12:59:00Z"), canceled.validTo)
        assertEquals(Notam.Status.ACTIVE, canceled.status)

        // The NOTAM that cancels another
        val canceling = notams.getValue(1796648380877304)
        assertEquals(Notam.Status.CANCELLED, canceling.status)
        assertEquals("A5543/26", canceling.notamId)

        val estimated = notams.getValue(1796648392628276)
        assertEquals("12/100", estimated.notamId)
        assertTrue(estimated.validToEstimated)

        assertEquals("6/1434", notams.getValue(1796648883821501).notamId)
        assertEquals("M4030/26", notams.getValue(1796648385998000).notamId)

        val perm = notams.getValue(1796649151687000)
        assertEquals("B6253/26", perm.notamId)
        assertNull(perm.validTo)
        assertFalse(perm.validToEstimated)
    }

    @Test
    fun spelledOutClassifications() {
        // The NMS API spells classifications out; the table keeps the short forms
        val body = resource("nms-geojson-response.json").readBytes().decodeToString()
            .replace("\"classification\": \"DOM\"", "\"classification\": \"DOMESTIC\"")
        val notams = GeoJsonParser().parse(body)
        assertEquals("DOM", notams[0].classification)
        assertEquals("08/430", notams[0].notamId)
        assertEquals("INTL", Notam.normalizeClassification("INTERNATIONAL"))
        assertEquals("MIL", Notam.normalizeClassification("military"))
        assertEquals("LMIL", Notam.normalizeClassification("LOCAL_MILITARY"))
        assertEquals("FDC", Notam.normalizeClassification("FDC"))
        assertEquals("DOM", Notam.normalizeClassification("DOM"))
        assertNull(Notam.normalizeClassification(" "))
    }

    @Test
    fun geoJsonFailure() {
        val e = runCatching {
            GeoJsonParser().parse("""{"status":"Failure","errors":[{"code":"401","message":"Bad token"}]}""")
        }.exceptionOrNull()
        assertTrue(e is GeoJsonParser.FailureException && "Bad token" in e.message!!)
    }

    @Test
    fun notamIds() {
        val issued = Instant.parse("2026-07-14T13:21:00Z")
        assertEquals("07/144", Notam.formatNotamId("DOM", "A", "144", "2026", issued))
        assertEquals("07/144", Notam.formatNotamId("DOM", "A", "07/144", "2026", issued))
        assertEquals("6/3003", Notam.formatNotamId("FDC", "", "3003", "2026", issued))
        assertEquals("A0332/26", Notam.formatNotamId("INTL", "A", "332", "2026", issued))
        assertEquals("SW0012", Notam.formatNotamId("DOM", "SW", "12", "2026", issued))
        // As NMS's full load gives a SNOWTAM's series
        assertEquals("SWOP0023", Notam.formatNotamId("INTL", "OTHER:SWOP", "23", "2027", issued))
        assertNull(Notam.formatNotamId("DOM", "A", null, "2026", issued))
        assertEquals(1796329120632893, Notam.fnsIdOf("NMS_ID_1796329120632893"))
        assertNull(Notam.fnsIdOf("NMS_ID_"))
    }

    @Test
    fun times() {
        assertEquals(Instant.parse("2025-10-01T23:59:00Z") to false, Times.parse("2025-10-01T23:59:00.000Z"))
        assertEquals(Instant.parse("2025-10-01T23:59:00Z") to true, Times.parse("2510012359EST"))
        assertEquals(null to false, Times.parse("PERM"))
        assertEquals(null to false, Times.parse(""))
    }
}
