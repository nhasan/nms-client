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
import java.time.ZoneOffset

/**
 * A NOTAM as the `notams` table holds it, with the same meanings fns-client
 * gave its columns, so FlightIntel-api reads it unchanged.
 */
data class Notam(
    /** The number in the NMS ID, such as 1757609538792382 for `NMS_ID_1757609538792382`. */
    val fnsId: Long,
    val issued: Instant?,
    val updated: Instant?,
    val validFrom: Instant?,
    /** Null for a permanent NOTAM. */
    val validTo: Instant?,
    /** True when [validTo] is an estimate, shown as EST. */
    val validToEstimated: Boolean,
    /** DOM, FDC, INTL, MIL and so on. */
    val classification: String?,
    /** The location it's about, such as EWR. */
    val location: String?,
    /** The office accountable for it, such as STL. */
    val accountability: String?,
    val text: String?,
    /** As pilots know it, such as 08/430, 5/3003 or A0332/25. */
    val notamId: String?,
    val xoverNotamId: String?,
    val xoverAccountability: String?,
    /** The ICAO form of [location], such as KEWR. */
    val icaoLocation: String?,
    val status: Status,
    /** Item D: when, within its period, it's in effect, such as MON-FRI 1200-2200. */
    val schedule: String? = null,
    /** Its Q-line, as far as it's given. */
    val qLine: QLine = QLine(),
    /** The whole NOTAM in ICAO format, Q-line and all, as NMS translates it. */
    val icaoText: String? = null,
) {
    /**
     * A NOTAM's Q-line, as NMS gives its parts: the FIR, the Q-code (such as
     * QMRLC, runway closed), the traffic it concerns (I, V or IV), its purpose
     * and scope, the lower and upper flight levels (000 and 999 for all), and
     * the centre and radius in NM of the area it covers (4158N08754W, 005).
     */
    data class QLine(
        val fir: String? = null,
        val code: String? = null,
        val traffic: String? = null,
        val purpose: String? = null,
        val scope: String? = null,
        val lowerFl: String? = null,
        val upperFl: String? = null,
        val coordinates: String? = null,
        val radius: String? = null,
    ) {
        /**
         * This Q-line with the parts it lacks taken from the Q) line of
         * [icaoText], the NOTAM in ICAO format, which NMS often gives whole
         * when it leaves parts out of the fields:
         * `Q) KZAU/QMRLC/IV/NBO/A/000/999/4158N08754W005`.
         */
        fun filledFrom(icaoText: String?): QLine {
            val line = icaoText?.lines()?.firstOrNull { it.trimStart().startsWith("Q)") } ?: return this
            val parts = line.substringAfter("Q)").trim().split('/').map { it.trim().ifEmpty { null } }
            if (parts.size != 8) return this
            val area = parts[7]?.let { AREA.matchEntire(it) }
            return QLine(
                fir = fir ?: parts[0],
                code = code ?: parts[1],
                traffic = traffic ?: parts[2],
                purpose = purpose ?: parts[3],
                scope = scope ?: parts[4],
                lowerFl = lowerFl ?: parts[5],
                upperFl = upperFl ?: parts[6],
                coordinates = coordinates ?: area?.groupValues?.get(1),
                radius = radius ?: area?.groupValues?.get(2)?.ifEmpty { null },
            )
        }

        private companion object {
            /** A centre and radius: 4158N08754W005 */
            val AREA = Regex("(\\d{4}[NS]\\d{5}[EW])(\\d{3})?")
        }
    }

    enum class Status { ACTIVE, CANCELLED, EXPIRED }

    companion object {
        /**
         * [classification] as the `notams` table and FlightIntel-api have it:
         * DOM, INTL, MIL, LMIL or FDC. The NMS API spells them out (DOMESTIC,
         * INTERNATIONAL, MILITARY, LOCAL_MILITARY), while its AIXM gives the
         * short forms; either reads the same.
         */
        fun normalizeClassification(classification: String?): String? {
            val c = classification?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
            return CLASSIFICATIONS[c] ?: c
        }

        private val CLASSIFICATIONS = mapOf(
            "DOMESTIC" to "DOM",
            "INTERNATIONAL" to "INTL",
            "MILITARY" to "MIL",
            "LOCAL_MILITARY" to "LMIL",
        )

        /**
         * The number in an NMS ID such as `NMS_ID_1757609538792382`, or null when
         * it has none.
         */
        fun fnsIdOf(nmsId: String?): Long? =
            nmsId?.substringAfterLast('_')?.toLongOrNull()

        /**
         * The NOTAM's number as pilots know it, formatted as fns-client did for
         * each classification from a plain [number] (430), as the AIXM gives
         * it, or as it is when it's formatted already (08/430, A8455/26), as
         * the NMS GeoJSON gives it.
         */
        fun formatNotamId(
            classification: String?,
            series: String?,
            number: String?,
            year: String?,
            issued: Instant?,
        ): String? {
            // NMS's GeoJSON gives it formatted already, such as A8455/26, 12/055 or 6/1434
            number?.trim()?.takeIf { '/' in it }?.let { return it }
            val n = number?.trim()?.toIntOrNull() ?: return null
            // AIXM writes series outside its code list as OTHER:<code>, such as
            // OTHER:SWOP for a SNOWTAM
            val s = series?.trim()?.removePrefix("OTHER:").orEmpty()
            val issuedUtc = issued?.atZone(ZoneOffset.UTC)
            return when {
                s.startsWith("SW") -> "%s%04d".format(s, n)
                classification in setOf("INTL", "MIL", "LMIL") -> {
                    val y = year?.trim()?.takeLast(2) ?: issuedUtc?.year?.toString()?.takeLast(2) ?: return null
                    "%s%04d/%s".format(s, n, y)
                }
                classification == "DOM" -> issuedUtc?.let { "%02d/%03d".format(it.monthValue, n) }
                classification == "FDC" -> issuedUtc?.let { "%d/%04d".format(it.year % 10, n) }
                else -> null
            }
        }
    }
}
