package io.github.pendenzlib.cycle

/**
 * The planned cycles whose source the current thread is asking (ADR 0057).
 *
 * The start of a planned cycle holds the row of the cycle while the source
 * runs. A call on that thread that needs the row, to replan or cancel the
 * cycle or to plan another cycle behind it, would wait for the start,
 * which waits for the source: on a database it never returns. Such a call
 * is refused instead, on every store alike, and a pass that the source
 * runs itself leaves the cycle alone.
 *
 * The guard knows the thread of the start only. A source that hands the
 * call to another thread and waits for it is not recognised. And the call
 * need not be the source's own: a source that blocks its thread in a way
 * that lets other work run on it, as a nested `runBlocking` inside an
 * outer one does, has that work refused too while it runs there.
 */
internal object CycleStartReentryGuard {
    /**
     * @property taskStore the store the cycle is in, compared by identity; two queues may have a cycle with the same
     *   id.
     * @property id the cycle whose source is asked.
     */
    private class StartingCycle(
        val taskStore: Any,
        val id: Any,
    )

    /** More than one when a source runs a pass that asks another source. */
    private val startingCycles = ThreadLocal<List<StartingCycle>>()

    /** Runs [sourceCall], the call of the source of cycle [id] of [store], with the cycle marked for this thread. */
    fun <T> runSourceCall(
        store: Any,
        id: Any,
        sourceCall: () -> T,
    ): T {
        val before = startingCycles.get()
        startingCycles.set(before.orEmpty() + StartingCycle(store, id))
        try {
            return sourceCall()
        } finally {
            if (before == null) startingCycles.remove() else startingCycles.set(before)
        }
    }

    /** Whether this thread is asking the source of the cycle [id] of [store]. */
    fun isStarting(
        store: Any,
        id: Any,
    ): Boolean = startingCycles.get().orEmpty().any { it.taskStore === store && it.id == id }

    /**
     * Refuses [operationName] when it needs the row of the cycle [id] of [store] and this thread is asking its
     * source.
     */
    fun requireNotStarting(
        store: Any,
        id: Any?,
        operationName: String,
    ) {
        check(id == null || !isStarting(store, id)) {
            "$operationName needs cycle $id, which this thread is starting: the call was made while the cycle's " +
                "source ran on it. The call would wait for the start, and the start waits for the source"
        }
    }
}
