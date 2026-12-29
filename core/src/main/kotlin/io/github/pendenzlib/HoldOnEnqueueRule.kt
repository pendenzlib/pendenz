package io.github.pendenzlib

import io.github.pendenzlib.store.CycleStore

/**
 * Whether a task of a type is held when it is enqueued, and why
 * (ADR 0054). A task the rule holds is stored as [TaskStatus.ON_HOLD] with
 * the reason in the status reason column and is not claimed until an operator resumes
 * it. What a held task waits for, and who may resume it, is decided by the
 * application (ADR 0052).
 */
public fun interface HoldOnEnqueueRule<in P : Any> {
    /**
     * The reason to hold this task when it is enqueued, or null to let it run. [payload] is null for tasks a cycle
     * creates from a query: their payloads stay in the database. A blank reason and the reason a paused cycle writes,
     * [CycleStore.PAUSED_REASON], fail the enqueue with an [IllegalStateException]: the fault is the rule's, not the
     * caller's.
     *
     * @param createdBy who or what enqueues the task; null when neither the call nor the caller context names one. For
     *   a follow-up or a cycle of a handler it is the creator of the running task.
     */
    public fun evaluate(
        createdBy: String?,
        payload: P?,
    ): String?

    public companion object {
        /** No task of the type is held. The default. */
        @JvmField
        public val NEVER: HoldOnEnqueueRule<Any> = HoldOnEnqueueRule { _, _ -> null }

        /** Every task of the type is held with [reason]. */
        @JvmStatic
        public fun always(reason: String): HoldOnEnqueueRule<Any> {
            requireUsable(reason)
            return HoldOnEnqueueRule { _, _ -> reason }
        }

        /**
         * A rule over creator and payload, for example "refunds above a thousand" or "what an agent created".
         *
         * @param rule the rule itself, returned as it is; the function gives a lambda its type.
         */
        @JvmStatic
        public fun <P : Any> of(rule: HoldOnEnqueueRule<P>): HoldOnEnqueueRule<P> = rule

        /** A reason is text for operators, and never the one the resume of a cycle gives tasks back by. */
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
internal fun <P : Any> HoldOnEnqueueRule<P>.evaluateChecked(
    createdBy: String?,
    payload: P?,
): String? =
    evaluate(createdBy, payload)?.also {
        try {
            HoldOnEnqueueRule.requireUsable(it)
        } catch (exception: IllegalArgumentException) {
            throw IllegalStateException(
                "the hold rule returned a reason that cannot be used: ${exception.message}",
                exception,
            )
        }
    }
