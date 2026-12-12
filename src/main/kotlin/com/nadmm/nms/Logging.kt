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
import ch.qos.logback.classic.encoder.PatternLayoutEncoder
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy
import ch.qos.logback.core.util.FileSize
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path

/** Where the log goes, beyond the console that logback.xml sets up, and how much of it. */
object Logging {
    /** As logback.xml has it for the console */
    private const val PATTERN = "%d{yyyy-MM-dd'T'HH:mm:ss.SSSX,UTC} %level %logger{0} - %msg%n"
    const val FILE_NAME = "nms-client.log"

    /**
     * Logs at [level], and when [dir] is given, also to [FILE_NAME] there. It
     * rolls over daily (UTC) and at 10 MB, compressing the old files, and
     * keeps [keepDays] days of them, at most 200 MB in all. Older ones are
     * deleted as it rolls over, and when it starts.
     */
    fun configure(level: String, dir: Path?, keepDays: Int = Config.DEFAULT_LOG_KEEP_DAYS) {
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val root = context.getLogger(Logger.ROOT_LOGGER_NAME)
        root.level = Level.toLevel(level, Level.INFO)
        if (dir == null) return

        Files.createDirectories(dir)
        val encoder = PatternLayoutEncoder().apply {
            this.context = context
            pattern = PATTERN
            start()
        }
        val appender = RollingFileAppender<ILoggingEvent>().apply {
            this.context = context
            name = "FILE"
            file = dir.resolve(FILE_NAME).toString()
            this.encoder = encoder
        }
        appender.rollingPolicy = SizeAndTimeBasedRollingPolicy<ILoggingEvent>().apply {
            this.context = context
            setParent(appender)
            fileNamePattern = dir.resolve("nms-client.%d{yyyy-MM-dd,UTC}.%i.log.gz").toString()
            setMaxFileSize(FileSize.valueOf("10MB"))
            maxHistory = keepDays
            isCleanHistoryOnStart = true
            setTotalSizeCap(FileSize.valueOf("200MB"))
            start()
        }
        appender.start()
        root.addAppender(appender)
    }
}
