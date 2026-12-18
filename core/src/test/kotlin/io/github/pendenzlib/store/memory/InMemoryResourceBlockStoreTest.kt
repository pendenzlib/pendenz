package io.github.pendenzlib.store.memory

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.ResourceBlockStoreContractTest
import io.github.pendenzlib.store.TaskStore

/** Runs the contract of the [io.github.pendenzlib.store.ResourceBlockStore] against the in-memory store. */
class InMemoryResourceBlockStoreTest : ResourceBlockStoreContractTest() {
    override fun newStore(): TaskStore<Long> = InMemoryTaskStore(IdType.BIGINT)
}
