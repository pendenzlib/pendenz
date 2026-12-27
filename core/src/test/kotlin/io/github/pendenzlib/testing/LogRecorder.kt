package io.github.pendenzlib.testing

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.slf4j.LoggerFactory

/** Records what the loggers of the library write during a test, for a check whose only effect is its log line. */
class LogRecorder :
    BeforeEachCallback,
    AfterEachCallback {
    private val appender = ListAppender<ILoggingEvent>()
    private val logger = LoggerFactory.getLogger("io.github.pendenzlib") as Logger

    override fun beforeEach(context: ExtensionContext) {
        appender.start()
        logger.addAppender(appender)
    }

    override fun afterEach(context: ExtensionContext) {
        logger.detachAppender(appender)
    }

    /** The entries so far whose text contains [text], in their order. */
    fun getEntries(text: String): List<ILoggingEvent> =
        appender.list.toList().filter { it.formattedMessage.contains(text) }
}
