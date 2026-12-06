package io.github.pendenzlib

/**
 * Whether a task of a type must be approved by a person before it runs
 * (ADR 0018). Decided when the task is enqueued; a task that needs
 * approval is stored as [TaskStatus.AWAITING_APPROVAL] and never claimed
 * until someone approves it. Who may approve is decided by the application
 * before it calls (ADR 0052).
 */
public fun interface Approval<in P : Any> {
    /**
     * Whether this task needs approval. [payload] is null for tasks a
     * cycle creates from a query, which the rule cannot see.
     */
    public fun requires(
        createdBy: String?,
        payload: P?,
    ): Boolean

    public companion object {
        /** No task of the type needs approval. The default. */
        @JvmField
        public val NEVER: Approval<Any> = Approval { _, _ -> false }

        /** Every task of the type needs approval. */
        @JvmField
        public val ALWAYS: Approval<Any> = Approval { _, _ -> true }

        /** A rule over creator and payload, for example "refunds above a thousand" or "what an agent created". */
        @JvmStatic
        public fun <P : Any> rule(rule: Approval<P>): Approval<P> = rule
    }
}
