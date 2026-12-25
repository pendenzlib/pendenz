package io.github.pendenzlib

import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.createExactLikePattern
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * A decision a handler reports by throwing, instead of a failed attempt
 * (ADR 0035). The worker looks for one in what the handler threw and in its
 * causes, so client code deep in the handler may throw it, and records the
 * outcome without asking the type's [RetryPolicy]. The first one found in
 * the cause chain wins.
 *
 * Each decision takes a `cause`, the exception of a client for example. The queue does not store it: it is
 * for interceptors and logs of the application that see the decision on its way out of the handler.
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
 * A task that reports its own resource waits behind the block as `PENDING`, with [reason] as its status
 * reason, and runs when the block ends: at [unavailableUntil], or earlier when an operator lifts the block
 * (ADR 0078). A task that reports another resource than its own is `SCHEDULED` at [unavailableUntil], whatever
 * happens to the block. The block stops every task of the resource: a condition that concerns this task alone
 * is a [RetryLaterException], since a task that reports the resource on every run writes a lifted block again.
 *
 * [resource] is the name of one resource, not a `LIKE` pattern: `%`, `_` and a backslash in it stand for
 * themselves, and the row of the block has them escaped (ADR 0077). A pattern is blocked with
 * [io.github.pendenzlib.resource.ResourceService.block].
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
 */
public class HandOverException
    @JvmOverloads
    constructor(
        public val reason: String,
        cause: Throwable? = null,
    ) : HandlerDecisionException(reason, cause)

/** Turns a decision the handler threw into the outcome to record (ADR 0035). */
internal class HandlerDecisionMapper<ID : Any>(
    private val store: TaskStore<ID>,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(HandlerDecisionMapper::class.java)

    /** Resources whose block was asked for without `enableResourceBlocks()`, warned about once each. */
    private val unblockable = ConcurrentHashMap.newKeySet<String>()

    /**
     * The outcome of the decision in [cause] or its causes; null when there
     * is none, or when its time is not after now and it counts as a failed
     * attempt for the retry policy.
     */
    fun resolveOutcome(
        task: ClaimedTask<ID>,
        context: TaskContext<ID>,
        cause: Throwable,
    ): HandlerDecisionResult? {
        val decision = findDecision(cause) ?: return null
        val provenance = context.provenance
        return when (decision) {
            is HandOverException -> {
                log.info("task {} handed over to an operator: {}", task.id, formatForLog(decision.reason))
                HandlerDecisionResult(TaskRunOutcome.HandedOver(decision.reason, provenance))
            }

            is RetryLaterException -> {
                HandlerDecisionResult(
                    TaskRunOutcome.Deferred(decision.nextRunTime, decision.reason, provenance),
                    reason = decision.reason,
                ).takeIf { isDeferrable(task, decision.nextRunTime, decision.reason) }
            }

            is ResourceUnavailableException -> {
                if (isDeferrable(task, decision.unavailableUntil, decision.reason)) {
                    createUnavailableResult(task, decision, provenance)
                } else {
                    null
                }
            }
        }
    }

    /** The task waits behind the block of its own resource (ADR 0078), or for the time when none holds it. */
    private fun createUnavailableResult(
        task: ClaimedTask<ID>,
        decision: ResourceUnavailableException,
        provenance: Map<String, String>,
    ): HandlerDecisionResult {
        val block = resolveResourceBlock(task, decision)
        val isBehindBlock = block != null && (decision.resource ?: task.resource) == task.resource
        val outcome =
            if (isBehindBlock) {
                TaskRunOutcome.Blocked(decision.reason, provenance)
            } else {
                TaskRunOutcome.Deferred(decision.unavailableUntil, decision.reason, provenance)
            }
        return HandlerDecisionResult(outcome, block, decision.reason)
    }

    /** Whether [nextRunTime] is after now, as a deferral of [task] for [reason] needs; logs either answer. */
    private fun isDeferrable(
        task: ClaimedTask<ID>,
        nextRunTime: Instant,
        reason: String,
    ): Boolean {
        if (!nextRunTime.isAfter(clock.instant())) {
            log.warn(
                "task {} deferred to {}, which is not after now; counted as a failed attempt",
                task.id,
                nextRunTime,
            )
            return false
        }
        log.debug("task {} deferred until {}: {}", task.id, nextRunTime, formatForLog(reason))
        return true
    }

    /** The block a [decision] asks for, or null when there is no resource or blocks are not enabled. */
    private fun resolveResourceBlock(
        task: ClaimedTask<ID>,
        decision: ResourceUnavailableException,
    ): RequestedResourceBlock? {
        val resource = decision.resource ?: task.resource ?: return null
        if (store.resourceBlocks == null) {
            if (unblockable.add(resource)) {
                log.warn(
                    "task {} reported resource {} unavailable, but resource blocks are not enabled; " +
                        "only the task is deferred. Call enableResourceBlocks() on the builder",
                    task.id,
                    formatForLog(resource),
                )
            }
            return null
        }
        return RequestedResourceBlock(createExactLikePattern(resource), decision.unavailableUntil, decision.reason)
    }
}

/** What a decision records: the outcome, the block it asks for, and the reason the handler gave for a deferral. */
internal class HandlerDecisionResult(
    val outcome: TaskRunOutcome,
    val resourceBlock: RequestedResourceBlock? = null,
    val reason: String? = null,
)

/**
 * A block to write in the transaction that records the outcome. [name] is the name of the row, which covers
 * exactly the reported resource (ADR 0077).
 */
internal class RequestedResourceBlock(
    val name: String,
    val blockedUntil: Instant,
    val reason: String,
)

/** The first decision in [error] and its causes, or null when the chain holds none. */
internal fun findDecision(error: Throwable): HandlerDecisionException? =
    generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }
        .take(MAX_CAUSE_DEPTH)
        .filterIsInstance<HandlerDecisionException>()
        .firstOrNull()

/**
 * A text of the application as one short piece of a log line: every control character and line separator is a
 * space, so the text cannot begin a line of its own, and what is beyond [MAX_LOGGED_LENGTH] is left out.
 */
private fun formatForLog(text: String): String {
    val line = text.take(MAX_LOGGED_LENGTH).replace(LINE_BREAKING_CHARACTERS, " ")
    return if (text.length <= MAX_LOGGED_LENGTH) line else "$line... (${text.length} characters)"
}

/** Room for a sentence or two; the row has the whole reason. */
private const val MAX_LOGGED_LENGTH = 500

private val LINE_BREAKING_CHARACTERS = Regex("[\\p{Cc}\\u2028\\u2029]")

/** Deep enough for any wrapping a client or framework does; a cause chain with a loop stops here. */
private const val MAX_CAUSE_DEPTH = 32
