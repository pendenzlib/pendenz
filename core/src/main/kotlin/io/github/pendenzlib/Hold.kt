package io.github.pendenzlib

import io.github.pendenzlib.store.CycleStore

/**
 * Whether a task of a type is held when it is enqueued, and why
 * (ADR 0054). A task the rule holds is stored as [TaskStatus.ON_HOLD] with
 * the reason in the status reason column and is not claimed until someone resumes
 * it. What a held task waits for, and who may resume it, is decided by the
 * application (ADR 0052).
 */
public fun interface Hold<in P : Any> {
    /**
     * The reason to hold this task when it is enqueued, or null to let it
     * run. [payload] is null for tasks a cycle creates from a query, which
     * the rule cannot see. A blank reason and the reason a paused cycle
     * writes, [CycleStore.PAUSED_REASON], fail the enqueue with an
     * [IllegalStateException]: the fault is the rule's, not the caller's.
     */
    public fun reason(
        createdBy: String?,
        payload: P?,
    ): String?

    public companion object {
        /** No task of the type is held. The default. */
        @JvmField
        public val NEVER: Hold<Any> = Hold { _, _ -> null }

        /** Every task of the type is held with [reason]. */
        @JvmStatic
        public fun always(reason: String): Hold<Any> {
            requireUsable(reason)
            return Hold { _, _ -> reason }
        }

        /** A rule over creator and payload, for example "refunds above a thousand" or "what an agent created". */
        @JvmStatic
        public fun <P : Any> rule(rule: Hold<P>): Hold<P> = rule

        /** A reason is text somebody reads, and never the one the resume of a cycle gives tasks back by. */
        internal fun requireUsable(reason: String) {
            require(reason.isNotBlank()) { "the reason to hold a task must not be blank" }
            require(reason != CycleStore.PAUSED_REASON) {
                "the reason '${CycleStore.PAUSED_REASON}' is the one a paused cycle writes; " +
                    "resuming the cycle would release a task held with it"
            }
        }
    }
}

/**
 * The reason this rule holds a task of [createdBy] with [payload], checked; null when it lets the task run.
 * A reason that cannot be used is a fault of the rule and not of what was enqueued, so it is an
 * [IllegalStateException]: a caller that reports an [IllegalArgumentException] as refused input, as the MCP
 * module does, does not blame the input for it.
 */
internal fun <P : Any> Hold<P>.checkedReason(
    createdBy: String?,
    payload: P?,
): String? =
    reason(createdBy, payload)?.also {
        try {
            Hold.requireUsable(it)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("the hold rule returned a reason that cannot be used: ${e.message}", e)
        }
    }
