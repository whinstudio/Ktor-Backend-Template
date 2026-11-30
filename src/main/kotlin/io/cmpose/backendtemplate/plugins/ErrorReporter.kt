package io.cmpose.backendtemplate.plugins

/**
 * Where a deployment sends unexpected errors (the ones answered with 500 `INTERNAL`) besides the log, for example to
 * Sentry or OpenTelemetry; pass one as `AppDeps.errorReporter`. The template has none and adds no dependency for it.
 *
 * [report] gets the original exception. Its messages may quote personal data (a database error quotes the failing
 * row), so the reporter strips or scrubs them before anything leaves the server (Sentry's `beforeSend`, an
 * OpenTelemetry span processor). It runs on the request's coroutine after the log line and before the answer, so it
 * should only hand the error over, not wait on the network. An exception it throws is logged by class name and does
 * not change the answer.
 */
fun interface ErrorReporter {
    fun report(error: Throwable, request: FailedRequest)
}

/** The request an unexpected error ended: its [requestId], [method] and [path] as the request log shows it. */
data class FailedRequest(val requestId: String, val method: String, val path: String)
