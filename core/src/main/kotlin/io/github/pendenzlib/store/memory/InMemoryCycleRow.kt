package io.github.pendenzlib.store.memory

import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleStatus
import java.time.Instant

/** A cycle as [InMemoryTaskStore] keeps it. */
@Suppress("LongParameterList") // one parameter per column, by design
internal class InMemoryCycleRow<ID : Any>(
    val id: ID,
    val taskType: String,
    val description: String?,
    val createdAt: Instant,
    val createdBy: String?,
    var status: CycleStatus,
    var startsAt: Instant?,
    var predecessorId: ID?,
    var awaitedPredecessorEnd: AwaitedPredecessorEnd?,
    var startedAt: Instant?,
    var paused: Boolean,
) {
    var finishedAt: Instant? = null
    var version: Long = 0

    fun toRecord() =
        CycleRecord(
            id,
            taskType,
            status,
            description,
            createdAt,
            createdBy,
            finishedAt,
            version,
            startsAt,
            predecessorId,
            awaitedPredecessorEnd,
            startedAt,
            paused,
        )
}
