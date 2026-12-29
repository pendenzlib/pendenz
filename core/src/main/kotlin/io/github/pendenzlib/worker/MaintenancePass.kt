package io.github.pendenzlib.worker

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.FINISHED_STATUSES
import io.github.pendenzlib.FailureLogLimiter
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.cycle.CyclePass
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schedule.ScheduleOccurrencePlanner
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.TimeLimitedTaskStore
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** The step of the sweep as a whole in the count of repeated failures (ADR 0065). */
private const val SWEEP_STEP_NAME = "the sweep"

/**
 * One maintenance sweep: schedules get their next occurrence (ADR 0033),
 * and retention runs over all registered task types (ADR 0011). Cycles
 * are finished by the [CyclePass] (ADR 0057). Rows go in batches of [WorkerOptions.retentionBatchSize]
 * so that a large backlog never holds one long lock.
 *
 * @param storeWithoutTimeLimit the store of the queue as the builder has it; the sweep adds the time limit of the
 *   options.
 * @param taskRegistry the schedules, and the types with their rules of retention.
 * @param clock gives the time that decides what is old enough and what has expired.
 * @param workerOptions gives the batch size, the interval of the sweep and of its failure log, and the time limit.
 * @param taskListener hears after the commit of inserted occurrences and, per type, of how many tasks retention
 *   removed; not of removed cycles, blocks or starts.
 */
internal class MaintenancePass<ID : Any>(
    storeWithoutTimeLimit: TaskStore<ID>,
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val workerOptions: WorkerOptions,
    private val taskListener: TaskListener<ID>,
) {
    private val taskStore = TimeLimitedTaskStore.of(storeWithoutTimeLimit, workerOptions)
    private val log = LoggerFactory.getLogger(MaintenancePass::class.java)
    private val occurrencePlanner = ScheduleOccurrencePlanner(taskStore, taskRegistry.schedules)
    private val failureLogLimiter = FailureLogLimiter(workerOptions.failureLogInterval)

    /**
     * Runs the sweep every [WorkerOptions.maintenanceInterval], the first
     * time one interval after the start, until cancelled; zero means no
     * maintenance on this worker (ADR 0029). A failed sweep is logged, not fatal.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun runRegularly(workerId: String) {
        if (workerOptions.maintenanceInterval.isZero) return
        while (true) {
            delay(workerOptions.maintenanceInterval.toMillis())
            try {
                run()
            } catch (exception: Exception) {
                rethrowWhenStopped(exception)
                failureLogLimiter.recordFailure(SWEEP_STEP_NAME)?.let { leftOut ->
                    log.error(
                        "worker {} could not run maintenance, retrying after {}{}",
                        workerId,
                        workerOptions.maintenanceInterval,
                        FailureLogLimiter.formatLeftOut(leftOut),
                        exception,
                    )
                }
            }
        }
    }

    /**
     * One sweep: schedules, expired locks of cancelled tasks, expired resource blocks, starts
     * older than every rate's window, then every retention rule; returns how many rows retention removed.
     */
    suspend fun run(): Int {
        checkSchedules()
        runAndLogFailure("clearing expired locks of cancelled tasks") { unlockExpiredCancelled() }
        runAndLogFailure("deleting expired resource blocks") { deleteExpiredBlocks() }
        runAndLogFailure("deleting old resource starts") { deleteOldResourceStarts() }
        return taskRegistry.taskTypes.sumOf { type ->
            runAndLogFailure("retention of type ${type.name}") {
                applyRetention(type)
            } ?: 0
        }
    }

    /**
     * Runs one part of the sweep; a failure is logged and the other parts still run. A part that keeps
     * failing writes its entry once per [WorkerOptions.failureLogInterval] (ADR 0065).
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> runAndLogFailure(
        stepName: String,
        part: suspend () -> T,
    ): T? =
        try {
            part().also {
                failureLogLimiter.recordSuccess(stepName)?.let { leftOut ->
                    log.info("maintenance runs again at {}; ${FailureLogLimiter.RUNS_AGAIN}", stepName, leftOut)
                }
            }
        } catch (exception: Exception) {
            // A timeout of the store's own must not end the sweeps of a worker, or the worker at its start
            rethrowWhenStopped(exception)
            failureLogLimiter.recordFailure(stepName)?.let { leftOut ->
                log.error(
                    "maintenance failed at {}, going on with the rest{}",
                    stepName,
                    FailureLogLimiter.formatLeftOut(leftOut),
                    exception,
                )
            }
            null
        }

    /**
     * Inserts the next occurrence of every schedule that has none open
     * (ADR 0033), each in a transaction of its own; a schedule that fails
     * is logged and the others still get theirs.
     */
    suspend fun checkSchedules() {
        occurrencePlanner.schedules.forEach { scheduled ->
            runAndLogFailure("checking schedule ${scheduled.name}") {
                val occurrence =
                    taskStore.runInTransaction { transaction ->
                        occurrencePlanner.ensureOpenOccurrence(transaction, scheduled, clock.instant())
                    }
                taskStore.runAfterCommit { occurrence?.report(taskListener) }
            }
        }
    }

    /** Clears locks a dead worker left on tasks cancelled while it ran them (ADR 0031). */
    private suspend fun unlockExpiredCancelled() {
        val clearedLockCount =
            taskStore.runInTransaction { transaction ->
                taskStore.unlockExpiredCancelled(transaction, clock.instant())
            }
        if (clearedLockCount > 0) log.info("{} expired lock(s) of cancelled tasks cleared", clearedLockCount)
    }

    /** Deletes blocks whose time has passed (ADR 0035); the listener event of each block is its history. */
    private suspend fun deleteExpiredBlocks() {
        val blocks = taskStore.resourceBlocks ?: return
        val deletedBlockCount =
            taskStore.runInTransaction { transaction ->
                blocks.deleteExpired(transaction, clock.instant())
            }
        if (deletedBlockCount > 0) log.info("{} expired resource block(s) deleted", deletedBlockCount)
    }

    /**
     * Deletes the starts older than the longest window of all rates, or all
     * of them when there is no rate (ADR 0040); no poll counts them any more.
     */
    private suspend fun deleteOldResourceStarts() {
        val rates = taskStore.resourceRates ?: return
        val deletedStartCount =
            taskStore.runInTransaction { transaction ->
                val now = clock.instant()
                val longestPeriod = rates.readRates(transaction).maxOfOrNull { it.period }
                rates.deleteStartsBefore(transaction, if (longestPeriod == null) now else now.minus(longestPeriod))
            }
        if (deletedStartCount > 0) log.debug("{} old resource start(s) deleted", deletedStartCount)
    }

    /**
     * Removes the type's finished tasks past their retention, each rule over
     * its statuses (ADR 0045), then its finished cycles that have no task
     * left; returns how many tasks went. Cycle rows are logged but not
     * counted, the listener hears of tasks.
     */
    private suspend fun applyRetention(type: TaskType<*>): Int {
        val rules = taskStore.createRetentionRules(type.name, type.retention, FINISHED_STATUSES)
        if (rules.isEmpty()) return 0
        val removedTaskCount =
            rules.sumOf { rule ->
                removeInBatches(type.name, rule.retentionPeriod, "task(s)", rule.remove)
            }
        if (removedTaskCount > 0) taskListener.onRetentionApplied(type.name, removedTaskCount)
        taskStore.cycles?.let { cycles ->
            removeInBatches(
                type.name,
                rules.minOf { it.retentionPeriod },
                "cycle(s)",
            ) { transaction, before, limit -> cycles.deleteFinishedCycles(transaction, type.name, before, limit) }
        }
        return removedTaskCount
    }

    private suspend fun removeInBatches(
        taskType: String,
        retentionPeriod: Duration,
        stepName: String,
        batch: (transaction: StoreTransaction, finishedBefore: Instant, limit: Int) -> Int,
    ): Int {
        val limit = workerOptions.retentionBatchSize
        var totalRemovedRowCount = 0
        do {
            val finishedBefore = clock.instant().minus(retentionPeriod)
            val removedRowCount =
                taskStore.runInTransaction { transaction ->
                    batch(transaction, finishedBefore, limit)
                }
            totalRemovedRowCount += removedRowCount
        } while (removedRowCount == limit)
        if (totalRemovedRowCount >
            0
        ) {
            log.info("retention removed {} finished {} of type {}", totalRemovedRowCount, stepName, taskType)
        }
        return totalRemovedRowCount
    }
}

/**
 * One rule that removes rows of some finished statuses once [retentionPeriod] has passed since they finished.
 *
 * @property retentionPeriod how long a finished row stays.
 * @property remove deletes or archives up to `limit` rows that finished before `finishedBefore` and returns how many; a
 *   row without a finish time counts by its creation time.
 */
private class RetentionRule(
    val retentionPeriod: Duration,
    val remove: (transaction: StoreTransaction, finishedBefore: Instant, limit: Int) -> Int,
)

/** The rules of [retention] over the finished [statuses] of [taskType]; none for rows that are kept (ADR 0045). */
private fun TaskStore<*>.createRetentionRules(
    taskType: String,
    retention: Retention,
    statuses: Set<TaskStatus>,
): List<RetentionRule> =
    when (retention) {
        Retention.Keep -> {
            emptyList()
        }

        is Retention.Delete -> {
            listOf(
                RetentionRule(
                    retention.retentionPeriod,
                ) { transaction, before, limit -> deleteFinished(transaction, taskType, statuses, before, limit) },
            )
        }

        is Retention.Archive -> {
            listOf(
                RetentionRule(retention.retentionPeriod) { transaction, before, limit ->
                    archiveFinished(transaction, taskType, statuses, before, limit, retention.archiveTable)
                },
            )
        }

        is Retention.ByStatus -> {
            createRetentionRules(taskType, retention.succeeded, setOf(TaskStatus.SUCCEEDED)) +
                createRetentionRules(taskType, retention.failed, setOf(TaskStatus.FAILED)) +
                createRetentionRules(taskType, retention.cancelled, setOf(TaskStatus.CANCELLED))
        }
    }
