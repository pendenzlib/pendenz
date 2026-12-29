package io.github.pendenzlib.javaapi

import io.github.pendenzlib.PauseService
import io.github.pendenzlib.PauseSetting
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.javaapi.BlockingCallUtils.runBlockingUnchecked

/**
 * The pauses of a queue for Java callers: [PauseService] with blocking methods. Read from [PendenzJava.pauses].
 *
 * @param pauses the operations of the core, which every method calls.
 */
public class PausesJava internal constructor(
    private val pauses: PauseService,
) {
    /** Pauses every task type until [resumeQueue]. See [PauseService.pauseQueue]. */
    @JvmOverloads
    public fun pauseQueue(
        reason: String,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { pauses.pauseQueue(reason, actor) }

    /** Pauses the tasks and planned cycles of [type] until [resumeType]. See [PauseService.pauseType]. */
    @JvmOverloads
    public fun pauseType(
        type: TaskType<*>,
        reason: String,
        actor: String? = null,
    ): Boolean = runBlockingUnchecked { pauses.pauseType(type, reason, actor) }

    /** Ends the pause of the queue; a type with a pause of its own stays paused. See [PauseService.resumeQueue]. */
    public fun resumeQueue(): Boolean = runBlockingUnchecked { pauses.resumeQueue() }

    /**
     * Ends the pause of the task type named [taskType]. See [PauseService.resumeType].
     *
     * @throws IllegalArgumentException when [taskType] is [PauseSetting.WHOLE_QUEUE].
     */
    public fun resumeType(taskType: String): Boolean = runBlockingUnchecked { pauses.resumeType(taskType) }

    /** Every pause as it stands, by type. See [PauseService.readPauses]. */
    public fun readPauses(): List<PauseSetting> = runBlockingUnchecked { pauses.readPauses() }
}
