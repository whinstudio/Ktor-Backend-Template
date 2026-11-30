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

/**
 * Up to this many orphans a sweep removes whatever share of the checked files they are (unless the `files` table is
 * empty); above it, only when they are at most half of them (see [OrphanSweeper]).
 */
const val ORPHAN_SHARE_FLOOR = 100

private val sweepLog = LoggerFactory.getLogger("io.cmpose.backendtemplate.files.OrphanSweeper")

/**
 * What one sweep did: how many stored files were old enough to check, how many of them it removed or could not, and
 * whether it [skipped] removing anything because the orphans looked like a wrong database (see [OrphanSweeper]).
 */
data class SweepResult(val checked: Int, val removed: Int, val failed: Int, val skipped: Boolean = false)

/**
 * Removes stored files that no `files` row points at: left behind when removing a file failed after its row went, or
 * when the server stopped between writing an upload and adding its row. Only files last written more than
 * [minAgeMillis] ago are looked at: an upload writes its file and adds its row right after, so a file that young may be
 * an upload whose row is still on its way, and it is never removed. Logs counts only, never a name.
 *
 * "No row" only means "orphan" when the database is the one the files belong to. A database that is new, restored from
 * a dump or another app's (a wrong `DATABASE_URL`, two apps sharing `FILES_DIR`) would make every file look orphaned,
 * so a sweep removes nothing, with a warning, when the `files` table has no rows at all, or when the orphans are more
 * than [ORPHAN_SHARE_FLOOR] and more than half of the files it checked. Real orphans are a few failed deletions, far
 * below either.
 */
class OrphanSweeper(
    private val store: FileStore,
    private val files: FileRepository,
    private val minAgeMillis: Long,
    private val now: () -> Long = System::currentTimeMillis,
    private val batchSize: Int = BATCH_SIZE,
) {
    init {
        require(minAgeMillis > 0) { "minAgeMillis must be positive" }
        require(batchSize > 0) { "batchSize must be positive" }
    }

    fun sweep(): SweepResult {
        val candidates = store.storedBefore(now() - minAgeMillis)
        val orphans = candidates.chunked(batchSize).flatMap { batch ->
            val referenced = files.referenced(batch)
            batch.filterNot { it in referenced }
        }
        skipReason(candidates.size, orphans.size)?.let { reason ->
            sweepLog.warn(
                "Orphan file sweep skipped: {} of {} checked files have no row, {}; is FILES_DIR this database's?",
                orphans.size,
                candidates.size,
                reason,
            )
            return SweepResult(candidates.size, removed = 0, failed = 0, skipped = true)
        }
        var removed = 0
        var failed = 0
        orphans.forEach { path ->
            runCatching { store.delete(path) }
                .onSuccess { removed++ }
                .onFailure { failed++ }
        }
        return SweepResult(candidates.size, removed, failed).also {
            sweepLog.info("Orphan file sweep: {} checked, {} removed, {} failed", it.checked, it.removed, it.failed)
        }
    }

    // Why removing [orphans] of [checked] files looks like a wrong database rather than a few failed deletions.
    private fun skipReason(checked: Int, orphans: Int): String? = when {
        orphans == 0 -> null
        !files.hasRows() -> "the files table is empty"
        orphans > ORPHAN_SHARE_FLOOR && orphans * 2 > checked -> "more than half"
        else -> null
    }
}

/**
 * Runs [sweep] every [interval] (the first time one interval after the start) on [dispatcher], until this scope ends.
 * A sweep that throws an exception (the database is down) is logged by class name and the next one still runs.
 */
fun CoroutineScope.launchOrphanSweeps(
    interval: Duration,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    sweep: () -> Unit,
): Job = launch(dispatcher) {
    while (true) {
        delay(interval)
        try {
            sweep()
        } catch (e: Exception) {
            sweepLog.warn("Orphan file sweep failed: {}", describe(e))
        }
    }
}
