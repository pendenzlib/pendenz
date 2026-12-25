package io.github.pendenzlib.store

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.ResourceUnavailableException
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.StoreContract
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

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

    /**
     * The names of blocks as a queue on the store writes and reads them (ADR 0077): one a handler reports is
     * exact, one written with `block` is an exact resource or a `LIKE` pattern.
     */
    @Nested
    inner class BlockNames {
        private val blocks get() = store.resourceBlocks!!

        @ParameterizedTest
        @CsvSource("shop_1, shop-1", "%, printer", "acme\\, acme-2", "a\\b, ab", "partner-api, partner-api-2")
        fun `resource unavailable - task's own resource - its tasks wait, one LIKE would match runs`(
            reported: String,
            other: String,
        ) = runBlocking<Unit> {
            // Arrange
            val queue = queue()
            queue.enqueue(syncType, Sync(isUnavailable = true)) { resource = reported }
            queue.runPending()
            val same = queue.enqueue(syncType, Sync()) { resource = reported }
            val free = queue.enqueue(syncType, Sync()) { resource = other }

            queue.runPending()

            // Assert
            assertThat(queue.find(same)!!.status).isEqualTo(TaskStatus.PENDING)
            assertThat(queue.find(free)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

        @ParameterizedTest
        @CsvSource("partner_api, partner-api", "partner:%, partner:orders")
        fun `resource unavailable - resource named in the exception - it waits, one LIKE would match runs`(
            reported: String,
            other: String,
        ) = runBlocking<Unit> {
            // Arrange
            val queue = queue()
            queue.enqueue(syncType, Sync(isUnavailable = true, partner = reported)) { resource = "customer:acme" }
            queue.runPending()
            val same = queue.enqueue(syncType, Sync()) { resource = reported }
            val free = queue.enqueue(syncType, Sync()) { resource = other }

            queue.runPending()

            // Assert
            assertThat(queue.find(same)!!.status).isEqualTo(TaskStatus.PENDING)
            assertThat(queue.find(free)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

        @Test
        fun `resource unavailable - reported twice, the second time earlier - one row with the later time`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue()
                val first = Sync(isUnavailable = true, partner = "shop_1", minutes = 120)
                queue.enqueue(syncType, first) { resource = "customer:acme" }
                queue.runPending()
                val second = Sync(isUnavailable = true, partner = "shop_1", minutes = 60)
                queue.enqueue(syncType, second) { resource = "customer:globex" }

                queue.runPending()

                // Assert
                val block = queue.resources.readBlocks().single()
                assertThat(block.name).isEqualTo("shop\\_1")
                assertThat(block.blockedUntil).isEqualTo(t0.plusSeconds(7200))
            }

        @ParameterizedTest
        @CsvSource(
            "partner-api:%, partner-api:orders, ledger",
            "shop_1, shop-1, shop-12",
            "acme\\, acme\\, acme-2",
            "%\\, acme\\, acme",
            "a\\b, ab, a\\b",
        )
        fun `claim - row written with the name as given - what it stands for waits, the other resource runs`(
            row: String,
            blocked: String,
            other: String,
        ) = runBlocking<Unit> {
            // Arrange
            val queue = queue()
            queue.resources.block(row, t0.plusSeconds(3600), "maintenance window")
            val waiting = queue.enqueue(syncType, Sync()) { resource = blocked }
            val free = queue.enqueue(syncType, Sync()) { resource = other }

            queue.runPending()

            // Assert
            assertThat(queue.find(waiting)!!.status).isEqualTo(TaskStatus.PENDING)
            assertThat(queue.find(free)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

        @ParameterizedTest
        @ValueSource(strings = ["shop_1", "shop\\_1"])
        fun `unblock - reported resource, by its own name and by the row's - true, its task runs`(name: String) =
            runBlocking<Unit> {
                // Arrange
                val queue = queue()
                queue.enqueue(syncType, Sync(isUnavailable = true)) { resource = "shop_1" }
                queue.runPending()
                val waiting = queue.enqueue(syncType, Sync()) { resource = "shop_1" }

                val lifted = queue.resources.unblock(name)

                // Assert
                queue.runPending()
                assertThat(lifted).isTrue()
                assertThat(queue.find(waiting)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @ParameterizedTest
        @ValueSource(strings = ["", " "])
        fun `readBlocks - block reported for a blank resource - listed like any other, and unblock lifts it`(
            blank: String,
        ) = runBlocking<Unit> {
            // Arrange
            val queue = queue()
            queue.enqueue(syncType, Sync(isUnavailable = true)) { resource = blank }
            queue.runPending()

            val listed = queue.resources.readBlocks()

            // Assert
            assertThat(listed.map { it.name }).containsExactly(blank)
            assertThat(queue.resources.unblock(blank)).isTrue()
            assertThat(queue.resources.readBlocks()).isEmpty()
        }

        @Test
        fun `unblock - one row of an operator and one of a handler - true, both rows are gone`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue()
                queue.enqueue(syncType, Sync(isUnavailable = true)) { resource = "shop_1" }
                queue.runPending()
                queue.resources.block("shop_1", t0.plusSeconds(3600), "maintenance window")

                val lifted = queue.resources.unblock("shop_1")

                // Assert
                assertThat(lifted).isTrue()
                assertThat(store.runInTransaction { blocks.readBlocks(it) }).isEmpty()
            }

        @Test
        fun `unblock - name with a wildcard and no row - false, the other block stays`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue()
                queue.resources.block("shop-1", t0.plusSeconds(3600), "maintenance window")

                val lifted = queue.resources.unblock("shop_1")

                // Assert
                assertThat(lifted).isFalse()
                assertThat(queue.resources.readBlocks().map { it.name }).containsExactly("shop-1")
            }

        private val syncType = TaskType.json<Sync>("sync-customer", retryPolicy = NoRetryPolicy)

        private fun queue(): Pendenz<Long> =
            Pendenz.create {
                store(store)
                clock(MutableClock(t0))
                register(syncType) { _, sync ->
                    if (sync.isUnavailable) {
                        val until = t0.plusSeconds(sync.minutes * 60)
                        throw ResourceUnavailableException(until, "quota used up", sync.partner)
                    }
                }
            }
    }

    /** Reports [partner], or the task's own resource when that is null, for [minutes] if it [isUnavailable]. */
    @Serializable
    data class Sync(
        val isUnavailable: Boolean = false,
        val partner: String? = null,
        val minutes: Long = 60,
    )
}
