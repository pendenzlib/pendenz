package io.github.pendenzlib.micrometer

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.connection.TransactionTimeLimit
import io.github.pendenzlib.cycle.CycleEvent
import io.github.pendenzlib.cycle.FinishedCycle
import io.github.pendenzlib.listener.OperatorMove
import io.github.pendenzlib.listener.TaskListener
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Micrometer meters for one queue: counters and timers from the listener
 * events, and, once [watchBacklog] runs, gauges for what waits in the
 * table and for every schedule. See ADR 0022 for the meters and their
 * tags, including the handler decisions of ADR 0035, and ADR 0034 for the
 * schedule gauges.
 *
 * Register it on the builder with `listener(metrics)`. Use one instance per
 * queue and tell queues apart with [tags], such as `queue=billing`.
 *
 * @param meterRegistry where the meters go.
 * @param tags added to every meter.
 * @param clock the clock the queue runs on; durations of runs that did not succeed are measured with it
 *   from the claim on, and the age of the oldest due task and the distances of the schedule gauges at every
 *   scrape.
 */
@Suppress("TooManyFunctions") // one method per listener event, the interface dictates the count
public class PendenzMetrics<ID : Any>
    @JvmOverloads
    constructor(
        private val meterRegistry: MeterRegistry,
        tags: Iterable<Tag> = Tags.empty(),
        private val clock: Clock = Clock.systemUTC(),
    ) : TaskListener<ID> {
        private val tags: Tags = Tags.of(tags)
        private val backlogGaugeRegistrar = BacklogGaugeRegistrar(meterRegistry, this.tags, clock)
        private val scheduleGaugeRegistrar = ScheduleGaugeRegistrar(meterRegistry, this.tags, clock)

        override fun onEnqueued(
            id: ID,
            taskType: String,
        ) {
            recordEnqueued(taskType, 1)
        }

        override fun onClaimed(task: TaskContext<ID>) {
            getTimer(WAIT, "Time from a task's run time to its claim", Tags.of(TYPE, task.type))
                .record(Duration.between(task.dueAt, task.claimedAt).coerceAtLeast(Duration.ZERO))
        }

        override fun onSucceeded(
            task: TaskContext<ID>,
            runDuration: Duration,
        ) {
            recordExecution(task, "succeeded", null, runDuration)
        }

        override fun onRetryScheduled(
            task: TaskContext<ID>,
            error: Throwable,
            nextAttemptTime: Instant,
        ) {
            recordExecution(task, "retry", error)
        }

        override fun onRejected(
            task: TaskContext<ID>,
            reason: String,
        ) {
            recordExecution(task, "rejected", null)
        }

        override fun onFailed(
            task: TaskContext<ID>,
            error: Throwable,
        ) {
            recordExecution(task, "failed", error)
        }

        override fun onReleased(task: TaskContext<ID>) {
            recordExecution(task, "released", null)
        }

        override fun onOutcomeDropped(task: TaskContext<ID>) {
            recordExecution(task, "dropped", null)
        }

        override fun onExpiredLockNotRecorded(
            task: TaskContext<ID>,
            error: Throwable,
        ) {
            Counter
                .builder(UNRECORDED)
                .description("Expired locks whose failed attempt the table did not take; the task stays RUNNING")
                .tags(tags.and(TYPE, task.type))
                .register(meterRegistry)
                .increment()
        }

        override fun onDeferred(
            task: TaskContext<ID>,
            runAt: Instant,
            reason: String,
        ) {
            recordExecution(task, "deferred", null)
        }

        override fun onHandedOver(
            task: TaskContext<ID>,
            reason: String,
        ) {
            recordExecution(task, "handed_over", null)
        }

        override fun onResourceBlocked(
            resource: String,
            blockedUntil: Instant,
            reason: String,
        ) {
            Counter
                .builder(RESOURCE_BLOCKS)
                .description("Resource blocks reported by a handler or set through the API")
                .tags(tags)
                .register(meterRegistry)
                .increment()
        }

        override fun onRetentionApplied(
            taskType: String,
            taskCount: Int,
        ) {
            getCounter(
                RETENTION,
                "Finished tasks deleted or archived by retention",
                taskType,
            ).increment(taskCount.toDouble())
        }

        override fun onHeld(
            id: ID,
            taskType: String,
            reason: String,
        ) {
            recordHeld(taskType, 1)
        }

        override fun onOperatorMove(move: OperatorMove<ID>) {
            Counter
                .builder(TASK_OPERATIONS)
                .description("Tasks restarted, completed, held, resumed or cancelled by an operator")
                .tags(tags)
                .tags(TYPE, move.taskType, OPERATION, move.operation.name.lowercase())
                .register(meterRegistry)
                .increment()
        }

        override fun onCycleStarted(event: CycleEvent<ID>) {
            recordCycleOperation(event)
            recordEnqueued(event.taskType, event.taskCount)
            recordHeld(event.taskType, event.heldTaskCount)
        }

        override fun onCycleMoved(event: CycleEvent<ID>) {
            recordCycleOperation(event)
        }

        override fun onCycleFinished(cycle: FinishedCycle<ID>) {
            Counter
                .builder(CYCLES_FINISHED)
                .description("Cycles marked FINISHED, by whether any of their tasks had failed")
                .tags(tags)
                .tags(TYPE, cycle.taskType, FAILURES, if (cycle.failedTaskCount == 0) FAILURES_NONE else FAILURES_SOME)
                .register(meterRegistry)
                .increment()
        }

        /**
         * Reads [Pendenz.readBacklog] and [Pendenz.readSchedules] once and updates the
         * backlog and schedule gauges; throws when a query fails. A queue
         * without schedules issues no query for them.
         *
         * @param pendenz the queue whose tables are read.
         */
        public suspend fun refreshBacklog(pendenz: Pendenz<*>) {
            backlogGaugeRegistrar.update(pendenz.readBacklog())
            scheduleGaugeRegistrar.update(pendenz.readSchedules())
        }

        /**
         * Like [refreshBacklog] for callers without coroutines that schedule
         * the refresh themselves, such as Spring's `@Scheduled` or Quartz:
         * blocks until the gauges are updated.
         *
         * @param pendenz the queue whose tables are read.
         */
        public fun refreshBacklogBlocking(pendenz: Pendenz<*>) {
            runBlocking { refreshBacklog(pendenz) }
        }

        /**
         * Refreshes the backlog and schedule gauges every [interval] in [scope], until the
         * scope ends or the returned job is cancelled. A failed query is
         * logged and the gauges keep their last values. Scrapes read those
         * values and never touch the database.
         *
         * A read on a connection that has gone silent holds the refresh and the end of [scope], unless the
         * scope carries a [TransactionTimeLimit].
         *
         * @param pendenz the queue whose tables are read.
         * @param interval at least one millisecond; 30 seconds by default.
         */
        @JvmOverloads
        public fun watchBacklog(
            pendenz: Pendenz<*>,
            scope: CoroutineScope,
            interval: Duration = DEFAULT_BACKLOG_INTERVAL,
        ): Job {
            requirePositive(interval)
            return scope.launch(CoroutineName("pendenz-backlog")) {
                while (isActive) {
                    refreshBacklogAndLogFailure(pendenz)
                    delay(interval.toMillis())
                }
            }
        }

        /**
         * Like [watchBacklog] for callers without coroutines, such as Java:
         * refreshes on [executor] every [interval] until the returned future is
         * cancelled.
         *
         * @param pendenz the queue whose tables are read.
         * @param interval at least one millisecond; 30 seconds by default.
         */
        @JvmOverloads
        public fun watchBacklog(
            pendenz: Pendenz<*>,
            executor: ScheduledExecutorService,
            interval: Duration = DEFAULT_BACKLOG_INTERVAL,
        ): ScheduledFuture<*> {
            requirePositive(interval)
            return executor.scheduleWithFixedDelay(
                { runBlocking { refreshBacklogAndLogFailure(pendenz) } },
                0,
                interval.toMillis(),
                TimeUnit.MILLISECONDS,
            )
        }

        /** Zero would read the backlog in a loop without a pause. */
        private fun requirePositive(interval: Duration) {
            require(interval.toMillis() >= 1) { "the backlog interval must be at least 1 ms, was $interval" }
        }

        // A failed refresh must not end the loop; the next one may succeed.
        @Suppress("TooGenericExceptionCaught")
        private suspend fun refreshBacklogAndLogFailure(pendenz: Pendenz<*>) {
            try {
                refreshBacklog(pendenz)
            } catch (exception: Exception) {
                // Ends the watch when it was cancelled; a CancellationException of the store alone does not
                currentCoroutineContext().ensureActive()
                log.warn("reading the backlog or the schedules failed, the gauges keep their last values", exception)
            }
        }

        private fun recordExecution(
            task: TaskContext<ID>,
            outcome: String,
            error: Throwable?,
            duration: Duration = Duration.between(task.claimedAt, clock.instant()),
        ) {
            val exception = error?.javaClass?.let { it.simpleName.ifEmpty { it.name } } ?: "none"
            val meterTags = Tags.of(TYPE, task.type, OUTCOME, outcome, EXCEPTION, exception)
            getTimer(EXECUTION, "Runs of a handler, by how they ended", meterTags)
                .record(duration.coerceAtLeast(Duration.ZERO))
        }

        private fun recordEnqueued(
            taskType: String,
            count: Int,
        ) {
            getCounter(ENQUEUED, "Tasks stored by enqueue and by cycle starts", taskType).increment(count.toDouble())
        }

        /** The reason is no tag: a rule may compute it from the payload, and tag values would grow with the data. */
        private fun recordHeld(
            taskType: String,
            count: Int,
        ) {
            if (count == 0) return
            getCounter(HELD, "Tasks put on hold when they were enqueued, replaced or started with a cycle", taskType)
                .increment(count.toDouble())
        }

        private fun recordCycleOperation(event: CycleEvent<ID>) {
            Counter
                .builder(CYCLES)
                .description("Operations on cycles: start, pause, resume, resume_held, cancel, plan, replan")
                .tags(tags)
                .tags(
                    TYPE,
                    event.taskType,
                    OPERATION,
                    event.operation.name
                        .lowercase()
                        .removeSuffix("_cycle"),
                ).register(meterRegistry)
                .increment()
        }

        private fun getCounter(
            name: String,
            description: String,
            taskType: String,
        ): Counter =
            Counter
                .builder(name)
                .description(description)
                .tags(tags)
                .tag(TYPE, taskType)
                .register(meterRegistry)

        private fun getTimer(
            name: String,
            description: String,
            meterTags: Tags,
        ): Timer =
            Timer
                .builder(name)
                .description(description)
                .tags(tags)
                .tags(meterTags)
                .register(meterRegistry)

        public companion object {
            /** How often [watchBacklog] reads the backlog unless told otherwise. */
            @JvmField
            public val DEFAULT_BACKLOG_INTERVAL: Duration = Duration.ofSeconds(30)

            public const val ENQUEUED: String = "pendenz.tasks.enqueued"
            public const val WAIT: String = "pendenz.tasks.wait"
            public const val EXECUTION: String = "pendenz.tasks.execution"

            /**
             * Counts the tasks put on hold by the rule of their type: at an enqueue, a replacement or the start
             * of a cycle (ADR 0054). Holds, resumes and cancels by an operator are in [TASK_OPERATIONS].
             */
            public const val HELD: String = "pendenz.tasks.held"
            public const val RETENTION: String = "pendenz.tasks.retention"
            public const val TASK_OPERATIONS: String = "pendenz.tasks.operations"
            public const val CYCLES: String = "pendenz.cycles.operations"

            /**
             * Counts the ends of cycles: every time the pass marks a cycle FINISHED, so a cycle that a restart
             * reopened and that finished again is counted twice (ADR 0068). Cancelled cycles are in [CYCLES].
             */
            public const val CYCLES_FINISHED: String = "pendenz.cycles.finished"
            public const val BACKLOG: String = "pendenz.tasks.backlog"
            public const val BACKLOG_OLDEST: String = "pendenz.tasks.backlog.oldest"
            public const val SCHEDULE_NEXT_RUN: String = "pendenz.schedules.next.run"
            public const val SCHEDULE_LAST_SUCCESS: String = "pendenz.schedules.last.success"

            /**
             * Counts the times a worker could not record an expired lock and left the task `RUNNING` (ADR 0049):
             * once per worker and lock timeout while the row refuses the write.
             */
            public const val UNRECORDED: String = "pendenz.tasks.unrecorded"

            /** Counts resource blocks; it carries only the common tags, since resource names grow with the data. */
            public const val RESOURCE_BLOCKS: String = "pendenz.resources.blocked"

            /** Tag key: the task type, on every meter but [RESOURCE_BLOCKS]. */
            public const val TYPE: String = "type"

            /** Tag key on [CYCLES_FINISHED]: [FAILURES_NONE] or [FAILURES_SOME]. */
            public const val FAILURES: String = "failures"

            /** Value of [FAILURES]: no task of the cycle was FAILED when it was marked FINISHED. */
            public const val FAILURES_NONE: String = "none"

            /** Value of [FAILURES]: at least one task of the cycle was FAILED when it was marked FINISHED. */
            public const val FAILURES_SOME: String = "some"

            /**
             * Tag key of [EXECUTION]: how the run ended, such as `succeeded`, `retry`, `failed`, or the handler's
             * decisions `deferred` and `handed_over`.
             */
            public const val OUTCOME: String = "outcome"

            /**
             * Tag key of [EXECUTION]: the simple class name of what the handler threw for `retry` and `failed`,
             * `none` otherwise.
             */
            public const val EXCEPTION: String = "exception"

            /**
             * Tag key of [TASK_OPERATIONS] and [CYCLES]: the operation in lower case, such as `restart` or `cancel`;
             * for cycles without the suffix, such as `start`, `pause` or `plan`.
             */
            public const val OPERATION: String = "operation"

            /** Tag key of [SCHEDULE_NEXT_RUN] and [SCHEDULE_LAST_SUCCESS]: the schedule's name. */
            public const val SCHEDULE: String = "schedule"

            /** Tag key of [BACKLOG]: the task status counted. */
            public const val STATUS: String = "status"

            private val log = LoggerFactory.getLogger(PendenzMetrics::class.java)
        }
    }
