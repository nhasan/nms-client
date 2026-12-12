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

import java.nio.charset.Charset

/** NOTAM text as it should be stored. */
object NotamText {
    private val reference = Regex("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|amp|lt|gt|quot|apos);")
    /**
     * The ICAO format of a NOTAM, decoded as [decode] does, its lines ending
     * in a newline alone and without the spaces NMS leaves at their ends.
     */
    fun decodeIcao(text: String): String =
        decode(text).replace("\r\n", "\n").replace('\r', '\n')
            .lines().joinToString("\n") { it.trimEnd() }.trim()

    private val windows1252: Charset = Charset.forName("windows-1252")
    private const val MAX_PASSES = 3

    /**
     * [text] with the character references NMS leaves in it decoded, such as
     * O&apos;HARE for O'HARE. Some come escaped twice, as 405&amp;#8209;681,
     * so it decodes until nothing changes. Zero-width spaces are dropped, as
     * they'd only hide inside words, and the references to 128-159 that
     * Windows-1252 text gives become the characters Windows-1252 means there.
     * Anything else that only looks like a reference is left as it is.
     */
    fun decode(text: String): String {
        var current = text
        repeat(MAX_PASSES) {
            val next = reference.replace(current) { character(it.groupValues[1]) ?: it.value }
            if (next == current) return current
            current = next
        }
        return current
    }

    /** What the reference &[name]; stands for, or null to leave it */
    private fun character(name: String): String? = when (name) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        else -> {
            val code = if (name[1] == 'x' || name[1] == 'X') name.substring(2).toInt(16) else name.substring(1).toInt()
            when {
                code == ZERO_WIDTH_SPACE -> ""
                code in 0x80..0x9F -> String(byteArrayOf(code.toByte()), windows1252).takeIf { it != "�" }
                code == 0 || !Character.isValidCodePoint(code) || code in 0xD800..0xDFFF -> null
                else -> String(Character.toChars(code))
            }
        }
    }

    private const val ZERO_WIDTH_SPACE = 0x200B
}
