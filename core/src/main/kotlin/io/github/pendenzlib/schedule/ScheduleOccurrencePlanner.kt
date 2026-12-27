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
 */
internal class RegisteredSchedule<P : Any>(
    val name: String,
    val type: TaskType<P>,
    val payload: P,
    val schedule: Schedule,
) {
    init {
        require(NAME_PATTERN.matches(name)) {
            "schedule name '$name' must be 1 to $MAX_NAME_LENGTH letters, digits, '.', '_' or '-'"
        }
        // A payload the mapping refuses fails when the queue is built, not at the first fire time
        type.encode(payload)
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
        var longest: Int? = null
        repeat(KEY_SAMPLE_COUNT) {
            val fireTime = schedule.calculateNextFireTime(referenceTime) ?: return longest
            longest = maxOf(longest ?: 0, "$creator@$fireTime".length)
            referenceTime = fireTime
        }
        return longest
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
        return type.createNewTask(payload, spec, now, replaceable = false)
    }

    override fun toString(): String = "RegisteredSchedule($name, ${type.name}, $schedule)"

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

/** An occurrence that was inserted, for the listener. */
internal class InsertedScheduleOccurrence<ID : Any>(
    val id: ID,
    val task: NewTask<ID>,
) {
    fun report(listener: TaskListener<ID>) {
        listener.onEnqueued(id, task.type)
        task.statusReason?.let { listener.onHeld(id, task.type, it) }
    }
}

/** Keeps one open occurrence ahead per schedule (ADR 0033). */
internal class ScheduleOccurrencePlanner<ID : Any>(
    private val store: TaskStore<ID>,
    val schedules: List<RegisteredSchedule<*>>,
) {
    private val byCreator = schedules.associateBy { it.creator }

    /**
     * After a final outcome of a task of [type] created by [createdBy], in
     * the same transaction: the next occurrence, when the task is an
     * occurrence of a schedule and nothing else of it is open. A task of
     * another type that inherited the schedule as its creator, a follow-up
     * or a cycle's task, is no occurrence: its end cannot leave the
     * schedule without an open one, so it is not checked (ADR 0047).
     */
    fun ensureOpenOccurrenceAfterOutcome(
        transaction: StoreTransaction,
        createdBy: String?,
        type: String,
        now: Instant,
    ): InsertedScheduleOccurrence<ID>? =
        byCreator[createdBy]
            ?.takeIf {
                it.type.name == type
            }?.let { ensureOpenOccurrence(transaction, it, now) }

    /** Reads where [scheduled] stands: its newest occurrence and its newest successful one (ADR 0034). */
    fun readState(
        transaction: StoreTransaction,
        scheduled: RegisteredSchedule<*>,
    ): ScheduleState<ID> {
        val types = setOf(scheduled.type.name)
        val latest = store.search(transaction, TaskQuery(scheduled.creator, types, limit = 1)).firstOrNull()
        val lastSuccess =
            latest?.takeIf { it.status == TaskStatus.SUCCEEDED }
                ?: store
                    .search(transaction, TaskQuery(scheduled.creator, types, setOf(TaskStatus.SUCCEEDED), limit = 1))
                    .firstOrNull()
        return ScheduleState(scheduled.name, scheduled.type.name, latest, lastSuccess)
    }

    /**
     * Inserts the occurrence at the next fire time after [now], unless the
     * newest task the schedule created is open, or the series has ended.
     * Returns the occurrence when a row was inserted; a fire time whose
     * occurrence exists already, say one an operator cancelled, inserts none.
     */
    fun ensureOpenOccurrence(
        transaction: StoreTransaction,
        scheduled: RegisteredSchedule<*>,
        now: Instant,
    ): InsertedScheduleOccurrence<ID>? {
        store.lockSchedule(transaction, scheduled.name)
        val newest = store.search(transaction, TaskQuery(scheduled.creator, setOf(scheduled.type.name), limit = 1))
        val fireTime = scheduled.schedule.calculateNextFireTime(now)
        if (newest.firstOrNull()?.status?.let { it in OPEN_STATUSES } == true || fireTime == null) return null
        val task = scheduled.createOccurrence<ID>(fireTime, now)
        val inserted = store.insert(transaction, task)
        return InsertedScheduleOccurrence(inserted.id, task).takeIf { inserted.isNew }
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
