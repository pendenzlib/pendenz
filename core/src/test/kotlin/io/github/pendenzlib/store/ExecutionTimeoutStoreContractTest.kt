package io.github.pendenzlib.store

import io.github.pendenzlib.testing.StoreContract
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration

/** The contract every [ExecutionTimeoutStore] fulfils, run once per implementation. */
abstract class ExecutionTimeoutStoreContractTest : StoreContract() {
    @Nested
    inner class ExecutionTimeouts {
        private val timeouts get() = store.executionTimeouts!!

        private suspend fun rows(): List<String> =
            store.runInTransaction { transaction ->
                timeouts.readTimeouts(transaction).map { "${it.taskType} ${it.timeout} ${it.isCalendarBased}" }
            }

        @Test
        fun `setTimeout - two types - timeouts lists both by type, each of a fixed length`() =
            runBlocking<Unit> {
                store.runInTransaction { transaction ->
                    timeouts.setTimeout(transaction, "send-invoice", Duration.ofMinutes(30))
                    timeouts.setTimeout(transaction, "import-orders", Duration.ofMillis(1))
                }

                assertThat(rows()).containsExactly("import-orders PT0.001S false", "send-invoice PT30M false")
            }

        @Test
        fun `setTimeout - type that has a row - the row holds the new timeout`() =
            runBlocking<Unit> {
                store.runInTransaction { timeouts.setTimeout(it, "import-orders", Duration.ofMinutes(30)) }

                store.runInTransaction { timeouts.setTimeout(it, "import-orders", Duration.ofHours(36)) }

                assertThat(rows()).containsExactly("import-orders PT36H false")
            }

        @Test
        fun `removeTimeout - type with a row - returns true and leaves the row of the other type`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { transaction ->
                    timeouts.setTimeout(transaction, "send-invoice", Duration.ofMinutes(30))
                    timeouts.setTimeout(transaction, "import-orders", Duration.ofMinutes(45))
                }

                val removed = store.runInTransaction { timeouts.removeTimeout(it, "import-orders") }

                // Assert
                assertThat(removed).isTrue()
                assertThat(rows()).containsExactly("send-invoice PT30M false")
            }

        @Test
        fun `removeTimeout - type without a row - returns false`() =
            runBlocking<Unit> {
                val removed = store.runInTransaction { timeouts.removeTimeout(it, "import-orders") }

                assertThat(removed).isFalse()
            }
    }
}
