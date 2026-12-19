package io.github.pendenzlib.javaapi

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.CycleOptions
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.cycle.CycleTasks
import io.github.pendenzlib.cycle.Cycles
import io.github.pendenzlib.cycle.PlanOptions
import io.github.pendenzlib.cycle.PredecessorEnd
import java.sql.Connection
import java.sql.SQLException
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
        options: CycleOptions<ID> = CycleOptions(),
    ): ID = blocking { cycles.start(type, tasks, options) }

    /** Starts a cycle inside the caller's transaction; the caller commits. */
    @JvmOverloads
    @Throws(SQLException::class)
    public fun <P : Any> start(
        connection: Connection,
        type: TaskType<P>,
        tasks: CycleTasks<P>,
        options: CycleOptions<ID> = CycleOptions(),
    ): ID = jdbc { cycles.start(connection, type, tasks, options) }

    /**
     * Plans a cycle and blocks until its row is stored; the pass for cycles of a worker starts it. See
     * [Cycles.plan].
     */
    @JvmOverloads
    public fun plan(
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions(),
    ): ID = blocking { cycles.plan(type, options) }

    /** Plans a cycle inside the caller's transaction; the caller commits. */
    @JvmOverloads
    @Throws(SQLException::class)
    public fun plan(
        connection: Connection,
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions(),
    ): ID = jdbc { cycles.plan(connection, type, options) }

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
    ): Boolean = blocking { cycles.replan(id, startsAt, startsAfter, startsAfterEnd) }

    /** Changes the plan of a cycle inside the caller's transaction; the caller commits. */
    @Throws(SQLException::class)
    public fun replan(
        connection: Connection,
        id: ID,
        startsAt: Instant?,
        startsAfter: ID?,
        startsAfterEnd: PredecessorEnd?,
    ): Boolean = jdbc { cycles.replan(connection, id, startsAt, startsAfter, startsAfterEnd) }

    /** Reads a cycle back, empty when there is none. */
    public fun find(id: ID): Optional<CycleRecord<ID>> = Optional.ofNullable(blocking { cycles.find(id) })

    /** How many tasks of the cycle are in each status. */
    public fun progress(id: ID): Map<TaskStatus, Int> = blocking { cycles.progress(id) }

    /** Pauses a cycle that runs, or keeps a planned one from starting (ADR 0064). See [Cycles.pause]. */
    @JvmOverloads
    public fun pause(
        id: ID,
        actor: String? = null,
    ): Boolean = blocking { cycles.pause(id, actor) }

    /** Resumes a paused cycle, also a planned one that was paused (ADR 0064). See [Cycles.resume]. */
    @JvmOverloads
    public fun resume(
        id: ID,
        actor: String? = null,
    ): Boolean = blocking { cycles.resume(id, actor) }

    /** Cancels a cycle. See [Cycles.cancel]. */
    @JvmOverloads
    public fun cancel(
        id: ID,
        actor: String? = null,
    ): Boolean = blocking { cycles.cancel(id, actor) }

    /** Resumes every task of an active cycle that is held with exactly [reason]. See [Cycles.resumeHeld]. */
    public fun resumeHeld(
        id: ID,
        reason: String,
        actor: String,
    ): Int = blocking { cycles.resumeHeld(id, reason, actor) }

    /**
     * Writes the rule by which the cycles of [type] recur, switched on unless [enabled] is false. See
     * [Cycles.setRecurrence], ADR 0059 and ADR 0069.
     */
    @JvmOverloads
    public fun setRecurrence(
        type: TaskType<*>,
        recurrence: CycleRecurrence,
        enabled: Boolean = true,
    ): Unit = blocking { cycles.setRecurrence(type, recurrence, enabled) }

    /** Removes the recurrence of the task type named [type]. See [Cycles.removeRecurrence]. */
    public fun removeRecurrence(type: String): Boolean = blocking { cycles.removeRecurrence(type) }

    /** Every recurrence as its row stands. See [Cycles.recurrences]. */
    public fun recurrences(): List<CycleRecurrenceSetting> = blocking { cycles.recurrences() }
}
