package io.github.pendenzlib.schedule

import io.github.pendenzlib.NewTaskSpec
import io.github.pendenzlib.OnDuplicateKey
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.newTask
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import java.time.Instant

/**
 * A schedule as registered on the builder: which type to enqueue with
 * which payload, and when (ADR 0033).
 */
internal class ScheduledTask<P : Any>(
    val name: String,
    val type: TaskType<P>,
    val payload: P,
    val schedule: Schedule,
) {
    init {
        require(NAME.matches(name)) {
            "schedule name '$name' must be 1 to $MAX_NAME_LENGTH letters, digits, '.', '_' or '-'"
        }
        // A payload the mapping refuses fails when the queue is built, not at the first fire time
        type.encode(payload)
    }

    /** The creator of every occurrence; it finds them in the table. */
    val creator: String = ScheduleMark.PREFIX + name

    /**
     * How long the longest idempotency key among the next occurrences after
     * [from] is, or null when the schedule has none: a sample, since a
     * schedule can be any function. The length depends on how fine its fire
     * times are: 20 characters for whole seconds, up to 30 with a fraction.
     */
    fun longestKey(from: Instant): Int? {
        var after = from
        var longest: Int? = null
        repeat(KEY_SAMPLES) {
            val fireTime = schedule.next(after) ?: return longest
            longest = maxOf(longest ?: 0, "$creator@$fireTime".length)
            after = fireTime
        }
        return longest
    }

    /**
     * The occurrence at [fireTime], keyed by it, so that every instance inserts it at most once; a repeat
     * never replaces it, whatever the type's [OnDuplicateKey] (ADR 0044).
     */
    fun <ID : Any> occurrence(
        fireTime: Instant,
        now: Instant,
    ): NewTask<ID> {
        val spec = NewTaskSpec<ID>(runAt = fireTime, idempotencyKey = "$creator@$fireTime", createdBy = creator)
        return type.newTask(payload, spec, now, replaceable = false)
    }

    override fun toString(): String = "ScheduledTask($name, ${type.name}, $schedule)"

    private companion object {
        const val MAX_NAME_LENGTH = 100

        /** How many occurrences [longestKey] looks at; enough for fire times that alternate in their fraction. */
        const val KEY_SAMPLES = 10
        val NAME = Regex("[A-Za-z0-9._-]{1,$MAX_NAME_LENGTH}")
    }
}

/**
 * The `schedule:` prefix that marks occurrences in `created_by` and in the
 * idempotency key; nobody else may use it (ADR 0033).
 */
internal object ScheduleMark {
    const val PREFIX: String = "schedule:"

    fun requireNotReserved(
        what: String,
        value: String?,
    ) {
        require(value?.startsWith(PREFIX) != true) { "$what '$value' starts with '$PREFIX', which schedules reserve" }
    }
}

/** An occurrence that was inserted, for the listener. */
internal class Occurrence<ID : Any>(
    val id: ID,
    val task: NewTask<ID>,
) {
    fun report(listener: TaskListener<ID>) {
        listener.onEnqueued(id, task.type)
        task.statusReason?.let { listener.onHeld(id, task.type, it) }
    }
}

/** Keeps one open occurrence ahead per schedule (ADR 0033). */
internal class Occurrences<ID : Any>(
    private val store: TaskStore<ID>,
    val schedules: List<ScheduledTask<*>>,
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
    fun afterOutcome(
        tx: StoreTransaction,
        createdBy: String?,
        type: String,
        now: Instant,
    ): Occurrence<ID>? = byCreator[createdBy]?.takeIf { it.type.name == type }?.let { ensure(tx, it, now) }

    /** Reads where [scheduled] stands: its newest occurrence and its newest successful one (ADR 0034). */
    fun state(
        tx: StoreTransaction,
        scheduled: ScheduledTask<*>,
    ): ScheduleState<ID> {
        val types = setOf(scheduled.type.name)
        val latest = store.search(tx, TaskQuery(scheduled.creator, types, limit = 1)).firstOrNull()
        val lastSuccess =
            latest?.takeIf { it.status == TaskStatus.SUCCEEDED }
                ?: store
                    .search(tx, TaskQuery(scheduled.creator, types, setOf(TaskStatus.SUCCEEDED), limit = 1))
                    .firstOrNull()
        return ScheduleState(scheduled.name, scheduled.type.name, latest, lastSuccess)
    }

    /**
     * Inserts the occurrence at the next fire time after [now], unless the
     * newest task the schedule created is open, or the series has ended.
     * Returns the occurrence when a row was inserted; a fire time whose
     * occurrence exists already, say one an operator cancelled, inserts none.
     */
    fun ensure(
        tx: StoreTransaction,
        scheduled: ScheduledTask<*>,
        now: Instant,
    ): Occurrence<ID>? {
        store.lockSchedule(tx, scheduled.name)
        val newest = store.search(tx, TaskQuery(scheduled.creator, setOf(scheduled.type.name), limit = 1))
        val fireTime = scheduled.schedule.next(now)
        if (newest.firstOrNull()?.status?.let { it in OPEN } == true || fireTime == null) return null
        val task = scheduled.occurrence<ID>(fireTime, now)
        val inserted = store.insert(tx, task)
        return Occurrence(inserted.id, task).takeIf { inserted.isNew }
    }

    companion object {
        /** What holds a series: an occurrence that will still run, or is held, whatever held it (ADR 0054). */
        val OPEN =
            setOf(
                TaskStatus.SCHEDULED,
                TaskStatus.PENDING,
                TaskStatus.RUNNING,
                TaskStatus.ON_HOLD,
            )
    }
}
