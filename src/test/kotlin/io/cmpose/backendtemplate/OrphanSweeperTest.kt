package io.cmpose.backendtemplate

import ch.qos.logback.classic.Level
import io.cmpose.backendtemplate.files.FileRepository
import io.cmpose.backendtemplate.files.LocalDiskFileStore
import io.cmpose.backendtemplate.files.OrphanSweeper
import io.cmpose.backendtemplate.files.StoredFiles
import io.cmpose.backendtemplate.files.SweepResult
import io.cmpose.backendtemplate.files.launchOrphanSweeps
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeBytes
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The orphan file sweep: removes old files no row points at, and nothing else. */
class OrphanSweeperTest {
    private val hour = 3_600_000L
    private lateinit var dir: Path
    private lateinit var store: LocalDiskFileStore

    @BeforeTest
    fun setUp() {
        TestDb.reset()
        dir = tempDir("sweep-test")
        store = LocalDiskFileStore(dir)
    }

    private fun sweeper() = OrphanSweeper(store, FileRepository(TestDb.database), minAgeMillis = hour)

    private fun Path.writtenAgo(millis: Long) =
        apply { Files.setLastModifiedTime(this, FileTime.fromMillis(System.currentTimeMillis() - millis)) }

    private fun storedFile(ageMillis: Long): Path = dir.resolve(store.write(PNG_BYTES)).writtenAgo(ageMillis)

    // A file with a row, through the upload route (whatever the row's owner column is in this variant).
    private fun uploadedFile(ageMillis: Long): Path {
        testApplication {
            application { module(authDeps(config = testConfig().copy(filesDir = dir.toString()))) }
            assertEquals(HttpStatusCode.Created, jsonClient().upload(TestKeys.token(sub = "alice")).status)
        }
        val path = transaction(TestDb.database) { StoredFiles.selectAll().single()[StoredFiles.path] }
        return dir.resolve(path).writtenAgo(ageMillis)
    }

    @Test
    fun removesOnlyOldFilesWithoutARow() {
        val referenced = uploadedFile(ageMillis = 2 * hour)
        val orphan = storedFile(ageMillis = 2 * hour)
        val young = storedFile(ageMillis = hour / 2)
        // Not names the store writes: left alone, however old.
        val foreign = dir.resolve("notes.txt").apply { writeBytes(PNG_BYTES) }.writtenAgo(2 * hour)
        val folder = dir.resolve(UUID.randomUUID().toString()).createDirectory().writtenAgo(2 * hour)

        val result = sweeper().sweep()

        assertEquals(SweepResult(checked = 2, removed = 1, failed = 0), result)
        assertFalse(orphan.exists())
        listOf(referenced, young, foreign, folder).forEach { assertTrue(it.exists(), "$it was removed") }
    }

    @Test
    fun logsCountsOnly() {
        val orphan = storedFile(ageMillis = 2 * hour).fileName.toString()
        val logs = capturedLogs { sweeper().sweep() }.filterNot { it.loggerName.startsWith("io.zonky") }
        val line = logs.single { it.level == Level.INFO }.formattedMessage
        assertEquals("Orphan file sweep: 1 checked, 1 removed, 0 failed", line)
        logs.forEach { assertFalse(orphan in it.fullText(), "the log names the file: ${it.fullText()}") }
    }

    @Test
    fun manyOrphansAreCheckedInBatches() {
        repeat(1_234) { storedFile(ageMillis = 2 * hour) }
        assertEquals(SweepResult(checked = 1_234, removed = 1_234, failed = 0), sweeper().sweep())
    }

    @Test
    fun aMissingFolderIsAnEmptySweep() {
        val missing = OrphanSweeper(LocalDiskFileStore(dir.resolve("never-written")), FileRepository(TestDb.database), hour)
        assertEquals(SweepResult(checked = 0, removed = 0, failed = 0), missing.sweep())
    }

    @Test
    fun sweepsRepeatAndSurviveAFailure() = runBlocking {
        val runs = AtomicInteger()
        val job = launchOrphanSweeps(10.milliseconds) {
            if (runs.incrementAndGet() == 1) error("database down")
        }
        try {
            withTimeout(5.seconds) { while (runs.get() < 3) delay(5) }
        } finally {
            job.cancel()
        }
        assertTrue(runs.get() >= 3)
    }
}
