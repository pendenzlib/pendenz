package io.github.pendenzlib.mcp

/**
 * Decides before every call of an enqueue tool whether the server takes
 * tasks of that type at the moment (ADR 0052): the application's switch
 * for what an agent may enqueue while the server runs. The read tools do
 * not ask it.
 */
public fun interface EnqueueGate {
    /** Whether a task of the type named [taskType] may be enqueued now. */
    public fun allows(taskType: String): Boolean

    public companion object {
        /** Takes every call. The default. */
        @JvmField
        public val OPEN: EnqueueGate = EnqueueGate { true }
    }
}
