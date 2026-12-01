package io.cmpose.backendtemplate

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import io.cmpose.backendtemplate.config.AppConfig
import io.cmpose.backendtemplate.plugins.ErrorReporter
import io.ktor.client.HttpClient
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertTrue

/** Runs [block] and returns every log event it produced, from any logger. */
fun capturedLogs(block: () -> Unit): List<ILoggingEvent> {
    val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    root.addAppender(appender)
    try {
        block()
    } finally {
        root.detachAppender(appender)
    }
    return appender.list.toList()
}

/**
 * Runs [block] and fails when the database aborted a transaction as deadlocked meanwhile. The answers cannot show it:
 * Exposed retries the aborted transaction, which then passes. Exposed logs each failed attempt before retrying it, on
 * the thread that ran it, so its log (off in `logback.xml`) is turned on while [block] runs.
 */
fun assertNoDeadlock(block: () -> Unit) {
    val exposed = LoggerFactory.getLogger("Exposed") as Logger
    val level = exposed.level
    exposed.level = Level.WARN
    val logs = try {
        capturedLogs(block)
    } finally {
        exposed.level = level
    }
    val deadlocks = logs.map { it.fullText() }.filter { "deadlock detected" in it }
    assertTrue(deadlocks.isEmpty(), "$deadlocks")
}

/** Everything an event would put in a log line: message, MDC and the exception chain with its messages. */
fun ILoggingEvent.fullText(): String = buildString {
    append(formattedMessage)
    append(mdcPropertyMap)
    generateSequence<IThrowableProxy>(throwableProxy) { it.cause }.forEach {
        append(it.className).append(": ").append(it.message)
    }
}

/**
 * Runs [block] against the app on [authDeps] with an error reporter and fails when an ERROR line was logged or the
 * reporter was called meanwhile: for answers that must be the client's error, never the server's.
 */
fun assertNoServerError(config: AppConfig = testConfig(), block: suspend ApplicationTestBuilder.(HttpClient) -> Unit) {
    val reported = CopyOnWriteArrayList<Throwable>()
    val logs = capturedLogs {
        testApplication {
            val deps = authDeps(config = config)
            val reporter = ErrorReporter { e, _ -> reported += e }
            application { module(AppDeps(deps.config, deps.jwkProvider, deps.db, errorReporter = reporter)) }
            block(jsonClient())
        }
    }
    assertTrue(reported.isEmpty(), "reported: $reported")
    val errors = logs.filter { it.level == Level.ERROR }.map { it.fullText() }
    assertTrue(errors.isEmpty(), "$errors")
}
