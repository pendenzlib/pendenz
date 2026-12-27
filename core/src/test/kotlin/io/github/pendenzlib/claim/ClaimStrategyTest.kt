package io.github.pendenzlib.claim

import io.github.pendenzlib.EnqueueOptions
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.ClaimGroup
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import io.github.pendenzlib.worker.PollClaimContext
import io.github.pendenzlib.worker.PollResourceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Fairness across lanes and priority as tiers (ADR 0015), through the in-memory mode. */
class ClaimStrategyTest {
    @Serializable
    data class Item(
        val name: String,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val ran = CopyOnWriteArrayList<String>()
    private val workType = TaskType.withJsonPayload<Item>("work")

    @Nested
    inner class Fair {
        @Test
        fun `runPending - a cycle of fifty tasks then one single task - the single task runs second`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                repeat(50) { pendenz.enqueue(workType, Item("cycle-$it")) { lane = "cycle-1" } }
                pendenz.enqueue(workType, Item("single"))

                pendenz.runPending(WorkerOptions(parallelism = 1, claimStrategy = FairClaimStrategy()))

                assertThat(ran.indexOf("single")).isEqualTo(1)
            }

        @Test
        fun `runPending - three lanes and one task per poll - visits the lanes in turn across polls`() =
            runBlocking<Unit> {
                // Arrange
                val strategy = FairClaimStrategy()
                val pendenz = pendenz()
                listOf("a", "b", "c").forEach { lane ->
                    repeat(2) { pendenz.enqueue(workType, Item("$lane$it"), EnqueueOptions(lane = lane)) }
                }

                pendenz.runPending(WorkerOptions(parallelism = 1, claimStrategy = strategy))

                assertThat(ran).containsExactly("a0", "b0", "c0", "a1", "b1", "c1")
            }

        @Test
        fun `runPending - the lane served last runs dry - the next lane after it comes next, not the first`() =
            runBlocking<Unit> {
                // Arrange: b has a single task, so the cursor points at a lane that is gone after its turn
                val pendenz = pendenz()
                listOf("a" to 2, "b" to 1, "c" to 2).forEach { (lane, count) ->
                    repeat(count) { pendenz.enqueue(workType, Item("$lane$it"), EnqueueOptions(lane = lane)) }
                }

                pendenz.runPending(WorkerOptions(parallelism = 1, claimStrategy = FairClaimStrategy()))

                assertThat(ran).containsExactly("a0", "b0", "c0", "a1", "c1")
            }

        @Test
        fun `runPending - lanes with different priorities - the higher tier runs out before the lower starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                repeat(2) { pendenz.enqueue(workType, Item("normal-$it")) { lane = "cycle-1" } }
                pendenz.enqueue(workType, Item("single"))
                repeat(2) {
                    pendenz.enqueue(workType, Item("urgent-$it")) {
                        lane = "payroll"
                        priority = 5
                    }
                }

                pendenz.runPending(WorkerOptions(parallelism = 1, claimStrategy = FairClaimStrategy()))

                assertThat(ran).startsWith("urgent-0", "urgent-1")
                assertThat(ran).hasSize(5)
            }

        @Test
        fun `runPending - several free permits - fills them round-robin from the lanes in one poll`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                repeat(3) { pendenz.enqueue(workType, Item("a$it")) { lane = "a" } }
                pendenz.enqueue(workType, Item("b0")) { lane = "b" }

                pendenz.runPending(WorkerOptions(parallelism = 4, claimStrategy = FairClaimStrategy()))

                assertThat(ran).containsExactly("a0", "b0", "a1", "a2")
            }
    }

    @Nested
    inner class EmptyVisits {
        /** A hundred due groups, none of which yields a task: a resource filled up or another worker came first. */
        private inner class EmptyGroups : ClaimContext<Long> {
            val visited = mutableListOf<String?>()

            override fun readDueGroups(): List<ClaimGroup> = (1..100).map { ClaimGroup(0, "work", "lane-$it") }

            override fun claimFromGroup(
                group: ClaimGroup,
                limit: Int,
            ): List<ClaimedTask<Long>> = emptyList<ClaimedTask<Long>>().also { visited += group.lane }

            override fun claimOldest(limit: Int): List<ClaimedTask<Long>> = emptyList()
        }

        @Test
        fun `claim - a hundred groups that all come back empty, three free permits - stops after three visits`() {
            val claims = EmptyGroups()

            FairClaimStrategy().claim(claims, ClaimRequest(mapOf("work" to 1), 3))

            assertThat(claims.visited).containsExactly("lane-1", "lane-2", "lane-3")
        }

        @Test
        fun `claim - poll stopped by empty visits - the next poll continues after the last group visited`() {
            // Arrange
            val strategy = FairClaimStrategy()
            val claims = EmptyGroups()
            strategy.claim(claims, ClaimRequest(mapOf("work" to 1), 3))
            claims.visited.clear()

            strategy.claim(claims, ClaimRequest(mapOf("work" to 1), 3))

            assertThat(claims.visited).containsExactly("lane-4", "lane-5", "lane-6")
        }
    }

    @Nested
    inner class Batches {
        @Test
        fun `worker - type declares a batch size of three - one poll takes three from each lane in turn`() =
            runBlocking<Unit> {
                // Arrange
                val bulkType = TaskType.withJsonPayload<Item>("bulk", claimBatchSize = 3)
                val claimedOrder = CopyOnWriteArrayList<Long>()
                val pendenz =
                    Pendenz.create {
                        store(store)
                        listener(
                            object : TaskListener<Long> {
                                override fun onClaimed(task: TaskContext<Long>) {
                                    claimedOrder += task.id
                                }
                            },
                        )
                        register(bulkType) { _, _ -> }
                    }
                val names = mutableMapOf<Long, String>()
                listOf("a", "b").forEach { lane ->
                    repeat(3) {
                        names[
                            pendenz.enqueue(
                                bulkType,
                                Item("$lane$it"),
                                EnqueueOptions(lane = lane),
                            ),
                        ] = "$lane$it"
                    }
                }

                // Act
                val options = WorkerOptions(parallelism = 6, pollInterval = Duration.ofMillis(10))
                val worker = pendenz.startWorker(this + Dispatchers.Default, options)

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(claimedOrder).hasSize(6) }
                worker.cancelAndJoin()
                assertThat(claimedOrder.map { names[it] }).containsExactly("a0", "a1", "a2", "b0", "b1", "b2")
            }

        @Test
        fun `claim - type with a batch size of three and two lanes - takes three per lane per visit`() =
            runBlocking<Unit> {
                // Arrange
                val bulkType = TaskType.withJsonPayload<Item>("bulk", claimBatchSize = 3)
                val pendenz = bulkPendenz(bulkType)
                listOf("a", "b").forEach { lane ->
                    repeat(4) {
                        pendenz.enqueue(
                            bulkType,
                            Item("$lane$it"),
                            EnqueueOptions(lane = lane),
                        )
                    }
                }

                val claimed = claim(FairClaimStrategy(), mapOf("bulk" to 3), limit = 8)

                assertThat(claimed).containsExactly("a0", "a1", "a2", "b0", "b1", "b2", "a3", "b3")
            }

        @Test
        fun `claim - batch larger than the free permits - takes only what fits, the next poll moves on`() =
            runBlocking<Unit> {
                // Arrange
                val bulkType = TaskType.withJsonPayload<Item>("bulk", claimBatchSize = 10)
                val pendenz = bulkPendenz(bulkType)
                repeat(3) { pendenz.enqueue(bulkType, Item("a$it")) { lane = "a" } }
                repeat(3) { pendenz.enqueue(bulkType, Item("b$it")) { lane = "b" } }
                val strategy = FairClaimStrategy()

                // Act
                val first = claim(strategy, mapOf("bulk" to 10), limit = 2)
                val second = claim(strategy, mapOf("bulk" to 10), limit = 2)

                // Assert: two from one lane, then two from the other
                assertThat(first).containsExactly("a0", "a1")
                assertThat(second).containsExactly("b0", "b1")
            }

        @Test
        fun `claim - batch of three, five free permits and two lanes of three - takes five`() =
            runBlocking<Unit> {
                // Arrange
                val bulkType = TaskType.withJsonPayload<Item>("bulk", claimBatchSize = 3)
                val pendenz = bulkPendenz(bulkType)
                repeat(3) { pendenz.enqueue(bulkType, Item("a$it")) { lane = "a" } }
                repeat(3) { pendenz.enqueue(bulkType, Item("b$it")) { lane = "b" } }

                val claimed = claim(FairClaimStrategy(), mapOf("bulk" to 3), limit = 5)

                assertThat(claimed).containsExactly("a0", "a1", "a2", "b0", "b1")
            }

        private fun bulkPendenz(bulkType: TaskType<Item>): Pendenz<Long> =
            Pendenz
                .create {
                    store(store)
                    clock(clock)
                    register(bulkType) { _, item -> ran += item.name }
                }.also { ran.clear() }

        /** Claims through the strategy and returns the item names, decoded from the JSON payload column. */
        private suspend fun claim(
            strategy: ClaimStrategy,
            types: Map<String, Int>,
            limit: Int,
        ): List<String> =
            store
                .runInTransaction { transaction ->
                    val claims =
                        PollClaimContext(
                            store,
                            transaction,
                            types.keys,
                            "w1",
                            clock.now,
                            clock.now.plusSeconds(60),
                            PollResourceState(null, emptyList()),
                        )
                    strategy.claim(claims, ClaimRequest(types, limit))
                }.map { Json.decodeFromString(Item.serializer(), it.payload["payload"] as String).name }
    }

    @Nested
    inner class Fifo {
        @Test
        fun `runPending - a cycle of fifty tasks then one single task - the single task runs last`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                repeat(50) { pendenz.enqueue(workType, Item("cycle-$it")) { lane = "cycle-1" } }
                pendenz.enqueue(workType, Item("single"))

                pendenz.runPending(WorkerOptions(parallelism = 1, claimStrategy = FifoClaimStrategy))

                assertThat(ran.indexOf("single")).isEqualTo(50)
            }

        @Test
        fun `runPending - a later task with higher priority - still runs first`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.enqueue(workType, Item("normal"))
                pendenz.enqueue(workType, Item("urgent")) { priority = 1 }

                pendenz.runPending(WorkerOptions(parallelism = 1, claimStrategy = FifoClaimStrategy))

                assertThat(ran).containsExactly("urgent", "normal")
            }
    }

    private fun pendenz(): Pendenz<Long> =
        Pendenz
            .create {
                inMemory()
                clock(clock)
                register(workType) { _, item -> ran += item.name }
            }.also { ran.clear() }
}
