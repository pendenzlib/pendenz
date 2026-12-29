package io.github.pendenzlib

import io.github.pendenzlib.payload.KotlinxJsonPayloadCodec
import io.github.pendenzlib.payload.PayloadCodec
import kotlinx.serialization.json.Json

/**
 * A handler that produces a result (ADR 0020). Registered together with a
 * [TaskResultConfig] that says how to store and validate it.
 */
public fun interface ResultProducingTaskHandler<ID : Any, P : Any, R : Any> {
    /**
     * @param context the task and its attempt, and what the handler may add to its outcome.
     * @param payload the decoded payload of the task.
     */
    public suspend fun handle(
        context: TaskContext<ID>,
        payload: P,
    ): R
}

/** What the worker does with a result after the handler returned it: accept, or refuse with a reason. */
public sealed class TaskResultVerdict {
    public object Accept : TaskResultVerdict()

    /** @property reason why the result is refused, stored as the status reason; not blank. */
    public class Reject(
        public val reason: String,
    ) : TaskResultVerdict() {
        init {
            require(reason.isNotBlank()) { "a rejection needs a reason" }
        }
    }

    public companion object {
        @JvmStatic
        public fun accept(): TaskResultVerdict = Accept

        /**
         * Refuses a result.
         *
         * @param reason why the result is refused, stored as the status reason; not blank.
         */
        @JvmStatic
        public fun reject(reason: String): TaskResultVerdict = Reject(reason)
    }
}

/** Validates a result against the payload it was produced for. */
public fun interface TaskResultValidator<P : Any, R : Any> {
    /**
     * @param payload the payload the handler ran with.
     * @param result what the handler returned.
     */
    public fun validate(
        payload: P,
        result: R,
    ): TaskResultVerdict
}

/**
 * How a result is stored in the `result` column and whether it is
 * accepted. A rejected result moves the task to `FAILED` with the result
 * kept; the retry policy is not consulted.
 *
 * The [resultCodec] must produce JSON, as the kotlinx and Jackson codecs do: the
 * column is `jsonb`, and PostgreSQL refuses a value it cannot parse. The
 * result is then not stored and the attempt counts as failed, with an
 * [OutcomeNotRecordedException] as its cause; [ExponentialBackoffRetryPolicy]
 * gives up on it at once.
 *
 * @property resultCodec turns the result into the JSON of the `result` column.
 * @property resultValidator accepts or refuses a result; accepts every result by default.
 */
public class TaskResultConfig<P : Any, R : Any>
    @JvmOverloads
    constructor(
        public val resultCodec: PayloadCodec<R>,
        public val resultValidator: TaskResultValidator<P, R> =
            TaskResultValidator {
                _,
                _,
                ->
                TaskResultVerdict.Accept
            },
    ) {
        public companion object {
            /**
             * A `@Serializable` result stored as JSON, validated by [validator].
             *
             * @param json the format the result is written in; `Json` by default.
             */
            public inline fun <P : Any, reified R : Any> forJson(
                json: Json = Json,
                validator: TaskResultValidator<P, R> = TaskResultValidator { _, _ -> TaskResultVerdict.Accept },
            ): TaskResultConfig<P, R> = TaskResultConfig(KotlinxJsonPayloadCodec.of<R>(json), validator)
        }
    }
