package io.github.pendenzlib

/**
 * The planned cycle whose source the current thread is asking (ADR 0057).
 *
 * The start of a planned cycle holds the row of the cycle while the source
 * runs. A call from the source that needs that row, to replan or cancel
 * the cycle or to plan another cycle behind it, would wait for the start,
 * which waits for the source: on a database it never returns. Such a call
 * is refused instead, on every store alike.
 *
 * The guard knows the thread of the start only. A source that hands the
 * call to another thread and waits for it is not recognised.
 */
internal object CycleBeingStarted {
    private class Start(
        val store: Any,
        val id: Any,
    )

    private val current = ThreadLocal<Start?>()

    /** Runs [ask], the call of the source of cycle [id] of [store], with the cycle marked for this thread. */
    fun <T> during(
        store: Any,
        id: Any,
        ask: () -> T,
    ): T {
        val before = current.get()
        current.set(Start(store, id))
        try {
            return ask()
        } finally {
            if (before == null) current.remove() else current.set(before)
        }
    }

    /** Refuses [operation] when it needs the row of the cycle [id] of [store] and this thread is asking its source. */
    fun requireNot(
        store: Any,
        id: Any?,
        operation: String,
    ) {
        val start = current.get() ?: return
        check(id == null || start.store !== store || start.id != id) {
            "$operation needs cycle $id, which is being started: its cycle source made this call. " +
                "The call would wait for the start, and the start waits for the source"
        }
    }
}
