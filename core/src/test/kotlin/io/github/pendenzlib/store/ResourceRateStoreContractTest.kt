package io.github.pendenzlib.store

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.StoreContract
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.time.Duration

/** The contract every [ResourceRateStore] fulfils, run once per implementation. */
abstract class ResourceRateStoreContractTest : StoreContract() {
    @Nested
    inner class ResourceRates {
        private val rates get() = store.resourceRates!!
        private val minute = Duration.ofMinutes(1)

        @Test
        fun `countStartsPerResource - starts inside and outside the window - counts the ones after now minus per`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { rates.setRate(it, ResourceRate("partner-api", 10, minute)) }
                store.runInTransaction { rates.recordStarts(it, listOf("partner-api"), t0.minusSeconds(60)) }
                store.runInTransaction {
                    rates.recordStarts(
                        it,
                        listOf("partner-api", "partner-api"),
                        t0.minusSeconds(59),
                    )
                }

                val starts = store.runInTransaction { rates.countStartsPerResource(it, t0) }

                assertThat(starts).containsExactlyEntriesOf(mapOf("partner-api" to 2))
            }

        @Test
        fun `countStartsPerResource - a pattern and a longer name - each value counted in its own rate's window`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { rates.setRate(it, ResourceRate("partner:%", 10, Duration.ofHours(1))) }
                store.runInTransaction { rates.setRate(it, ResourceRate("partner:acme", 10, minute)) }
                store.runInTransaction {
                    rates.recordStarts(it, listOf("partner:acme", "partner:globex"), t0.minusSeconds(600))
                }

                val starts = store.runInTransaction { rates.countStartsPerResource(it, t0) }

                assertThat(starts).containsExactlyEntriesOf(mapOf("partner:globex" to 1))
            }

        @Test
        fun `countStartsPerResource - starts of a resource without a rate - left out`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { rates.setRate(it, ResourceRate("partner-api", 10, minute)) }
                store.runInTransaction { rates.recordStarts(it, listOf("mail-server"), t0) }

                val starts = store.runInTransaction { rates.countStartsPerResource(it, t0.plusSeconds(1)) }

                assertThat(starts).isEmpty()
            }

        @ParameterizedTest
        @CsvSource("acme\\, acme\\, acme-2", "%\\, acme\\, acme")
        fun `rate - row that ends in a backslash beside a wider one - holds for that end, the other resource runs`(
            row: String,
            rated: String,
            other: String,
        ) = runBlocking<Unit> {
            // Arrange
            val queue = queue()
            queue.resources.setRate("%", 10, minute)
            queue.resources.setRate(row, 1, minute)
            queue.enqueue(greetType, "Ada") { resource = rated }
            queue.enqueue(greetType, "Bob") { resource = other }
            queue.runPending()
            val waiting = queue.enqueue(greetType, "Ada") { resource = rated }
            val free = queue.enqueue(greetType, "Bob") { resource = other }

            queue.runPending()

            // Assert
            assertThat(queue.find(waiting)!!.status).isEqualTo(TaskStatus.PENDING)
            assertThat(queue.find(free)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

        @Test
        fun `seedRate - name with a row - the row stays as it was`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { rates.setRate(it, ResourceRate("partner-api", 30, minute)) }

                store.runInTransaction { rates.seedRate(it, ResourceRate("partner-api", 10, minute)) }

                val listed = store.runInTransaction { rates.readRates(it) }
                assertThat(listed).containsExactly(ResourceRate("partner-api", 30, minute))
            }

        @Test
        fun `deleteStartsBefore - one start at the instant, two after - deletes the one at the instant`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { rates.setRate(it, ResourceRate("partner-api", 10, Duration.ofHours(1))) }
                store.runInTransaction { rates.recordStarts(it, listOf("partner-api"), t0) }
                store.runInTransaction { rates.recordStarts(it, listOf("partner-api", "partner-api"), t1) }

                val deleted = store.runInTransaction { rates.deleteStartsBefore(it, t0) }

                // Assert
                assertThat(deleted).isOne()
                assertThat(store.runInTransaction { rates.countStartsPerResource(it, t1) }).containsExactlyEntriesOf(
                    mapOf("partner-api" to 2),
                )
            }

        @Test
        fun `setRate - name with a row - the row holds the new starts and window`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { rates.setRate(it, ResourceRate("partner-api", 10, minute)) }

                store.runInTransaction { rates.setRate(it, ResourceRate("partner-api", 30, Duration.ofHours(1))) }

                val listed = store.runInTransaction { rates.readRates(it) }
                assertThat(listed).containsExactly(ResourceRate("partner-api", 30, Duration.ofHours(1)))
            }

        @Test
        fun `removeRate - three rates, not inserted by name - the other two stay, listed by name`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { transaction ->
                    listOf("partner-api", "mail-server", "ledger").forEach {
                        rates.setRate(transaction, ResourceRate(it, 10, minute))
                    }
                }

                store.runInTransaction { rates.removeRate(it, "mail-server") }

                assertThat(store.runInTransaction { rates.readRates(it) }.map { it.name })
                    .containsExactly("ledger", "partner-api")
            }

        @Test
        fun `removeRate - existing rate and a name without one - true, then false`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { rates.setRate(it, ResourceRate("partner-api", 10, minute)) }

                val removed = store.runInTransaction { rates.removeRate(it, "partner-api") }

                // Assert
                assertThat(removed).isTrue()
                assertThat(store.runInTransaction { rates.removeRate(it, "partner-api") }).isFalse()
            }

        private val greetType = TaskType.withJsonPayload<String>("greet")

        private fun queue(): Pendenz<Long> =
            Pendenz.create {
                store(store)
                clock(MutableClock(t0))
                register(greetType) { _, _ -> }
            }
    }
}
