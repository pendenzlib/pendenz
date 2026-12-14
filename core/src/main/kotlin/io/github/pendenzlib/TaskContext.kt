package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleResource
import io.github.pendenzlib.cycle.CycleStart
import io.github.pendenzlib.cycle.CycleTasks
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.NewTask
import java.time.Instant

/**
 * What a handler may know about the task it is running, and where it
 * enqueues follow-ups (ADR 0019) and starts cycles (ADR 0047).
 *
 * @property id the row's id.
 * @property type the task type name.
 * @property attempt which attempt this is, starting at 1.
 * @property createdBy who or what enqueued the task, null when not given.
 * @property lane the fairness group the task was enqueued in, null for a single task. See ADR 0015.
 * @property priority the task's priority; follow-ups inherit it.
 * @property resource what the task runs against, null for none. See ADR 0017.
 * @property parentId the task whose handler enqueued this one, null for a root.
 * @property correlationId the chain this task belongs to, null when none was given.
 * @property dueAt the run time the task was claimed for; for a retry, the retry's run time.
 * @property claimedAt the worker's clock when it claimed the task. `claimedAt - dueAt` is how long the task
 *   waited for a worker.
 * @property createdAt when the task was inserted, by enqueue, a cycle, a follow-up or a schedule (ADR 0042).
 * @property deadline when the execution timeout of the current run ends, on the queue's clock; null where no run
 *   is going on: in `onClaimed` and `onReleased`, for an expired lock and in a [FailedAttempt] (ADR 0042).
 */
@Suppress("LongParameterList") // one parameter per thing a handler may ask about, by design
public class TaskContext<ID : Any>
    @JvmOverloads
    constructor(
        public val id: ID,
        public val type: String,
        public val attempt: Int,
        public val createdBy: String?,
        public val lane: String?,
        public val priority: Int,
        public val resource: String?,
        public val parentId: ID?,
        public val correlationId: String?,
        public val dueAt: Instant,
        public val claimedAt: Instant,
        public val createdAt: Instant,
        public val deadline: Instant? = null,
    ) {
        internal var chain: Chain<ID>? = null
        private val collected = ArrayList<NewTask<ID>>()
        private val startedCycles = ArrayList<CycleStart<ID, *>>()
        private val attached = LinkedHashMap<String, String>()

        /** The provenance pairs attached so far. */
        internal val provenance: Map<String, String>
            get() = attached

        /** Attaches what produced the result: a code, rule or model version. Stored with every outcome (ADR 0020). */
        public fun provenance(
            key: String,
            value: String,
        ) {
            attached[key] = value
        }

        /** The follow-ups collected so far, in order. */
        internal val followUps: List<NewTask<ID>>
            get() = collected

        /**
         * Enqueues a follow-up once this task's outcome is recorded, in the
         * same transaction; nothing is written if the handler throws. The
         * follow-up inherits creator, lane, priority and correlation, and
         * names this task as its parent. See ADR 0019. Another cycle's lane
         * is refused (ADR 0018).
         */
        @Suppress("LongParameterList") // one parameter per concept the handler may set, by design
        @JvmOverloads
        public fun <P : Any> enqueue(
            type: TaskType<P>,
            payload: P,
            runAt: Instant? = null,
            idempotencyKey: String? = null,
            lane: String? = this.lane,
            priority: Int? = null,
            resource: String? = null,
        ) {
            val chain = checkNotNull(chain) { "follow-ups can only be enqueued from a running handler" }
            collected += chain.followUp(this, type, payload, runAt, idempotencyKey, lane, priority, resource)
        }

        /** The cycle starts collected so far, in order. */
        internal val cycleStarts: List<CycleStart<ID, *>>
            get() = startedCycles

        /**
         * Starts a cycle once this task's outcome is recorded as succeeded,
         * in the same transaction; nothing is written if the handler throws
         * or its result is refused. A query runs then, not at this call. The
         * cycle and its tasks inherit creator and correlation, the tasks
         * name this task as their parent, and the cycle gets a lane of its
         * own. The hold rule of [type] applies. See ADR 0047.
         *
         * @param priority the priority of the cycle's tasks; this task's when omitted.
         * @param id the cycle's id for a table without generated ids, or to know it beforehand.
         * @throws IllegalStateException outside a running handler, or when cycles are not enabled.
         * @throws UnsupportedOperationException for a query on a store that cannot run one.
         */
        @Suppress("LongParameterList") // one parameter per aspect of a cycle the handler may set, by design
        @JvmOverloads
        public fun <P : Any> startCycle(
            type: TaskType<P>,
            tasks: CycleTasks<P>,
            description: String? = null,
            priority: Int? = null,
            id: ID? = null,
            resource: CycleResource = CycleResource.Default,
        ) {
            val chain = checkNotNull(chain) { "a cycle can only be started from a running handler" }
            startedCycles += chain.cycleStart(this, type, tasks, description, priority, id, resource)
        }

        override fun toString(): String =
            "TaskContext(id=$id, type=$type, attempt=$attempt, createdBy=$createdBy, lane=$lane, resource=$resource, " +
                "parentId=$parentId, correlationId=$correlationId)"
    }

internal fun <ID : Any> ClaimedTask<ID>.context(deadline: Instant? = null): TaskContext<ID> =
    TaskContext(
        id,
        type,
        attempt,
        createdBy,
        lane,
        priority,
        resource,
        parentId,
        correlationId,
        runAt,
        claimedAt,
        createdAt,
        deadline,
    )
