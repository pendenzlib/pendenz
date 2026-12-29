package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleOptions
import io.github.pendenzlib.cycle.CycleStartRequest
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.NewTask
import java.time.Instant
import java.util.function.Consumer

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
 * @property dueAt the run time the task was claimed for; for a retry, the retry's run time; for a task that waited
 *   behind the block it reported, the time of that report (ADR 0078).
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
        /**
         * The id of the cycle this task belongs to, null for a task outside a cycle. A follow-up that a task
         * of a cycle enqueued into the cycle's lane belongs to it too. A handler that stores what it found
         * per cycle, in a table of the application that refers to the cycle, reads the id here.
         *
         * @throws IllegalStateException on a store of the application whose ids are neither `Long`, `UUID`
         *   nor `String`, for a task in the lane of a cycle.
         */
        public val cycleId: ID?
            get() = CycleLaneCodec.decode(lane, id)

        internal var followUpFactory: HandlerFollowUpFactory<ID>? = null
        private val collectedFollowUps = ArrayList<NewTask<ID>>()
        private val startedCycles = ArrayList<CycleStartRequest<ID, *>>()
        private val addedProvenance = LinkedHashMap<String, String>()

        /** The provenance pairs attached so far. */
        internal val provenance: Map<String, String>
            get() = addedProvenance

        /**
         * Attaches what produced the result: a code, rule or model version. Stored with every outcome, unless the
         * database refuses it (ADR 0020).
         *
         * @param key what the version is of, such as `model`; a second call with the same key replaces the value.
         * @param value the version, such as the commit or the name of the model.
         */
        public fun addProvenance(
            key: String,
            value: String,
        ) {
            addedProvenance[key] = value
        }

        /** The follow-ups collected so far, in order. */
        internal val followUps: List<NewTask<ID>>
            get() = collectedFollowUps

        /**
         * Enqueues a follow-up once this task's outcome is recorded, in the
         * same transaction; nothing is written if the handler throws. The
         * follow-up inherits creator, lane, priority and correlation, and
         * names this task as its parent. See ADR 0019.
         *
         * @param type the type of the follow-up, registered on this queue as this instance.
         * @param payload what the handler of the follow-up receives.
         */
        public fun <P : Any> enqueue(
            type: TaskType<P>,
            payload: P,
        ) {
            addFollowUp(type, payload) {}
        }

        /**
         * Enqueues a follow-up with the attributes [configure] sets (ADR 0063). The builder starts with the lane
         * and the priority of this task, so a block that does not name them keeps them; `lane = null` leaves
         * the lane. Another cycle's lane is refused (ADR 0018).
         *
         * @param type the type of the follow-up, registered on this queue as this instance.
         * @param payload what the handler of the follow-up receives.
         * @throws IllegalArgumentException when the block sets `id`, `createdBy` or `correlationId`: a
         *   follow-up gets a generated id and inherits the other two.
         */
        @JvmSynthetic
        public fun <P : Any> enqueue(
            type: TaskType<P>,
            payload: P,
            configure: EnqueueOptions.Builder<ID>.() -> Unit,
        ) {
            addFollowUp(type, payload, configure)
        }

        /**
         * Enqueues a follow-up with the attributes [configure] sets, for Java: `o -> o.runAt(inAWeek)`.
         *
         * @param type the type of the follow-up, registered on this queue as this instance.
         * @param payload what the handler of the follow-up receives.
         */
        public fun <P : Any> enqueue(
            type: TaskType<P>,
            payload: P,
            configure: Consumer<EnqueueOptions.Builder<ID>>,
        ) {
            addFollowUp(type, payload, configure::accept)
        }

        /** Collects a follow-up whose options start with what it inherits; [set] may change them. */
        private fun <P : Any> addFollowUp(
            type: TaskType<P>,
            payload: P,
            set: (EnqueueOptions.Builder<ID>) -> Unit,
        ) {
            val factory =
                checkNotNull(followUpFactory) {
                    "follow-ups can only be enqueued from a running handler; elsewhere, call enqueue on the queue"
                }
            val options = EnqueueOptions<ID>(lane = lane, priority = priority).toBuilder().also(set).build()
            collectedFollowUps += factory.createFollowUp(this, type, payload, options)
        }

        /** The cycle starts collected so far, in order. */
        internal val cycleStarts: List<CycleStartRequest<ID, *>>
            get() = startedCycles

        /**
         * Starts a cycle once this task's outcome is recorded as succeeded,
         * in the same transaction; nothing is written if the handler throws
         * or its result is refused. A query runs then, not at this call. The
         * cycle and its tasks inherit creator and correlation, the tasks
         * name this task as their parent and get its priority, and the cycle
         * gets a lane of its own. The hold rule of [type] applies. See
         * ADR 0047.
         *
         * @param tasks the tasks of the cycle, as a list of payloads or a query.
         * @throws IllegalStateException outside a running handler, or when cycles are not enabled.
         * @throws IllegalArgumentException for a query without a resource expression when [type] derives its
         *   resource from the payload (ADR 0074).
         * @throws UnsupportedOperationException for a query on a store that cannot run one.
         */
        public fun <P : Any> startCycle(
            type: TaskType<P>,
            tasks: CycleTaskDefinition<P>,
        ) {
            addCycleStart(type, tasks) {}
        }

        /**
         * Starts a cycle with the attributes [configure] sets (ADR 0063). The builder starts with the priority of this
         * task. The block may also set the id of the cycle, for a table that generates none or to know the id
         * beforehand.
         *
         * @param tasks the tasks of the cycle, as a list of payloads or a query.
         * @throws IllegalArgumentException when the block sets `createdBy` or `correlationId`: the cycle
         *   inherits both. Also for a query without a resource expression when [type] derives its resource from
         *   the payload and the block sets no [io.github.pendenzlib.cycle.CycleResource] (ADR 0074).
         */
        @JvmSynthetic
        public fun <P : Any> startCycle(
            type: TaskType<P>,
            tasks: CycleTaskDefinition<P>,
            configure: CycleOptions.Builder<ID>.() -> Unit,
        ) {
            addCycleStart(type, tasks, configure)
        }

        /**
         * Starts a cycle with the attributes [configure] sets, for Java: `o -> o.description("October")`.
         *
         * @param type the type of the cycle's tasks, registered on this queue as this instance.
         * @param tasks the tasks of the cycle, as a list of payloads or a query.
         */
        public fun <P : Any> startCycle(
            type: TaskType<P>,
            tasks: CycleTaskDefinition<P>,
            configure: Consumer<CycleOptions.Builder<ID>>,
        ) {
            addCycleStart(type, tasks, configure::accept)
        }

        /** Collects a cycle start whose options start with what it inherits; [set] may change them. */
        private fun <P : Any> addCycleStart(
            type: TaskType<P>,
            tasks: CycleTaskDefinition<P>,
            set: (CycleOptions.Builder<ID>) -> Unit,
        ) {
            val factory =
                checkNotNull(followUpFactory) {
                    "a cycle can only be started from a running handler; elsewhere, call cycles.start on the queue"
                }
            val options = CycleOptions<ID>(priority = priority).toBuilder().also(set).build()
            startedCycles += factory.createCycleStart(this, type, tasks, options)
        }

        override fun toString(): String =
            "TaskContext(id=$id, type=$type, attempt=$attempt, createdBy=$createdBy, lane=$lane, resource=$resource, " +
                "parentId=$parentId, correlationId=$correlationId)"

        public companion object {
            /**
             * A builder for the test of a retry policy, a listener or a handler (ADR 0083). Unless set, the
             * attempt is 1, the priority 0, `dueAt` and `createdAt` are [claimedAt] and everything else is null.
             *
             * The context belongs to no queue: [TaskContext.enqueue] and [TaskContext.startCycle] throw an
             * [IllegalStateException] on it. A handler that calls them is tested through [Pendenz.runPending].
             *
             * @param id the id the context reports as the task's.
             * @param type the name of the task type.
             */
            @JvmStatic
            public fun <ID : Any> builder(
                id: ID,
                type: String,
                claimedAt: Instant,
            ): Builder<ID> = Builder(id, type, claimedAt)
        }

        /**
         * Builds a [TaskContext]; what is not set has the default named at [builder].
         *
         * @param id the id the context reports as the task's.
         * @param type the name of the task type.
         * @param claimedAt when the attempt began.
         */
        @Suppress("TooManyFunctions") // one setter per value, by design
        public class Builder<ID : Any> internal constructor(
            private val id: ID,
            private val type: String,
            private val claimedAt: Instant,
        ) {
            private var attempt: Int = 1
            private var createdBy: String? = null
            private var lane: String? = null
            private var priority: Int = 0
            private var resource: String? = null
            private var parentId: ID? = null
            private var correlationId: String? = null
            private var dueAt: Instant = claimedAt
            private var createdAt: Instant = claimedAt
            private var deadline: Instant? = null

            public fun attempt(value: Int): Builder<ID> = apply { attempt = value }

            public fun createdBy(value: String?): Builder<ID> = apply { createdBy = value }

            public fun lane(value: String?): Builder<ID> = apply { lane = value }

            public fun priority(value: Int): Builder<ID> = apply { priority = value }

            public fun resource(value: String?): Builder<ID> = apply { resource = value }

            public fun parentId(value: ID?): Builder<ID> = apply { parentId = value }

            public fun correlationId(value: String?): Builder<ID> = apply { correlationId = value }

            public fun dueAt(value: Instant): Builder<ID> = apply { dueAt = value }

            public fun createdAt(value: Instant): Builder<ID> = apply { createdAt = value }

            public fun deadline(value: Instant?): Builder<ID> = apply { deadline = value }

            public fun build(): TaskContext<ID> =
                TaskContext(
                    id = id,
                    type = type,
                    attempt = attempt,
                    createdBy = createdBy,
                    lane = lane,
                    priority = priority,
                    resource = resource,
                    parentId = parentId,
                    correlationId = correlationId,
                    dueAt = dueAt,
                    claimedAt = claimedAt,
                    createdAt = createdAt,
                    deadline = deadline,
                )
        }
    }

internal fun <ID : Any> ClaimedTask<ID>.toContext(deadline: Instant? = null): TaskContext<ID> =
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
