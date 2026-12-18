package io.github.pendenzlib.store

import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.testing.StoreContract
import io.github.pendenzlib.testing.claim
import io.github.pendenzlib.testing.claimFromGroup
import io.github.pendenzlib.testing.dueGroups
import io.github.pendenzlib.testing.guest
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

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
                store.transaction { store.resourceLimits!!.setLimit(it, ResourceLimit("mail-server", 1)) }
                store.transaction { store.insert(it, pending("greet", "Ada").against("mail-server")).id }
                store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }
                store.transaction { store.insert(it, pending("greet", "Bob").against("mail-server")).id }
                val free = store.transaction { store.insert(it, pending("greet", "Cleo")).id }

                val claimed =
                    store.transaction {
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
                store.transaction { store.resourceLimits!!.setLimit(it, ResourceLimit("customer:%", 0)) }
                store.transaction { store.resourceLimits!!.setLimit(it, ResourceLimit("customer:acme", 5)) }
                val acme = store.transaction { store.insert(it, pending("greet", "Ada").against("customer:acme")).id }
                store.transaction { store.insert(it, pending("greet", "Bob").against("customer:initech")).id }
                val paused = terms(paused = listOf("customer:%"), other = listOf("customer:acme"))

                val claimed = store.transaction { store.claim(it, setOf("greet"), 10, paused) }

                assertThat(claimed.map { it.id }).containsExactly(acme)
            }

        @Test
        fun `claimFromGroup - resource in the filter's full set - returns nothing`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.resourceLimits!!.setLimit(it, ResourceLimit("mail-server", 1)) }
                repeat(2) { i ->
                    store.transaction { tx ->
                        store.insert(tx, pending("greet", guest(i)).against("mail-server")).id
                    }
                }
                store.transaction { store.claimFromGroup(it, "w1", ClaimGroup(0, "greet", null), 1, t0) }
                val full = terms(full = setOf("mail-server"))

                val next = store.transaction { store.claimFromGroup(it, ClaimGroup(0, "greet", null), 1, full) }

                assertThat(next).isEmpty()
            }

        @Test
        fun `dueGroups - the group's only resource is full - the group is not listed`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.resourceLimits!!.setLimit(it, ResourceLimit("mail-server", 1)) }
                store.transaction {
                    store
                        .insert(
                            it,
                            pending("greet", "Ada").inLane("tenant-a").against("mail-server"),
                        ).id
                }
                store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }
                store.transaction {
                    store
                        .insert(
                            it,
                            pending("greet", "Bob").inLane("tenant-a").against("mail-server"),
                        ).id
                }

                val groups =
                    store.transaction {
                        store.dueGroups(
                            it,
                            setOf("greet"),
                            terms(full = setOf("mail-server")),
                        )
                    }

                assertThat(groups).isEmpty()
            }

        @Test
        fun `runningPerResource - running and pending tasks - counts the running ones per resource`() =
            runBlocking<Unit> {
                // Arrange
                repeat(2) { store.transaction { store.insert(it, pending("greet", "m$it").against("mail-server")).id } }
                store.transaction { store.insert(it, pending("greet", "Ada").against("crm")).id }
                store.transaction { store.claim(it, "w1", setOf("greet"), 3, t0) }
                store.transaction { store.insert(it, pending("greet", "Bob").against("crm")).id }

                val running = store.transaction { store.runningPerResource(it, t0) }

                assertThat(running).containsExactlyInAnyOrderEntriesOf(mapOf("mail-server" to 2, "crm" to 1))
            }

        @Test
        fun `runningPerResource - two cancelled while running, one lock still held - counts the held one`() =
            runBlocking<Unit> {
                // Arrange: both cancelled while running, w1 keeps holding the first, the second's lock ran out
                val ids =
                    store.transaction { tx ->
                        listOf("Ada", "Bob").map { store.insert(tx, pending("greet", it).against("mail-server")).id }
                    }
                store.transaction { store.claim(it, "w1", setOf("greet"), 2, t0, lockedUntil = t1) }
                store.transaction { tx ->
                    ids.forEach { store.move(tx, it, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }
                    store.holdCancelled(tx, ids.first(), "w1", t1.plusSeconds(60))
                }

                val running = store.transaction { store.runningPerResource(it, t1.plusSeconds(1)) }

                assertThat(running).containsExactlyEntriesOf(mapOf("mail-server" to 1))
            }

        private fun terms(
            full: Set<String> = emptySet(),
            paused: List<String> = emptyList(),
            other: List<String> = emptyList(),
        ) = ClaimTerms("w1", t0, t0.plusSeconds(60), ResourceFilter(full, paused, other))

        @Test
        fun `seedLimit - one name already set, one new - keeps the set value and adds the new name`() =
            runBlocking<Unit> {
                // Arrange
                val limits = store.resourceLimits!!
                store.transaction { limits.setLimit(it, ResourceLimit("mail-server", 2)) }

                // Act
                store.transaction { tx ->
                    limits.seedLimit(tx, ResourceLimit("mail-server", 9))
                    limits.seedLimit(tx, ResourceLimit("customer:%", 1))
                }

                // Assert
                assertThat(store.transaction { limits.limits(it) })
                    .containsExactly(ResourceLimit("customer:%", 1), ResourceLimit("mail-server", 2))
            }

        @Test
        fun `removeLimit - name with a row - returns true and the row is gone`() =
            runBlocking<Unit> {
                // Arrange
                val limits = store.resourceLimits!!
                store.transaction { limits.setLimit(it, ResourceLimit("mail-server", 2)) }

                val removed = store.transaction { limits.removeLimit(it, "mail-server") }

                // Assert
                assertThat(removed).isTrue()
                assertThat(store.transaction { limits.limits(it) }).isEmpty()
            }

        @Test
        fun `removeLimit - name without a row - returns false`() =
            runBlocking<Unit> {
                val limits = store.resourceLimits!!

                val removed = store.transaction { limits.removeLimit(it, "mail-server") }

                assertThat(removed).isFalse()
            }
    }
}
