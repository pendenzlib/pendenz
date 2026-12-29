package io.github.pendenzlib.worker

import io.github.pendenzlib.HandlerFollowUpFactory
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskRegistry
import io.github.pendenzlib.ValidatedTaskResult
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.toContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * One run of the handler of [task]: its payload, when it began, its [taskContext] and what it returned. A payload
 * the claim left out is read first, and the run begins, with its execution timeout, once it is there (ADR 0085).
 *
 * @param task the claimed task; its payload may have been left out.
 * @param timeout the execution timeout, counted from the start of the handler and not from the claim.
 * @param taskRegistry finds the handler and decodes the payload.
 * @param clock gives the time the run began and its deadline.
 * @param cycles where cycles the handler starts are stored; null when cycles are not enabled.
 * @param payloadReader reads the payload the claim left out.
 */
internal class HandlerRun<ID : Any>(
    private val task: ClaimedTask<ID>,
    private val timeout: Duration,
    private val taskRegistry: TaskRegistry<ID>,
    private val clock: Clock,
    private val cycles: CycleStore<ID>?,
    private val payloadReader: LeftOutPayloadReader<ID>,
) {
    /** When the run began; before the read of a payload that was left out, when that began. */
    @Volatile
    var startedAt: Instant = clock.instant()
        private set

    /** What the handler gets, with the deadline of the run. */
    @Volatile
    var taskContext: TaskContext<ID> = createContext()
        private set

    /**
     * What the handler returned, kept even if a cancellation or timeout is noticed only afterwards:
     * a blocking handler cannot be interrupted, and work that was done is recorded, not thrown away.
     */
    @Volatile
    var validatedResult: ValidatedTaskResult? = null
        private set

    /** Runs the handler once and returns its result; null, without a run, when the row moved on before the read. */
    suspend fun run(): ValidatedTaskResult? {
        val payload = if (task.isPayloadLeftOut) payloadReader.read(task) ?: return null else task.payload
        if (task.isPayloadLeftOut) {
            // Neither the read nor withTimeout has to notice a cancellation, and the handler must not begin after one
            currentCoroutineContext().ensureActive()
            startedAt = clock.instant()
            taskContext = createContext()
        }
        return withTimeout(timeout.toMillis()) {
            taskRegistry.run(task, payload, taskContext).also { validatedResult = it }
        }
    }

    private fun createContext(): TaskContext<ID> =
        task.toContext(startedAt.plus(timeout)).also {
            it.followUpFactory = HandlerFollowUpFactory(taskRegistry, clock, cycles)
        }
}
