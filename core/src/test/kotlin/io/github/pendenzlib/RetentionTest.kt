package io.github.pendenzlib

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.guest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** Retention rules per task type (ADR 0011), through the in-memory mode and a controlled clock. */
class RetentionTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val sevenDays = Duration.ofDays(7)

    @Nested
    inner class Delete {
        @Test
        fun `runMaintenance - succeeded task older than the retention period - is deleted`() =
            runBlocking<Unit> {
                // Arrange
                val type =
                    TaskType.withJsonPayload<Greeting>(
                        "greet",
                        retention = Retention.delete(retentionPeriod = sevenDays),
                    )
                val pendenz = pendenz { register(type) { _, _ -> } }
                val id = pendenz.enqueue(type, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(sevenDays.plusMinutes(1))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(pendenz.find(id)).isNull()
            }

        @Test
        fun `runMaintenance - succeeded task younger than the retention period - stays`() =
            runBlocking<Unit> {
                // Arrange
                val type =
                    TaskType.withJsonPayload<Greeting>(
                        "greet",
                        retention = Retention.delete(retentionPeriod = sevenDays),
                    )
                val pendenz = pendenz { register(type) { _, _ -> } }
                val id = pendenz.enqueue(type, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(sevenDays.minusMinutes(1))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isZero()
                assertThat(pendenz.find(id)).isNotNull()
            }

        @Test
        fun `runMaintenance - failed task older than the retention period - is deleted`() =
            runBlocking<Unit> {
                // Arrange
                val type =
                    TaskType.withJsonPayload<Greeting>(
                        "greet",
                        retryPolicy = NoRetryPolicy,
                        retention = Retention.delete(sevenDays),
                    )
                val pendenz = pendenz { register(type) { _, _ -> error("broken") } }
                val id = pendenz.enqueue(type, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(sevenDays.plusMinutes(1))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(pendenz.find(id)).isNull()
            }

        @Test
        fun `runMaintenance - failed task younger than the retention period - stays`() =
            runBlocking<Unit> {
                // Arrange
                val type =
                    TaskType.withJsonPayload<Greeting>(
                        "greet",
                        retryPolicy = NoRetryPolicy,
                        retention = Retention.delete(sevenDays),
                    )
                val pendenz = pendenz { register(type) { _, _ -> error("broken") } }
                val id = pendenz.enqueue(type, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(sevenDays.minusMinutes(1))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isZero()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.FAILED)
            }

        @Test
        fun `runMaintenance - failed task of a type kept forever - stays however old`() =
            runBlocking<Unit> {
                // Arrange
                val type = TaskType.withJsonPayload<Greeting>("greet", retryPolicy = NoRetryPolicy)
                val pendenz = pendenz { register(type) { _, _ -> error("broken") } }
                val id = pendenz.enqueue(type, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(Duration.ofDays(3650))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isZero()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.FAILED)
            }

        @Test
        fun `runMaintenance - cancelled task older than the retention period - is deleted`() =
            runBlocking<Unit> {
                // Arrange
                val type = TaskType.withJsonPayload<Greeting>("greet", retention = Retention.delete(sevenDays))
                val pendenz = pendenz { register(type) { _, _ -> } }
                val id = pendenz.enqueue(type, Greeting("Ada"))
                pendenz.cancel(id)
                clock.advance(sevenDays.plusMinutes(1))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(pendenz.find(id)).isNull()
            }

        @Test
        fun `runMaintenance - held task older than the retention period - stays ON_HOLD`() =
            runBlocking<Unit> {
                // Arrange
                val type = TaskType.withJsonPayload<Greeting>("greet", retention = Retention.delete(sevenDays))
                val pendenz = pendenz { register(type) { _, _ -> } }
                val held = pendenz.enqueue(type, Greeting("Ada"))
                pendenz.hold(held, "ticket #123")
                clock.advance(Duration.ofDays(30))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isZero()
                assertThat(pendenz.find(held)!!.status).isEqualTo(TaskStatus.ON_HOLD)
            }

        @Test
        fun `runMaintenance - refused result older than the retention period - is deleted`() =
            runBlocking<Unit> {
                // Arrange
                val rudeType =
                    TaskType.withJsonPayload<Greeting>(
                        "rude",
                        retryPolicy = NoRetryPolicy,
                        retention = Retention.delete(sevenDays),
                    )
                val refused = TaskResultConfig.forJson<Greeting, Greeting> { _, _ -> TaskResultVerdict.reject("rude") }
                val pendenz = pendenz { register(rudeType, refused) { _, g -> g } }
                val rejected = pendenz.enqueue(rudeType, Greeting("Bob"))
                pendenz.runPending()
                clock.advance(sevenDays.plusMinutes(1))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(pendenz.find(rejected)).isNull()
            }

        @Test
        fun `runMaintenance - type kept forever - nothing is removed`() =
            runBlocking<Unit> {
                // Arrange
                val type = TaskType.withJsonPayload<Greeting>("greet")
                val pendenz = pendenz { register(type) { _, _ -> } }
                pendenz.enqueue(type, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(Duration.ofDays(365))

                val removed = pendenz.runMaintenance()

                assertThat(removed).isZero()
            }

        @Test
        fun `runMaintenance - more expired rows than the batch size - removes them all in several batches`() =
            runBlocking<Unit> {
                // Arrange
                val type = TaskType.withJsonPayload<Greeting>("greet", retention = Retention.delete(Duration.ZERO))
                val pendenz = pendenz { register(type) { _, _ -> } }
                repeat(5) { pendenz.enqueue(type, Greeting(guest(it))) }
                pendenz.runPending()
                clock.advance(Duration.ofSeconds(1))

                val removed = pendenz.runMaintenance(WorkerOptions(retentionBatchSize = 2))

                // Assert
                assertThat(removed).isEqualTo(5)
                assertThat(store.getTasks()).isEmpty()
            }
    }

    @Nested
    inner class Archive {
        @Test
        fun `runMaintenance - succeeded task older than the retention period - is moved to the archive`() =
            runBlocking<Unit> {
                // Arrange
                val type =
                    TaskType.withJsonPayload<Greeting>(
                        "greet",
                        retention = Retention.archive(sevenDays, "greet_archive"),
                    )
                val pendenz = pendenz { register(type) { _, _ -> } }
                val id = pendenz.enqueue(type, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(sevenDays.plusMinutes(1))

                val moved = pendenz.runMaintenance()

                // Assert
                assertThat(moved).isEqualTo(1)
                assertThat(pendenz.find(id)).isNull()
                assertThat(store.getArchivedTasks().map { it.id }).containsExactly(id)
                assertThat(store.getArchivedTasks().single().status).isEqualTo(TaskStatus.SUCCEEDED)
            }
    }

    @Nested
    inner class ByStatus {
        private val oneDay = Duration.ofDays(1)
        private val thirtyDays = Duration.ofDays(30)
        private val ninetyDays = Duration.ofDays(90)

        /** Successes go after a day, failures after thirty; cancellations are archived after ninety. */
        private val invoiceType =
            TaskType.withJsonPayload<Greeting>(
                "send-invoice",
                retryPolicy = NoRetryPolicy,
                retention =
                    Retention.byStatus(
                        succeeded = Retention.delete(oneDay),
                        failed = Retention.delete(thirtyDays),
                        cancelled = Retention.archive(ninetyDays, "invoice_archive"),
                    ),
            )

        @Test
        fun `runMaintenance - succeeded and cancelled task two days old - the success goes, the cancellation stays`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(invoiceType) { _, _ -> } }
                val sent = pendenz.enqueue(invoiceType, Greeting("Ada"))
                pendenz.runPending()
                val cancelled = pendenz.enqueue(invoiceType, Greeting("Bob"))
                pendenz.cancel(cancelled, actor = "ops@example.com")
                clock.advance(Duration.ofDays(2))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(pendenz.find(sent)).isNull()
                assertThat(pendenz.find(cancelled)!!.status).isEqualTo(TaskStatus.CANCELLED)
            }

        @Test
        fun `runMaintenance - cancelled task past its own period - is moved to the archive`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(invoiceType) { _, _ -> } }
                val cancelled = pendenz.enqueue(invoiceType, Greeting("Bob"))
                pendenz.cancel(cancelled, actor = "ops@example.com")
                clock.advance(ninetyDays.plusMinutes(1))

                val moved = pendenz.runMaintenance()

                // Assert
                assertThat(moved).isEqualTo(1)
                assertThat(store.getArchivedTasks().map { it.id }).containsExactly(cancelled)
            }

        @Test
        fun `runMaintenance - failed task two days old - stays, the part for failed rows gives it thirty`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(invoiceType) { _, _ -> error("printer offline") } }
                val failed = pendenz.enqueue(invoiceType, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(Duration.ofDays(2))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isZero()
                assertThat(pendenz.find(failed)!!.status).isEqualTo(TaskStatus.FAILED)
            }

        @Test
        fun `runMaintenance - failed task past the period for failed rows - is deleted, not archived`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(invoiceType) { _, _ -> error("printer offline") } }
                val failed = pendenz.enqueue(invoiceType, Greeting("Ada"))
                pendenz.runPending()
                clock.advance(thirtyDays.plusMinutes(1))

                val removed = pendenz.runMaintenance()

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(pendenz.find(failed)).isNull()
                assertThat(store.getArchivedTasks()).isEmpty()
            }

        @Test
        fun `runMaintenance - one status kept - its rows stay however old`() =
            runBlocking<Unit> {
                // Arrange
                val auditedType =
                    TaskType.withJsonPayload<Greeting>(
                        "send-invoice",
                        retention =
                            Retention.byStatus(
                                succeeded = Retention.delete(oneDay),
                                failed = Retention.delete(oneDay),
                                cancelled = Retention.keep(),
                            ),
                    )
                val pendenz = pendenz { register(auditedType) { _, _ -> } }
                val cancelled = pendenz.enqueue(auditedType, Greeting("Bob"))
                pendenz.cancel(cancelled, actor = "ops@example.com")
                clock.advance(Duration.ofDays(3650))

                pendenz.runMaintenance()

                assertThat(pendenz.find(cancelled)).isNotNull()
            }

        @Test
        fun `runMaintenance - store without the overloads with statuses - rows stay, other types are swept`() =
            runBlocking<Unit> {
                // Arrange: a store of the application's that implements only the methods without statuses
                val oldStore =
                    object : TaskStore<Long> by store {
                        override fun deleteFinished(
                            transaction: StoreTransaction,
                            taskType: String,
                            statuses: Set<TaskStatus>,
                            finishedBefore: Instant,
                            limit: Int,
                        ): Int = super.deleteFinished(transaction, taskType, statuses, finishedBefore, limit)

                        override fun archiveFinished(
                            transaction: StoreTransaction,
                            taskType: String,
                            statuses: Set<TaskStatus>,
                            finishedBefore: Instant,
                            limit: Int,
                            archiveTable: String,
                        ): Int =
                            super.archiveFinished(transaction, taskType, statuses, finishedBefore, limit, archiveTable)
                    }
                val greetType = TaskType.withJsonPayload<Greeting>("greet", retention = Retention.delete(oneDay))
                val pendenz =
                    Pendenz.create {
                        store(oldStore)
                        clock(clock)
                        register(invoiceType) { _, _ -> }
                        register(greetType) { _, _ -> }
                    }
                val sent = pendenz.enqueue(invoiceType, Greeting("Ada"))
                val greeted = pendenz.enqueue(greetType, Greeting("Bob"))
                pendenz.runPending()
                clock.advance(Duration.ofDays(2))

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.find(sent)).isNotNull()
                assertThat(pendenz.find(greeted)).isNull()
            }

        @Test
        fun `byStatus - a part that is itself byStatus - throws IllegalArgumentException`() {
            val nested = Retention.byStatus(Retention.keep(), Retention.keep(), Retention.keep())

            assertThatThrownBy {
                Retention.byStatus(succeeded = Retention.keep(), failed = nested, cancelled = Retention.keep())
            }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Nested
    inner class Failures {
        /** A store whose retention fails for the type "broken", as a missing archive table would. */
        private val failing =
            object : TaskStore<Long> by store {
                override fun deleteFinished(
                    transaction: StoreTransaction,
                    taskType: String,
                    statuses: Set<TaskStatus>,
                    finishedBefore: Instant,
                    limit: Int,
                ): Int {
                    check(taskType != "broken") { "archive table missing" }
                    return store.deleteFinished(transaction, taskType, statuses, finishedBefore, limit)
                }
            }

        @Test
        fun `runMaintenance - retention of one type fails - the other types are still swept`() =
            runBlocking<Unit> {
                // Arrange: the broken type comes first in the registry
                val brokenType =
                    TaskType.withJsonPayload<Greeting>(
                        "broken",
                        retention = Retention.delete(retentionPeriod = sevenDays),
                    )
                val greetType =
                    TaskType.withJsonPayload<Greeting>(
                        "greet",
                        retention = Retention.delete(retentionPeriod = sevenDays),
                    )
                val pendenz =
                    Pendenz.create {
                        store(failing)
                        clock(clock)
                        register(brokenType) { _, _ -> }
                        register(greetType) { _, _ -> }
                    }
                pendenz.enqueue(brokenType, Greeting("Ada"))
                val swept = pendenz.enqueue(greetType, Greeting("Bob"))
                pendenz.runPending()
                clock.advance(sevenDays.plusMinutes(1))

                pendenz.runMaintenance()

                assertThat(pendenz.find(swept)).isNull()
            }
    }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            configure()
        }
}
