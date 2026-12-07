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
            val notam = (feature as? JsonObject)
                ?.obj("properties")?.obj("coreNOTAMData")?.obj("notam")
            notam?.let(::toNotam).also {
                if (it == null) log.warn("Skipping GeoJSON feature without a usable NOTAM: {}", feature.toString().take(200))
            }
        }
    }

    private fun toNotam(n: JsonObject): Notam? {
        val fnsId = Notam.fnsIdOf(n.string("id")) ?: return null
        val text = n.string("text") ?: return null
        val issued = Times.instant(n.string("issued"))
        val (end, endEstimated) = Times.parse(n.string("effectiveEnd"))
        val classification = Notam.normalizeClassification(n.string("classification"))
        // Not seen in a sample yet: the names the AIXM and the FAA's older
        // NOTAM API used
        val estimated = n.string("estimatedEnd", "effectiveEndEstimated")
            ?.let { it.equals("Y", true) || it.equals("true", true) } ?: false
        return Notam(
            fnsId = fnsId,
            issued = issued,
            updated = Times.instant(n.string("lastUpdated")),
            validFrom = Times.instant(n.string("effectiveStart")),
            validTo = end,
            validToEstimated = endEstimated || estimated,
            classification = classification,
            location = n.string("location"),
            accountability = n.string("accountId"),
            text = text,
            notamId = Notam.formatNotamId(classification, n.string("series"), n.string("number"), n.string("year"), issued),
            xoverNotamId = n.string("xovernotamID", "xoverNotamID", "xoverNotamId"),
            xoverAccountability = n.string("xoveraccountID", "xoverAccountID", "xoverAccountId"),
            icaoLocation = n.string("icaoLocation"),
            status = n.string("status")?.let(::statusOf) ?: AixmParser.statusOf(n.string("type")),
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
