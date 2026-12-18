package io.github.pendenzlib.store

import io.github.pendenzlib.testing.StoreContract
import io.github.pendenzlib.testing.claim
import io.github.pendenzlib.testing.dueGroups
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
                store.transaction { store.insert(it, pending("greet", "Ada").against("customer:acme")).id }
                val free = store.transaction { store.insert(it, pending("greet", "Bob").against("ledger")).id }
                val blocked =
                    ClaimTerms("w1", t0, t1, ResourceFilter(emptySet(), emptyList(), emptyList(), listOf("customer:%")))

                val claimed = store.transaction { store.claim(it, setOf("greet"), 10, blocked) }

                assertThat(claimed.map { it.id }).containsExactly(free)
            }

        @Test
        fun `dueGroups - the group's only resource is blocked by a pattern - the group is not listed`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada").against("customer:acme")).id }
                val blocked =
                    ClaimTerms("w1", t0, t1, ResourceFilter(emptySet(), emptyList(), emptyList(), listOf("customer:%")))

                val groups = store.transaction { store.dueGroups(it, setOf("greet"), blocked) }

                assertThat(groups).isEmpty()
            }

        @Test
        fun `block - name blocked twice, the second time earlier - the later time and its reason stay`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { blocks.block(it, "partner-api", t0.plusSeconds(7200), "daily quota", t0) }

                store.transaction { blocks.block(it, "partner-api", t0.plusSeconds(3600), "hourly quota", t1) }

                // Assert
                val block = store.transaction { blocks.blocks(it) }.single()
                assertThat(block.blockedUntil).isEqualTo(t0.plusSeconds(7200))
                assertThat(block.reason).isEqualTo("daily quota")
                assertThat(block.blockedAt).isEqualTo(t0)
            }

        @Test
        fun `activeBlocks - one block ahead, one ending now - only the one ahead`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { blocks.block(it, "partner-api", t1, "quota", t0) }
                store.transaction { blocks.block(it, "ledger", t0, "closing", t0) }

                val active = store.transaction { blocks.activeBlocks(it, t0) }

                assertThat(active).containsExactly("partner-api")
            }

        @Test
        fun `deleteExpired - one block ahead, one ending now - deletes the one ending now`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { blocks.block(it, "partner-api", t1, "quota", t0) }
                store.transaction { blocks.block(it, "ledger", t0, "closing", t0) }

                val deleted = store.transaction { blocks.deleteExpired(it, t0) }

                // Assert
                assertThat(deleted).isOne()
                assertThat(store.transaction { blocks.blocks(it) }.map { it.name }).containsExactly("partner-api")
            }

        @Test
        fun `unblock - existing block and a name without one - true, then false`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { blocks.block(it, "partner-api", t1, "quota", t0) }

                val removed = store.transaction { blocks.unblock(it, "partner-api") }

                // Assert
                assertThat(removed).isTrue()
                assertThat(store.transaction { blocks.unblock(it, "partner-api") }).isFalse()
            }
    }
}
