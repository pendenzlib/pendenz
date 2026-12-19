package io.github.pendenzlib.testing

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.store.NewTask
import io.github.pendenzlib.store.TaskStore
import org.junit.jupiter.api.BeforeEach
import java.time.Instant

/**
 * What the contract tests of the stores share: a fresh store per test, two points in time and the builders of
 * the tasks they insert. Subclasses provide a fresh, empty store with `bigint` ids per test through [newStore].
 */
abstract class StoreContract {
    protected abstract fun newStore(): TaskStore<Long>

    protected lateinit var store: TaskStore<Long>
    protected val t0: Instant = Instant.parse("2026-10-19T09:00:00Z")
    protected val t1: Instant = t0.plusSeconds(90)

    @BeforeEach
    fun createStore() {
        store = newStore()
    }

    protected fun NewTask<Long>.inLane(
        lane: String?,
        priority: Int = 0,
    ) = NewTask(
        id,
        type,
        payload,
        runAt,
        status,
        createdAt,
        idempotencyKey,
        createdBy,
        payloadVersion,
        lane,
        priority,
        statusReason = statusReason,
    )

    protected fun NewTask<Long>.against(resource: String) =
        NewTask(
            id,
            type,
            payload,
            runAt,
            status,
            createdAt,
            idempotencyKey,
            createdBy,
            payloadVersion,
            lane,
            priority,
            resource,
            statusReason = statusReason,
        )

    protected suspend fun insert(task: NewTask<Long>): Long = store.runInTransaction { store.insert(it, task).id }

    protected fun pending(
        type: String,
        name: String,
        runAt: Instant = t0,
        status: TaskStatus = TaskStatus.PENDING,
    ): NewTask<Long> =
        NewTask(
            null,
            type,
            json("""{"name":"$name"}"""),
            runAt,
            status,
            createdAt = t0,
            statusReason = HELD_REASON.takeIf { status == TaskStatus.ON_HOLD },
        )

    protected fun json(document: String): Map<String, Any?> = mapOf("payload" to document)

    companion object {
        const val HELD_REASON = "second pair of eyes"
    }
}
