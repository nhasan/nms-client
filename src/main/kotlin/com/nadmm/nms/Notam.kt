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
         * each classification. [number] may be plain (430) or already carry its
         * month or year (08/430), as the NMS GeoJSON gives it.
         */
        fun formatNotamId(
            classification: String?,
            series: String?,
            number: String?,
            year: String?,
            issued: Instant?,
        ): String? {
            val n = number?.substringAfterLast('/')?.trim()?.toIntOrNull() ?: return null
            val s = series?.trim().orEmpty()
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
