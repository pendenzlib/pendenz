package io.github.pendenzlib

import java.time.Instant

/**
 * A decision a handler reports by throwing, instead of a failed attempt
 * (ADR 0035). The worker looks for one in what the handler threw and in its
 * causes, so client code deep in the handler may throw it, and records the
 * outcome without asking the type's [RetryPolicy]. The first one found in
 * the cause chain wins.
 *
 * Each decision takes a `cause`, the exception of a client for example. The queue does not store it: it is
 * for interceptors and logs of the application that see the decision on its way out of the handler.
 *
 * @param message the reason of the decision, which each subclass offers as a property of its own.
 * @param cause what made the handler decide so, such as the exception of a client; null when there is none.
 */
public sealed class HandlerDecisionException(
    message: String,
    cause: Throwable?,
) : RuntimeException(message, cause)

/**
 * The work cannot be done yet, and that is not a failure: the task runs
 * again at [nextRunTime] and the attempt does not count. A time that is not after
 * now is a programming error; it counts as a failed attempt for the retry
 * policy, so that a handler cannot make a task loop at the poll rate.
 *
 * @property nextRunTime when the task runs again; a time that is not after now counts as a failed attempt.
 * @property reason stored as the status reason of the task until it is due again and a poll makes it `PENDING`.
 * @param cause what made the handler decide so, such as the exception of a client; null by default.
 */
public class RetryLaterException
    @JvmOverloads
    constructor(
        public val nextRunTime: Instant,
        public val reason: String,
        cause: Throwable? = null,
    ) : HandlerDecisionException(reason, cause)

/**
 * The resource is unavailable, not only this task: the attempt does not count, and no task of [resource], or
 * of the task's own resource when that is null, is claimed before [unavailableUntil]. The block needs
 * `enableResourceBlocks()`; without it, or for a task with no resource and none named here, the task is only
 * deferred, as by [RetryLaterException].
 *
 * A task that reports its own resource waits behind the block as `PENDING`, with [reason] as its status reason, and
 * runs when the block ends: at [unavailableUntil], later when a longer block exists, or earlier when an operator lifts
 * the block (ADR 0078). A task that reports another resource than its own is `SCHEDULED` at [unavailableUntil],
 * whatever happens to the block. The block stops every task of the resource: a condition that concerns this task alone
 * is a [RetryLaterException], since a task that reports the resource on every run writes a lifted block again.
 *
 * [resource] is the name of one resource, not a `LIKE` pattern: `%`, `_` and a backslash in it stand for
 * themselves, and the row of the block has them escaped (ADR 0077). A pattern is blocked with
 * [io.github.pendenzlib.resource.ResourceService.block].
 *
 * @property unavailableUntil until when the resource is to be blocked; a longer block that exists stays. A time that is
 *   not after now counts as a failed attempt.
 * @property reason stored in the row of the block, unless a longer block exists, and as the status reason of the task:
 *   until it is claimed when it waits behind the block, until it is due when it is deferred.
 * @property resource the name of the unavailable resource; null, the default, for the task's own.
 * @param cause what made the handler decide so, such as the exception of a client; null by default.
 */
public class ResourceUnavailableException
    @JvmOverloads
    constructor(
        public val unavailableUntil: Instant,
        public val reason: String,
        public val resource: String? = null,
        cause: Throwable? = null,
    ) : HandlerDecisionException(reason, cause)

/**
 * An operator must decide on this task: it is put `ON_HOLD` with [reason],
 * without a retry, as an operator's hold would (ADR 0054).
 *
 * @property reason stored as the status reason, for the operator who decides.
 * @param cause what made the handler decide so, such as the exception of a client; null by default.
 */
public class HandOverException
    @JvmOverloads
    constructor(
        public val reason: String,
        cause: Throwable? = null,
    ) : HandlerDecisionException(reason, cause)
