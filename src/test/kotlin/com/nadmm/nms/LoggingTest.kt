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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoggingTest {
    private val root = (LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(Logger.ROOT_LOGGER_NAME)

    /** Puts logging back as the other tests expect it */
    private fun reset() {
        root.getAppender("FILE")?.stop()
        root.detachAppender("FILE")
        root.level = Level.INFO
    }

    @Test
    fun deletesRotatedFilesOlderThanTheDaysKept() {
        val dir = Files.createTempDirectory("nms-logs")
        val today = LocalDate.now(ZoneOffset.UTC)
        val old = dir.resolve("nms-client.${today.minusDays(20)}.0.log.gz").apply { writeText("old") }
        val recent = dir.resolve("nms-client.${today.minusDays(10)}.0.log.gz").apply { writeText("recent") }
        try {
            Logging.configure("INFO", dir, keepDays = 14)
            // Logback cleans up in the background
            val deadline = System.currentTimeMillis() + 5_000
            while (old.exists() && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertFalse(old.exists(), "a file 20 days old was kept")
            assertTrue(recent.exists(), "a file 10 days old was deleted")
        } finally {
            reset()
        }
    }

    @Test
    fun logsToAFileAtTheLevelSet() {
        val dir = Files.createTempDirectory("nms-logs").resolve("logs")
        try {
            Logging.configure("DEBUG", dir)
            assertEquals(Level.DEBUG, root.level)
            LoggerFactory.getLogger("test").debug("A line for the file")
            val text = dir.resolve(Logging.FILE_NAME).readText()
            assertTrue(Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z DEBUG test - A line for the file""").containsMatchIn(text), text)
        } finally {
            reset()
        }
    }
}
