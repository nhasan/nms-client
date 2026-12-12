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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory

/**
 * Reads NOTAMs from an NMS GeoJSON response: an envelope
 * `{"status": "Success", "data": {"geojson": [features]}}`, each feature's
 * `properties.coreNOTAMData.notam` one NOTAM.
 *
 * As NMS staging sends them: `number` already formatted, such as A8455/26 or
 * 12/055; `estimated` for an estimated end; `cancelationDate` on a NOTAM that's
 * been canceled; and no cross-over NOTAM, which only the full load gives.
 */
class GeoJsonParser {
    private val log = LoggerFactory.getLogger(GeoJsonParser::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    class FailureException(message: String) : Exception(message)

    /** The NOTAMs in [body]; throws [FailureException] when NMS reports a failure. */
    fun parse(body: String): List<Notam> {
        val root = json.parseToJsonElement(body).jsonObject
        val status = root.string("status")
        if (status != null && !status.equals("Success", ignoreCase = true)) {
            val errors = (root["errors"] as? JsonArray)?.joinToString("; ") {
                (it as? JsonObject)?.string("message") ?: it.toString()
            }
            throw FailureException("NMS reported $status: ${errors ?: "no details"}")
        }
        val features = (root["data"] as? JsonObject)?.get("geojson") as? JsonArray ?: return emptyList()
        return features.mapNotNull { feature ->
            val core = (feature as? JsonObject)?.obj("properties")?.obj("coreNOTAMData")
            core?.let(::toNotam).also {
                if (it == null) log.warn("Skipping GeoJSON feature without a usable NOTAM: {}", feature.toString().take(200))
            }
        }
    }

    private fun toNotam(core: JsonObject): Notam? {
        val n = core.obj("notam") ?: return null
        val fnsId = Notam.fnsIdOf(n.string("id")) ?: return null
        val text = n.string("text") ?: return null
        val issued = Times.instant(n.string("issued"))
        val (end, endEstimated) = Times.parse(n.string("effectiveEnd"))
        val classification = Notam.normalizeClassification(n.string("classification"))
        val icaoText = (core["notamTranslation"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it.string("type") == "ICAO" }
            ?.string("formattedText")
            ?.let(NotamText::decodeIcao)
        // NMS sends "estimated": "True"; the others are older APIs' names
        val estimated = n.string("estimated", "estimatedEnd", "effectiveEndEstimated")
            ?.let { it.equals("Y", true) || it.equals("true", true) } ?: false
        // A canceled NOTAM comes back with when it was canceled: it ends then,
        // and is removed once that's past, as NMS sends them after the fact
        val canceled = Times.instant(n.string("cancelationDate"))
        val validTo = when {
            canceled == null -> end
            end == null || canceled < end -> canceled
            else -> end
        }
        return Notam(
            fnsId = fnsId,
            issued = issued,
            updated = Times.instant(n.string("lastUpdated")),
            validFrom = Times.instant(n.string("effectiveStart")),
            validTo = validTo,
            // An estimate of the end, not of when it was canceled
            validToEstimated = validTo == end && end != null && (endEstimated || estimated),
            classification = classification,
            location = n.string("location"),
            accountability = n.string("accountId"),
            text = NotamText.decode(text),
            notamId = Notam.formatNotamId(classification, n.string("series"), n.string("number"), n.string("year"), issued),
            xoverNotamId = n.string("xovernotamID", "xoverNotamID", "xoverNotamId"),
            xoverAccountability = n.string("xoveraccountID", "xoverAccountID", "xoverAccountId"),
            icaoLocation = n.string("icaoLocation"),
            status = n.string("status")?.let(::statusOf) ?: AixmParser.statusOf(n.string("type")),
            schedule = n.string("schedule"),
            qLine = Notam.QLine(
                fir = n.string("affectedFir", "affectedFIR"),
                code = n.string("selectionCode"),
                traffic = n.string("traffic"),
                purpose = n.string("purpose"),
                scope = n.string("scope"),
                lowerFl = n.string("minimumFl", "minimumFL"),
                upperFl = n.string("maximumFl", "maximumFL"),
                coordinates = n.string("coordinates"),
                radius = n.string("radius"),
            ).filledFrom(icaoText),
            icaoText = icaoText,
        )
    }

    private fun statusOf(value: String): Notam.Status? = when {
        value.equals("Cancelled", true) || value.equals("Canceled", true) -> Notam.Status.CANCELLED
        value.equals("Expired", true) -> Notam.Status.EXPIRED
        value.equals("Active", true) -> Notam.Status.ACTIVE
        else -> null
    }

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject

    /** The first of [keys] with a non-blank string value. */
    private fun JsonObject.string(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }
}
