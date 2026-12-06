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
