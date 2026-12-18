package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.store.ExecutionTimeoutStoreContractTest
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.createJdbcStore
import org.junit.jupiter.api.extension.RegisterExtension

/** Runs the contract of the [io.github.pendenzlib.store.ExecutionTimeoutStore] against the JDBC store on PostgreSQL. */
class JdbcExecutionTimeoutStoreTest : ExecutionTimeoutStoreContractTest() {
    override fun newStore(): TaskStore<Long> = db.createJdbcStore()

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
