package io.cmpose.backendtemplate

import io.cmpose.backendtemplate.plugins.stackFrames
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The 500 log's stack trace: class names, SQLState and frames, never a message. */
class StackFramesTest {
    private fun frame(method: String, line: Int = 10) = StackTraceElement("io.example.Service", method, "Service.kt", line)

    private fun <T : Throwable> T.withFrames(vararg frames: StackTraceElement) = apply { stackTrace = arrayOf(*frames) }

    @Test
    fun messagesAreLeftOutAlongTheCauseChain() {
        val root = SQLException("Failing row contains (alice@example.com)", "23514")
            .withFrames(frame("insert", 3), frame("handle", 2), frame("main", 1))
        val error = IllegalStateException("token=s3cr3t", root)
            .withFrames(frame("wrap", 7), frame("handle", 2), frame("main", 1))

        val trace = stackFrames(error)

        assertEquals(
            listOf(
                "java.lang.IllegalStateException",
                "\tat io.example.Service.wrap(Service.kt:7)",
                "\tat io.example.Service.handle(Service.kt:2)",
                "\tat io.example.Service.main(Service.kt:1)",
                "Caused by: java.sql.SQLException (SQLState 23514)",
                "\tat io.example.Service.insert(Service.kt:3)",
                "\t... 2 more",
            ),
            trace.lines(),
        )
        listOf("alice", "s3cr3t", "Failing row").forEach { assertFalse(it in trace, "the trace leaks [$it]: $trace") }
    }

    @Test
    fun longTracesAreCut() {
        val error = RuntimeException("x").withFrames(*Array(100) { frame("step$it", it) })
        val lines = stackFrames(error).lines()
        assertEquals(1 + 60 + 1, lines.size)
        assertEquals("\t... 40 more", lines.last())
    }

    @Test
    fun framesWithoutALineOrAFileStillRead() {
        val error = RuntimeException().withFrames(
            StackTraceElement("io.example.Native", "call", null, -2),
            StackTraceElement("io.example.Generated", "run", null, -1),
            StackTraceElement("io.example.Plain", "run", "Plain.kt", -1),
        )
        assertEquals(
            listOf(
                "java.lang.RuntimeException",
                "\tat io.example.Native.call(Native Method)",
                "\tat io.example.Generated.run(Unknown Source)",
                "\tat io.example.Plain.run(Plain.kt)",
            ),
            stackFrames(error).lines(),
        )
    }

    @Test
    fun aRealTraceNamesTheThrowingFrame() {
        val trace = stackFrames(runCatching { error("hidden message") }.exceptionOrNull()!!)
        assertTrue(trace.contains("(StackFramesTest.kt:"), trace)
        assertFalse(trace.contains("hidden message"), trace)
    }
}
