package io.github.pendenzlib.store

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.StoreContract
import io.github.pendenzlib.testing.claim
import io.github.pendenzlib.testing.claimFromGroup
import io.github.pendenzlib.testing.guest
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/**
 * The contract every [ResourceLimitStore] fulfils, together with the claim of the [TaskStore] that obeys the
 * limits. Run once per implementation.
 */
abstract class ResourceLimitStoreContractTest : StoreContract() {
    @Nested
    inner class ResourceLimits {
        @Test
        fun `claim - resource in the filter's full set - skipped, the task without resource is claimed`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.resourceLimits!!.setLimit(it, ResourceLimit("mail-server", 1)) }
                store.runInTransaction { store.insert(it, pending("greet", "Ada").against("mail-server")).id }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }
                store.runInTransaction { store.insert(it, pending("greet", "Bob").against("mail-server")).id }
                val free = store.runInTransaction { store.insert(it, pending("greet", "Cleo")).id }

                val claimed =
                    store.runInTransaction {
                        store.claim(
                            it,
                            setOf("greet"),
                            10,
                            terms(full = setOf("mail-server")),
                        )
                    }

                assertThat(claimed.map { it.id }).containsExactly(free)
            }

        @Test
        fun `claim - pattern paused by a limit of zero - skipped unless a longer pattern with a limit matches`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.resourceLimits!!.setLimit(it, ResourceLimit("customer:%", 0)) }
                store.runInTransaction { store.resourceLimits!!.setLimit(it, ResourceLimit("customer:acme", 5)) }
                val acme =
                    store.runInTransaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Ada").against("customer:acme"),
                            ).id
                    }
                store.runInTransaction { store.insert(it, pending("greet", "Bob").against("customer:initech")).id }
                val paused = terms(paused = listOf("customer:%"), other = listOf("customer:acme"))

                val claimed = store.runInTransaction { store.claim(it, setOf("greet"), 10, paused) }

                assertThat(claimed.map { it.id }).containsExactly(acme)
            }

        @ParameterizedTest
        @CsvSource("smtp:a, smtp:%", "smtp:%, smtp:a")
        fun `runPending - paused and open limit with names of one length - runs nothing, whichever was set first`(
            firstName: String,
            secondName: String,
        ) = runBlocking<Unit> {
            // Arrange
            val greetType = TaskType.withJsonPayload<String>("greet")
            val pendenz =
                Pendenz.create {
                    store(store)
                    clock(MutableClock())
                    register(greetType) { _, _ -> }
                }
            listOf(firstName, secondName).forEach { name ->
                pendenz.resources.setLimit(name, if (name == "smtp:%") 0 else 2)
            }
            pendenz.enqueue(greetType, "Ada") { resource = "smtp:a" }

            val ranTaskCount = pendenz.runPending()

            assertThat(ranTaskCount).isZero()
        }

        @Test
        fun `claimFromGroup - resource in the filter's full set - returns nothing`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.resourceLimits!!.setLimit(it, ResourceLimit("mail-server", 1)) }
                repeat(2) { i ->
                    store.runInTransaction { transaction ->
                        store.insert(transaction, pending("greet", guest(i)).against("mail-server")).id
                    }
                }
                store.runInTransaction { store.claimFromGroup(it, "w1", ClaimGroup(0, "greet", null), 1, t0) }
                val full = terms(full = setOf("mail-server"))

                val next = store.runInTransaction { store.claimFromGroup(it, ClaimGroup(0, "greet", null), 1, full) }

                assertThat(next).isEmpty()
            }

        @Test
        fun `readDueGroups - the group's only resource is full - the group is not listed`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.resourceLimits!!.setLimit(it, ResourceLimit("mail-server", 1)) }
                store.runInTransaction {
                    store
                        .insert(
                            it,
                            pending("greet", "Ada").inLane("tenant-a").against("mail-server"),
                        ).id
                }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }
                store.runInTransaction {
                    store
                        .insert(
                            it,
                            pending("greet", "Bob").inLane("tenant-a").against("mail-server"),
                        ).id
                }

                val groups =
                    store.runInTransaction {
                        store.readDueGroups(
                            it,
                            setOf("greet"),
                            terms(full = setOf("mail-server")),
                        )
                    }

                assertThat(groups).isEmpty()
            }

        @Test
        fun `readDueGroups - free task behind full ones, lane without a free one - only lanes with one are listed`() =
            runBlocking<Unit> {
                // Arrange
                val full = { lane: String? -> pending("greet", "Ada").inLane(lane).against("mail-server") }
                val free = { lane: String? -> pending("greet", "Bob", runAt = t0.minusSeconds(1)).inLane(lane) }
                val tasks =
                    listOf(
                        full("tenant-a"),
                        full("tenant-a"),
                        pending("greet", "Cleo").inLane("tenant-a").against("crm"),
                        full("tenant-b"),
                        free("tenant-c"),
                        full(null),
                    )
                store.runInTransaction { store.insertAll(it, tasks) }

                val groups =
                    store.runInTransaction {
                        store.readDueGroups(it, setOf("greet"), terms(full = setOf("mail-server")))
                    }

                assertThat(groups).containsExactly(
                    ClaimGroup(0, "greet", "tenant-a"),
                    ClaimGroup(0, "greet", "tenant-c"),
                )
            }

        @ParameterizedTest
        @CsvSource("acme\\, acme\\, acme-2", "%\\, acme\\, acme", "acme\\\\, acme\\, acme-2")
        fun `limit of zero - row that ends in a backslash - a resource with that end waits, the other runs`(
            row: String,
            paused: String,
            other: String,
        ) = runBlocking<Unit> {
            // Arrange
            val queue = queue()
            queue.resources.setLimit(row, 0)
            val waiting = queue.enqueue(greetType, "Ada") { resource = paused }
            val free = queue.enqueue(greetType, "Bob") { resource = other }

            queue.runPending()

            // Assert
            assertThat(queue.find(waiting)!!.status).isEqualTo(TaskStatus.PENDING)
            assertThat(queue.find(free)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

        @Test
        fun `limit of zero - row that ends in a backslash beside a shorter pattern above zero - the row wins`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue()
                queue.resources.setLimit("acme\\", 0)
                queue.resources.setLimit("acme%", 5)
                val waiting = queue.enqueue(greetType, "Ada") { resource = "acme\\" }
                val free = queue.enqueue(greetType, "Bob") { resource = "acme-2" }

                queue.runPending()

                // Assert
                assertThat(queue.find(waiting)!!.status).isEqualTo(TaskStatus.PENDING)
                assertThat(queue.find(free)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `claim - pattern paused by a limit of zero, a shorter one above zero - only the other resource runs`() =
            runBlocking<Unit> {
                // Arrange
                val limits = store.resourceLimits!!
                val free =
                    store.runInTransaction { transaction ->
                        limits.setLimit(transaction, ResourceLimit("partner:%", 0))
                        limits.setLimit(transaction, ResourceLimit("p%", 5))
                        store.insert(transaction, pending("greet", "Ada").against("partner:acme"))
                        store.insert(transaction, pending("greet", "Bob").against("mail-server")).id
                    }
                val request = terms(paused = listOf("partner:%"), other = listOf("p%"))

                val claimed = store.runInTransaction { store.claim(it, setOf("greet"), 10, request) }

                assertThat(claimed.map { it.id }).containsExactly(free)
            }

        @Test
        fun `countRunningPerResource - running and pending tasks - counts the running ones per resource`() =
            runBlocking<Unit> {
                // Arrange
                repeat(
                    2,
                ) { store.runInTransaction { store.insert(it, pending("greet", "m$it").against("mail-server")).id } }
                store.runInTransaction { store.insert(it, pending("greet", "Ada").against("crm")).id }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 3, t0) }
                store.runInTransaction { store.insert(it, pending("greet", "Bob").against("crm")).id }

                val running = store.runInTransaction { store.countRunningPerResource(it, t0) }

                assertThat(running).containsExactlyInAnyOrderEntriesOf(mapOf("mail-server" to 2, "crm" to 1))
            }

        @Test
        fun `countRunningPerResource - running task without a resource - is not counted`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada").against("crm")) }
                store.runInTransaction { store.insert(it, pending("greet", "Bob")) }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 2, t0) }

                val running = store.runInTransaction { store.countRunningPerResource(it, t0) }

                assertThat(running).containsExactlyEntriesOf(mapOf("crm" to 1))
            }

        @Test
        fun `countRunningPerResource - two cancelled while running, one lock still held - counts the held one`() =
            runBlocking<Unit> {
                // Arrange: both cancelled while running, w1 keeps holding the first, the second's lock ran out
                val ids =
                    store.runInTransaction { transaction ->
                        listOf(
                            "Ada",
                            "Bob",
                        ).map { store.insert(transaction, pending("greet", it).against("mail-server")).id }
                    }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 2, t0, lockedUntil = t1) }
                store.runInTransaction { transaction ->
                    ids.forEach {
                        store.move(
                            transaction,
                            it,
                            setOf(TaskStatus.RUNNING),
                            TaskStatus.CANCELLED,
                            null,
                            t0,
                        )
                    }
                    store.extendCancelledTaskLock(transaction, ids.first(), "w1", t1.plusSeconds(60))
                }

                val running = store.runInTransaction { store.countRunningPerResource(it, t1.plusSeconds(1)) }

                assertThat(running).containsExactlyEntriesOf(mapOf("mail-server" to 1))
            }

        private fun terms(
            full: Set<String> = emptySet(),
            paused: List<String> = emptyList(),
            other: List<String> = emptyList(),
        ) = StoreClaimRequest("w1", t0, t0.plusSeconds(60), ResourceExclusion(full, paused, other))

        @Test
        fun `seedLimit - one name already set, one new - keeps the set value and adds the new name`() =
            runBlocking<Unit> {
                // Arrange
                val limits = store.resourceLimits!!
                store.runInTransaction { limits.setLimit(it, ResourceLimit("mail-server", 2)) }

                // Act
                store.runInTransaction { transaction ->
                    limits.seedLimit(transaction, ResourceLimit("mail-server", 9))
                    limits.seedLimit(transaction, ResourceLimit("customer:%", 1))
                }

                // Assert
                assertThat(store.runInTransaction { limits.readLimits(it) })
                    .containsExactly(ResourceLimit("customer:%", 1), ResourceLimit("mail-server", 2))
            }

        @Test
        fun `removeLimit - name with a row - returns true and the row is gone`() =
            runBlocking<Unit> {
                // Arrange
                val limits = store.resourceLimits!!
                store.runInTransaction { limits.setLimit(it, ResourceLimit("mail-server", 2)) }

                val removed = store.runInTransaction { limits.removeLimit(it, "mail-server") }

                // Assert
                assertThat(removed).isTrue()
                assertThat(store.runInTransaction { limits.readLimits(it) }).isEmpty()
            }

        @Test
        fun `setLimit - name with a row - the row holds the new limit`() =
            runBlocking<Unit> {
                // Arrange
                val limits = store.resourceLimits!!
                store.runInTransaction { limits.setLimit(it, ResourceLimit("mail-server", 2)) }

                store.runInTransaction { limits.setLimit(it, ResourceLimit("mail-server", 5)) }

                assertThat(store.runInTransaction { limits.readLimits(it) })
                    .containsExactly(ResourceLimit("mail-server", 5))
            }

        @Test
        fun `removeLimit - rows of two names - the other row stays`() =
            runBlocking<Unit> {
                // Arrange
                val limits = store.resourceLimits!!
                store.runInTransaction { transaction ->
                    limits.setLimit(transaction, ResourceLimit("mail-server", 2))
                    limits.setLimit(transaction, ResourceLimit("ledger", 1))
                }

                store.runInTransaction { limits.removeLimit(it, "mail-server") }

                assertThat(store.runInTransaction { limits.readLimits(it) }).containsExactly(ResourceLimit("ledger", 1))
            }

        @Test
        fun `removeLimit - name without a row - returns false`() =
            runBlocking<Unit> {
                val limits = store.resourceLimits!!

                val removed = store.runInTransaction { limits.removeLimit(it, "mail-server") }

                assertThat(removed).isFalse()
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
