package io.github.pendenzlib

import io.github.pendenzlib.store.PauseStore
import io.github.pendenzlib.store.TaskStore
import java.time.Clock

/**
 * The pauses of a queue (ADR 0087). Read from [Pendenz.pauses]; every operation throws an [IllegalStateException]
 * on a queue without `enablePauses()`.
 *
 * While a type is paused, no worker that reads the same pause table claims a task of it, and no planned cycle of it
 * is started. Running handlers finish, and tasks can still be enqueued. A worker that polls while the pause is
 * written can claim once more after the call has returned; the guide has a recipe that waits for it.
 *
 * A pause of the queue and one of a type are independent rows: resuming one leaves the other. The core checks no
 * permission for these calls (ADR 0052).
 *
 * @param taskStore the store that keeps the pauses; without a pause table every operation throws.
 * @param taskRegistry refuses the pause of a type this queue does not know.
 * @param clock gives the time a pause is stamped with.
 * @param operationRunner names the caller of an operation that gives no actor.
 */
public class PauseService internal constructor(
    private val taskStore: TaskStore<*>,
    private val taskRegistry: TaskRegistry<*>,
    private val clock: Clock,
    private val operationRunner: QueueOperationRunner<*>,
) {
    private val pauseStore: PauseStore
        get() = checkNotNull(taskStore.pauses) { "pauses are not enabled; call enablePauses() on the builder" }

    /**
     * Pauses every task type until [resumeQueue].
     *
     * @param reason why, for whoever reads the table; not blank.
     * @param actor who pauses; [io.github.pendenzlib.listener.CallerContextProvider.resolveActor] when omitted.
     * @return whether the queue was running; false when it was paused already, with the first reason and actor kept.
     * @throws IllegalArgumentException when [reason] is blank.
     */
    @JvmOverloads
    public suspend fun pauseQueue(
        reason: String,
        actor: String? = null,
    ): Boolean = insertPause(PauseSetting.WHOLE_QUEUE, reason, actor)

    /**
     * Pauses the tasks and planned cycles of [type] until [resumeType].
     *
     * @param reason why, for whoever reads the table; not blank.
     * @param actor who pauses; [io.github.pendenzlib.listener.CallerContextProvider.resolveActor] when omitted.
     * @return whether a pause was written; false when the type had one already, with the first reason and actor kept.
     * @throws IllegalArgumentException when [type] is not registered on this queue, when its name is
     *   [PauseSetting.WHOLE_QUEUE], or when [reason] is blank.
     */
    @JvmOverloads
    public suspend fun pauseType(
        type: TaskType<*>,
        reason: String,
        actor: String? = null,
    ): Boolean {
        taskRegistry.requireRegistered(type)
        require(type.name != PauseSetting.WHOLE_QUEUE) {
            "a pause of the task type '${type.name}' would pause the whole queue; call pauseQueue() for that"
        }
        return insertPause(type.name, reason, actor)
    }

    private suspend fun insertPause(
        taskType: String,
        reason: String,
        actor: String?,
    ): Boolean {
        require(reason.isNotBlank()) { "the reason of a pause must not be blank" }
        val pausedBy = operationRunner.resolveActor(actor)
        return taskStore.runInTransaction { pauseStore.pause(it, taskType, reason, pausedBy, clock.instant()) }
    }

    /**
     * Ends the pause of the queue; workers claim again from their next poll on. A type with a pause of its own
     * stays paused.
     *
     * @return whether the queue was paused.
     */
    public suspend fun resumeQueue(): Boolean =
        taskStore.runInTransaction { pauseStore.resume(it, PauseSetting.WHOLE_QUEUE) }

    /**
     * Ends the pause of the task type named [taskType], also of one this queue does not know. While the queue is
     * paused, its tasks go on waiting.
     *
     * @return whether the type had a pause of its own.
     * @throws IllegalArgumentException when [taskType] is [PauseSetting.WHOLE_QUEUE]; [resumeQueue] ends that pause.
     */
    public suspend fun resumeType(taskType: String): Boolean {
        require(taskType != PauseSetting.WHOLE_QUEUE) {
            "'$taskType' stands for the pause of the whole queue; call resumeQueue() to end it"
        }
        return taskStore.runInTransaction { pauseStore.resume(it, taskType) }
    }

    /** Every pause as it stands, by type, also of types this queue does not know. */
    public suspend fun readPauses(): List<PauseSetting> = taskStore.runInReadTransaction { pauseStore.readPauses(it) }
}
