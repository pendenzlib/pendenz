package io.github.pendenzlib.store.memory

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.CycleStoreContractTest
import io.github.pendenzlib.store.TaskStore

/** Runs the contract of the [io.github.pendenzlib.store.CycleStore] against the in-memory store. */
class InMemoryCycleStoreTest : CycleStoreContractTest() {
    override fun newStore(): TaskStore<Long> = InMemoryTaskStore(IdType.BIGINT)
}
