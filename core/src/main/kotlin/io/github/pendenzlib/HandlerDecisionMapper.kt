package io.github.pendenzlib

import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.LikePatternUtils.createExactLikePattern
import io.github.pendenzlib.store.TaskRunOutcome
import io.github.pendenzlib.store.TaskStore
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Turns a decision the handler threw into the outcome to record (ADR 0035).
 *
 * @param taskStore asked whether resource blocks are enabled; without them a reported resource only defers the task.
 * @param clock tells whether the time a handler named is still ahead.
 */
internal class HandlerDecisionMapper<ID : Any>(
    private val taskStore: TaskStore<ID>,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(HandlerDecisionMapper::class.java)

    /** Resources whose block was asked for without `enableResourceBlocks()`, warned about once each. */
    private val warnedResources = ConcurrentHashMap.newKeySet<String>()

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
        if (taskStore.resourceBlocks == null) {
            if (warnedResources.add(resource)) {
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

/**
 * What a decision records: the outcome, the block it asks for, and the reason the handler gave for a deferral.
 *
 * @property outcome what is recorded for the run.
 * @property resourceBlock written in the same transaction; null when the decision blocks no resource.
 * @property reason the handler's words for a deferral, for the log; null for a decision whose outcome carries them.
 */
internal class HandlerDecisionResult(
    val outcome: TaskRunOutcome,
    val resourceBlock: RequestedResourceBlock? = null,
    val reason: String? = null,
)

/**
 * A block to write in the transaction that records the outcome. [name] is the name of the row, which covers
 * exactly the reported resource (ADR 0077).
 *
 * @property name the resource as the row of the block has it, with `%`, `_` and a backslash escaped.
 * @property blockedUntil when the block ends.
 * @property reason the handler's words, stored in the row for operators.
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
