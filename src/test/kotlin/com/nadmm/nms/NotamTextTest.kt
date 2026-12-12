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

import kotlin.test.Test
import kotlin.test.assertEquals

class NotamTextTest {
    @Test
    fun namedReferences() {
        assertEquals("CHICAGO O'HARE INTL", NotamText.decode("CHICAGO O&apos;HARE INTL"))
        assertEquals("R&D <A> \"B\"", NotamText.decode("R&amp;D &lt;A&gt; &quot;B&quot;"))
    }

    @Test
    fun escapedTwice() {
        // As NMS sends some: the reference to a non-breaking hyphen, escaped again
        assertEquals("CTC 405‑681‑5683", NotamText.decode("CTC 405&amp;#8209;681&amp;#8209;5683"))
        assertEquals("O'HARE", NotamText.decode("O&amp;apos;HARE"))
    }

    @Test
    fun numericReferences() {
        assertEquals("5⅞ SM", NotamText.decode("5&#8542; SM"))
        assertEquals("12′", NotamText.decode("12&#x2032;"))
        // Zero-width spaces would only hide inside words
        assertEquals("RWY 09", NotamText.decode("RWY&#8203; 09"))
        // Windows-1252's right quote and en dash, given by their code there
        assertEquals("O’HARE 1–2", NotamText.decode("O&#146;HARE 1&#150;2"))
    }

    @Test
    fun leavesWhatIsNotAReference() {
        for (text in listOf("A & B", "R&D", "&nbsp;", "&#0;", "&#55296;", "&#129;", "&#99999999;", "AT&T;")) {
            assertEquals(text, NotamText.decode(text))
        }
    }
}
