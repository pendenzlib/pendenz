package io.github.pendenzlib

import io.github.pendenzlib.payload.KotlinxJsonPayloadCodec
import io.github.pendenzlib.payload.PayloadCodec
import kotlinx.serialization.json.Json

/**
 * A handler that produces a result (ADR 0020). Registered together with a
 * [TaskResultConfig] that says how to store and validate it.
 */
public fun interface ResultProducingTaskHandler<ID : Any, P : Any, R : Any> {
    public suspend fun handle(
        context: TaskContext<ID>,
        payload: P,
    ): R
}

/** What the worker does with a result after the handler returned it: accept, or refuse with a reason. */
public sealed class TaskResultVerdict {
    public object Accept : TaskResultVerdict()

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

        @JvmStatic
        public fun reject(reason: String): TaskResultVerdict = Reject(reason)
    }
}

/** Validates a result against the payload it was produced for. */
public fun interface TaskResultValidator<P : Any, R : Any> {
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
 * The [codec] must produce JSON: the column is `jsonb` (ADR 0020), and a
 * value PostgreSQL cannot parse makes recording the outcome fail, so the
 * task stays `RUNNING` until its lock times out and then runs again, to
 * the same end. The kotlinx and Jackson codecs produce JSON.
 */
public class TaskResultConfig<P : Any, R : Any>
    @JvmOverloads
    constructor(
        public val codec: PayloadCodec<R>,
        public val validator: TaskResultValidator<P, R> = TaskResultValidator { _, _ -> TaskResultVerdict.Accept },
    ) {
        public companion object {
            /** A `@Serializable` result stored as JSON, validated by [validator]. */
            public inline fun <P : Any, reified R : Any> forJson(
                json: Json = Json,
                validator: TaskResultValidator<P, R> = TaskResultValidator { _, _ -> TaskResultVerdict.Accept },
            ): TaskResultConfig<P, R> = TaskResultConfig(KotlinxJsonPayloadCodec.of<R>(json), validator)
        }
    }
