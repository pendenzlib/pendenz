package io.github.pendenzlib.store.memory

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.CycleRecurrenceStoreContractTest
import io.github.pendenzlib.store.TaskStore

/** Runs the contract of the [io.github.pendenzlib.store.CycleRecurrenceStore] against the in-memory store. */
class InMemoryCycleRecurrenceStoreTest : CycleRecurrenceStoreContractTest() {
    override fun newStore(): TaskStore<Long> = InMemoryTaskStore(IdType.BIGINT)
}
