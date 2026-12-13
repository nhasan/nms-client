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
import java.io.InputStream
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamReader

/**
 * Reads NOTAMs from AIXM 5.1, as the NMS full load gives them: a feature
 * collection, perhaps in a SOAP envelope, of `AIXMBasicMessage`s, each one
 * NOTAM. It streams, holding one NOTAM at a time, as a full load has tens of
 * thousands.
 *
 * In each message it reads the `event:Event`: its valid time, the
 * `event:NOTAM` under its `event:textNOTAM`, and the FAA's `fnse:EventExtension`
 * for the classification, accountability, ICAO location and cross-over NOTAM.
 */
class AixmParser {
    private val log = LoggerFactory.getLogger(AixmParser::class.java)
    private val factory = XMLInputFactory.newFactory().apply {
        // No DTDs or external entities from the network
        setProperty(XMLInputFactory.SUPPORT_DTD, false)
        setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        setProperty(XMLInputFactory.IS_COALESCING, true)
    }

    /** Calls [onNotam] for each NOTAM in [input]; returns how many messages it couldn't read. */
    fun parse(input: InputStream, onNotam: (Notam) -> Unit): Int {
        val reader = factory.createXMLStreamReader(input)
        var skipped = 0
        try {
            while (reader.hasNext()) {
                if (reader.next() == XMLStreamConstants.START_ELEMENT && reader.localName == "AIXMBasicMessage") {
                    val id = reader.getAttributeValue(GML, "id")
                    val notam = readMessage(reader, id)
                    if (notam != null) onNotam(notam) else skipped++
                }
            }
        } finally {
            reader.close()
        }
        return skipped
    }

    /** Reads the message [reader] is at the start of, to its end. */
    private fun readMessage(reader: XMLStreamReader, id: String?): Notam? {
        val fields = HashMap<String, String>()
        val endIndeterminate = arrayOf<String?>(null)
        // The type of the translation being read: its formatted text is kept when ICAO
        var translationType: String? = null
        // The names of the open elements within the message, innermost last
        val path = ArrayList<String>()
        while (reader.hasNext()) {
            when (reader.next()) {
                XMLStreamConstants.START_ELEMENT -> {
                    val name = reader.localName
                    val parent = path.lastOrNull()
                    path.add(name)
                    val key = keyFor(name, parent, path) ?: continue
                    if (key == "end") endIndeterminate[0] = reader.getAttributeValue(null, "indeterminatePosition")
                    if (reader.getAttributeValue(XSI, "nil") == "true") continue
                    val text = readText(reader).trim()
                    // readText moved past the end tag
                    path.removeAt(path.size - 1)
                    when {
                        text.isEmpty() -> {}
                        key == TRANSLATION_TYPE -> translationType = text
                        key == TRANSLATION_TEXT -> if (translationType == "ICAO") fields.putIfAbsent("icaoText", text)
                        // The first of each, as fns-client took the first time slice
                        else -> fields.putIfAbsent(key, text)
                    }
                }
                XMLStreamConstants.END_ELEMENT -> {
                    if (path.isEmpty()) break
                    path.removeAt(path.size - 1)
                }
            }
        }
        val fnsId = Notam.fnsIdOf(id)
        if (fnsId == null || !fields.containsKey("text")) {
            // A few, mostly foreign military NOTAMs, have their text only in an
            // HTML translation, as fns-client found too; the run's total is logged
            log.debug("Skipping AIXM message {}: no NOTAM ID or text", id)
            return null
        }
        return toNotam(fnsId, fields, endIndeterminate[0])
    }

    /**
     * The text within the element [reader] is at the start of, its children's
     * too, leaving [reader] at its end tag. Unlike getElementText, it doesn't
     * fail on child elements, such as the XHTML in an HTML translation's
     * formattedText.
     */
    private fun readText(reader: XMLStreamReader): String {
        val text = StringBuilder()
        var depth = 1
        while (depth > 0 && reader.hasNext()) {
            when (reader.next()) {
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE,
                XMLStreamConstants.ENTITY_REFERENCE -> text.append(reader.text)
                XMLStreamConstants.START_ELEMENT -> depth++
                XMLStreamConstants.END_ELEMENT -> depth--
            }
        }
        return text.toString()
    }

    /** The field an element holds, from its name and where it is, or null for one not needed. */
    private fun keyFor(name: String, parent: String?, path: List<String>): String? = when (parent) {
        "NOTAM" -> if (name in NOTAM_FIELDS) name else null
        "NOTAMTranslation" -> when (name) {
            "type" -> TRANSLATION_TYPE
            "formattedText" -> TRANSLATION_TEXT
            else -> null
        }
        "EventExtension" -> if (name in EXTENSION_FIELDS) name else null
        "TimePeriod" -> if ("EventTimeSlice" in path && "validTime" in path) {
            when (name) {
                "beginPosition" -> "begin"
                "endPosition" -> "end"
                else -> null
            }
        } else null
        else -> null
    }

    private fun toNotam(fnsId: Long, f: Map<String, String>, endIndeterminate: String?): Notam {
        val issued = Times.instant(f["issued"])
        val (begin, _) = Times.parse(f["begin"] ?: f["effectiveStart"])
        val (end, endEstimated) = Times.parse(f["end"] ?: f["effectiveEnd"])
        val classification = Notam.normalizeClassification(f["classification"])
        val icaoText = f["icaoText"]?.let(NotamText::decodeIcao)
        return Notam(
            fnsId = fnsId,
            issued = issued,
            updated = Times.instant(f["lastUpdated"]),
            validFrom = begin,
            validTo = end,
            // As fns-client: only a given end can be an estimate
            validToEstimated = end != null && (endEstimated || endIndeterminate == "unknown"),
            classification = classification,
            location = f["location"],
            accountability = f["accountId"],
            text = f["text"]?.let(NotamText::decode),
            notamId = Notam.formatNotamId(classification, f["series"], f["number"], f["year"], issued),
            xoverNotamId = f["xovernotamID"],
            xoverAccountability = f["xoveraccountID"],
            icaoLocation = f["icaoLocation"],
            status = statusOf(f["type"]),
            schedule = f["schedule"],
            qLine = Notam.QLine(
                fir = f["affectedFIR"],
                code = f["selectionCode"],
                traffic = f["traffic"],
                purpose = f["purpose"],
                scope = f["scope"],
                lowerFl = f["minimumFL"],
                upperFl = f["maximumFL"],
                coordinates = f["coordinates"],
                radius = f["radius"],
            ).filledFrom(icaoText),
            icaoText = icaoText,
        )
    }

    companion object {
        private const val GML = "http://www.opengis.net/gml/3.2"
        private const val XSI = "http://www.w3.org/2001/XMLSchema-instance"

        private val NOTAM_FIELDS = setOf(
            "series", "number", "year", "type", "issued", "location",
            "effectiveStart", "effectiveEnd", "text", "schedule",
            "affectedFIR", "selectionCode", "traffic", "purpose", "scope",
            "minimumFL", "maximumFL", "coordinates", "radius",
        )
        private const val TRANSLATION_TYPE = "translation.type"
        private const val TRANSLATION_TEXT = "translation.formattedText"
        private val EXTENSION_FIELDS = setOf(
            "classification", "accountId", "lastUpdated", "icaoLocation",
            "xovernotamID", "xoveraccountID",
        )

        /** A cancelling NOTAM (type C) is no NOTAM to show itself. */
        fun statusOf(type: String?) =
            if (type?.trim().equals("C", ignoreCase = true)) Notam.Status.CANCELLED else Notam.Status.ACTIVE
    }
}
