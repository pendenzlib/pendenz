package io.github.pendenzlib

import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore

/** Reads the pause table for a poll or a pass for cycles (ADR 0087). A store without the table has no pauses. */
internal class PauseReader(
    private val store: TaskStore<*>,
) {
    /** Which of [types] are paused, as [transaction] sees it; a row of any other type is left out. */
    fun read(
        transaction: StoreTransaction,
        types: Set<String>,
    ): PauseState {
        val paused = store.pauses?.readPausedTypes(transaction).orEmpty()
        return PauseState(PauseSetting.WHOLE_QUEUE in paused, types.intersect(paused))
    }
}

/** What is paused at one moment: the whole queue, or [pausedTypes] of the types that were asked for. */
internal data class PauseState(
    val isQueuePaused: Boolean,
    val pausedTypes: Set<String>,
) {
    /** The ones of [types] whose tasks may be claimed and whose cycles may start. */
    fun filterActive(types: Set<String>): Set<String> = if (isQueuePaused) emptySet() else types - pausedTypes

    companion object {
        val NONE = PauseState(isQueuePaused = false, pausedTypes = emptySet())
    }
}
