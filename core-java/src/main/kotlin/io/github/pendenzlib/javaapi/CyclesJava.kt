package io.github.pendenzlib.javaapi

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleOptions
import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.cycle.CycleService
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.cycle.PlanOptions
import io.github.pendenzlib.javaapi.BlockingCallUtils.runBlockingUnchecked
import io.github.pendenzlib.javaapi.BlockingCallUtils.runJdbcCall
import java.sql.Connection
import java.sql.SQLException
import java.time.Instant
import java.util.Optional

/**
 * The operations on the cycles of a queue for Java callers: [CycleService] with blocking methods. Read from
 * [PendenzJava.cycles].
 *
 * @param cycles the operations of the core, which every method calls.
 */
@Suppress("TooManyFunctions") // one blocking method per operation on a cycle
public class CyclesJava<ID : Any> internal constructor(
    private val cycles: CycleService<ID>,
) {
    /** Starts a cycle and blocks until its row and tasks are stored. See [CycleService.start]. */
    @JvmOverloads
    public fun <P : Any> start(
        type: TaskType<P>,
        tasks: CycleTaskDefinition<P>,
        options: CycleOptions<ID> = CycleOptions(),
    ): ID = runBlockingUnchecked { cycles.start(type, tasks, options) }

    /** Starts a cycle inside the caller's transaction; the caller commits. See [CycleService.start]. */
    @JvmOverloads
    @Throws(SQLException::class)
    public fun <P : Any> start(
        connection: Connection,
        type: TaskType<P>,
        tasks: CycleTaskDefinition<P>,
        options: CycleOptions<ID> = CycleOptions(),
    ): ID = runJdbcCall { cycles.start(connection, type, tasks, options) }

    /**
     * Plans a cycle and blocks until its row is stored; the pass for cycles of a worker starts it. See
     * [CycleService.plan].
     */
    @JvmOverloads
    public fun plan(
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions(),
    ): ID = runBlockingUnchecked { cycles.plan(type, options) }

    /** Plans a cycle inside the caller's transaction; the caller commits. See [CycleService.plan]. */
    @JvmOverloads
    @Throws(SQLException::class)
    public fun plan(
        connection: Connection,
        type: TaskType<*>,
        options: PlanOptions<ID> = PlanOptions(),
    ): ID = runJdbcCall { cycles.plan(connection, type, options) }

    /**
     * Changes the plan of a cycle that is PLANNED. The call gives the whole plan: a condition passed as
     * `null` is removed, and with all three `null` the next pass starts the cycle. Returns false for a
     * cycle that is not PLANNED any more. See [CycleService.replan].
     */
    public fun replan(
        id: ID,
        startsAt: Instant?,
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    ): Boolean = runBlockingUnchecked { cycles.replan(id, startsAt, predecessorId, awaitedPredecessorEnd) }

    /** Changes the plan of a cycle inside the caller's transaction; the caller commits. See [CycleService.replan]. */
    @Throws(SQLException::class)
    public fun replan(
        connection: Connection,
        id: ID,
        startsAt: Instant?,
        predecessorId: ID?,
        awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    ): Boolean = runJdbcCall { cycles.replan(connection, id, startsAt, predecessorId, awaitedPredecessorEnd) }

    /** Reads a cycle back, empty when there is none. See [CycleService.find]. */
    public fun find(id: ID): Optional<CycleRecord<ID>> = Optional.ofNullable(runBlockingUnchecked { cycles.find(id) })

    /** The cycles matching [query], newest first by creation. See [CycleService.read]. */
    @JvmOverloads
    public fun read(query: CycleQuery = CycleQuery()): List<CycleRecord<ID>> =
        runBlockingUnchecked { cycles.read(query) }

    /** How many tasks of the cycle are in each status. See [CycleService.readProgress]. */
    public fun readProgress(id: ID): Map<TaskStatus, Int> = runBlockingUnchecked { cycles.readProgress(id) }

    /** Pauses a cycle that runs, or keeps a planned one from starting (ADR 0064). See [CycleService.pause]. */
    @JvmOverloads
    public fun pause(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { cycles.pause(id, actor) }

    /** Resumes a paused cycle, also a planned one that was paused (ADR 0064). See [CycleService.resume]. */
    @JvmOverloads
    public fun resume(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { cycles.resume(id, actor) }

    /** Cancels a cycle. See [CycleService.cancel]. */
    @JvmOverloads
    public fun cancel(
        id: ID,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { cycles.cancel(id, actor) }

    /** Resumes every task of an active cycle that is held with exactly [reason]. See [CycleService.resumeHeldTasks]. */
    public fun resumeHeldTasks(
        id: ID,
        reason: String,
        actor: String,
    ): Int = runBlockingUnchecked { cycles.resumeHeldTasks(id, reason, actor) }

    /**
     * Writes the rule by which the cycles of [type] recur, switched on unless [enabled] is false. See
     * [CycleService.setRecurrence], ADR 0059 and ADR 0069.
     */
    @JvmOverloads
    public fun setRecurrence(
        type: TaskType<*>,
        recurrence: CycleRecurrence,
        enabled: Boolean = true,
    ): Unit = runBlockingUnchecked { cycles.setRecurrence(type, recurrence, enabled) }

    /** Removes the recurrence of the task type named [taskType]. See [CycleService.removeRecurrence]. */
    public fun removeRecurrence(taskType: String): Boolean = runBlockingUnchecked { cycles.removeRecurrence(taskType) }

    /** Every recurrence as its row stands. See [CycleService.readRecurrences]. */
    public fun readRecurrences(): List<CycleRecurrenceSetting> = runBlockingUnchecked { cycles.readRecurrences() }
}
