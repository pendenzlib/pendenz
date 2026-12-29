package io.github.pendenzlib

/**
 * One task of [Pendenz.enqueueAll]: what a single `enqueue` takes. See ADR 0046 and ADR 0063.
 *
 * @property taskType the task's type, registered with the queue.
 * @property payload the task's payload.
 * @property enqueueOptions the optional attributes of the task. A creator named here comes before the one of the
 *   call; see [Pendenz.enqueueAll].
 */
public class EnqueueRequest<ID : Any, P : Any>
    @JvmOverloads
    constructor(
        public val taskType: TaskType<P>,
        public val payload: P,
        public val enqueueOptions: EnqueueOptions<ID> = EnqueueOptions(),
    )
