package io.github.pendenzlib.store.memory

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.PauseStoreContractTest
import io.github.pendenzlib.store.TaskStore

/** Runs the contract of the [io.github.pendenzlib.store.PauseStore] against the in-memory store. */
class InMemoryPauseStoreTest : PauseStoreContractTest() {
    override fun newStore(): TaskStore<Long> = InMemoryTaskStore(IdType.BIGINT)
}
