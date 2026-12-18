package io.github.pendenzlib.store.memory

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.ResourceRateStoreContractTest
import io.github.pendenzlib.store.TaskStore

/** Runs the contract of the [io.github.pendenzlib.store.ResourceRateStore] against the in-memory store. */
class InMemoryResourceRateStoreTest : ResourceRateStoreContractTest() {
    override fun newStore(): TaskStore<Long> = InMemoryTaskStore(IdType.BIGINT)
}
