package io.github.pendenzlib

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.TimeLimitedTaskStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/**
 * Inserts what code declares into the tables that hold what applies,
 * only where a table has no row yet, so that a change by an operator
 * survives a restart: the limits and rates of the task types (ADR 0017,
 * ADR 0040) and the recurrences of the builder (ADR 0059). Each of the
 * two is done once per queue, once it has worked and is committed.
 *
 * Rows go in the order of their names, so that two queues that insert the
 * same new names at once wait for each other and do not deadlock. Every
 * transaction has the time limit of the worker's own (ADR 0084, ADR 0086).
 */
internal class RuntimeSettingSeeder<ID : Any>(
    private val store: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val declaredRecurrences: List<CycleRecurrenceSetting>,
) {
    private val log = LoggerFactory.getLogger(RuntimeSettingSeeder::class.java)

    // One each: a wait for the recurrence table must not hold back the limits of a worker that starts (ADR 0086)
    private val limitSeeding = Mutex()
    private val recurrenceSeeding = Mutex()

    @Volatile
    private var limitsSeeded = false

    @Volatile
    private var recurrencesSeeded = false

    /** For `runPending`: a failure is the caller's. */
    suspend fun insertAll(options: WorkerOptions) {
        insertLimitsAndRates(options)
        insertRecurrences(options)
    }

    suspend fun insertLimitsAndRates(options: WorkerOptions) {
        val limits = store.resourceLimits ?: return
        if (limitsSeeded) return
        limitSeeding.withLock {
            if (limitsSeeded) return
            val defaults = registry.types.mapNotNull { it.resource.defaultLimit }.sortedBy { it.name }
            val defaultRates = registry.types.mapNotNull { it.resource.defaultRate }.sortedBy { it.name }
            val rates = store.resourceRates
            if (defaults.isNotEmpty() || (rates != null && defaultRates.isNotEmpty())) {
                TimeLimitedTaskStore.of(store, options).runInTransaction { transaction ->
                    defaults.forEach { limits.seedLimit(transaction, it) }
                    if (rates != null) defaultRates.forEach { rates.seedRate(transaction, it) }
                }
            }
            // Inside a transaction of the application only its commit makes the rows last (ADR 0086)
            store.runAfterCommit { limitsSeeded = true }
        }
    }

    suspend fun insertRecurrences(options: WorkerOptions) {
        if (recurrencesSeeded) return
        recurrenceSeeding.withLock {
            if (recurrencesSeeded) return
            if (declaredRecurrences.isNotEmpty()) {
                // The builder refuses a declared recurrence on a store without the table
                val recurrences = checkNotNull(store.cycleRecurrences) { "recurring cycles are not enabled" }
                TimeLimitedTaskStore.of(store, options).runInTransaction { transaction ->
                    declaredRecurrences.sortedBy { it.type }.forEach { recurrences.seedRecurrence(transaction, it) }
                }
            }
            store.runAfterCommit { recurrencesSeeded = true }
        }
    }

    /**
     * For `runMaintenance`, whose parts each fail alone: a recurrence table that is missing or refuses a
     * declared row must not keep the schedules, the retention and the pass for cycles from running. The
     * failure is logged and the next call tries again.
     */
    @Suppress("TooGenericExceptionCaught") // a part of the maintenance that fails must not end the others
    suspend fun insertRecurrencesAndLogFailure(options: WorkerOptions) {
        try {
            insertRecurrences(options)
        } catch (exception: Exception) {
            rethrowWhenStopped(exception)
            log.error(
                "the declared recurrences of cycles could not be inserted, the next maintenance tries again",
                exception,
            )
        }
    }
}
