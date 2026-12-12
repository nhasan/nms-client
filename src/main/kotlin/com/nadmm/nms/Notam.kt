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
) {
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
