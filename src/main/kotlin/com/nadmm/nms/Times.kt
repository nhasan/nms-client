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
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** Reading the times NMS gives, in its several forms. */
object Times {
    private val compact = DateTimeFormatter.ofPattern("yyMMddHHmm")
    private val compactFull = DateTimeFormatter.ofPattern("yyyyMMddHHmm")

    /**
     * A time and whether it's an estimate: ISO 8601 such as
     * 2025-10-01T23:59:00.000Z, or the NOTAM form 2510012359, either perhaps
     * ending in EST. PERM, blank or unreadable give no time.
     */
    fun parse(value: String?): Pair<Instant?, Boolean> {
        var v = value?.trim().orEmpty()
        if (v.isEmpty() || v.equals("PERM", ignoreCase = true) || v.equals("PERMANENT", ignoreCase = true)) {
            return null to false
        }
        val estimated = v.endsWith("EST", ignoreCase = true)
        if (estimated) v = v.dropLast(3).trim()
        val instant = try {
            when {
                v.all { it.isDigit() } && v.length == 10 ->
                    LocalDateTime.parse(v, compact).toInstant(ZoneOffset.UTC)
                v.all { it.isDigit() } && v.length == 12 ->
                    LocalDateTime.parse(v, compactFull).toInstant(ZoneOffset.UTC)
                else -> Instant.parse(v)
            }
        } catch (_: DateTimeParseException) {
            null
        }
        return instant to estimated
    }

    fun instant(value: String?): Instant? = parse(value).first
}
