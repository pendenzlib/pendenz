package io.github.pendenzlib.store

import io.github.pendenzlib.testing.StoreContract
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * The contract every [ResourceBlockStore] fulfils, together with the claim of the [TaskStore] that obeys the
 * blocks. Run once per implementation.
 */
abstract class ResourceBlockStoreContractTest : StoreContract() {
    @Nested
    inner class ResourceBlocks {
        private val blocks get() = store.resourceBlocks!!

        @Test
        fun `claim - resource of a blocked pattern - skipped, other resources are claimed`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada").against("customer:acme")).id }
                val free = store.runInTransaction { store.insert(it, pending("greet", "Bob").against("ledger")).id }
                val blocked =
                    StoreClaimRequest(
                        "w1",
                        t0,
                        t1,
                        ResourceExclusion(emptySet(), emptyList(), emptyList(), listOf("customer:%")),
                    )

                val claimed = store.runInTransaction { store.claim(it, setOf("greet"), 10, blocked) }

                assertThat(claimed.map { it.id }).containsExactly(free)
            }

        @Test
        fun `readDueGroups - the group's only resource is blocked by a pattern - the group is not listed`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada").against("customer:acme")).id }
                val blocked =
                    StoreClaimRequest(
                        "w1",
                        t0,
                        t1,
                        ResourceExclusion(emptySet(), emptyList(), emptyList(), listOf("customer:%")),
                    )

                val groups = store.runInTransaction { store.readDueGroups(it, setOf("greet"), blocked) }

                assertThat(groups).isEmpty()
            }

        @Test
        fun `readDueGroups - free task behind blocked ones, lane without a free one - lists the lane with one`() =
            runBlocking<Unit> {
                // Arrange
                val blockedTask = { lane: String -> pending("greet", "Ada").inLane(lane).against("customer:acme") }
                val tasks =
                    listOf(
                        blockedTask("tenant-a"),
                        blockedTask("tenant-b"),
                        blockedTask("tenant-b"),
                        pending("greet", "Bob").inLane("tenant-b").against("ledger"),
                    )
                store.runInTransaction { store.insertAll(it, tasks) }
                val exclusion = ResourceExclusion(emptySet(), emptyList(), emptyList(), listOf("customer:%"))
                val request = StoreClaimRequest("w1", t0, t1, exclusion)

                val groups = store.runInTransaction { store.readDueGroups(it, setOf("greet"), request) }

                assertThat(groups).containsExactly(ClaimGroup(0, "greet", "tenant-b"))
            }

        @Test
        fun `block - name blocked twice, the second time earlier - the later time and its reason stay`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { blocks.block(it, "partner-api", t0.plusSeconds(7200), "daily quota", t0) }

                store.runInTransaction { blocks.block(it, "partner-api", t0.plusSeconds(3600), "hourly quota", t1) }

                // Assert
                val block = store.runInTransaction { blocks.readBlocks(it) }.single()
                assertThat(block.blockedUntil).isEqualTo(t0.plusSeconds(7200))
                assertThat(block.reason).isEqualTo("daily quota")
                assertThat(block.blockedAt).isEqualTo(t0)
            }

        @Test
        fun `readActiveBlocks - one block ahead, one ending now - only the one ahead`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { blocks.block(it, "partner-api", t1, "quota", t0) }
                store.runInTransaction { blocks.block(it, "ledger", t0, "closing", t0) }

                val active = store.runInTransaction { blocks.readActiveBlocks(it, t0) }

                assertThat(active).containsExactly("partner-api")
            }

        @Test
        fun `deleteExpired - one block ahead, one ending now - deletes the one ending now`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { blocks.block(it, "partner-api", t1, "quota", t0) }
                store.runInTransaction { blocks.block(it, "ledger", t0, "closing", t0) }

                val deleted = store.runInTransaction { blocks.deleteExpired(it, t0) }

                // Assert
                assertThat(deleted).isOne()
                assertThat(
                    store.runInTransaction { blocks.readBlocks(it) }.map { it.name },
                ).containsExactly("partner-api")
            }

        @Test
        fun `unblock - existing block and a name without one - true, then false`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { blocks.block(it, "partner-api", t1, "quota", t0) }

                val removed = store.runInTransaction { blocks.unblock(it, "partner-api") }

                // Assert
                assertThat(removed).isTrue()
                assertThat(store.runInTransaction { blocks.unblock(it, "partner-api") }).isFalse()
            }
    }
}
