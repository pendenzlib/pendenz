package io.github.pendenzlib

import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore

/**
 * Reads the pause table for a poll or a pass for cycles (ADR 0087). A store without the table has no pauses.
 *
 * @param taskStore the store whose pause table is read, when it has one.
 */
internal class PauseReader(
    private val taskStore: TaskStore<*>,
) {
    /** Which of [taskTypes] are paused, as [transaction] sees it; a row of any other type is left out. */
    fun read(
        transaction: StoreTransaction,
        taskTypes: Set<String>,
    ): PauseState {
        val paused = taskStore.pauses?.readPausedTypes(transaction).orEmpty()
        return PauseState(PauseSetting.WHOLE_QUEUE in paused, taskTypes.intersect(paused))
    }
}

/**
 * What is paused at one moment: whether the whole queue is, and which of the types that were asked for.
 *
 * @property isQueuePaused whether the pause of the whole queue is set; then every type counts as paused.
 * @property pausedTypes the names of the types asked for that have a pause of their own, also while the whole queue is
 *   paused; empty when none has.
 */
internal data class PauseState(
    val isQueuePaused: Boolean,
    val pausedTypes: Set<String>,
) {
    /** The ones of [taskTypes] whose tasks may be claimed and whose cycles may start. */
    fun filterActive(taskTypes: Set<String>): Set<String> = if (isQueuePaused) emptySet() else taskTypes - pausedTypes

    companion object {
        val NONE = PauseState(isQueuePaused = false, pausedTypes = emptySet())
    }
}
