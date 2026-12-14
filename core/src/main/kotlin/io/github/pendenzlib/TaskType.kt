package io.github.pendenzlib

import io.github.pendenzlib.cycle.CycleResource
import io.github.pendenzlib.cycle.CycleStart
import io.github.pendenzlib.cycle.CycleTasks
import io.github.pendenzlib.payload.ColumnsPayload
import io.github.pendenzlib.payload.JsonPayload
import io.github.pendenzlib.payload.KotlinxJsonCodec
import io.github.pendenzlib.payload.PayloadCodec
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.PayloadMapping
import io.github.pendenzlib.payload.PayloadUpgrade
import io.github.pendenzlib.payload.PayloadValues
import io.github.pendenzlib.payload.UnsupportedPayloadVersionException
import io.github.pendenzlib.resource.TaskResource
import io.github.pendenzlib.store.NewTask
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.Instant

/**
 * A kind of work the application knows how to do.
 *
 * Task types are registered by the developer together with a [TaskHandler].
 * Anyone enqueuing work, be it the application itself, a UI, another system
 * or an AI agent, can only pick a registered type and supply a payload that
 * the mapping accepts. Nothing else can be enqueued. Enqueue with the
 * instance that was registered: another instance under the same name is
 * refused, because its hold rule and mapping are not the ones checked
 * at registration (ADR 0018).
 *
 * @property name stored in the type column; stable, part of the schema contract.
 * @property payload how the payload is laid out in the table, see [PayloadMapping] and ADR 0013.
 * @property retryPolicy what happens after the handler throws.
 * @property version the payload schema version this type writes and its handler reads, starting at 1.
 * @property upgrades how to rewrite stored payloads of older versions, keyed by the version they upgrade
 *   from; every step from the oldest supported version up to [version] needs one. See ADR 0010.
 * @property retention what happens to final rows of this type; kept forever by default. See ADR 0011.
 * @property resource what the tasks run against, for concurrency limits; none by default. See ADR 0017.
 * @property claimBatchSize how many tasks of this type a worker takes from one lane per visit; 1 by default.
 *   Larger batches save polls for cheap tasks; lanes still take turns, see ADR 0015.
 * @property hold whether a task is held when it is enqueued, and why; never by default. See ADR 0054.
 * @property preview what running a task would do, as text for the person who resumes it, computed at
 *   enqueue without side effects; none by default. See ADR 0020.
 * @property executionTimeout how long one run of this type's handler may take; null, the default, leaves it to
 *   [WorkerOptions.executionTimeout]. Either way the timeout ends the attempt as a failure. See ADR 0039. On a
 *   queue with `enableExecutionTimeouts()`, a row of the type in the timeout table goes before both (ADR 0060).
 * @property onDuplicateKey what an enqueue with a taken idempotency key does: keep the existing task, the
 *   default, or replace it while it waits. See [OnDuplicateKey] and ADR 0044.
 * @property refusedWriteRetry how long the worker repeats the write of an outcome the database refuses, before
 *   it records the attempt as failed; null, the default, leaves it to [WorkerOptions.refusedWriteRetry]. A long
 *   value keeps the handler's result while someone removes the cause, and the task's place in the worker with
 *   it. See ADR 0048.
 */
@Suppress("LongParameterList") // one parameter per aspect of a task type, by design
public class TaskType<P : Any>
    @JvmOverloads
    constructor(
        public val name: String,
        public val payload: PayloadMapping<P>,
        public val retryPolicy: RetryPolicy = ExponentialBackoff(),
        public val version: Int = 1,
        public val upgrades: Map<Int, PayloadUpgrade> = emptyMap(),
        public val retention: Retention = Retention.Keep,
        public val resource: TaskResource<P> = TaskResource.None,
        public val claimBatchSize: Int = 1,
        public val hold: Hold<P> = Hold.NEVER,
        public val preview: ((P) -> String)? = null,
        public val executionTimeout: Duration? = null,
        public val onDuplicateKey: OnDuplicateKey = OnDuplicateKey.KEEP,
        public val refusedWriteRetry: Duration? = null,
    ) {
        /** A task type whose payload is one JSON document encoded by [codec], in the column `payload`. */
        @JvmOverloads
        public constructor(
            name: String,
            codec: PayloadCodec<P>,
            retryPolicy: RetryPolicy = ExponentialBackoff(),
            version: Int = 1,
            upgrades: Map<Int, PayloadUpgrade> = emptyMap(),
            retention: Retention = Retention.Keep,
            resource: TaskResource<P> = TaskResource.None,
            claimBatchSize: Int = 1,
            hold: Hold<P> = Hold.NEVER,
            preview: ((P) -> String)? = null,
            executionTimeout: Duration? = null,
            onDuplicateKey: OnDuplicateKey = OnDuplicateKey.KEEP,
            refusedWriteRetry: Duration? = null,
        ) : this(
            name,
            JsonPayload(codec),
            retryPolicy,
            version,
            upgrades,
            retention,
            resource,
            claimBatchSize,
            hold,
            preview,
            executionTimeout,
            onDuplicateKey,
            refusedWriteRetry,
        )

        init {
            require(name.isNotBlank()) { "task type name must not be blank" }
            require(version >= 1) { "version must be at least 1" }
            require(claimBatchSize >= 1) { "claimBatchSize must be at least 1" }
            // Below a millisecond the handler would be cancelled before it could start
            require(executionTimeout == null || executionTimeout.toMillis() >= 1) {
                "executionTimeout must be at least 1 ms, was $executionTimeout"
            }
            require(refusedWriteRetry == null || !refusedWriteRetry.isNegative) {
                "refusedWriteRetry must not be negative, was $refusedWriteRetry"
            }
            upgrades.keys.forEach {
                require(it in 1 until version) { "upgrade from version $it makes no sense for version $version" }
            }
        }

        private val columnNames: Set<String> = payload.columns.map { it.name }.toSet()

        /** The column values of [value], checked against the declared columns. */
        public fun encode(value: P): Map<String, Any?> {
            val values = payload.write(value)
            val unknown = values.keys - columnNames
            require(unknown.isEmpty()) { "task type '$name' wrote undeclared payload columns $unknown" }
            return values
        }

        /**
         * Decodes stored column values, upgrading them first when they are
         * older than [version].
         *
         * @throws UnsupportedPayloadVersionException when no upgrade path exists, or when an upgrade step
         *   fails: the stored payload cannot be read, and trying again changes nothing.
         */
        public fun decode(
            values: Map<String, Any?>,
            storedVersion: Int,
        ): P {
            var current = values
            for (from in storedVersion until version) {
                val step = upgrades[from] ?: throw UnsupportedPayloadVersionException(name, storedVersion, version)
                current = upgradeStep(step, current, storedVersion)
            }
            if (storedVersion > version) throw UnsupportedPayloadVersionException(name, storedVersion, version)
            return payload.read(PayloadValues(current))
        }

        // An upgrade step may throw anything its JSON library throws; all of it means "this payload cannot be read"
        @Suppress("TooGenericExceptionCaught")
        private fun upgradeStep(
            step: PayloadUpgrade,
            values: Map<String, Any?>,
            storedVersion: Int,
        ): Map<String, Any?> =
            try {
                step.upgrade(values)
            } catch (e: RuntimeException) {
                throw UnsupportedPayloadVersionException(name, storedVersion, version, e)
            }

        override fun toString(): String = "TaskType($name, v$version)"

        /** A builder that starts from this type's values, for a variant under another name (ADR 0041). */
        public fun toBuilder(): Builder<P> = Builder(this)

        /**
         * Builds a [TaskType] one aspect at a time, for callers without named
         * arguments (ADR 0041). Every aspect not set keeps the constructor's
         * default, or the value of the type [toBuilder] started from; [build]
         * checks the values as the constructor does.
         */
        @Suppress("TooManyFunctions") // one setter per aspect of a task type, the constructor dictates the count
        public class Builder<P : Any> internal constructor(
            private var name: String,
            private val payload: PayloadMapping<P>,
        ) {
            private var retryPolicy: RetryPolicy = ExponentialBackoff()
            private var version: Int = 1
            private val upgrades = LinkedHashMap<Int, PayloadUpgrade>()
            private var retention: Retention = Retention.Keep
            private var resource: TaskResource<P> = TaskResource.None
            private var claimBatchSize: Int = 1
            private var hold: Hold<P> = Hold.NEVER
            private var preview: ((P) -> String)? = null
            private var executionTimeout: Duration? = null
            private var onDuplicateKey: OnDuplicateKey = OnDuplicateKey.KEEP
            private var refusedWriteRetry: Duration? = null

            internal constructor(from: TaskType<P>) : this(from.name, from.payload) {
                retryPolicy = from.retryPolicy
                version = from.version
                upgrades.putAll(from.upgrades)
                retention = from.retention
                resource = from.resource
                claimBatchSize = from.claimBatchSize
                hold = from.hold
                preview = from.preview
                executionTimeout = from.executionTimeout
                onDuplicateKey = from.onDuplicateKey
                refusedWriteRetry = from.refusedWriteRetry
            }

            /** The name stored in the type column, for a variant built with [toBuilder]. */
            public fun name(value: String): Builder<P> = apply { name = value }

            public fun retryPolicy(value: RetryPolicy): Builder<P> = apply { retryPolicy = value }

            public fun version(value: Int): Builder<P> = apply { version = value }

            /** Adds the step that upgrades stored payloads of version [from] to the next one. */
            public fun upgrade(
                from: Int,
                step: PayloadUpgrade,
            ): Builder<P> = apply { upgrades[from] = step }

            /** Replaces all upgrade steps, keyed by the version they upgrade from. */
            public fun upgrades(value: Map<Int, PayloadUpgrade>): Builder<P> =
                apply {
                    upgrades.clear()
                    upgrades.putAll(value)
                }

            public fun retention(value: Retention): Builder<P> = apply { retention = value }

            public fun resource(value: TaskResource<P>): Builder<P> = apply { resource = value }

            public fun claimBatchSize(value: Int): Builder<P> = apply { claimBatchSize = value }

            public fun hold(value: Hold<P>): Builder<P> = apply { hold = value }

            /** What running a task would do, as text for the person who resumes it; null for none. */
            public fun preview(value: ((P) -> String)?): Builder<P> = apply { preview = value }

            /** How long one run of the handler may take; null leaves it to the worker. */
            public fun executionTimeout(value: Duration?): Builder<P> = apply { executionTimeout = value }

            public fun onDuplicateKey(value: OnDuplicateKey): Builder<P> = apply { onDuplicateKey = value }

            /** How long a write the database refuses is repeated; null leaves it to the worker (ADR 0048). */
            public fun refusedWriteRetry(value: Duration?): Builder<P> = apply { refusedWriteRetry = value }

            public fun build(): TaskType<P> =
                TaskType(
                    name,
                    payload,
                    retryPolicy,
                    version,
                    upgrades.toMap(),
                    retention,
                    resource,
                    claimBatchSize,
                    hold,
                    preview,
                    executionTimeout,
                    onDuplicateKey,
                    refusedWriteRetry,
                )
        }

        public companion object {
            /** A builder for a type whose payload is one JSON document encoded by [codec] (ADR 0041). */
            @JvmStatic
            public fun <P : Any> builder(
                name: String,
                codec: PayloadCodec<P>,
            ): Builder<P> = Builder(name, JsonPayload(codec))

            /** A builder for a type whose payload is laid out by [payload], for example a [ColumnsPayload]. */
            @JvmStatic
            public fun <P : Any> builder(
                name: String,
                payload: PayloadMapping<P>,
            ): Builder<P> = Builder(name, payload)

            /** A task type whose payload is a `@Serializable` class stored as JSON in the column `payload`. */
            public inline fun <reified P : Any> json(
                name: String,
                retryPolicy: RetryPolicy = ExponentialBackoff(),
                json: Json = Json,
                version: Int = 1,
                upgrades: Map<Int, PayloadUpgrade> = emptyMap(),
                retention: Retention = Retention.Keep,
                resource: TaskResource<P> = TaskResource.None,
                claimBatchSize: Int = 1,
                hold: Hold<P> = Hold.NEVER,
                noinline preview: ((P) -> String)? = null,
                executionTimeout: Duration? = null,
                onDuplicateKey: OnDuplicateKey = OnDuplicateKey.KEEP,
                refusedWriteRetry: Duration? = null,
            ): TaskType<P> =
                TaskType(
                    name,
                    JsonPayload(KotlinxJsonCodec.of<P>(json)),
                    retryPolicy,
                    version,
                    upgrades,
                    retention,
                    resource,
                    claimBatchSize,
                    hold,
                    preview,
                    executionTimeout,
                    onDuplicateKey,
                    refusedWriteRetry,
                )

            /**
             * A task type whose payload is spread over typed columns. [write]
             * turns a payload into column values, [read] turns them back.
             */
            @JvmStatic
            @JvmOverloads
            @Suppress("LongParameterList") // the mapping plus the aspects every task type has
            public fun <P : Any> columns(
                name: String,
                columns: List<PayloadColumn>,
                write: (P) -> Map<String, Any?>,
                read: (PayloadValues) -> P,
                retryPolicy: RetryPolicy = ExponentialBackoff(),
                version: Int = 1,
                upgrades: Map<Int, PayloadUpgrade> = emptyMap(),
                retention: Retention = Retention.Keep,
                resource: TaskResource<P> = TaskResource.None,
                claimBatchSize: Int = 1,
                hold: Hold<P> = Hold.NEVER,
                preview: ((P) -> String)? = null,
                executionTimeout: Duration? = null,
                onDuplicateKey: OnDuplicateKey = OnDuplicateKey.KEEP,
                refusedWriteRetry: Duration? = null,
            ): TaskType<P> =
                TaskType(
                    name,
                    ColumnsPayload(columns, write, read),
                    retryPolicy,
                    version,
                    upgrades,
                    retention,
                    resource,
                    claimBatchSize,
                    hold,
                    preview,
                    executionTimeout,
                    onDuplicateKey,
                    refusedWriteRetry,
                )
        }
    }

/**
 * The code that runs a task. Return normally for success, throw for failure.
 *
 * Handlers are registered as instances, so they are built by whatever wiring
 * the application already has, with or without a dependency injection container.
 *
 * @param ID the id type of the table the handler is registered on.
 * @param P the payload type.
 */
public fun interface TaskHandler<ID : Any, P : Any> {
    public suspend fun handle(
        context: TaskContext<ID>,
        payload: P,
    )
}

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
