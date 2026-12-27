package io.github.pendenzlib.resource

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ResourceLimitStore
import io.github.pendenzlib.store.StoreTransaction
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.claim
import io.github.pendenzlib.testing.claimFromGroup
import io.github.pendenzlib.testing.guest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean

/** Concurrency limits per resource (ADR 0017), through the in-memory store's claim. */
class ResourceLimitTest {
    @Serializable
    data class Mail(
        val customer: String,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val mailType =
        TaskType.withJsonPayload<Mail>(
            "mail",
            resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 2),
        )
    private val perCustomerType =
        TaskType.withJsonPayload<Mail>(
            "notify",
            resource =
                TaskResourceAssignment.fromPayload(
                    { "customer:${it.customer}" },
                    pattern = "customer:%",
                    maxRunning = 1,
                ),
        )

    @Nested
    inner class Resources {
        @Test
        fun `enqueue - type with a fixed resource - the task carries it and the handler sees it`() =
            runBlocking<Unit> {
                // Arrange
                val seen = mutableListOf<String?>()
                val pendenz = pendenz { register(mailType) { ctx, _ -> seen += ctx.resource } }

                // Act
                val id = pendenz.enqueue(mailType, Mail("acme"))
                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(id)!!.resource).isEqualTo("mail-server")
                assertThat(seen).containsExactly("mail-server")
            }

        @Test
        fun `enqueue - resource derived from the payload, overridden by the caller - the caller wins`() =
            runBlocking<Unit> {
                val pendenz = pendenz { register(perCustomerType) { _, _ -> } }

                val derived = pendenz.enqueue(perCustomerType, Mail("acme"))
                val overridden = pendenz.enqueue(perCustomerType, Mail("acme")) { resource = "customer:globex" }

                // Assert
                assertThat(pendenz.find(derived)!!.resource).isEqualTo("customer:acme")
                assertThat(pendenz.find(overridden)!!.resource).isEqualTo("customer:globex")
            }
    }

    @Nested
    inner class Limits {
        @Test
        fun `runPending - type declares a default limit - it is seeded on the first run`() =
            runBlocking<Unit> {
                val pendenz = pendenz { register(mailType) { _, _ -> } }

                pendenz.runPending()

                assertThat(pendenz.resources.readLimits()).containsExactly(ResourceLimit("mail-server", 2))
            }

        @Test
        fun `runPending - seeding the default limit failed once - seeded by the next run`() =
            runBlocking<Unit> {
                // Arrange: the first seed fails, as with a pool that is briefly exhausted
                val failOnce = AtomicBoolean(true)
                val limits = store.resourceLimits
                val flaky =
                    object : TaskStore<Long> by store {
                        override val resourceLimits =
                            object : ResourceLimitStore by limits {
                                override fun seedLimit(
                                    transaction: StoreTransaction,
                                    limit: ResourceLimit,
                                ) {
                                    check(!failOnce.getAndSet(false)) { "pool exhausted" }
                                    limits.seedLimit(transaction, limit)
                                }
                            }
                    }
                val pendenz = Pendenz.create { store(flaky).register(mailType) { _, _ -> } }
                val firstFailure = runCatching { pendenz.runPending() }.exceptionOrNull()

                pendenz.runPending()

                // Assert
                assertThat(firstFailure).hasMessageContaining("pool exhausted")
                assertThat(pendenz.resources.readLimits()).containsExactly(ResourceLimit("mail-server", 2))
            }

        @Test
        fun `build - type declares a limit, store without limits - throws IllegalArgumentException naming the type`() {
            val unlimited =
                object : TaskStore<Long> by store {
                    override val resourceLimits = null
                }

            val attempt = ThrowingCallable { Pendenz.create { store(unlimited).register(mailType) { _, _ -> } } }

            assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("mail")
        }

        @Test
        fun `build - enableResourceLimits() beside an in-memory store - throws IllegalArgumentException`() {
            val attempt = ThrowingCallable { Pendenz.create { inMemory().enableResourceLimits() } }

            assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `fromPayload - pattern without maxRunning - throws IllegalArgumentException`() {
            val attempt =
                ThrowingCallable {
                    TaskResourceAssignment.fromPayload<Mail>(
                        { "customer:${it.customer}" },
                        pattern = "customer:%",
                    )
                }

            assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `setLimit - an operator's value set before the seed - survives the seed`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(mailType) { _, _ -> } }
                pendenz.resources.setLimit("mail-server", 5)

                pendenz.runPending()

                assertThat(pendenz.resources.readLimits()).containsExactly(ResourceLimit("mail-server", 5))
            }

        @Test
        fun `claim - four tasks of a resource limited to two - two are claimed, the rest wait`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(mailType) { _, _ -> } }
                repeat(4) { pendenz.enqueue(mailType, Mail(guest(it))) }
                pendenz.resources.setLimit("mail-server", 2)

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("mail"), 10, clock.now) }

                // Assert
                assertThat(claimed).hasSize(2)
                assertThat(store.getTasks().count { it.status == TaskStatus.PENDING }).isEqualTo(2)
            }

        @Test
        fun `claimFromGroup - a lane whose resource is full - returns nothing and the lane waits`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(mailType) { _, _ -> } }
                repeat(3) { pendenz.enqueue(mailType, Mail(guest(it))) { lane = "batch" } }
                pendenz.resources.setLimit("mail-server", 1)
                store.runInTransaction { store.claimFromGroup(it, "w1", ClaimGroup(0, "mail", "batch"), 1, clock.now) }

                val next =
                    store.runInTransaction {
                        store.claimFromGroup(
                            it,
                            "w1",
                            ClaimGroup(0, "mail", "batch"),
                            1,
                            clock.now,
                        )
                    }

                assertThat(next).isEmpty()
            }

        @Test
        fun `claim - LIKE pattern per customer - one task per customer at a time, the longest match wins`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(perCustomerType) { _, _ -> } }
                repeat(2) { pendenz.enqueue(perCustomerType, Mail("acme")) }
                repeat(2) { pendenz.enqueue(perCustomerType, Mail("globex")) }
                pendenz.resources.setLimit("customer:%", 1)
                pendenz.resources.setLimit("customer:globex", 2)

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("notify"), 10, clock.now) }

                // Assert
                assertThat(
                    claimed.map { it.resource },
                ).containsExactlyInAnyOrder("customer:acme", "customer:globex", "customer:globex")
            }

        @Test
        fun `claim - LIKE pattern with an escaped underscore - matches the underscore only, not any character`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(perCustomerType) { _, _ -> } }
                repeat(2) { pendenz.enqueue(perCustomerType, Mail("a_b")) }
                repeat(2) { pendenz.enqueue(perCustomerType, Mail("axb")) }
                pendenz.resources.setLimit("customer:%", 2)
                pendenz.resources.setLimit("""customer:a\_b""", 1)

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("notify"), 10, clock.now) }

                // Assert: the escaped pattern limits a_b alone; axb falls under the general limit
                assertThat(
                    claimed.map { it.resource },
                ).containsExactlyInAnyOrder("customer:a_b", "customer:axb", "customer:axb")
            }

        @Test
        fun `claim - resource without a limit row - is unlimited`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(mailType) { _, _ -> } }
                repeat(3) { pendenz.enqueue(mailType, Mail(guest(it))) }

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("mail"), 10, clock.now) }

                assertThat(claimed).hasSize(3)
            }

        @Test
        fun `removeLimit - resource limited to one - returns true and the next claim takes all three`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(mailType) { _, _ -> } }
                repeat(3) { pendenz.enqueue(mailType, Mail(guest(it))) }
                pendenz.resources.setLimit("mail-server", 1)

                val removed = pendenz.resources.removeLimit("mail-server")

                // Assert
                assertThat(removed).isTrue()
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("mail"), 10, clock.now) }
                assertThat(claimed).hasSize(3)
            }

        @Test
        fun `claim - a limited task finished - frees its slot for the next`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { register(mailType) { _, _ -> } }
                repeat(2) { pendenz.enqueue(mailType, Mail(guest(it))) }
                pendenz.resources.setLimit("mail-server", 1)
                val first = store.runInTransaction { store.claim(it, "w1", setOf("mail"), 10, clock.now) }.single()
                store.runInTransaction {
                    store.finish(
                        it,
                        first.id,
                        first.version,
                        io.github.pendenzlib.store.TaskRunOutcome
                            .Succeeded(),
                        clock.now,
                    )
                }

                val second = store.runInTransaction { store.claim(it, "w1", setOf("mail"), 10, clock.now) }

                assertThat(second).hasSize(1)
            }
    }

    private fun pendenz(configure: Pendenz.Builder<Long>.() -> Unit): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            configure()
        }
}
