package io.github.pendenzlib.schedule

import io.github.pendenzlib.DuplicateKeyAction
import io.github.pendenzlib.NewTaskDefinition
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.createNewTask
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.time.Instant

/**
 * A schedule as registered on the builder: which type to enqueue with
 * which payload, and when (ADR 0033).
 *
 * @property name identifies the schedule in the table through the creator of its tasks; a new name starts a new series.
 * @property taskType the type of the tasks it enqueues.
 * @property payload the payload of every task it enqueues.
 * @property schedule calculates the run time of the next task: the first fire time after the moment it is inserted.
 */
internal class RegisteredSchedule<P : Any>(
    val name: String,
    val taskType: TaskType<P>,
    val payload: P,
    val schedule: Schedule,
) {
    init {
        require(NAME_PATTERN.matches(name)) {
            "schedule name '$name' must be 1 to $MAX_NAME_LENGTH letters, digits, '.', '_' or '-'"
        }
        // A payload the mapping refuses fails when the queue is built, not at the first fire time
        taskType.encode(payload)
    }

    /** The creator of every occurrence; it finds them in the table. */
    val creator: String = ScheduleCreatorUtils.CREATOR_PREFIX + name

    /**
     * How long the longest idempotency key among the next occurrences after
     * [startTime] is, or null when the schedule has none: a sample, since a
     * schedule can be any function. The length depends on how fine its fire
     * times are: 20 characters for whole seconds, up to 30 with a fraction.
     */
    fun calculateLongestIdempotencyKeyLength(startTime: Instant): Int? {
        var referenceTime = startTime
        var maxKeyLength: Int? = null
        repeat(KEY_SAMPLE_COUNT) {
            val fireTime = schedule.calculateNextFireTime(referenceTime) ?: return maxKeyLength
            maxKeyLength = maxOf(maxKeyLength ?: 0, "$creator@$fireTime".length)
            referenceTime = fireTime
        }
        return maxKeyLength
    }

    /**
     * The occurrence at [fireTime], keyed by it, so that every instance inserts it at most once; a repeat
     * never replaces it, whatever the type's [DuplicateKeyAction] (ADR 0044).
     */
    fun <ID : Any> createOccurrence(
        fireTime: Instant,
        now: Instant,
    ): NewTask<ID> {
        val spec = NewTaskDefinition<ID>(runAt = fireTime, idempotencyKey = "$creator@$fireTime", createdBy = creator)
        return taskType.createNewTask(payload, spec, now, replaceable = false)
    }

    override fun toString(): String = "RegisteredSchedule($name, ${taskType.name}, $schedule)"

    private companion object {
        const val MAX_NAME_LENGTH = 100

        /**
         * How many occurrences [calculateLongestIdempotencyKeyLength] looks at; enough for fire times that alternate
         * in their fraction.
         */
        const val KEY_SAMPLE_COUNT = 10
        val NAME_PATTERN = Regex("[A-Za-z0-9._-]{1,$MAX_NAME_LENGTH}")
    }
}

/**
 * The `schedule:` prefix that marks occurrences in `created_by` and in the
 * idempotency key; nobody else may use it (ADR 0033).
 */
internal object ScheduleCreatorUtils {
    const val CREATOR_PREFIX: String = "schedule:"

    fun requireUnreservedPrefix(
        valueName: String,
        value: String?,
    ) {
        require(value?.startsWith(CREATOR_PREFIX) != true) {
            "$valueName '$value' starts with '$CREATOR_PREFIX', which schedules reserve"
        }
    }
}

/**
 * An occurrence that was inserted, for the listener.
 *
 * @property id the id the store gave the task.
 * @property task the task as it was inserted, with a status reason when the [io.github.pendenzlib.HoldOnEnqueueRule] of
 *   its type puts it ON_HOLD.
 */
internal class InsertedScheduleOccurrence<ID : Any>(
    val id: ID,
    val task: NewTask<ID>,
) {
    fun report(listener: TaskListener<ID>) {
        listener.onEnqueued(id, task.type)
        task.statusReason?.let { listener.onHeld(id, task.type, it) }
    }
}

/**
 * Keeps one open occurrence ahead per schedule (ADR 0033).
 *
 * @param taskStore where the occurrences are read and inserted.
 * @property schedules the schedules of the queue; empty when none is registered.
 */
internal class ScheduleOccurrencePlanner<ID : Any>(
    private val taskStore: TaskStore<ID>,
    val schedules: List<RegisteredSchedule<*>>,
) {
    private val scheduleByCreator = schedules.associateBy { it.creator }

    /**
     * After a final outcome of a task of [taskType] created by [createdBy], in
     * the same transaction: the next occurrence, when the task is an
     * occurrence of a schedule and nothing else of it is open. A task of
     * another type that inherited the schedule as its creator, a follow-up
     * or a cycle's task, is no occurrence: its end cannot leave the
     * schedule without an open one, so it is not checked (ADR 0047).
     */
    fun ensureOpenOccurrenceAfterOutcome(
        transaction: StoreTransaction,
        createdBy: String?,
        taskType: String,
        now: Instant,
    ): InsertedScheduleOccurrence<ID>? =
        scheduleByCreator[createdBy]
            ?.takeIf {
                it.taskType.name == taskType
            }?.let { ensureOpenOccurrence(transaction, it, now) }

    /** Reads where [registeredSchedule] stands: its newest occurrence and its newest successful one (ADR 0034). */
    fun readState(
        transaction: StoreTransaction,
        registeredSchedule: RegisteredSchedule<*>,
    ): ScheduleState<ID> {
        val types = setOf(registeredSchedule.taskType.name)
        val latestOccurrence =
            taskStore
                .search(
                    transaction,
                    TaskQuery(registeredSchedule.creator, types, limit = 1),
                ).firstOrNull()
        val lastSuccess =
            latestOccurrence?.takeIf { it.status == TaskStatus.SUCCEEDED }
                ?: taskStore
                    .search(
                        transaction,
                        TaskQuery(registeredSchedule.creator, types, setOf(TaskStatus.SUCCEEDED), limit = 1),
                    ).firstOrNull()
        return ScheduleState(registeredSchedule.name, registeredSchedule.taskType.name, latestOccurrence, lastSuccess)
    }

    /**
     * Inserts the occurrence at the next fire time after [now], unless the
     * newest task the schedule created is open, or the series has ended.
     * Returns the occurrence when a row was inserted; a fire time whose
     * occurrence exists already, say one an operator cancelled, inserts none.
     */
    fun ensureOpenOccurrence(
        transaction: StoreTransaction,
        registeredSchedule: RegisteredSchedule<*>,
        now: Instant,
    ): InsertedScheduleOccurrence<ID>? {
        taskStore.lockSchedule(transaction, registeredSchedule.name)
        val newestOccurrences =
            taskStore.search(
                transaction,
                TaskQuery(registeredSchedule.creator, setOf(registeredSchedule.taskType.name), limit = 1),
            )
        val fireTime = registeredSchedule.schedule.calculateNextFireTime(now)
        if (newestOccurrences.firstOrNull()?.status?.let { it in OPEN_STATUSES } == true ||
            fireTime == null
        ) {
            return null
        }
        val task = registeredSchedule.createOccurrence<ID>(fireTime, now)
        val insertedTask = taskStore.insert(transaction, task)
        return InsertedScheduleOccurrence(insertedTask.id, task).takeIf { insertedTask.isNew }
    }

    companion object {
        /** What holds a series: an occurrence that will still run, or is held, whatever held it (ADR 0054). */
        val OPEN_STATUSES =
            setOf(
                TaskStatus.SCHEDULED,
                TaskStatus.PENDING,
                TaskStatus.RUNNING,
                TaskStatus.ON_HOLD,
            )
    }
}
