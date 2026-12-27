package io.github.pendenzlib

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/**
 * Inserts what code declares into the tables that hold what applies,
 * only where a table has no row yet, so that a change by an operator
 * survives a restart: the limits and rates of the task types (ADR 0017,
 * ADR 0040) and the recurrences of the builder (ADR 0059). Each of the
 * two is done once per queue, once it has worked; a failed attempt is
 * tried again by the next start.
 */
internal class RuntimeSettingSeeder<ID : Any>(
    private val store: TaskStore<ID>,
    private val registry: TaskRegistry<ID>,
    private val declaredRecurrences: List<CycleRecurrenceSetting>,
) {
    private val log = LoggerFactory.getLogger(RuntimeSettingSeeder::class.java)
    private val seeding = Mutex()

    @Volatile
    private var limitsSeeded = false

    @Volatile
    private var recurrencesSeeded = false

    /** For a worker and `runPending`: a failure is the caller's. */
    suspend fun insertAll() {
        insertLimitsAndRates()
        insertRecurrences()
    }

    private suspend fun insertLimitsAndRates() {
        val limits = store.resourceLimits ?: return
        if (limitsSeeded) return
        seeding.withLock {
            if (limitsSeeded) return
            val defaults = registry.types.mapNotNull { it.resource.defaultLimit }
            val defaultRates = registry.types.mapNotNull { it.resource.defaultRate }
            val rates = store.resourceRates
            if (defaults.isNotEmpty() || (rates != null && defaultRates.isNotEmpty())) {
                store.runInTransaction { transaction ->
                    defaults.forEach { limits.seedLimit(transaction, it) }
                    if (rates != null) defaultRates.forEach { rates.seedRate(transaction, it) }
                }
            }
            limitsSeeded = true
        }
    }

    private suspend fun insertRecurrences() {
        if (recurrencesSeeded) return
        seeding.withLock {
            if (recurrencesSeeded) return
            if (declaredRecurrences.isNotEmpty()) {
                // The builder refuses a declared recurrence on a store without the table
                val recurrences = checkNotNull(store.cycleRecurrences) { "recurring cycles are not enabled" }
                store.runInTransaction { transaction ->
                    declaredRecurrences.forEach { recurrences.seedRecurrence(transaction, it) }
                }
            }
            recurrencesSeeded = true
        }
    }

    /**
     * For `runMaintenance`, whose parts each fail alone: a recurrence table that is missing or refuses a
     * declared row must not keep the schedules, the retention and the pass for cycles from running. The
     * failure is logged and the next call tries again.
     */
    @Suppress("TooGenericExceptionCaught") // a part of the maintenance that fails must not end the others
    suspend fun insertRecurrencesAndLogFailure() {
        try {
            insertRecurrences()
        } catch (exception: Exception) {
            rethrowWhenStopped(exception)
            log.error(
                "the declared recurrences of cycles could not be inserted, the next maintenance tries again",
                exception,
            )
        }
    }
}
