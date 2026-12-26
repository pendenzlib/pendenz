package io.github.pendenzlib.spring.boot

/** Where the starter's worker stands in the context's lifecycle (ADR 0079). */
internal enum class WorkerLifecycleStatus {
    /** The context has not started it yet. */
    NOT_STARTED,

    RUNNING,

    /** It returned or threw although nobody stopped it. */
    ENDED,

    /** The context told it to stop; its handlers may still be running. */
    STOPPED,
}
