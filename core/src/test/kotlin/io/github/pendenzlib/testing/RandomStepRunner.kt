package io.github.pendenzlib.testing

import io.github.pendenzlib.DuplicateKeyAction
import io.github.pendenzlib.EnqueueOptions
import io.github.pendenzlib.EnqueueRequest
import io.github.pendenzlib.FailedAttempt
import io.github.pendenzlib.HandOverException
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.ResourceUnavailableException
import io.github.pendenzlib.Retention
import io.github.pendenzlib.RetryLaterException
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskRecord
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskStatusTransitionUtils
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleResource
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.store.TaskStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.Instant

/**
 * Carries out [RandomStep]s on one queue and says as text what they did, so that two queues on different stores can
 * be compared step by step.
 *
 * The queue has its own clock, which every handler run moves on. Two workers share the store: the first runs what is
 * due, the second only while a handler of a task runs, as its [ErrandRun.interruptions] say. Everything runs in one
 * coroutine, one call after the other.
 *
 * @param store an empty store with cycles and every optional table.
 */
class RandomStepRunner(
    store: TaskStore<Long>,
) {
    /** The result of the type `survey`, which its validator can refuse. */
    @Serializable
    data class Answer(
        val isUsable: Boolean,
    )

    private val clock = MutableClock()
    private val eventRecorder = ListenerEventRecorder()
    private val handlerRuns = ArrayList<String>()
    private val runCountByErrand = HashMap<String, Int>()
    private val errandsByCycle = HashMap<Long, List<Errand>>()

    /** The rows after the last step, by id: what an index of the next step counts round. */
    private var taskRecords = emptyList<TaskRecord<Long>>()
    private var cycleRecords = emptyList<CycleRecord<Long>>()

    private val deliverType =
        TaskType
            .withJsonPayload<Errand>("deliver")
            .toBuilder()
            .retryPolicy(::calculateNextAttemptTime)
            .retention(
                Retention.byStatus(
                    succeeded = Retention.delete(Duration.ofMinutes(15)),
                    failed = Retention.keep(),
                    cancelled = Retention.delete(Duration.ofMinutes(40)),
                ),
            ).build()
    private val surveyType =
        TaskType
            .withJsonPayload<Errand>("survey")
            .toBuilder()
            .retryPolicy(::calculateNextAttemptTime)
            .duplicateKeyAction(DuplicateKeyAction.REPLACE)
            .claimBatchSize(2)
            .holdOnEnqueueRule { _, errand -> "to be approved".takeIf { errand?.name?.endsWith("7") == true } }
            .preview { "asks ${it.name}" }
            .build()
    private val typeByName = listOf(deliverType, surveyType).associateBy { it.name }

    private val pendenz = createQueue(store, "worker-1")
    private val secondPendenz = createQueue(store, "worker-2")
    private val workerOptions = WorkerOptions(lockTimeout = LOCK_TIMEOUT)
    private val secondWorkerOptions = WorkerOptions(lockTimeout = LOCK_TIMEOUT)

    private fun createQueue(
        store: TaskStore<Long>,
        workerId: String,
    ): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            workerId(workerId)
            listener(eventRecorder)
            register(deliverType) { context, errand -> runErrand(context, errand) }
            register(
                surveyType,
                TaskResultConfig.forJson<Errand, Answer> { _, answer ->
                    if (answer.isUsable) TaskResultVerdict.accept() else TaskResultVerdict.reject("not usable")
                },
            ) { context, errand -> Answer(isUsable = runErrand(context, errand)) }
            cycleSource(deliverType) { CycleTaskDefinition.of(createErrandsOf(it)) }
            cycleSource(surveyType) { CycleTaskDefinition.of(createErrandsOf(it)) }
            cycleAfter(deliverType, surveyType)
            schedule("hourly", deliverType, Errand("hourly"), Schedule.every(Duration.ofHours(1)))
        }

    /** Carries out [step] and returns what it did and how the queue stands after it, a line for each fact. */
    @Suppress("TooGenericExceptionCaught") // whatever a store throws is compared with what the other one throws
    suspend fun run(step: RandomStep): List<String> {
        // Every step at a time of its own, so that no two calls write the same instant
        clock.advance(Duration.ofMillis(1))
        val answer =
            try {
                perform(step).toString()
            } catch (exception: Exception) {
                "throws $exception"
            }
        taskRecords = pendenz.readTasks(TaskQuery(limit = TaskQuery.MAX_LIMIT))
        cycleRecords = pendenz.cycles.read(CycleQuery(limit = CycleQuery.MAX_LIMIT))
        val lines = listOf("answer: $answer") + handlerRuns + eventRecorder.takeEvents() + describeQueue()
        handlerRuns.clear()
        return lines
    }

    @Suppress("CyclomaticComplexMethod") // one branch per kind of step
    private suspend fun perform(step: RandomStep): Any? =
        when (step) {
            is RandomStep.ClockStep -> clock.advance(Duration.ofSeconds(step.seconds))
            is RandomStep.EnqueueStep -> enqueue(step.tasks)
            is RandomStep.TaskMoveStep -> findTarget(step)?.let { moveTask(step.operation, it.id) }
            is RandomStep.CycleStartStep -> startCycle(step)
            is RandomStep.CyclePlanStep -> planCycle(step)
            is RandomStep.CycleReplanStep -> findAt(cycleRecords, step.cycleIndex)?.let { replan(step, it.id) }
            is RandomStep.CycleMoveStep -> findTarget(step)?.let { moveCycle(step.operation, it.id) }
            is RandomStep.PauseStep -> setPause(step)
            is RandomStep.LimitStep -> setLimit(step)
            is RandomStep.RateStep -> setRate(step)
            is RandomStep.BlockStep -> setBlock(step)
            is RandomStep.RecurrenceStep -> setRecurrence(step)
            RandomStep.RunPendingStep -> pendenz.runPending(workerOptions)
            RandomStep.MaintenanceStep -> pendenz.runMaintenance(workerOptions)
        }

    private fun <T> findAt(
        records: List<T>,
        index: Int,
    ): T? = if (records.isEmpty()) null else records[index % records.size]

    private fun findTarget(step: RandomStep.TaskMoveStep): TaskRecord<Long>? {
        val statuses =
            when (step.operation) {
                TaskOperationKind.CANCEL, TaskOperationKind.CANCEL_WITH_REASON -> {
                    TaskStatusTransitionUtils.cancellableStatuses
                }

                TaskOperationKind.HOLD -> {
                    TaskStatusTransitionUtils.holdableStatuses
                }

                TaskOperationKind.RESUME -> {
                    setOf(TaskStatus.ON_HOLD)
                }

                TaskOperationKind.RESTART -> {
                    TaskStatusTransitionUtils.restartableStatuses
                }

                TaskOperationKind.COMPLETE -> {
                    TaskStatusTransitionUtils.completableStatuses
                }
            }
        return findAt(taskRecords.filter { !step.isAimed || it.status in statuses }, step.taskIndex)
    }

    private fun findTarget(step: RandomStep.CycleMoveStep): CycleRecord<Long>? =
        findAt(cycleRecords.filter { !step.isAimed || !it.status.isFinal }, step.cycleIndex)

    private suspend fun enqueue(tasks: List<RandomTask>) {
        val requests =
            tasks.map {
                val options =
                    EnqueueOptions<Long>(
                        runAt = it.delaySeconds?.let(clock.now::plusSeconds),
                        idempotencyKey = it.idempotencyKey,
                        createdBy = "clerk",
                        lane = it.lane,
                        priority = it.priority,
                        resource = it.resource,
                        correlationId = "chain of ${it.errand.name}",
                    )
                EnqueueRequest(typeByName.getValue(it.taskType), it.errand, options)
            }
        val single = requests.singleOrNull()
        if (single == null) {
            pendenz.enqueueAll(requests)
        } else {
            pendenz.enqueue(single.taskType, single.payload, single.enqueueOptions)
        }
    }

    private suspend fun moveTask(
        operation: TaskOperationKind,
        id: Long,
    ): Boolean =
        when (operation) {
            TaskOperationKind.CANCEL -> pendenz.cancel(id)
            TaskOperationKind.CANCEL_WITH_REASON -> pendenz.cancel(id, "no longer needed", OPERATOR)
            TaskOperationKind.HOLD -> pendenz.hold(id, HOLD_REASON, OPERATOR)
            TaskOperationKind.RESUME -> pendenz.resume(id, OPERATOR)
            TaskOperationKind.RESTART -> pendenz.restart(id, OPERATOR)
            TaskOperationKind.COMPLETE -> pendenz.complete(id, OPERATOR)
        }

    private suspend fun startCycle(step: RandomStep.CycleStartStep): Long =
        pendenz.cycles.start(typeByName.getValue(step.taskType), CycleTaskDefinition.of(step.errands)) {
            id = step.cycleId
            description = "started"
            createdBy = "clerk"
            priority = step.priority
            resource = step.resource?.let { CycleResource.fixed(it) } ?: CycleResource.none()
        }

    private suspend fun planCycle(step: RandomStep.CyclePlanStep): Long {
        errandsByCycle[step.cycleId] = step.errands
        return pendenz.cycles.plan(typeByName.getValue(step.taskType)) {
            id = step.cycleId
            startsAt = step.conditions.delaySeconds?.let(clock.now::plusSeconds)
            predecessorId = findPredecessorId(step.conditions)
            awaitedPredecessorEnd = step.conditions.awaitedPredecessorEnd.takeIf { predecessorId != null }
            paused = step.isPaused
        }
    }

    private suspend fun replan(
        step: RandomStep.CycleReplanStep,
        id: Long,
    ): Boolean {
        val predecessorId = findPredecessorId(step.conditions)
        return pendenz.cycles.replan(
            id,
            step.conditions.delaySeconds?.let(clock.now::plusSeconds),
            predecessorId,
            step.conditions.awaitedPredecessorEnd.takeIf { predecessorId != null },
        )
    }

    private fun findPredecessorId(conditions: RandomCycleConditions): Long? =
        conditions.predecessorIndex?.let { findAt(cycleRecords, it) }?.id

    private suspend fun moveCycle(
        operation: CycleOperationKind,
        id: Long,
    ): Any =
        when (operation) {
            CycleOperationKind.PAUSE -> pendenz.cycles.pause(id, OPERATOR)
            CycleOperationKind.RESUME -> pendenz.cycles.resume(id, OPERATOR)
            CycleOperationKind.CANCEL -> pendenz.cycles.cancel(id, OPERATOR)
            CycleOperationKind.RESUME_HELD_TASKS -> pendenz.cycles.resumeHeldTasks(id, HOLD_REASON, OPERATOR)
        }

    private suspend fun setPause(step: RandomStep.PauseStep): Boolean {
        val type = step.taskType?.let(typeByName::getValue)
        return when {
            type == null && step.isPaused -> pendenz.pauses.pauseQueue("migration", OPERATOR)
            type == null -> pendenz.pauses.resumeQueue()
            step.isPaused -> pendenz.pauses.pauseType(type, "migration", OPERATOR)
            else -> pendenz.pauses.resumeType(type.name)
        }
    }

    private suspend fun setLimit(step: RandomStep.LimitStep): Any =
        step.maxRunning?.let { pendenz.resources.setLimit(step.name, it) } ?: pendenz.resources.removeLimit(step.name)

    private suspend fun setRate(step: RandomStep.RateStep): Any =
        step.maxStarts?.let { pendenz.resources.setRate(step.name, it, Duration.ofMinutes(step.minutes)) }
            ?: pendenz.resources.removeRate(step.name)

    private suspend fun setBlock(step: RandomStep.BlockStep): Any =
        step.seconds?.let { pendenz.resources.block(step.name, clock.now.plusSeconds(it), "outage") }
            ?: pendenz.resources.unblock(step.name)

    private suspend fun setRecurrence(step: RandomStep.RecurrenceStep): Any {
        val interval = step.minutes ?: return pendenz.cycles.removeRecurrence(step.taskType)
        val recurrence = CycleRecurrence.afterEnd(Duration.ofMinutes(interval))
        return pendenz.cycles.setRecurrence(typeByName.getValue(step.taskType), recurrence)
    }

    /** What a cycle consists of that no step gave its errands: one a rule or a recurrence has planned. */
    private fun createErrandsOf(cycle: CycleRecord<Long>): List<Errand> =
        errandsByCycle[cycle.id] ?: listOf(Errand("cycle-${cycle.id}"))

    /** The handler of both types; returns whether the result of the run is usable. */
    private suspend fun runErrand(
        context: TaskContext<Long>,
        errand: Errand,
    ): Boolean {
        // Every run at a time of its own, as with the steps
        clock.advance(Duration.ofMillis(1))
        val runIndex = runCountByErrand.merge(errand.name, 1, Int::plus)!! - 1
        handlerRuns +=
            "run $runIndex of ${errand.name}: attempt ${context.attempt}, due ${context.dueAt}, " +
            "claimed ${context.claimedAt}, lane ${context.lane}, resource ${context.resource}"
        val run = errand.runs.getOrNull(runIndex) ?: return true
        run.interruptions.forEach { interrupt(it, context) }
        return finishRun(run.outcome, context, "${errand.name}.$runIndex")
    }

    private suspend fun interrupt(
        interruption: RunInterruptionKind,
        context: TaskContext<Long>,
    ) {
        val answer =
            when (interruption) {
                RunInterruptionKind.CANCEL_TASK -> {
                    pendenz.cancel(context.id)
                }

                RunInterruptionKind.HOLD_TASK -> {
                    pendenz.hold(context.id, HOLD_REASON)
                }

                RunInterruptionKind.RESTART_TASK -> {
                    pendenz.restart(context.id)
                }

                RunInterruptionKind.CANCEL_CYCLE -> {
                    context.cycleId?.let { pendenz.cycles.cancel(it) }
                }

                RunInterruptionKind.PAUSE_CYCLE -> {
                    context.cycleId?.let { pendenz.cycles.pause(it) }
                }

                RunInterruptionKind.RUN_SECOND_WORKER -> {
                    secondPendenz.runMaintenance(secondWorkerOptions)
                    secondPendenz.runPending(secondWorkerOptions)
                }

                RunInterruptionKind.LOSE_LOCK -> {
                    clock.advance(LOCK_TIMEOUT.plusSeconds(1))
                    secondPendenz.runPending(secondWorkerOptions)
                }
            }
        handlerRuns += "$interruption: $answer"
    }

    private fun finishRun(
        outcome: RunOutcomeKind,
        context: TaskContext<Long>,
        runName: String,
    ): Boolean {
        context.addProvenance("run", runName)
        createFailure(outcome)?.let { throw it }
        if (outcome == RunOutcomeKind.SUCCEED_WITH_FOLLOW_UP) {
            context.enqueue(surveyType, Errand("follow-up-$runName"))
        }
        if (outcome == RunOutcomeKind.SUCCEED_WITH_CYCLE) startCycleOfTwo(context, runName)
        return outcome != RunOutcomeKind.SUCCEED_WITH_REJECTED_RESULT
    }

    /** What the handler throws for [outcome], or null when it returns. */
    private fun createFailure(outcome: RunOutcomeKind): Exception? =
        when (outcome) {
            RunOutcomeKind.FAIL -> {
                IllegalStateException("no answer")
            }

            RunOutcomeKind.RETRY_LATER -> {
                RetryLaterException(clock.now.plusSeconds(20), "closed")
            }

            RunOutcomeKind.BLOCK_OWN_RESOURCE -> {
                ResourceUnavailableException(clock.now.plusSeconds(45), "down")
            }

            RunOutcomeKind.BLOCK_OTHER_RESOURCE -> {
                ResourceUnavailableException(
                    clock.now.plusSeconds(45),
                    "down",
                    "crm",
                )
            }

            RunOutcomeKind.HAND_OVER -> {
                HandOverException("unclear")
            }

            RunOutcomeKind.SUCCEED,
            RunOutcomeKind.SUCCEED_WITH_FOLLOW_UP,
            RunOutcomeKind.SUCCEED_WITH_CYCLE,
            RunOutcomeKind.SUCCEED_WITH_REJECTED_RESULT,
            -> {
                null
            }
        }

    private fun startCycleOfTwo(
        context: TaskContext<Long>,
        runName: String,
    ) = context.startCycle(
        deliverType,
        CycleTaskDefinition.of(listOf(Errand("first-$runName"), Errand("second-$runName"))),
    )

    private suspend fun describeQueue(): List<String> =
        taskRecords.map(::describeTask) +
            cycleRecords.map(::describeCycle) +
            cycleRecords.map { "progress of ${it.id}: ${pendenz.cycles.readProgress(it.id).toSortedMap()}" } +
            pendenz.readBacklog().map { "backlog $it" } +
            pendenz.readSchedules().map { "schedule ${it.name}: next ${it.nextRunTime}" } +
            pendenz.cycles.readRecurrences().map { "recurrence $it" } +
            pendenz.pauses.readPauses().map { "pause $it" } +
            pendenz.resources.readLimits().map { "limit $it" } +
            pendenz.resources.readRates().map { "rate $it" } +
            pendenz.resources.readBlocks().map { "block $it since ${it.blockedAt}" }

    /** Every column but the id: the sequence of a database skips numbers, the one in memory does not. */
    private fun describeTask(task: TaskRecord<Long>): String =
        with(task) {
            val parent = parentId?.let { id -> taskRecords.find { it.id == id }?.let(::findName) ?: "a deleted task" }
            "task ${findName(task)}: $type $status, run $runAt, attempts $attempts, error $lastError, " +
                "locked by $lockedBy until $lockedUntil, version $version, created $createdAt by $createdBy, " +
                "key $idempotencyKey, finished $finishedAt, lane $lane, priority $priority, resource $resource, " +
                "resumed by $resumedBy at $resumedAt, parent $parent, correlation $correlationId, " +
                "result ${result?.let(Json::parseToJsonElement)}, provenance ${provenance.toSortedMap()}, " +
                "preview $preview, reason $statusReason, payload ${typeByName.getValue(type).decode(payload, 1)}"
        }

    private fun findName(task: TaskRecord<Long>): String =
        typeByName.getValue(task.type).decode(task.payload, task.payloadVersion).name

    private fun describeCycle(cycle: CycleRecord<Long>): String =
        with(cycle) {
            "cycle $id: $taskType $status, $description, created $createdAt by $createdBy, starts $startsAt, " +
                "after $predecessorId $awaitedPredecessorEnd, started $startedAt, finished $finishedAt, " +
                "paused $paused, version $version"
        }

    private companion object {
        const val OPERATOR = "operator"
        const val HOLD_REASON = "to be checked"
        val LOCK_TIMEOUT: Duration = Duration.ofMinutes(2)

        /** Three attempts, 30 seconds apart. */
        fun calculateNextAttemptTime(failure: FailedAttempt): Instant? =
            failure.failedAt.plusSeconds(30).takeIf { failure.attempt < 3 }
    }
}
