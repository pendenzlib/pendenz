package io.github.pendenzlib.javaapi

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.cycle.CycleTasks
import io.github.pendenzlib.cycle.Cycles
import io.github.pendenzlib.cycle.PredecessorEnd
import kotlinx.coroutines.runBlocking
import java.sql.Connection
import java.time.Instant
import java.util.Optional

/**
 * The operations on the cycles of a queue for Java callers: [Cycles] with blocking methods. Read from
 * [PendenzJava.cycles].
 */
@Suppress("TooManyFunctions") // one blocking method per operation on a cycle
public class CyclesJava<ID : Any> internal constructor(
    private val cycles: Cycles<ID>,
) {
    /** Starts a cycle and blocks until its row and tasks are stored. See [Cycles.start]. */
    @JvmOverloads
    public fun <P : Any> start(
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        options: CycleOptions<ID> = CycleOptions.defaults(),
    ): ID =
        runBlocking {
            with(options) { cycles.start(type, tasks, description, createdBy, priority, id, resource, correlationId) }
        }

    /** Starts a cycle inside the caller's transaction; the caller commits. */
    @JvmOverloads
    public fun <P : Any> start(
        connection: Connection,
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        options: CycleOptions<ID> = CycleOptions.defaults(),
    ): ID =
        with(options) {
            cycles.start(connection, type, tasks, description, createdBy, priority, id, resource, correlationId)
        }

    /**
     * Plans a cycle and blocks until its row is stored; the pass for cycles of a worker starts it. See
     * [Cycles.plan].
     */
    @JvmOverloads
    public fun plan(
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions.defaults(),
    ): ID =
        runBlocking {
            with(options) { cycles.plan(type, startsAt, startsAfter, startsAfterEnd, description, createdBy, id) }
        }

    /** Plans a cycle inside the caller's transaction; the caller commits. */
    @JvmOverloads
    public fun plan(
        connection: Connection,
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions.defaults(),
    ): ID =
        with(options) {
            cycles.plan(connection, type, startsAt, startsAfter, startsAfterEnd, description, createdBy, id)
        }

    /**
     * Changes the plan of a cycle that is PLANNED. The call gives the whole plan: a condition passed as
     * `null` is removed, and with all three `null` the next pass starts the cycle. Returns false for a
     * cycle that is not PLANNED any more. See [Cycles.replan].
     */
    public fun replan(
        id: ID,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): Boolean = runBlocking { cycles.replan(id, startsAt, startsAfter, startsAfterEnd) }

    /** Changes the plan of a cycle inside the caller's transaction; the caller commits. */
    public fun replan(
        connection: Connection,
        id: ID,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): Boolean = cycles.replan(connection, id, startsAt, startsAfter, startsAfterEnd)

    /** Reads a cycle back, empty when there is none. */
    public fun find(id: ID): Optional<CycleRecord<ID>> = Optional.ofNullable(runBlocking { cycles.find(id) })

    /** How many tasks of the cycle are in each status. */
    public fun progress(id: ID): Map<TaskStatus, Int> = runBlocking { cycles.progress(id) }

    /** Pauses a cycle. See [Cycles.pause]. */
    @JvmOverloads
    public fun pause(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlocking { cycles.pause(id, actor) }

    /** Resumes a paused cycle. See [Cycles.resume]. */
    @JvmOverloads
    public fun resume(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlocking { cycles.resume(id, actor) }

    /** Cancels a cycle. See [Cycles.cancel]. */
    @JvmOverloads
    public fun cancel(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlocking { cycles.cancel(id, actor) }

    /** Resumes every task of an active cycle that is held with exactly [reason]. See [Cycles.resumeHeld]. */
    public fun resumeHeld(
        id: ID,
        reason: String,
        actor: String,
    ): Int = runBlocking { cycles.resumeHeld(id, reason, actor) }

    /**
     * Writes the rule by which the cycles of [type] recur, switched on unless [enabled] is false. See
     * [Cycles.setRecurrence] and ADR 0059.
     */
    @JvmOverloads
    public fun setRecurrence(
        type: TaskType<*>,
        recurrence: CycleRecurrence,
        enabled: Boolean = true,
    ): Unit = runBlocking { cycles.setRecurrence(type, recurrence, enabled) }

    /** Removes the recurrence of the task type named [type]. See [Cycles.removeRecurrence]. */
    public fun removeRecurrence(type: String): Boolean = runBlocking { cycles.removeRecurrence(type) }

    /** Every recurrence as its row stands. See [Cycles.recurrences]. */
    public fun recurrences(): List<CycleRecurrenceSetting> = runBlocking { cycles.recurrences() }
}
