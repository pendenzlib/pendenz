package io.github.pendenzlib

import io.github.pendenzlib.claim.ClaimStrategy
import io.github.pendenzlib.claim.FairClaimStrategy
import io.github.pendenzlib.connection.TransactionTimeLimit
import java.time.Duration

/**
 * How a worker polls and runs tasks.
 *
 * @property parallelism how many tasks one worker runs at the same time; 4 by default.
 * @property pollInterval how long to wait when no task was found; 500 ms by default.
 * @property heartbeatInterval how often a running task refreshes its lock; 5 seconds by default.
 * @property lockTimeout how long other workers wait for this worker's heartbeat before they take its tasks
 *   over, at least twice [heartbeatInterval]; each claim and heartbeat writes now plus this value into the row.
 *   60 seconds by default. See ADR 0027.
 * @property executionTimeout how long a single handler may run before it is cancelled, for task types that do not
 *   set their own `TaskType.executionTimeout` (ADR 0039) and have no row in the execution timeout table
 *   (ADR 0060); 10 minutes by default.
 * @property shutdownTimeout how long a stopping worker lets running handlers finish before cancelling them
 *   and releasing their tasks; zero cancels at once. 30 seconds by default. See ADR 0005.
 * @property maintenanceInterval how often the worker runs its maintenance sweep beside the claim loop: the schedule
 *   check, the retention rules of its task types, and the removal of expired locks of cancelled tasks, of expired
 *   blocks and of starts outside every rate's window. The first sweep comes one interval after the start, one minute by
 *   default; zero means no maintenance on this worker, which then still checks the schedules at its start. See ADR
 *   0011, ADR 0029 and ADR 0033.
 * @property retentionBatchSize how many rows one retention statement removes at most; 1000 by default.
 * @property wakeUpStrategy how the worker waits when a poll found nothing; polling by default. See ADR 0014.
 * @property claimStrategy which due tasks a poll takes; fair across lanes by default. See ADR 0015.
 * @property refusedWriteRetryPeriod how long the write of an outcome is repeated when the database refuses it, before
 *   the attempt is recorded as failed, for task types that do not set their own `TaskType.refusedWriteRetryPeriod`;
 *   never more than half of [lockTimeout]. Zero writes once. Not given, or null, it is 300 ms, or half of
 *   [lockTimeout] where that is shorter. See ADR 0048.
 * @property promotionBatchSize how many due tasks one poll moves to `PENDING` at most, the longest due first.
 *   A poll that moved that many is followed by the next one without waiting. 10,000 by default. See ADR 0050.
 * @property cycleInterval how often the worker runs its pass for cycles beside the claim loop and the maintenance
 *   sweep: it finishes the cycles whose tasks are all finished and starts the planned cycles that are due and whose
 *   type is not paused. Null, the default, means [maintenanceInterval]; zero means no pass on this worker. The first
 *   pass comes one interval after the start. See ADR 0057. A planned cycle waits for the locks of cancelled tasks of
 *   its predecessor (ADR 0061); the lock a dead worker left is cleared only by a maintenance sweep, so a queue with
 *   cycles needs one: a worker with a [maintenanceInterval] above zero, or calls of `runMaintenance`.
 * @property clockTolerance how far the clock of the queue may differ from the time of the database before the
 *   worker logs a warning. Null, the default, means a tenth of [lockTimeout]. The worker compares at its start
 *   and every [maintenanceInterval]. See ADR 0058.
 * @property failureLogInterval how often a step the worker repeats, the poll, the wait for work, a part of the
 *   maintenance sweep or of the pass for cycles, writes its entry while it keeps failing. Failures in between
 *   are counted, and the next entry says how many; a line at INFO says when the step runs again. Elapsed
 *   time, not the clock of the queue. Zero logs every failure; one minute by default, at most one day.
 *   See ADR 0065.
 * @property transactionTimeout how long the worker waits in its own transactions for a statement, a lock or an
 *   answer of the database before it gives up and tries again; at most half of [lockTimeout]. Zero turns the limit
 *   off. Null, the default, means a third of [lockTimeout], 20 seconds with its default, and at least one second
 *   where half of [lockTimeout] is not shorter. The start of a planned cycle and an outcome that starts a cycle have
 *   no limit, because a query of the application runs in them. See ADR 0084.
 */
@Suppress("LongParameterList") // one parameter per knob, by design
public class WorkerOptions(
    public val parallelism: Int = DEFAULT_PARALLELISM,
    public val pollInterval: Duration = DEFAULT_POLL_INTERVAL,
    public val heartbeatInterval: Duration = DEFAULT_HEARTBEAT_INTERVAL,
    public val lockTimeout: Duration = DEFAULT_LOCK_TIMEOUT,
    public val executionTimeout: Duration = DEFAULT_EXECUTION_TIMEOUT,
    public val shutdownTimeout: Duration = DEFAULT_SHUTDOWN_TIMEOUT,
    public val maintenanceInterval: Duration = DEFAULT_MAINTENANCE_INTERVAL,
    public val retentionBatchSize: Int = DEFAULT_RETENTION_BATCH_SIZE,
    public val wakeUpStrategy: WorkerWakeUpStrategy = DEFAULT_WAKE_UP_STRATEGY,
    public val claimStrategy: ClaimStrategy = FairClaimStrategy(),
    refusedWriteRetryPeriod: Duration? = null,
    public val promotionBatchSize: Int = DEFAULT_PROMOTION_BATCH_SIZE,
    public val cycleInterval: Duration? = null,
    public val clockTolerance: Duration? = null,
    public val failureLogInterval: Duration = DEFAULT_FAILURE_LOG_INTERVAL,
    public val transactionTimeout: Duration? = null,
) {
    /** What the caller gave, null for the default: a builder keeps a given value and lets the default follow. */
    private val givenRefusedWriteRetryPeriod: Duration? = refusedWriteRetryPeriod

    public val refusedWriteRetryPeriod: Duration =
        refusedWriteRetryPeriod ?: minOf(DEFAULT_REFUSED_WRITE_RETRY_PERIOD, lockTimeout.dividedBy(2))

    /** How often the pass for cycles runs: [cycleInterval], or [maintenanceInterval] when that is not given. */
    internal val cyclePassInterval: Duration = cycleInterval ?: maintenanceInterval

    /** The tolerance of the clock comparison: [clockTolerance], or a tenth of [lockTimeout] when that is not given. */
    internal val allowedClockDifference: Duration = clockTolerance ?: lockTimeout.dividedBy(CLOCK_TOLERANCE_DIVISOR)

    /**
     * The limit of the worker's own transactions: [transactionTimeout], or its default when that is not given;
     * null when it is zero. In the coroutine context of a call of the application, such as the refresh of the
     * backlog gauges, it limits that call as well.
     */
    public val transactionTimeLimit: TransactionTimeLimit? =
        (transactionTimeout ?: resolveDefaultTransactionTimeout(lockTimeout))
            .takeIf { it > Duration.ZERO }
            ?.let { TransactionTimeLimit(it) }

    init {
        require(parallelism >= 1) { "parallelism must be at least 1" }
        // Below a millisecond the worker would wait for nothing: a busy loop of polls, heartbeats or timeouts
        require(pollInterval.toMillis() >= 1) { "pollInterval must be at least 1 ms, was $pollInterval" }
        require(heartbeatInterval.toMillis() >= 1) { "heartbeatInterval must be at least 1 ms, was $heartbeatInterval" }
        require(executionTimeout.toMillis() >= 1) { "executionTimeout must be at least 1 ms, was $executionTimeout" }
        // One late heartbeat must not cost the lock: at least two have to fit into it
        require(lockTimeout >= heartbeatInterval.multipliedBy(2)) {
            "lockTimeout must be at least twice the heartbeatInterval, was $lockTimeout and $heartbeatInterval"
        }
        require(!shutdownTimeout.isNegative) { "shutdownTimeout must not be negative" }
        require(!failureLogInterval.isNegative && failureLogInterval <= MAX_FAILURE_LOG_INTERVAL) {
            "failureLogInterval must be between zero and $MAX_FAILURE_LOG_INTERVAL, was $failureLogInterval; " +
                "zero logs every failure"
        }
        require(!maintenanceInterval.isNegative) { "maintenanceInterval must not be negative" }
        require(cycleInterval == null || !cycleInterval.isNegative) { "cycleInterval must not be negative" }
        // Zero turns a sweep or a pass off; below a millisecond it would run without a pause
        require(maintenanceInterval.isZero || maintenanceInterval.toMillis() >= 1) {
            "maintenanceInterval must be zero or at least 1 ms, was $maintenanceInterval"
        }
        require(cycleInterval == null || cycleInterval.isZero || cycleInterval.toMillis() >= 1) {
            "cycleInterval must be zero or at least 1 ms, was $cycleInterval"
        }
        require(clockTolerance == null || !clockTolerance.isNegative) {
            "clockTolerance must not be negative, was $clockTolerance"
        }
        // Below a millisecond the limit would round to zero, which the database takes for none
        require(transactionTimeout == null || transactionTimeout.isZero || transactionTimeout.toMillis() >= 1) {
            "transactionTimeout must be zero or at least 1 ms, was $transactionTimeout"
        }
        // A heartbeat that hangs until the limit must leave the next one time to renew the lock
        require(transactionTimeout == null || transactionTimeout <= lockTimeout.dividedBy(2)) {
            "transactionTimeout must be at most half the lockTimeout, was $transactionTimeout and $lockTimeout"
        }
        require(retentionBatchSize >= 1) { "retentionBatchSize must be at least 1" }
        require(promotionBatchSize >= 1) { "promotionBatchSize must be at least 1, was $promotionBatchSize" }
        require(!this.refusedWriteRetryPeriod.isNegative) {
            "refusedWriteRetryPeriod must not be negative, was ${this.refusedWriteRetryPeriod}"
        }
        // A stopping worker waits for a write in progress; half the lock timeout bounds every repeated write
        require(this.refusedWriteRetryPeriod <= lockTimeout.dividedBy(2)) {
            "refusedWriteRetryPeriod must be at most half the lockTimeout, " +
                "was ${this.refusedWriteRetryPeriod} and $lockTimeout"
        }
    }

    /** A builder that starts from these options, to change some of them. */
    public fun toBuilder(): Builder = Builder(this)

    /**
     * Builds [WorkerOptions] one setting at a time, for callers without
     * named arguments; every setting not given keeps the value of the
     * options it started from, the defaults for [WorkerOptions.builder].
     *
     * @param workerOptions what the builder starts from; a setting that is not given keeps its value.
     */
    @Suppress("TooManyFunctions") // one setter per option, the options dictate the count
    public class Builder internal constructor(
        workerOptions: WorkerOptions,
    ) {
        private var parallelism = workerOptions.parallelism
        private var pollInterval = workerOptions.pollInterval
        private var heartbeatInterval = workerOptions.heartbeatInterval
        private var lockTimeout = workerOptions.lockTimeout
        private var executionTimeout = workerOptions.executionTimeout
        private var shutdownTimeout = workerOptions.shutdownTimeout
        private var maintenanceInterval = workerOptions.maintenanceInterval
        private var retentionBatchSize = workerOptions.retentionBatchSize
        private var wakeUpStrategy = workerOptions.wakeUpStrategy
        private var claimStrategy = workerOptions.claimStrategy
        private var promotionBatchSize = workerOptions.promotionBatchSize
        private var cycleInterval = workerOptions.cycleInterval
        private var clockTolerance = workerOptions.clockTolerance
        private var failureLogInterval = workerOptions.failureLogInterval
        private var transactionTimeout = workerOptions.transactionTimeout

        // Null unless given: the default follows the lock timeout this builder ends up with
        private var refusedWriteRetryPeriod: Duration? = workerOptions.givenRefusedWriteRetryPeriod

        public fun parallelism(value: Int): Builder = apply { parallelism = value }

        public fun pollInterval(value: Duration): Builder = apply { pollInterval = value }

        public fun heartbeatInterval(value: Duration): Builder = apply { heartbeatInterval = value }

        public fun lockTimeout(value: Duration): Builder = apply { lockTimeout = value }

        public fun executionTimeout(value: Duration): Builder = apply { executionTimeout = value }

        public fun shutdownTimeout(value: Duration): Builder = apply { shutdownTimeout = value }

        public fun maintenanceInterval(value: Duration): Builder = apply { maintenanceInterval = value }

        public fun retentionBatchSize(value: Int): Builder = apply { retentionBatchSize = value }

        /** How the worker waits when a poll found nothing, for example `PostgresNotifyWorkerWakeUpStrategy`. */
        public fun wakeUpStrategy(value: WorkerWakeUpStrategy): Builder = apply { wakeUpStrategy = value }

        /** Which due tasks a poll takes; `FairClaimStrategy` by default, `FifoClaimStrategy` for arrival order. */
        public fun claimStrategy(value: ClaimStrategy): Builder = apply { claimStrategy = value }

        /** How long a write the database refuses is repeated, at most half the lock timeout (ADR 0048). */
        public fun refusedWriteRetryPeriod(value: Duration): Builder = apply { refusedWriteRetryPeriod = value }

        /** How many due tasks one poll moves to `PENDING` at most (ADR 0050). */
        public fun promotionBatchSize(value: Int): Builder = apply { promotionBatchSize = value }

        /** How often the pass for cycles runs; null follows the maintenance interval, zero turns it off (ADR 0057). */
        public fun cycleInterval(value: Duration?): Builder = apply { cycleInterval = value }

        /** How far the clock may differ from the database's time; null is a tenth of the lock timeout (ADR 0058). */
        public fun clockTolerance(value: Duration?): Builder = apply { clockTolerance = value }

        /** How often a step that keeps failing writes its entry; zero logs every failure (ADR 0065). */
        public fun failureLogInterval(value: Duration): Builder = apply { failureLogInterval = value }

        /**
         * How long the worker waits for the database; null, the default, means a third of the lock timeout, raised to
         * one second for a short lock timeout but never above half of it; zero means no limit (ADR 0084).
         */
        public fun transactionTimeout(value: Duration?): Builder = apply { transactionTimeout = value }

        public fun build(): WorkerOptions =
            WorkerOptions(
                parallelism = parallelism,
                pollInterval = pollInterval,
                heartbeatInterval = heartbeatInterval,
                lockTimeout = lockTimeout,
                executionTimeout = executionTimeout,
                shutdownTimeout = shutdownTimeout,
                maintenanceInterval = maintenanceInterval,
                retentionBatchSize = retentionBatchSize,
                wakeUpStrategy = wakeUpStrategy,
                claimStrategy = claimStrategy,
                refusedWriteRetryPeriod = refusedWriteRetryPeriod,
                promotionBatchSize = promotionBatchSize,
                cycleInterval = cycleInterval,
                clockTolerance = clockTolerance,
                failureLogInterval = failureLogInterval,
                transactionTimeout = transactionTimeout,
            )
    }

    public companion object {
        /** A builder that starts from the defaults. */
        @JvmStatic
        public fun builder(): Builder = Builder(WorkerOptions())

        public const val DEFAULT_PARALLELISM: Int = 4

        @JvmField
        public val DEFAULT_POLL_INTERVAL: Duration = Duration.ofMillis(500)

        @JvmField
        public val DEFAULT_HEARTBEAT_INTERVAL: Duration = Duration.ofSeconds(5)

        @JvmField
        public val DEFAULT_LOCK_TIMEOUT: Duration = Duration.ofSeconds(60)

        @JvmField
        public val DEFAULT_EXECUTION_TIMEOUT: Duration = Duration.ofMinutes(10)

        @JvmField
        public val DEFAULT_SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(30)

        @JvmField
        public val DEFAULT_MAINTENANCE_INTERVAL: Duration = Duration.ofMinutes(1)

        @JvmField
        public val DEFAULT_FAILURE_LOG_INTERVAL: Duration = Duration.ofMinutes(1)

        private val MAX_FAILURE_LOG_INTERVAL: Duration = Duration.ofDays(1)

        public const val DEFAULT_RETENTION_BATCH_SIZE: Int = 1000
        public const val DEFAULT_PROMOTION_BATCH_SIZE: Int = 10_000

        @JvmField
        public val DEFAULT_WAKE_UP_STRATEGY: WorkerWakeUpStrategy = WorkerWakeUpStrategy.POLLING

        /** The part of [lockTimeout] that is the default of [clockTolerance]: a tenth. */
        private const val CLOCK_TOLERANCE_DIVISOR = 10L

        /** The part of [lockTimeout] that is the default of [transactionTimeout]: a third. */
        private const val TRANSACTION_TIMEOUT_DIVISOR = 3L

        /** Shorter only where half the lock timeout is: a slow moment must not end the polls of a short one. */
        private val MIN_DEFAULT_TRANSACTION_TIMEOUT: Duration = Duration.ofSeconds(1)

        private fun resolveDefaultTransactionTimeout(lockTimeout: Duration): Duration =
            minOf(
                maxOf(lockTimeout.dividedBy(TRANSACTION_TIMEOUT_DIVISOR), MIN_DEFAULT_TRANSACTION_TIMEOUT),
                lockTimeout.dividedBy(2),
            )

        /** The default of [refusedWriteRetryPeriod] where half the lock timeout is not shorter. */
        @JvmField
        public val DEFAULT_REFUSED_WRITE_RETRY_PERIOD: Duration = Duration.ofMillis(300)
    }
}
