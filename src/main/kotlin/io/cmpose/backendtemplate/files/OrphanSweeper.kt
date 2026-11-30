package io.cmpose.backendtemplate.files

import io.cmpose.backendtemplate.plugins.describe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlin.time.Duration

// How many stored names one query checks against the file rows.
private const val BATCH_SIZE = 500

private val sweepLog = LoggerFactory.getLogger("io.cmpose.backendtemplate.files.OrphanSweeper")

/** What one sweep did: how many stored files were old enough to check, and how many of them it removed or could not. */
data class SweepResult(val checked: Int, val removed: Int, val failed: Int)

/**
 * Removes stored files that no `files` row points at: left behind when removing a file failed after its row went, or
 * when the server stopped between writing an upload and adding its row. Only files last written more than
 * [minAgeMillis] ago are looked at: an upload writes its file and adds its row right after, so a file that young may be
 * an upload whose row is still on its way, and it is never removed. Logs counts only, never a name.
 */
class OrphanSweeper(
    private val store: FileStore,
    private val files: FileRepository,
    private val minAgeMillis: Long,
    private val now: () -> Long = System::currentTimeMillis,
) {
    init {
        require(minAgeMillis > 0) { "minAgeMillis must be positive" }
    }

    fun sweep(): SweepResult {
        val candidates = store.storedBefore(now() - minAgeMillis)
        var removed = 0
        var failed = 0
        candidates.chunked(BATCH_SIZE).forEach { batch ->
            val referenced = files.referenced(batch)
            batch.filterNot { it in referenced }.forEach { path ->
                runCatching { store.delete(path) }
                    .onSuccess { removed++ }
                    .onFailure { failed++ }
            }
        }
        return SweepResult(candidates.size, removed, failed).also {
            sweepLog.info("Orphan file sweep: {} checked, {} removed, {} failed", it.checked, it.removed, it.failed)
        }
    }
}

/**
 * Runs [sweep] every [interval] (the first time one interval after the start) on [dispatcher], until this scope ends.
 * A sweep that throws (the database is down) is logged by class name and the next one still runs.
 */
fun CoroutineScope.launchOrphanSweeps(
    interval: Duration,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    sweep: () -> Unit,
): Job = launch(dispatcher) {
    while (true) {
        delay(interval)
        runCatching(sweep).onFailure { sweepLog.warn("Orphan file sweep failed: {}", describe(it)) }
    }
}
