package io.github.pendenzlib.store

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.ResourceUnavailableException
import io.github.pendenzlib.RetryLaterException
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.testing.StoreContract
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration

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
        fun `block - name blocked twice, the second time later - the row holds the second report`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { blocks.block(it, "partner-api", t0.plusSeconds(3600), "hourly quota", t0) }

                store.runInTransaction { blocks.block(it, "partner-api", t0.plusSeconds(7200), "daily quota", t1) }

                // Assert
                val block = store.runInTransaction { blocks.readBlocks(it) }.single()
                assertThat(block.blockedUntil).isEqualTo(t0.plusSeconds(7200))
                assertThat(block.reason).isEqualTo("daily quota")
                assertThat(block.blockedAt).isEqualTo(t1)
            }

        @Test
        fun `readBlocks - two blocks, not inserted by name - lists them by name`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { blocks.block(it, "partner-api", t1, "quota", t0) }
                store.runInTransaction { blocks.block(it, "ledger", t1, "closing", t0) }

                val listed = store.runInTransaction { blocks.readBlocks(it) }

                assertThat(listed.map { it.name }).containsExactly("ledger", "partner-api")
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

        private val syncType = TaskType.withJsonPayload<Sync>("sync-customer", retryPolicy = NoRetryPolicy)

        private val reportedIds = mutableSetOf<Long>()

        private fun queue(): Pendenz<Long> =
            Pendenz.create {
                store(store)
                clock(MutableClock(t0))
                register(syncType) { context, sync ->
                    // A task that reported on every run would write a lifted block again (ADR 0078)
                    if (sync.isUnavailable && reportedIds.add(context.id)) {
                        val until = t0.plusSeconds(sync.minutes * 60)
                        throw ResourceUnavailableException(until, "quota used up", sync.partner)
                    }
                }
            }
    }

    /**
     * A task whose handler reports the task's own resource waits behind the block (ADR 0078), as a queue on the
     * store sees it. The clock moves by a second per handler run, so a report has a time of its own.
     */
    @Nested
    inner class ReportedResource {
        private val clock = MutableClock(t0)
        private val until = t0.plusSeconds(3600)
        private val ran = mutableListOf<String>()
        private val reasonsWhileRunning = mutableListOf<String?>()
        private var isUnavailable = true

        @ParameterizedTest
        @NullSource
        @ValueSource(strings = ["partner-api"])
        fun `resource unavailable - own resource, named or not - PENDING with the reason, the attempt taken back`(
            named: String?,
        ) = runBlocking<Unit> {
            // Arrange
            val queue = queue { throw ResourceUnavailableException(until, "quota used up", named) }
            val id = queue.enqueue(orderType, Order("acme"))

            queue.runPending()

            // Assert
            val task = queue.find(id)!!
            assertThat(task.status).isEqualTo(TaskStatus.PENDING)
            assertThat(task.statusReason).isEqualTo("quota used up")
            assertThat(task.attempts).isZero()
            assertThat(task.runAt).isEqualTo(t0.plusSeconds(1))
            assertThat(ran).containsExactly("acme")
        }

        @Test
        fun `resource unavailable - own resource with a wildcard in its name - PENDING behind the escaped block`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue { throw ResourceUnavailableException(until, "quota used up", "shop_1") }
                val id = queue.enqueue(orderType, Order("acme")) { resource = "shop_1" }

                queue.runPending()

                // Assert
                assertThat(queue.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
                assertThat(ran).containsExactly("acme")
            }

        @Test
        fun `resource unavailable - the block's time has come - runs again without a status reason, one attempt`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue { reportWhileUnavailable() }
                val id = queue.enqueue(orderType, Order("acme"))
                queue.runPending()
                isUnavailable = false
                clock.now = clock.now.plusSeconds(3600)

                queue.runPending()

                // Assert
                val task = queue.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(task.attempts).isOne()
                assertThat(reasonsWhileRunning).containsExactly(null, null)
            }

        @Test
        fun `unblock - before the block's time - the reporting task and a waiting one both run`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue { reportWhileUnavailable() }
                val reporting = queue.enqueue(orderType, Order("acme"))
                val waiting = queue.enqueue(orderType, Order("globex"))
                queue.runPending()
                isUnavailable = false

                queue.resources.unblock("partner-api")
                queue.runPending()

                // Assert
                assertThat(queue.find(reporting)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(queue.find(waiting)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `unblock - the exception named another resource - the task stays SCHEDULED until the time it gave`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue { throw ResourceUnavailableException(until, "gateway down", "gateway") }
                val id = queue.enqueue(orderType, Order("acme"))
                queue.runPending()

                queue.resources.unblock("gateway")
                queue.runPending()

                // Assert
                val task = queue.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.runAt).isEqualTo(until)
            }

        @Test
        fun `unblock - task deferred with RetryLaterException - stays SCHEDULED until the time it gave`() =
            runBlocking<Unit> {
                // Arrange: the resource is blocked while the handler runs
                val queue =
                    queue {
                        blockPartner()
                        throw RetryLaterException(until, "export not ready")
                    }
                val id = queue.enqueue(orderType, Order("acme"))
                queue.runPending()

                queue.resources.unblock("partner-api")
                queue.runPending()

                // Assert
                val task = queue.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(task.runAt).isEqualTo(until)
            }

        @Test
        fun `resource unavailable - oldest task reports on every run - the ones due before its report run first`() =
            runBlocking<Unit> {
                // Arrange
                val queue =
                    queue { order ->
                        if (order.customer == "acme") {
                            throw ResourceUnavailableException(clock.now.plusSeconds(60), "quota used up")
                        }
                    }
                listOf("acme", "globex", "initech").forEach { customer ->
                    queue.enqueue(orderType, Order(customer))
                }
                queue.runPending()
                clock.now = clock.now.plusSeconds(60)

                queue.runPending()

                assertThat(ran).containsExactly("acme", "globex", "initech", "acme")
            }

        @Test
        fun `resource unavailable - follow-up collected before the report - no follow-up is stored`() =
            runBlocking<Unit> {
                // Arrange
                val queue =
                    queue { order ->
                        enqueue(orderType, Order("${order.customer}-receipt"))
                        reportWhileUnavailable()
                    }
                val id = queue.enqueue(orderType, Order("acme"))

                queue.runPending()

                assertThat(queue.readTasks(TaskQuery()).map { it.id }).containsExactly(id)
            }

        @Test
        fun `resource unavailable - occurrence of a schedule - the next one comes only after the task succeeded`() =
            runBlocking<Unit> {
                // Arrange
                val hourly = Schedule.every(Duration.ofHours(1))
                val queue = queue(hourly) { reportWhileUnavailable() }
                queue.runPending()
                clock.now = queue.readTasks(TaskQuery()).single().runAt
                queue.runPending()
                val whileWaiting = queue.readTasks(TaskQuery()).map { it.status }
                isUnavailable = false

                queue.resources.unblock("partner-api")
                queue.runPending()

                // Assert
                assertThat(whileWaiting).containsExactly(TaskStatus.PENDING)
                assertThat(queue.readTasks(TaskQuery()).map { it.status })
                    .containsExactlyInAnyOrder(TaskStatus.SUCCEEDED, TaskStatus.SCHEDULED)
            }

        @Test
        fun `cancel - task behind its block, no reason given - CANCELLED with the reason of the report`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue { reportWhileUnavailable() }
                val id = queue.enqueue(orderType, Order("acme"))
                queue.runPending()

                queue.cancel(id, actor = "grace")

                // Assert
                val task = queue.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(task.statusReason).isEqualTo("quota used up")
            }

        @Test
        fun `resume - task held behind its block - PENDING without a reason, not claimed until the block ends`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue { reportWhileUnavailable() }
                val id = queue.enqueue(orderType, Order("acme"))
                queue.runPending()
                queue.hold(id, actor = "grace", reason = "reports on every run")

                queue.resume(id, actor = "grace")
                queue.runPending()

                // Assert
                val task = queue.find(id)!!
                assertThat(task.status).isEqualTo(TaskStatus.PENDING)
                assertThat(task.statusReason).isNull()
                assertThat(ran).containsExactly("acme")
            }

        @Test
        fun `hold - task that reports on every run, held before unblock - the others run, no new block`() =
            runBlocking<Unit> {
                // Arrange
                val queue = queue { order -> if (order.customer == "acme") reportWhileUnavailable() }
                val reporting = queue.enqueue(orderType, Order("acme"))
                val waiting = queue.enqueue(orderType, Order("globex"))
                queue.runPending()

                // Act
                queue.hold(reporting, actor = "grace", reason = "reports on every run")
                queue.resources.unblock("partner-api")
                queue.runPending()

                // Assert
                assertThat(queue.find(reporting)!!.statusReason).isEqualTo("reports on every run")
                assertThat(queue.find(waiting)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(queue.resources.readBlocks()).isEmpty()
            }

        private val orderType =
            TaskType.withJsonPayload<Order>(
                "ship-order",
                retryPolicy = NoRetryPolicy,
                resource = TaskResourceAssignment.fixed("partner-api"),
            )

        private fun reportWhileUnavailable() {
            if (isUnavailable) throw ResourceUnavailableException(clock.now.plusSeconds(3600), "quota used up")
        }

        private suspend fun blockPartner() =
            store.runInTransaction {
                store.resourceBlocks!!.block(it, "partner-api", until, "maintenance window", clock.now)
            }

        /** A queue whose handler notes the run and its status reason, lets a second pass and calls [handle]. */
        private fun queue(
            schedule: Schedule? = null,
            handle: suspend TaskContext<Long>.(Order) -> Unit,
        ): Pendenz<Long> =
            Pendenz.create {
                store(store)
                clock(clock)
                register(orderType) { context, order ->
                    ran += order.customer
                    reasonsWhileRunning += store.runInTransaction { store.find(it, context.id) }!!.statusReason
                    clock.now = clock.now.plusSeconds(1)
                    context.handle(order)
                }
                if (schedule != null) {
                    schedule("hourly-order", orderType, Order("all"), schedule)
                }
            }
    }

    @Serializable
    data class Order(
        val customer: String,
    )

    /** Reports [partner], or the task's own resource when that is null, for [minutes] if it [isUnavailable]. */
    @Serializable
    data class Sync(
        val isUnavailable: Boolean = false,
        val partner: String? = null,
        val minutes: Long = 60,
    )
}
