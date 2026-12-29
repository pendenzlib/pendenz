package io.github.pendenzlib

import io.github.pendenzlib.payload.ColumnPayloadMapping
import io.github.pendenzlib.payload.JsonPayloadMapping
import io.github.pendenzlib.payload.KotlinxJsonPayloadCodec
import io.github.pendenzlib.payload.PayloadCodec
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.PayloadMapping
import io.github.pendenzlib.payload.PayloadMigrator
import io.github.pendenzlib.payload.PayloadRow
import io.github.pendenzlib.payload.UnsupportedPayloadVersionException
import io.github.pendenzlib.resource.TaskResourceAssignment
import kotlinx.serialization.json.Json
import java.time.Duration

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
 * @property name stored in the type column; stable, part of the schema contract. It must not be blank, nor contain
 *   half of a surrogate pair: no database text can hold that.
 * @property payloadMapping how the payload is laid out in the table, see [PayloadMapping] and ADR 0013.
 * @property retryPolicy what happens after the handler throws.
 * @property version the payload schema version this type writes and its handler reads, starting at 1.
 * @property payloadMigrators how to rewrite stored payloads of older versions, keyed by the version they migrate
 *   from; every step from the oldest supported version up to [version] needs one. See ADR 0010.
 * @property retention what happens to final rows of this type; kept forever by default. See ADR 0011.
 * @property resource what the tasks run against, for concurrency limits; none by default. See ADR 0017.
 * @property claimBatchSize how many tasks of this type a worker takes from one lane per visit; 1 by default.
 *   Larger batches save polls for cheap tasks; lanes still take turns, see ADR 0015.
 * @property holdOnEnqueueRule whether a task is held when it is enqueued, and why; never by default. See ADR 0054.
 * @property preview what running a task would do, as text for the operator who resumes it, computed at
 *   enqueue without side effects; none by default. See ADR 0020.
 * @property executionTimeout how long one run of this type's handler may take; null, the default, leaves it to
 *   [WorkerOptions.executionTimeout]. Either way the timeout ends the attempt as a failure. See ADR 0039. On a
 *   queue with `enableExecutionTimeouts()`, a row of the type in the timeout table goes before both (ADR 0060).
 * @property duplicateKeyAction what an enqueue with a taken idempotency key does: keep the existing task, the
 *   default, or replace it while it waits. See [DuplicateKeyAction] and ADR 0044.
 * @property refusedWriteRetryPeriod how long the worker repeats the write of an outcome the database refuses, before it
 *   records the attempt as failed; null, the default, leaves it to [WorkerOptions.refusedWriteRetryPeriod]. A long
 *   value keeps the handler's result while an operator removes the cause; the task counts against the parallelism of
 *   the worker for as long. See ADR 0048.
 */
@Suppress("LongParameterList") // one parameter per aspect of a task type, by design
public class TaskType<P : Any>
    @JvmOverloads
    constructor(
        public val name: String,
        public val payloadMapping: PayloadMapping<P>,
        public val retryPolicy: RetryPolicy = ExponentialBackoffRetryPolicy(),
        public val version: Int = 1,
        public val payloadMigrators: Map<Int, PayloadMigrator> = emptyMap(),
        public val retention: Retention = Retention.Keep,
        public val resource: TaskResourceAssignment<P> = TaskResourceAssignment.None,
        public val claimBatchSize: Int = 1,
        public val holdOnEnqueueRule: HoldOnEnqueueRule<P> = HoldOnEnqueueRule.NEVER,
        public val preview: ((P) -> String)? = null,
        public val executionTimeout: Duration? = null,
        public val duplicateKeyAction: DuplicateKeyAction = DuplicateKeyAction.KEEP,
        public val refusedWriteRetryPeriod: Duration? = null,
    ) {
        /**
         * A task type whose payload is one JSON document encoded by [codec], in the column `payload`.
         *
         * The other parameters are those of [TaskType].
         */
        @JvmOverloads
        public constructor(
            name: String,
            codec: PayloadCodec<P>,
            retryPolicy: RetryPolicy = ExponentialBackoffRetryPolicy(),
            version: Int = 1,
            payloadMigrators: Map<Int, PayloadMigrator> = emptyMap(),
            retention: Retention = Retention.Keep,
            resource: TaskResourceAssignment<P> = TaskResourceAssignment.None,
            claimBatchSize: Int = 1,
            holdOnEnqueueRule: HoldOnEnqueueRule<P> = HoldOnEnqueueRule.NEVER,
            preview: ((P) -> String)? = null,
            executionTimeout: Duration? = null,
            duplicateKeyAction: DuplicateKeyAction = DuplicateKeyAction.KEEP,
            refusedWriteRetryPeriod: Duration? = null,
        ) : this(
            name,
            JsonPayloadMapping(codec),
            retryPolicy,
            version,
            payloadMigrators,
            retention,
            resource,
            claimBatchSize,
            holdOnEnqueueRule,
            preview,
            executionTimeout,
            duplicateKeyAction,
            refusedWriteRetryPeriod,
        )

        init {
            require(name.isNotBlank()) { "task type name must not be blank" }
            // The driver would write a question mark, and the rows would belong to a type nobody registered
            require(Charsets.UTF_8.newEncoder().canEncode(name)) {
                "task type name must not contain an unpaired surrogate, it has no form in UTF-8"
            }
            require(version >= 1) { "version must be at least 1" }
            require(claimBatchSize >= 1) { "claimBatchSize must be at least 1" }
            // Below a millisecond the handler would be cancelled before it could start
            require(executionTimeout == null || executionTimeout.toMillis() >= 1) {
                "executionTimeout must be at least 1 ms, was $executionTimeout"
            }
            require(refusedWriteRetryPeriod == null || !refusedWriteRetryPeriod.isNegative) {
                "refusedWriteRetryPeriod must not be negative, was $refusedWriteRetryPeriod"
            }
            payloadMigrators.keys.forEach {
                require(it in 1 until version) {
                    "a payload migrator from version $it makes no sense for version $version; " +
                        "a migrator starts at a version from 1 to ${version - 1}"
                }
            }
        }

        private val columnNames: Set<String> = payloadMapping.columns.map { it.name }.toSet()

        /** The column values of [value], checked against the declared columns. */
        public fun encode(value: P): Map<String, Any?> {
            val values = payloadMapping.toColumnValues(value)
            val unknown = values.keys - columnNames
            require(unknown.isEmpty()) {
                "task type '$name' wrote undeclared payload columns $unknown; " +
                    "name them in the columns of its payload mapping"
            }
            return values
        }

        /**
         * Decodes stored column values, migrating them first when they are
         * older than [version].
         *
         * @param values the payload columns by name, as [TaskRecord.payload] has them.
         * @param storedVersion the version the payload was written with, [TaskRecord.payloadVersion].
         * @throws UnsupportedPayloadVersionException when no migrator path exists, or when a migrator
         *   fails: the stored payload cannot be read, and trying again changes nothing.
         */
        public fun decode(
            values: Map<String, Any?>,
            storedVersion: Int,
        ): P {
            var current = values
            for (fromVersion in storedVersion until version) {
                val migrator =
                    payloadMigrators[fromVersion]
                        ?: throw UnsupportedPayloadVersionException(name, storedVersion, version)
                current = migratePayload(migrator, current, storedVersion)
            }
            if (storedVersion > version) throw UnsupportedPayloadVersionException(name, storedVersion, version)
            return payloadMapping.toPayload(PayloadRow(current))
        }

        // A migrator may throw anything its JSON library throws; all of it means "this payload cannot be read"
        @Suppress("TooGenericExceptionCaught")
        private fun migratePayload(
            migrator: PayloadMigrator,
            values: Map<String, Any?>,
            storedVersion: Int,
        ): Map<String, Any?> =
            try {
                migrator.migrate(values)
            } catch (exception: RuntimeException) {
                throw UnsupportedPayloadVersionException(name, storedVersion, version, exception)
            }

        override fun toString(): String = "TaskType($name, v$version)"

        /** A builder that starts from this type's values, for a variant under another name (ADR 0041). */
        public fun toBuilder(): Builder<P> = Builder(this)

        /**
         * Builds a [TaskType] one aspect at a time, for callers without named
         * arguments (ADR 0041). Every aspect not set keeps the constructor's
         * default, or the value of the type [toBuilder] started from; [build]
         * checks the values as the constructor does.
         *
         * @param name the name of the type, stored in the type column.
         * @param payloadMapping how the payload is laid out in the table.
         */
        @Suppress("TooManyFunctions") // one setter per aspect of a task type, the constructor dictates the count
        public class Builder<P : Any> internal constructor(
            private var name: String,
            private val payloadMapping: PayloadMapping<P>,
        ) {
            private var retryPolicy: RetryPolicy = ExponentialBackoffRetryPolicy()
            private var version: Int = 1
            private val payloadMigrators = LinkedHashMap<Int, PayloadMigrator>()
            private var retention: Retention = Retention.Keep
            private var resource: TaskResourceAssignment<P> = TaskResourceAssignment.None
            private var claimBatchSize: Int = 1
            private var holdOnEnqueueRule: HoldOnEnqueueRule<P> = HoldOnEnqueueRule.NEVER
            private var preview: ((P) -> String)? = null
            private var executionTimeout: Duration? = null
            private var duplicateKeyAction: DuplicateKeyAction = DuplicateKeyAction.KEEP
            private var refusedWriteRetryPeriod: Duration? = null

            internal constructor(taskType: TaskType<P>) : this(taskType.name, taskType.payloadMapping) {
                retryPolicy = taskType.retryPolicy
                version = taskType.version
                payloadMigrators.putAll(taskType.payloadMigrators)
                retention = taskType.retention
                resource = taskType.resource
                claimBatchSize = taskType.claimBatchSize
                holdOnEnqueueRule = taskType.holdOnEnqueueRule
                preview = taskType.preview
                executionTimeout = taskType.executionTimeout
                duplicateKeyAction = taskType.duplicateKeyAction
                refusedWriteRetryPeriod = taskType.refusedWriteRetryPeriod
            }

            /** The name stored in the type column, for a variant built with [toBuilder]. */
            public fun name(value: String): Builder<P> = apply { name = value }

            public fun retryPolicy(value: RetryPolicy): Builder<P> = apply { retryPolicy = value }

            public fun version(value: Int): Builder<P> = apply { version = value }

            /** Adds the migrator that rewrites stored payloads of version [fromVersion] to the next one. */
            public fun payloadMigrator(
                fromVersion: Int,
                migrator: PayloadMigrator,
            ): Builder<P> = apply { payloadMigrators[fromVersion] = migrator }

            /** Replaces all migrators, keyed by the version they migrate from. */
            public fun payloadMigrators(value: Map<Int, PayloadMigrator>): Builder<P> =
                apply {
                    payloadMigrators.clear()
                    payloadMigrators.putAll(value)
                }

            public fun retention(value: Retention): Builder<P> = apply { retention = value }

            public fun resource(value: TaskResourceAssignment<P>): Builder<P> = apply { resource = value }

            public fun claimBatchSize(value: Int): Builder<P> = apply { claimBatchSize = value }

            public fun holdOnEnqueueRule(value: HoldOnEnqueueRule<P>): Builder<P> = apply { holdOnEnqueueRule = value }

            /** What running a task would do, as text for the operator who resumes it; null for none. */
            public fun preview(value: ((P) -> String)?): Builder<P> = apply { preview = value }

            /** How long one run of the handler may take; null leaves it to the worker. */
            public fun executionTimeout(value: Duration?): Builder<P> = apply { executionTimeout = value }

            public fun duplicateKeyAction(value: DuplicateKeyAction): Builder<P> = apply { duplicateKeyAction = value }

            /** How long a write the database refuses is repeated; null leaves it to the worker (ADR 0048). */
            public fun refusedWriteRetryPeriod(value: Duration?): Builder<P> = apply { refusedWriteRetryPeriod = value }

            public fun build(): TaskType<P> =
                TaskType(
                    name,
                    payloadMapping,
                    retryPolicy,
                    version,
                    payloadMigrators.toMap(),
                    retention,
                    resource,
                    claimBatchSize,
                    holdOnEnqueueRule,
                    preview,
                    executionTimeout,
                    duplicateKeyAction,
                    refusedWriteRetryPeriod,
                )
        }

        public companion object {
            /**
             * A builder for a type whose payload is one JSON document encoded by [codec] (ADR 0041).
             *
             * @param name the name of the type, stored in the type column.
             */
            @JvmStatic
            public fun <P : Any> builder(
                name: String,
                codec: PayloadCodec<P>,
            ): Builder<P> = Builder(name, JsonPayloadMapping(codec))

            /**
             * A builder for a type whose payload is laid out by [payloadMapping], for example a
             * [ColumnPayloadMapping].
             *
             * @param name the name of the type, stored in the type column.
             */
            @JvmStatic
            public fun <P : Any> builder(
                name: String,
                payloadMapping: PayloadMapping<P>,
            ): Builder<P> = Builder(name, payloadMapping)

            /**
             * A task type whose payload is a `@Serializable` class stored as JSON in the column `payload`.
             *
             * @param name the name of the type, stored in the type column.
             * @param retryPolicy see [TaskType.retryPolicy]; exponential backoff with five attempts by default.
             * @param json the format the payload is written in; `Json` by default.
             * @param version see [TaskType.version]; 1 by default.
             * @param payloadMigrators see [TaskType.payloadMigrators]; none by default.
             * @param retention see [TaskType.retention]; final rows are kept by default.
             * @param resource see [TaskType.resource]; none by default.
             * @param claimBatchSize see [TaskType.claimBatchSize]; 1 by default.
             * @param holdOnEnqueueRule see [TaskType.holdOnEnqueueRule]; holds nothing by default.
             * @param preview see [TaskType.preview]; null, the default, computes none.
             * @param executionTimeout see [TaskType.executionTimeout]; null, the default, leaves it to the worker.
             * @param duplicateKeyAction see [TaskType.duplicateKeyAction]; the existing task is kept by default.
             * @param refusedWriteRetryPeriod see [TaskType.refusedWriteRetryPeriod]; null, the default, leaves it to
             *   the worker.
             */
            public inline fun <reified P : Any> withJsonPayload(
                name: String,
                retryPolicy: RetryPolicy = ExponentialBackoffRetryPolicy(),
                json: Json = Json,
                version: Int = 1,
                payloadMigrators: Map<Int, PayloadMigrator> = emptyMap(),
                retention: Retention = Retention.Keep,
                resource: TaskResourceAssignment<P> = TaskResourceAssignment.None,
                claimBatchSize: Int = 1,
                holdOnEnqueueRule: HoldOnEnqueueRule<P> = HoldOnEnqueueRule.NEVER,
                noinline preview: ((P) -> String)? = null,
                executionTimeout: Duration? = null,
                duplicateKeyAction: DuplicateKeyAction = DuplicateKeyAction.KEEP,
                refusedWriteRetryPeriod: Duration? = null,
            ): TaskType<P> =
                TaskType(
                    name,
                    JsonPayloadMapping(KotlinxJsonPayloadCodec.of<P>(json)),
                    retryPolicy,
                    version,
                    payloadMigrators,
                    retention,
                    resource,
                    claimBatchSize,
                    holdOnEnqueueRule,
                    preview,
                    executionTimeout,
                    duplicateKeyAction,
                    refusedWriteRetryPeriod,
                )

            /**
             * A task type whose payload is spread over typed columns. [toColumnValues]
             * turns a payload into column values, [toPayload] turns them back.
             *
             * @param name the name of the type, stored in the type column.
             * @param columns the payload columns with their SQL types, for the generated DDL and the statements.
             * @param retryPolicy see [TaskType.retryPolicy]; exponential backoff with five attempts by default.
             * @param version see [TaskType.version]; 1 by default.
             * @param payloadMigrators see [TaskType.payloadMigrators]; none by default.
             * @param retention see [TaskType.retention]; final rows are kept by default.
             * @param resource see [TaskType.resource]; none by default.
             * @param claimBatchSize see [TaskType.claimBatchSize]; 1 by default.
             * @param holdOnEnqueueRule see [TaskType.holdOnEnqueueRule]; holds nothing by default.
             * @param preview see [TaskType.preview]; null, the default, computes none.
             * @param executionTimeout see [TaskType.executionTimeout]; null, the default, leaves it to the worker.
             * @param duplicateKeyAction see [TaskType.duplicateKeyAction]; the existing task is kept by default.
             * @param refusedWriteRetryPeriod see [TaskType.refusedWriteRetryPeriod]; null, the default, leaves it to
             *   the worker.
             */
            @JvmStatic
            @JvmOverloads
            @Suppress("LongParameterList") // the mapping plus the aspects every task type has
            public fun <P : Any> withColumnPayload(
                name: String,
                columns: List<PayloadColumn>,
                toColumnValues: (P) -> Map<String, Any?>,
                toPayload: (PayloadRow) -> P,
                retryPolicy: RetryPolicy = ExponentialBackoffRetryPolicy(),
                version: Int = 1,
                payloadMigrators: Map<Int, PayloadMigrator> = emptyMap(),
                retention: Retention = Retention.Keep,
                resource: TaskResourceAssignment<P> = TaskResourceAssignment.None,
                claimBatchSize: Int = 1,
                holdOnEnqueueRule: HoldOnEnqueueRule<P> = HoldOnEnqueueRule.NEVER,
                preview: ((P) -> String)? = null,
                executionTimeout: Duration? = null,
                duplicateKeyAction: DuplicateKeyAction = DuplicateKeyAction.KEEP,
                refusedWriteRetryPeriod: Duration? = null,
            ): TaskType<P> =
                TaskType(
                    name,
                    ColumnPayloadMapping(columns, toColumnValues, toPayload),
                    retryPolicy,
                    version,
                    payloadMigrators,
                    retention,
                    resource,
                    claimBatchSize,
                    holdOnEnqueueRule,
                    preview,
                    executionTimeout,
                    duplicateKeyAction,
                    refusedWriteRetryPeriod,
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
    /**
     * @param context the task and its attempt, and what the handler may add to its outcome.
     * @param payload the decoded payload of the task.
     */
    public suspend fun handle(
        context: TaskContext<ID>,
        payload: P,
    )
}
