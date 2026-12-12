package com.nadmm.nms

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LoggingTest {
    @Test
    fun logsToAFileAtTheLevelSet() {
        val dir = Files.createTempDirectory("nms-logs").resolve("logs")
        val root = (LoggerFactory.getILoggerFactory() as LoggerContext).getLogger(Logger.ROOT_LOGGER_NAME)
        try {
            Logging.configure("DEBUG", dir)
            assertEquals(Level.DEBUG, root.level)
            LoggerFactory.getLogger("test").debug("A line for the file")
            val text = dir.resolve(Logging.FILE_NAME).readText()
            assertTrue(Regex("""\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z DEBUG test - A line for the file""").containsMatchIn(text), text)
        } finally {
            // As the other tests expect it
            root.getAppender("FILE")?.stop()
            root.detachAppender("FILE")
            root.level = Level.INFO
        }
    }
}
