package io.github.pendenzlib.store

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskStatusTransitionUtils
import io.github.pendenzlib.connection.TransactionTimeLimit
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.testing.StoreContract
import io.github.pendenzlib.testing.claim
import io.github.pendenzlib.testing.claimFromGroup
import io.github.pendenzlib.testing.guest
import io.github.pendenzlib.testing.lockDueIdsAndPromote
import io.github.pendenzlib.testing.lockTasksWithExpiredLock
import io.github.pendenzlib.testing.readDueGroups
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * The contract every [TaskStore] fulfils, run once per implementation.
 * Subclasses provide a fresh, empty store with `bigint` ids per test.
 */
abstract class TaskStoreContractTest : StoreContract() {
    protected abstract fun createArchiveTable(): String

    protected abstract fun archivedCount(archiveTable: String): Long

    /**
     * Every operation an operator or a cycle performs, on a
     * task in every status: the status stays or takes a legal transition
     * (ADR 0002, ADR 0031). The run time lies ahead, so a restart and a
     * release take their different ways.
     */
    @ParameterizedTest(name = "{0} on {1}")
    @MethodSource("everyOperationOnEveryStatus")
    fun `operator operation - task in any status - stays or moves along a legal transition`(
        operation: Operation,
        status: TaskStatus,
    ) = runBlocking<Unit> {
        // Arrange
        val cycles = store.cycles!!
        val pendenz = Pendenz.create { store(store).clock(Clock.fixed(t0, ZoneOffset.UTC)) }
        val cycle =
            store.runInTransaction {
                cycles.insertCycle(
                    it,
                    NewCycle.started(null, "invoice", "October", t0, "ops"),
                )
            }
        val lane = CycleLaneCodec.encode(cycle)
        val id =
            store.runInTransaction {
                store
                    .insert(
                        it,
                        pending("invoice", "Ada", runAt = t1, status).inLane(lane),
                    ).id
            }
        store.runInTransaction { transaction ->
            if (operation == Operation.RESUME_CYCLE) {
                cycles.updateCycleStatus(transaction, cycle, setOf(CycleStatus.ACTIVE), CycleStatus.PAUSED, t0)
            }
        }

        // Act
        pendenz.perform(operation, id, cycle)

        // Assert
        val after = store.runInTransaction { store.find(it, id) }!!.status
        if (after != status) {
            assertThat(TaskStatusTransitionUtils.isAllowed(status, after))
                .describedAs("%s took %s -> %s", operation, status, after)
                .isTrue()
        }
    }

    private suspend fun Pendenz<Long>.perform(
        operation: Operation,
        id: Long,
        cycle: Long,
    ) {
        when (operation) {
            Operation.RESTART -> restart(id)
            Operation.COMPLETE -> complete(id)
            Operation.HOLD -> hold(id, "held for ticket #123")
            Operation.CANCEL -> cancel(id)
            Operation.RESUME -> resume(id, "grace")
            Operation.CANCEL_WITH_REASON -> cancel(id, "not this month", "grace")
            Operation.PAUSE_CYCLE -> cycles.pause(cycle)
            Operation.RESUME_CYCLE -> cycles.resume(cycle)
            Operation.CANCEL_CYCLE -> cycles.cancel(cycle)
            Operation.RESUME_HELD -> cycles.resumeHeldTasks(cycle, HELD_REASON, "grace")
        }
    }

    enum class Operation {
        RESTART,
        COMPLETE,
        HOLD,
        CANCEL,
        RESUME,
        CANCEL_WITH_REASON,
        PAUSE_CYCLE,
        RESUME_CYCLE,
        CANCEL_CYCLE,
        RESUME_HELD,
    }

    @Nested
    inner class Insert {
        @Test
        fun `insert - no id given - returns a generated id and find reads the row back`() =
            runBlocking<Unit> {
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.id).isEqualTo(id)
                assertThat(record.type).isEqualTo("greet")
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.payload["payload"].toString().normalised()).isEqualTo("""{"name":"Ada"}""")
                assertThat(record.attempts).isZero()
                assertThat(record.version).isZero()
                assertThat(record.createdAt).isEqualTo(t0)
            }

        @Test
        fun `insert - creator given - find and claim both carry it`() =
            runBlocking<Unit> {
                // Arrange
                val byAgent =
                    NewTask<Long>(null, "greet", json("{}"), t0, TaskStatus.PENDING, t0, createdBy = "triage-agent")

                val id = store.runInTransaction { store.insert(it, byAgent).id }

                // Assert
                assertThat(store.runInTransaction { store.find(it, id) }!!.createdBy).isEqualTo("triage-agent")
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                assertThat(claimed.createdBy).isEqualTo("triage-agent")
            }

        @Test
        fun `find - unknown id - returns null`() =
            runBlocking<Unit> {
                val record = store.runInTransaction { store.find(it, 404L) }

                assertThat(record).isNull()
            }
    }

    @Nested
    inner class TimeLimit {
        @Test
        fun `runInTransaction - time limit in the context - stores the task, a read with a limit finds it`() =
            runBlocking<Unit> {
                val limit = TransactionTimeLimit(Duration.ofSeconds(20))

                val id =
                    withContext(limit) { store.runInTransaction { store.insert(it, pending("invoice", "Ada")).id } }

                assertThat(withContext(limit) { store.runInReadTransaction { store.find(it, id) } }).isNotNull()
            }
    }

    @Nested
    inner class IdempotencyKey {
        @Test
        fun `insert - key already used for the type - inserts nothing, returns the existing id as not new`() =
            runBlocking<Unit> {
                // Arrange
                val first = pending("greet", "Ada").withKey("ticket-4711")
                val existing = store.runInTransaction { store.insert(it, first) }

                val repeat = pending("greet", "Bob").withKey("ticket-4711")
                val returned = store.runInTransaction { store.insert(it, repeat) }

                // Assert
                assertThat(existing.isNew).isTrue()
                assertThat(returned.id).isEqualTo(existing.id)
                assertThat(returned.isNew).isFalse()
                val record = store.runInTransaction { store.find(it, existing.id) }!!
                assertThat(record.payload["payload"].toString()).contains("Ada")
                assertThat(record.idempotencyKey).isEqualTo("ticket-4711")
            }

        @Test
        fun `insert - same key for another type - inserts a second task`() =
            runBlocking<Unit> {
                // Arrange
                val mail = store.runInTransaction { store.insert(it, pending("mail", "Ada").withKey("ticket-4711")).id }

                val credit =
                    store.runInTransaction {
                        store
                            .insert(
                                it,
                                pending("credit", "Ada").withKey("ticket-4711"),
                            ).id
                    }

                assertThat(credit).isNotEqualTo(mail)
            }

        @Test
        fun `insert - two waiting tasks of two types under one key, replacing one - changes that type's task alone`() =
            runBlocking<Unit> {
                // Arrange
                val later = t1.plusSeconds(60)
                val (greeting, reminder) =
                    store.runInTransaction { transaction ->
                        listOf("greet", "remind").map { type ->
                            store.insert(transaction, pending(type, "Ada", t1, TaskStatus.SCHEDULED).withKey("t-1")).id
                        }
                    }

                val returned =
                    store.runInTransaction { store.insert(it, replacing("remind", "Bob", later).withKey("t-1")) }

                // Assert
                assertThat(returned.id).isEqualTo(reminder)
                val runTimes =
                    store.runInTransaction { transaction ->
                        listOf(greeting, reminder).map { store.find(transaction, it)!!.runAt }
                    }
                assertThat(runTimes).containsExactly(t1, later)
            }

        @Test
        fun `insert - two tasks of two types under one key, the key used again - the id of the type's own task`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada").withKey("t-1")) }
                val reminder = store.runInTransaction { store.insert(it, pending("remind", "Ada").withKey("t-1")).id }

                val returned = store.runInTransaction { store.insert(it, pending("remind", "Bob").withKey("t-1")) }

                assertThat(returned.id).isEqualTo(reminder)
            }

        @Test
        fun `insert - no key twice - inserts two tasks`() =
            runBlocking<Unit> {
                val first = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }

                val second = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }

                assertThat(second).isNotEqualTo(first)
            }

        @ParameterizedTest(name = "{0}")
        @EnumSource(TaskStatus::class)
        fun `insert - key taken, replacing - replaces the row only while PENDING or SCHEDULED`(status: TaskStatus) =
            runBlocking<Unit> {
                // Arrange
                val first =
                    store.runInTransaction {
                        store.insert(
                            it,
                            pending("greet", "Ada", t1, status).withKey("t-1"),
                        )
                    }
                val repeat = replacing("greet", "Bob", runAt = t1.plusSeconds(60)).withKey("t-1")

                val returned = store.runInTransaction { store.insert(it, repeat) }

                // Assert
                val waiting = status == TaskStatus.PENDING || status == TaskStatus.SCHEDULED
                val record = store.runInTransaction { store.find(it, first.id) }!!
                assertThat(returned.id).isEqualTo(first.id)
                assertThat(returned.isNew).isFalse()
                assertThat(returned.isReplacement).describedAs("replaced from %s", status).isEqualTo(waiting)
                assertThat(record.payload["payload"].toString())
                    .describedAs("payload after a repeat on %s", status)
                    .contains(if (waiting) "Bob" else "Ada")
                assertThat(record.status).isEqualTo(if (waiting) TaskStatus.SCHEDULED else status)
                assertThat(
                    record.version,
                ).describedAs("version after a repeat on %s", status).isEqualTo(if (waiting) 1 else 0)
            }

        @Test
        fun `insert - key taken, replacing a waiting row - takes the new values and keeps id, creation and creator`() =
            runBlocking<Unit> {
                // Arrange
                val first =
                    NewTask<Long>(
                        null,
                        "greet",
                        json("""{"name":"Ada"}"""),
                        t0,
                        TaskStatus.PENDING,
                        t0,
                        idempotencyKey = "t-1",
                        createdBy = "shop",
                        correlationId = "order-17",
                    )
                val id = store.runInTransaction { store.insert(it, first) }.id
                val repeat =
                    NewTask<Long>(
                        null,
                        "greet",
                        json("""{"name":"Bob"}"""),
                        t1,
                        TaskStatus.SCHEDULED,
                        t1,
                        idempotencyKey = "t-1",
                        createdBy = "admin",
                        payloadVersion = 2,
                        lane = "tenant-7",
                        priority = 5,
                        resource = "mail-server",
                        preview = "greets Bob",
                        isReplacingWaiting = true,
                    )

                store.runInTransaction { store.insert(it, repeat) }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.runAt).isEqualTo(t1)
                assertThat(record.payloadVersion).isEqualTo(2)
                assertThat(record.lane).isEqualTo("tenant-7")
                assertThat(record.priority).isEqualTo(5)
                assertThat(record.resource).isEqualTo("mail-server")
                assertThat(record.preview).isEqualTo("greets Bob")
                assertThat(record.createdAt).isEqualTo(t0)
                assertThat(record.createdBy).isEqualTo("shop")
                assertThat(record.correlationId).isEqualTo("order-17")
            }

        @Test
        fun `insert - key taken, replacing a row that waits for its next attempt - keeps attempts and error`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada").withKey("t-1")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val retry = TaskRunOutcome.Retry(t0.plusSeconds(30), "downstream is down")
                store.runInTransaction { store.finish(it, id, claimed.version, retry, t0) }
                val repeat = replacing("greet", "Bob", runAt = t1).withKey("t-1")

                val inserted = store.runInTransaction { store.insert(it, repeat) }

                // Assert
                assertThat(inserted.id).isEqualTo(id)
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.payload["payload"].toString()).contains("Bob")
                assertThat(record.runAt).isEqualTo(t1)
                assertThat(record.attempts).isEqualTo(1)
                assertThat(record.lastError).isEqualTo("downstream is down")
            }

        @Test
        fun `insert - key taken, replacing a resumed row with a held one - ON_HOLD, nobody resumed it`() =
            runBlocking<Unit> {
                // Arrange
                val id =
                    store
                        .runInTransaction {
                            store.insert(it, pending("greet", "Ada", t1, TaskStatus.ON_HOLD).withKey("t-1"))
                        }.id
                store.runInTransaction { store.resume(it, id, "ops@example.com", t0) }
                val repeat = replacing("greet", "Bob", runAt = t1, status = TaskStatus.ON_HOLD).withKey("t-1")

                store.runInTransaction { store.insert(it, repeat) }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo(HELD_REASON)
                assertThat(record.resumedBy).isNull()
                assertThat(record.resumedAt).isNull()
            }
    }

    @Nested
    inner class InsertAll {
        @Test
        fun `insertAll - three new tasks - returns new ids ascending in list order and stores each`() =
            runBlocking<Unit> {
                val inserted =
                    store.runInTransaction {
                        store.insertAll(
                            it,
                            listOf(pending("greet", "Ada"), pending("greet", "Bob"), pending("mail", "Cy")),
                        )
                    }

                // Assert
                assertThat(inserted).allMatch { it.isNew }
                assertThat(inserted.map { it.id }).isSorted().doesNotHaveDuplicates()
                val payloads =
                    store.runInTransaction { transaction ->
                        inserted.map {
                            store
                                .find(transaction, it.id)!!
                                .payload["payload"]
                                .toString()
                                .normalised()
                        }
                    }
                assertThat(payloads).containsExactly("""{"name":"Ada"}""", """{"name":"Bob"}""", """{"name":"Cy"}""")
            }

        @Test
        fun `insertAll - keys taken, repeated, mixed with keyless and other types - matches every id to its task`() =
            runBlocking<Unit> {
                // Arrange
                val existing = store.runInTransaction { store.insert(it, pending("greet", "Ada").withKey("t-1")) }.id
                val tasks =
                    listOf(
                        pending("greet", "Ada again").withKey("t-1"),
                        pending("mail", "Ada").withKey("t-1"),
                        pending("greet", "Bob"),
                        pending("greet", "Cy").withKey("t-2"),
                        pending("greet", "Cy again").withKey("t-2"),
                        pending("greet", "Dee"),
                    )

                val inserted = store.runInTransaction { store.insertAll(it, tasks) }

                // Assert
                assertThat(inserted.map { it.isNew }).containsExactly(false, true, true, true, false, true)
                assertThat(inserted[0].id).isEqualTo(existing)
                assertThat(inserted[4].id).isEqualTo(inserted[3].id)
                val stored = store.runInTransaction { transaction -> inserted.map { store.find(transaction, it.id)!! } }
                stored.forEachIndexed { i, record ->
                    assertThat(record.type).describedAs("type of task %d", i).isEqualTo(tasks[i].type)
                    assertThat(
                        record.idempotencyKey,
                    ).describedAs("key of task %d", i).isEqualTo(tasks[i].idempotencyKey)
                }
                assertThat(stored[3].payload["payload"].toString()).contains("Cy").doesNotContain("again")
                assertThat(stored[5].payload["payload"].toString()).contains("Dee")
            }

        @Test
        fun `insertAll - key repeated in the list, replacing - the later task replaces the earlier one`() =
            runBlocking<Unit> {
                // Arrange
                val tasks =
                    listOf(
                        replacing("greet", "Ada", runAt = t1).withKey("t-1"),
                        replacing("greet", "Bob", runAt = t1.plusSeconds(60)).withKey("t-1"),
                    )

                val inserted = store.runInTransaction { store.insertAll(it, tasks) }

                // Assert
                assertThat(inserted.map { it.id }.distinct()).hasSize(1)
                assertThat(inserted.map { it.isNew }).containsExactly(true, false)
                assertThat(inserted[1].isReplacement).isTrue()
                val record = store.runInTransaction { store.find(it, inserted[0].id) }!!
                assertThat(record.payload["payload"].toString()).contains("Bob")
                assertThat(record.runAt).isEqualTo(t1.plusSeconds(60))
            }

        @Test
        fun `insertAll - empty list - returns an empty list`() =
            runBlocking<Unit> {
                val inserted = store.runInTransaction { store.insertAll(it, emptyList()) }

                assertThat(inserted).isEmpty()
            }
    }

    @Nested
    inner class Claim {
        @Test
        fun `claim - task created at t0, due a minute later - carries its creation time beside the due time`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada", runAt = t0.plusSeconds(60))) }

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t1) }.single()

                // Assert
                assertThat(claimed.createdAt).isEqualTo(t0)
                assertThat(claimed.runAt).isEqualTo(t0.plusSeconds(60))
            }

        @Test
        fun `claim - two pending tasks and limit 1 - claims the one due first as RUNNING, locked until the deadline`() =
            runBlocking<Unit> {
                // Arrange
                val later =
                    store.runInTransaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Bob", runAt = t0.plusSeconds(1)),
                            ).id
                    }
                val earlier = store.runInTransaction { store.insert(it, pending("greet", "Ada", runAt = t0)).id }

                val claimed =
                    store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0.plusSeconds(5), t1) }

                // Assert
                assertThat(claimed.map { it.id }).containsExactly(earlier)
                assertThat(claimed.single().attempt).isEqualTo(1)
                val record = store.runInTransaction { store.find(it, earlier) }!!
                assertThat(record.status).isEqualTo(TaskStatus.RUNNING)
                assertThat(record.lockedBy).isEqualTo("w1")
                assertThat(record.lockedUntil).isEqualTo(t1)
                assertThat(record.version).isEqualTo(claimed.single().version)
                assertThat(record.version).isEqualTo(1)
                assertThat(store.runInTransaction { store.find(it, later) }!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `claim - task of a type the worker does not handle - is left PENDING`() =
            runBlocking<Unit> {
                val id = store.runInTransaction { store.insert(it, pending("other", "Ada")).id }

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 10, t0) }

                // Assert
                assertThat(claimed).isEmpty()
                assertThat(store.runInTransaction { store.find(it, id) }!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `claim - pending task not yet due - is left alone`() =
            runBlocking<Unit> {
                store.runInTransaction { store.insert(it, pending("greet", "Ada", runAt = t0.plusSeconds(60))).id }

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 10, t0) }

                assertThat(claimed).isEmpty()
            }

        @Test
        fun `claim - task due 90 seconds before the claim - returns its due time and the claim time`() =
            runBlocking<Unit> {
                store.runInTransaction { store.insert(it, pending("greet", "Ada", runAt = t0)).id }

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t1) }.single()

                // Assert
                assertThat(claimed.runAt).isEqualTo(t0)
                assertThat(claimed.claimedAt).isEqualTo(t1)
            }
    }

    @Nested
    inner class Lanes {
        @Test
        fun `readDueGroups - two lanes, two priorities, another type - each group once, highest priority first`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada").inLane("cycle-1")).id }
                store.runInTransaction { store.insert(it, pending("greet", "Bob").inLane("cycle-1")).id }
                store.runInTransaction { store.insert(it, pending("greet", "Cleo")).id }
                store.runInTransaction { store.insert(it, pending("greet", "Dan").inLane("cycle-2", priority = 5)).id }
                store.runInTransaction { store.insert(it, pending("other", "Eve")).id }
                store.runInTransaction { store.insert(it, pending("greet", "Fay", runAt = t0.plusSeconds(60))).id }

                val groups = store.runInTransaction { store.readDueGroups(it, setOf("greet"), t0) }

                // Assert
                assertThat(groups).containsExactly(
                    ClaimGroup(5, "greet", "cycle-2"),
                    ClaimGroup(0, "greet", "cycle-1"),
                    ClaimGroup(0, "greet", null),
                )
            }

        @Test
        fun `readDueGroups - two types, lanes and singles, two priorities - each group once, in order`() =
            runBlocking<Unit> {
                // Arrange
                val lanes = listOf("tenant-a", "tenant-b", null)
                val tasks =
                    listOf(0, 5).flatMap { priority ->
                        lanes.flatMap { lane ->
                            listOf("remind", "greet", "greet").map { pending(it, "Ada").inLane(lane, priority) }
                        }
                    }
                store.runInTransaction { store.insertAll(it, tasks) }

                val groups = store.runInTransaction { store.readDueGroups(it, listOf("remind", "greet"), t0) }

                val expected =
                    listOf(5, 0).flatMap { priority ->
                        listOf("greet", "remind").flatMap { type -> lanes.map { ClaimGroup(priority, type, it) } }
                    }
                assertThat(groups).containsExactlyElementsOf(expected)
            }

        @Test
        fun `readDueGroups - groups whose only task is not due yet - left out, those behind are listed`() =
            runBlocking<Unit> {
                // Arrange
                val later = t0.plusSeconds(60)
                val tasks =
                    listOf(
                        pending("greet", "Ada", runAt = later).inLane("tenant-a"),
                        pending("greet", "Bob").inLane("tenant-b"),
                        pending("greet", "Cleo", runAt = later),
                        pending("greet", "Dan").inLane(null, priority = 5),
                    )
                store.runInTransaction { store.insertAll(it, tasks) }

                val groups = store.runInTransaction { store.readDueGroups(it, setOf("greet"), t0) }

                assertThat(groups).containsExactly(ClaimGroup(5, "greet", null), ClaimGroup(0, "greet", "tenant-b"))
            }

        @ParameterizedTest
        @ValueSource(ints = [250, 251])
        fun `readDueGroups - as many lanes as are walked, and one more - every lane in order`(laneCount: Int) =
            runBlocking<Unit> {
                // Arrange
                val lanes = (1..laneCount).map { "tenant-%03d".format(it) }
                store.runInTransaction { transaction ->
                    store.insertAll(transaction, lanes.map { pending("greet", "Ada").inLane(it) })
                }

                val groups = store.runInTransaction { store.readDueGroups(it, setOf("greet"), t0) }

                assertThat(groups).containsExactlyElementsOf(lanes.map { ClaimGroup(0, "greet", it) })
            }

        @Test
        fun `claimFromGroup - two tasks in the lane and one outside - takes the lane's oldest only`() =
            runBlocking<Unit> {
                // Arrange
                val single = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val first = store.runInTransaction { store.insert(it, pending("greet", "Bob").inLane("cycle-1")).id }
                store.runInTransaction { store.insert(it, pending("greet", "Cleo").inLane("cycle-1")).id }

                val claimed =
                    store.runInTransaction {
                        store.claimFromGroup(
                            it,
                            "w1",
                            ClaimGroup(0, "greet", "cycle-1"),
                            1,
                            t0,
                        )
                    }

                // Assert
                assertThat(claimed.map { it.id }).containsExactly(first)
                assertThat(claimed.single().lane).isEqualTo("cycle-1")
                assertThat(store.runInTransaction { store.find(it, single) }!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `claimFromGroup - older tasks of another lane, priority and type - takes the task of the group alone`() =
            runBlocking<Unit> {
                // Arrange
                val member =
                    store.runInTransaction { transaction ->
                        store.insertAll(
                            transaction,
                            listOf(
                                pending("greet", "Ada").inLane("tenant-b", priority = 5),
                                pending("greet", "Bob").inLane("tenant-a", priority = 1),
                                pending("greet", "Cleo").inLane(null, priority = 5),
                                pending("remind", "Dan").inLane("tenant-a", priority = 5),
                            ),
                        )
                        store.insert(transaction, pending("greet", "Eve", t1).inLane("tenant-a", priority = 5)).id
                    }

                val claimed =
                    store.runInTransaction {
                        store.claimFromGroup(it, "w1", ClaimGroup(5, "greet", "tenant-a"), 10, t1)
                    }

                assertThat(claimed.map { it.id }).containsExactly(member)
            }

        @Test
        fun `claimFromGroup - group without a lane, older singles of another priority and type - left out`() =
            runBlocking<Unit> {
                // Arrange
                val member =
                    store.runInTransaction { transaction ->
                        store.insertAll(
                            transaction,
                            listOf(
                                pending("greet", "Ada").inLane(null, priority = 1),
                                pending("remind", "Bob").inLane(null, priority = 5),
                            ),
                        )
                        store.insert(transaction, pending("greet", "Cleo", t1).inLane(null, priority = 5)).id
                    }

                val claimed =
                    store.runInTransaction { store.claimFromGroup(it, "w1", ClaimGroup(5, "greet", null), 10, t1) }

                assertThat(claimed.map { it.id }).containsExactly(member)
            }

        @Test
        fun `claimFromGroup - the singles group - takes tasks without a lane only`() =
            runBlocking<Unit> {
                // Arrange
                val single = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                store.runInTransaction { store.insert(it, pending("greet", "Bob").inLane("cycle-1")).id }

                val claimed =
                    store.runInTransaction {
                        store.claimFromGroup(
                            it,
                            "w1",
                            ClaimGroup(0, "greet", null),
                            5,
                            t0,
                        )
                    }

                assertThat(claimed.map { it.id }).containsExactly(single)
            }

        @Test
        fun `claim - a later task with higher priority - comes first even in arrival order`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val urgent =
                    store.runInTransaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Bob").inLane(null, priority = 9),
                            ).id
                    }

                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }

                // Assert
                assertThat(claimed.map { it.id }).containsExactly(urgent)
                assertThat(store.runInTransaction { store.find(it, urgent) }!!.priority).isEqualTo(9)
            }
    }

    @Nested
    inner class Promotion {
        @Test
        fun `lockDueIds - two scheduled tasks whose run time passed - both, the longest due first`() =
            runBlocking<Unit> {
                // Arrange
                val later = insert(pending("greet", "Ada", t0.plusSeconds(30), TaskStatus.SCHEDULED))
                val earlier = insert(pending("greet", "Bob", t0.plusSeconds(10), TaskStatus.SCHEDULED))

                val ids = store.runInTransaction { store.lockDueIds(it, t0.plusSeconds(31), 10, emptyList()) }

                assertThat(ids).containsExactly(earlier, later)
            }

        @Test
        fun `lockDueIds - retry and deferral before their run time - returns none of them`() =
            runBlocking<Unit> {
                // Arrange
                retriedAndDeferred(runAt = t0.plusSeconds(30))

                val ids = store.runInTransaction { store.lockDueIds(it, t0.plusSeconds(29), 10, emptyList()) }

                assertThat(ids).isEmpty()
            }

        @Test
        fun `promote - retry and deferral whose run time has come - both PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val (retried, deferred) = retriedAndDeferred(runAt = t0.plusSeconds(30))
                val due = t0.plusSeconds(30)

                val changed =
                    store.runInTransaction {
                        store.promote(
                            it,
                            store.lockDueIds(it, due, 10, emptyList()),
                            due,
                        )
                    }

                // Assert
                assertThat(changed).isEqualTo(2)
                assertThat(statusOf(retried)).isEqualTo(TaskStatus.PENDING)
                assertThat(statusOf(deferred)).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `lockDueIds - task still ahead, pending task and succeeded task - returns none of them`() =
            runBlocking<Unit> {
                // Arrange
                insert(pending("greet", "Ada", runAt = t1, status = TaskStatus.SCHEDULED))
                insert(pending("greet", "Bob"))
                insert(pending("greet", "Cleo", status = TaskStatus.SUCCEEDED))

                val ids = store.runInTransaction { store.lockDueIds(it, t0.plusSeconds(1), 10, emptyList()) }

                assertThat(ids).isEmpty()
            }

        @Test
        fun `lockDueIds - three due and limit 2 - the two that are due longest`() =
            runBlocking<Unit> {
                // Arrange
                val third = insert(pending("greet", "Ada", runAt = t0.plusSeconds(3), status = TaskStatus.SCHEDULED))
                val first = insert(pending("greet", "Bob", runAt = t0.plusSeconds(1), status = TaskStatus.SCHEDULED))
                val second = insert(pending("greet", "Cleo", runAt = t0.plusSeconds(2), status = TaskStatus.SCHEDULED))

                val ids = store.runInTransaction { store.lockDueIds(it, t1, 2, emptyList()) }

                // Assert
                assertThat(ids).containsExactly(first, second)
                assertThat(ids).doesNotContain(third)
            }

        @Test
        fun `lockDueIds - the longest due id is to be left out - returns the ones after it up to the limit`() =
            runBlocking<Unit> {
                // Arrange
                val first = insert(pending("greet", "Ada", runAt = t0.plusSeconds(1), status = TaskStatus.SCHEDULED))
                val second = insert(pending("greet", "Bob", runAt = t0.plusSeconds(2), status = TaskStatus.SCHEDULED))
                val third = insert(pending("greet", "Cleo", runAt = t0.plusSeconds(3), status = TaskStatus.SCHEDULED))

                val ids = store.runInTransaction { store.lockDueIds(it, t1, 2, listOf(first)) }

                assertThat(ids).containsExactly(second, third)
            }

        @Test
        fun `promote - ids of two due scheduled tasks - both PENDING, returns 2`() =
            runBlocking<Unit> {
                // Arrange
                val first = insert(pending("greet", "Ada", status = TaskStatus.SCHEDULED))
                val second = insert(pending("greet", "Bob", status = TaskStatus.SCHEDULED))

                val changed = store.runInTransaction { store.promote(it, listOf(first, second), t0.plusSeconds(1)) }

                // Assert
                assertThat(changed).isEqualTo(2)
                assertThat(statusOf(first)).isEqualTo(TaskStatus.PENDING)
                assertThat(statusOf(second)).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `promote - a due task whose id is not given - stays SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                val given = insert(pending("greet", "Ada", status = TaskStatus.SCHEDULED))
                val other = insert(pending("greet", "Bob", status = TaskStatus.SCHEDULED))

                val changed = store.runInTransaction { store.promote(it, listOf(given), t0.plusSeconds(1)) }

                // Assert
                assertThat(changed).isEqualTo(1)
                assertThat(statusOf(other)).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `promote - ids of a task not due yet and of a succeeded one - leaves both alone, returns 0`() =
            runBlocking<Unit> {
                // Arrange
                val ahead = insert(pending("greet", "Ada", runAt = t1, status = TaskStatus.SCHEDULED))
                val done = insert(pending("greet", "Bob", status = TaskStatus.SUCCEEDED))

                val changed = store.runInTransaction { store.promote(it, listOf(ahead, done), t0.plusSeconds(1)) }

                // Assert
                assertThat(changed).isZero()
                assertThat(statusOf(ahead)).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(statusOf(done)).isEqualTo(TaskStatus.SUCCEEDED)
            }

        @Test
        fun `promote - the same id given twice - promotes the task once and returns 1`() =
            runBlocking<Unit> {
                // Arrange
                val id = insert(pending("greet", "Ada", status = TaskStatus.SCHEDULED))
                val before = store.runInTransaction { store.find(it, id) }!!.version

                val changed = store.runInTransaction { store.promote(it, listOf(id, id), t0.plusSeconds(1)) }

                // Assert
                assertThat(changed).isOne()
                assertThat(store.runInTransaction { store.find(it, id) }!!.version).isEqualTo(before + 1)
            }

        @Test
        fun `promote - a promoted task - its version is raised by one`() =
            runBlocking<Unit> {
                // Arrange
                val id = insert(pending("greet", "Ada", status = TaskStatus.SCHEDULED))
                val before = store.runInTransaction { store.find(it, id) }!!.version

                store.runInTransaction { store.promote(it, listOf(id), t0.plusSeconds(1)) }

                assertThat(store.runInTransaction { store.find(it, id) }!!.version).isEqualTo(before + 1)
            }
    }

    @Nested
    inner class ExpiredLocks {
        @Test
        fun `lockTasksWithExpiredLock - lock deadline passed - returns row, holder and deadline, still RUNNING`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                store.runInTransaction { store.claim(it, "dead-worker", setOf("greet"), 1, t0, t0.plusSeconds(60)) }

                val expired =
                    store.runInTransaction {
                        store.lockTasksWithExpiredLock(it, setOf("greet"), t0.plusSeconds(61), 10)
                    }

                // Assert
                val lock = expired.single()
                assertThat(lock.task.id).isEqualTo(id)
                assertThat(lock.task.attempt).isEqualTo(1)
                assertThat(lock.lockedBy).isEqualTo("dead-worker")
                assertThat(lock.lockedUntil).isEqualTo(t0.plusSeconds(60))
                assertThat(store.runInTransaction { store.find(it, id) }!!.status).isEqualTo(TaskStatus.RUNNING)
            }

        @Test
        fun `lockTasksWithExpiredLock - lock deadline still ahead - returns nothing`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0, t0.plusSeconds(60)) }

                val expired =
                    store.runInTransaction {
                        store.lockTasksWithExpiredLock(it, setOf("greet"), t0.plusSeconds(59), 10)
                    }

                assertThat(expired).isEmpty()
            }

        @Test
        fun `lockTasksWithExpiredLock - expired lock of a type not asked for - returns nothing`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("invoice", "Ada")).id }
                store.runInTransaction { store.claim(it, "dead-worker", setOf("invoice"), 1, t0, t0.plusSeconds(60)) }

                val expired =
                    store.runInTransaction {
                        store.lockTasksWithExpiredLock(it, setOf("greet"), t0.plusSeconds(61), 10)
                    }

                assertThat(expired).isEmpty()
            }

        @Test
        fun `lockTasksWithExpiredLock - three expired and limit 2 - returns the two whose deadline passed first`() =
            runBlocking<Unit> {
                // Arrange
                listOf("Ada", "Bob", "Cleo").forEach { name ->
                    store.runInTransaction { store.insert(it, pending("greet", name)).id }
                }
                listOf(30L, 10L, 20L).forEach { seconds ->
                    store.runInTransaction {
                        store.claim(
                            it,
                            "dead-worker",
                            setOf("greet"),
                            1,
                            t0,
                            t0.plusSeconds(seconds),
                        )
                    }
                }

                val expired =
                    store.runInTransaction { store.lockTasksWithExpiredLock(it, setOf("greet"), t0.plusSeconds(61), 2) }

                // Assert
                assertThat(expired.map { it.lockedUntil }).containsExactly(t0.plusSeconds(10), t0.plusSeconds(20))
            }

        @Test
        fun `lockTasksWithExpiredLock - longest expired id excluded - returns the next ones up to the limit`() =
            runBlocking<Unit> {
                // Arrange
                val ids = listOf("Ada", "Bob", "Cleo").map { name -> insert(pending("greet", name)) }
                listOf(10L, 20L, 30L).forEach { seconds ->
                    store.runInTransaction {
                        store.claim(
                            it,
                            "dead-worker",
                            setOf("greet"),
                            1,
                            t0,
                            t0.plusSeconds(seconds),
                        )
                    }
                }

                val expired =
                    store.runInTransaction {
                        store.lockTasksWithExpiredLock(
                            it,
                            setOf("greet"),
                            t0.plusSeconds(61),
                            2,
                            listOf(ids[0]),
                        )
                    }

                assertThat(expired.map { it.task.id }).containsExactly(ids[1], ids[2])
            }
    }

    @Nested
    inner class Heartbeat {
        @Test
        fun `extendLock - running task with matching version - moves the lock deadline on and returns true`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val alive =
                    store.runInTransaction {
                        store.extendLock(
                            it,
                            claimed.id,
                            claimed.version,
                            t0.plusSeconds(65),
                        )
                    }

                // Assert
                assertThat(alive).isTrue()
                assertThat(
                    store.runInTransaction { store.find(it, claimed.id) }!!.lockedUntil,
                ).isEqualTo(t0.plusSeconds(65))
            }

        @Test
        fun `extendLock - version moved on - returns false`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val alive = store.runInTransaction { store.extendLock(it, claimed.id, claimed.version + 1, t0) }

                assertThat(alive).isFalse()
            }
    }

    @Nested
    inner class CancelledWhileRunning {
        /** A task w1 claimed with a lock until [t1], then cancelled by an operator. */
        private suspend fun cancelledRunningTask(name: String = "Ada"): Long {
            val id = store.runInTransaction { store.insert(it, pending("greet", name)).id }
            store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0, lockedUntil = t1) }
            store.runInTransaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }
            return id
        }

        @Test
        fun `extendCancelledTaskLock - the worker that ran it - moves the lock on`() =
            runBlocking<Unit> {
                val id = cancelledRunningTask()

                val held = store.runInTransaction { store.extendCancelledTaskLock(it, id, "w1", t1.plusSeconds(60)) }

                // Assert
                assertThat(held).isTrue()
                assertThat(store.runInTransaction { store.find(it, id) }!!.lockedUntil).isEqualTo(t1.plusSeconds(60))
            }

        @Test
        fun `extendCancelledTaskLock - another worker, or a task not cancelled - returns false, lock unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val cancelled = cancelledRunningTask()
                val running = store.runInTransaction { store.insert(it, pending("greet", "Bob")).id }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0, lockedUntil = t1) }

                // Act
                val held =
                    store.runInTransaction { transaction ->
                        listOf(
                            store.extendCancelledTaskLock(transaction, cancelled, "w2", t1.plusSeconds(60)),
                            store.extendCancelledTaskLock(transaction, running, "w1", t1.plusSeconds(60)),
                        )
                    }

                // Assert
                assertThat(held).containsExactly(false, false)
                val locks =
                    store.runInTransaction { transaction ->
                        listOf(cancelled, running).map { store.find(transaction, it)!!.lockedUntil }
                    }
                assertThat(locks).containsExactly(t1, t1)
            }

        @Test
        fun `unlockCancelled - the worker that ran it - clears the lock, the task stays CANCELLED`() =
            runBlocking<Unit> {
                val id = cancelledRunningTask()

                val unlocked = store.runInTransaction { store.unlockCancelled(it, id, "w1") }

                // Assert
                assertThat(unlocked).isTrue()
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.lockedBy).isNull()
                assertThat(record.lockedUntil).isNull()
            }

        @Test
        fun `lockTasksWithExpiredLock - cancelled task whose lock has expired - returns nothing`() =
            runBlocking<Unit> {
                cancelledRunningTask()

                val expired =
                    store.runInTransaction { store.lockTasksWithExpiredLock(it, setOf("greet"), t1.plusSeconds(1), 10) }

                assertThat(expired).isEmpty()
            }

        @Test
        fun `unlockCancelled - two cancelled tasks, the second asked for by another worker - clears the first alone`() =
            runBlocking<Unit> {
                // Arrange
                val (first, second) = listOf(cancelledRunningTask("Ada"), cancelledRunningTask("Bob"))

                // Act
                val unlocked =
                    store.runInTransaction { transaction ->
                        listOf(
                            store.unlockCancelled(transaction, first, "w1"),
                            store.unlockCancelled(transaction, second, "w2"),
                        )
                    }

                // Assert
                assertThat(unlocked).containsExactly(true, false)
                val holders =
                    store.runInTransaction { transaction ->
                        listOf(first, second).map { store.find(transaction, it)!!.lockedBy }
                    }
                assertThat(holders).containsExactly(null, "w1")
            }

        @Test
        fun `unlockExpiredCancelled - running task whose lock has expired - keeps its lock`() =
            runBlocking<Unit> {
                // Arrange
                val running = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                store.runInTransaction { store.claim(it, "dead-worker", setOf("greet"), 1, t0, lockedUntil = t1) }

                val cleared = store.runInTransaction { store.unlockExpiredCancelled(it, t1.plusSeconds(1)) }

                // Assert
                assertThat(cleared).isZero()
                assertThat(store.runInTransaction { store.find(it, running) }!!.lockedBy).isEqualTo("dead-worker")
            }

        @Test
        fun `unlockExpiredCancelled - one lock expired, one still held - clears the expired one only`() =
            runBlocking<Unit> {
                // Arrange
                val expired = cancelledRunningTask("Ada")
                val held = cancelledRunningTask("Bob")
                store.runInTransaction { store.extendCancelledTaskLock(it, held, "w1", t1.plusSeconds(60)) }

                val cleared = store.runInTransaction { store.unlockExpiredCancelled(it, t1.plusSeconds(1)) }

                // Assert
                assertThat(cleared).isEqualTo(1)
                val locks =
                    store.runInTransaction { transaction ->
                        listOf(expired, held).map { id ->
                            store.find(transaction, id)!!.let {
                                it.lockedBy to
                                    it.lockedUntil
                            }
                        }
                    }
                assertThat(locks).containsExactly(null to null, "w1" to t1.plusSeconds(60))
            }
    }

    @Nested
    inner class Finish {
        @Test
        fun `finish - retry of a restarted task that had a result - result and finish time are cleared`() =
            runBlocking<Unit> {
                // Arrange: rejected with a result, restarted by an operator, claimed again
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val first = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val rejected = TaskRunOutcome.Rejected("""{"sentences":0}""", "empty")
                store.runInTransaction { store.finish(it, id, first.version, rejected, t0) }
                store.runInTransaction { store.move(it, id, setOf(TaskStatus.FAILED), TaskStatus.PENDING, null, t0) }
                val second = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                store.runInTransaction {
                    store.finish(
                        it,
                        id,
                        second.version,
                        TaskRunOutcome.Retry(t1, "mail server down"),
                        t0,
                    )
                }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.result).isNull()
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `finish - succeeded - SUCCEEDED without lock or error and a bumped version`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val applied =
                    store.runInTransaction {
                        store.finish(
                            it,
                            claimed.id,
                            claimed.version,
                            TaskRunOutcome.Succeeded(),
                            t1,
                        )
                    }

                // Assert
                assertThat(applied).isTrue()
                val record = store.runInTransaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(record.lockedBy).isNull()
                assertThat(record.lockedUntil).isNull()
                assertThat(record.lastError).isNull()
                assertThat(record.version).isEqualTo(claimed.version + 1)
                assertThat(record.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `finish - retry - SCHEDULED with the next run time and the error`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val outcome = TaskRunOutcome.Retry(t0.plusSeconds(30), "downstream is down")

                val applied = store.runInTransaction { store.finish(it, claimed.id, claimed.version, outcome, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.runInTransaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(t0.plusSeconds(30))
                assertThat(record.lastError).isEqualTo("downstream is down")
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `finish - deferred - SCHEDULED at the run time with the reason, the claim's attempt taken back`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val deferred = TaskRunOutcome.Deferred(t0.plusSeconds(3600), "quota used up")

                val applied = store.runInTransaction { store.finish(it, claimed.id, claimed.version, deferred, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.runInTransaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(t0.plusSeconds(3600))
                assertThat(record.statusReason).isEqualTo("quota used up")
                assertThat(record.attempts).isZero()
                assertThat(record.version).isEqualTo(claimed.version + 1)
                assertThat(record.lockedBy).isNull()
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `finish - handed over - ON_HOLD with the reason, unlocked, without a finish time`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val handedOver = TaskRunOutcome.HandedOver("lines do not add up")

                val applied = store.runInTransaction { store.finish(it, claimed.id, claimed.version, handedOver, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.runInTransaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("lines do not add up")
                assertThat(record.attempts).isOne()
                assertThat(record.lockedBy).isNull()
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `finish - failed - FAILED with the error and the run time untouched`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val failed = TaskRunOutcome.Failed("gave up")
                val applied = store.runInTransaction { store.finish(it, claimed.id, claimed.version, failed, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.runInTransaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.runAt).isEqualTo(t0)
                assertThat(record.lastError).isEqualTo("gave up")
                assertThat(record.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `finish - deferral of a restarted task that had a result - the result is cleared`() =
            runBlocking<Unit> {
                // Arrange: rejected with a result, restarted by an operator, claimed again
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val first = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val rejected = TaskRunOutcome.Rejected("""{"sentences":0}""", "empty")
                store.runInTransaction { store.finish(it, id, first.version, rejected, t0) }
                store.runInTransaction { store.move(it, id, setOf(TaskStatus.FAILED), TaskStatus.PENDING, null, t0) }
                val second = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                store.runInTransaction { store.finish(it, id, second.version, TaskRunOutcome.Deferred(t1, QUOTA), t0) }

                assertThat(store.runInTransaction { store.find(it, id) }!!.result).isNull()
            }

        @Test
        fun `finish - deferral with a version that moved on - returns false, the task stays RUNNING`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")) }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val deferred = TaskRunOutcome.Deferred(t1, QUOTA)

                val applied = store.runInTransaction { store.finish(it, claimed.id, claimed.version + 1, deferred, t0) }

                // Assert
                assertThat(applied).isFalse()
                assertThat(statusOf(claimed.id)).isEqualTo(TaskStatus.RUNNING)
            }

        @Test
        fun `finish - version moved on - returns false and leaves the row as it is`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val applied =
                    store.runInTransaction {
                        store.finish(
                            it,
                            claimed.id,
                            claimed.version + 1,
                            TaskRunOutcome.Succeeded(),
                            t1,
                        )
                    }

                // Assert
                assertThat(applied).isFalse()
                assertThat(store.runInTransaction { store.find(it, claimed.id) }!!.status).isEqualTo(TaskStatus.RUNNING)
            }
    }

    @Nested
    inner class Retention {
        @Test
        fun `deleteFinished - succeeded task older than the cut-off - is deleted, younger and open ones stay`() =
            runBlocking<Unit> {
                // Arrange
                val old = finished("greet", "Ada", at = t1)
                val young = finished("greet", "Bob", at = t1.plusSeconds(3600))
                val pending = store.runInTransaction { store.insert(it, pending("greet", "Dan")).id }

                val removed = store.runInTransaction { store.deleteFinished(it, "greet", t1.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(store.runInTransaction { store.find(it, old) }).isNull()
                assertThat(store.runInTransaction { store.find(it, young) }).isNotNull()
                assertThat(store.runInTransaction { store.find(it, pending) }).isNotNull()
            }

        @Test
        fun `deleteFinished - failed task older and younger than the cut-off - the older goes, the younger stays`() =
            runBlocking<Unit> {
                // Arrange: both fail at t1
                val failed = store.runInTransaction { store.insert(it, pending("greet", "Cleo")).id }
                claimAndFail(failed)
                val later = store.runInTransaction { store.insert(it, pending("greet", "Dan")).id }
                claimAndFail(later)

                val before = store.runInTransaction { store.deleteFinished(it, "greet", t1, 100) }
                val after = store.runInTransaction { store.deleteFinished(it, "greet", t1.plusSeconds(1), 100) }

                // Assert
                assertThat(before).isZero()
                assertThat(after).isEqualTo(2)
            }

        @Test
        fun `deleteFinished - cancelled by SQL without a finish time - expires by its creation time`() =
            runBlocking<Unit> {
                // Arrange: inserted CANCELLED as an SQL recipe might leave it, created at t0
                val cancelled = pending("greet", "Ada", status = TaskStatus.CANCELLED)
                val id = store.runInTransaction { store.insert(it, cancelled).id }

                val removed = store.runInTransaction { store.deleteFinished(it, "greet", t0.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(store.runInTransaction { store.find(it, id) }).isNull()
            }

        @Test
        fun `deleteFinished - no finish time, created after the cut-off - stays`() =
            runBlocking<Unit> {
                // Arrange
                val cancelled = pending("greet", "Ada", status = TaskStatus.CANCELLED)
                store.runInTransaction { store.insert(it, cancelled) }

                val removed = store.runInTransaction { store.deleteFinished(it, "greet", t0.minusSeconds(1), 100) }

                assertThat(removed).isZero()
            }

        @Test
        fun `deleteFinished - every finished status and a waiting task past the cut-off - the waiting one stays`() =
            runBlocking<Unit> {
                // Arrange
                val refused = store.runInTransaction { store.insert(it, pending("greet", "Bob")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                store.runInTransaction {
                    store.finish(
                        it,
                        refused,
                        claimed.version,
                        TaskRunOutcome.Rejected(null, "rude"),
                        t0,
                    )
                }
                val waiting = insertInEveryFinishedStatusAndHeld()

                val removed = store.runInTransaction { store.deleteFinished(it, "greet", t0.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isEqualTo(4)
                assertThat(
                    store.runInTransaction { store.search(it, TaskQuery()) }.map { it.id },
                ).containsExactly(waiting)
            }

        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
        fun `deleteFinished - one finished status asked - only its expired row goes`(status: TaskStatus) =
            runBlocking<Unit> {
                insertInEveryFinishedStatusAndHeld()

                val removed =
                    store.runInTransaction { store.deleteFinished(it, "greet", setOf(status), t0.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isEqualTo(1)
                val left = store.runInTransaction { store.search(it, TaskQuery()) }.map { it.status }
                assertThat(left).hasSize(3).doesNotContain(status)
            }

        @Test
        fun `archiveFinished - every finished status and a waiting task past the cut-off - the waiting one stays`() =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                val waiting = insertInEveryFinishedStatusAndHeld()

                val moved =
                    store.runInTransaction {
                        store.archiveFinished(
                            it,
                            "greet",
                            t0.plusSeconds(1),
                            100,
                            archive,
                        )
                    }

                // Assert
                assertThat(moved).isEqualTo(3)
                assertThat(archivedCount(archive)).isEqualTo(3)
                assertThat(
                    store.runInTransaction { store.search(it, TaskQuery()) }.map { it.id },
                ).containsExactly(waiting)
            }

        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
        fun `archiveFinished - one finished status asked - only its expired row moves`(status: TaskStatus) =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                insertInEveryFinishedStatusAndHeld()

                val moved =
                    store.runInTransaction {
                        store.archiveFinished(it, "greet", setOf(status), t0.plusSeconds(1), 100, archive)
                    }

                // Assert
                assertThat(moved).isEqualTo(1)
                val left = store.runInTransaction { store.search(it, TaskQuery()) }.map { it.status }
                assertThat(left).hasSize(3).doesNotContain(status)
            }

        @Test
        fun `deleteFinished - another task type - is left alone`() =
            runBlocking<Unit> {
                val other = finished("other", "Ada", at = t1)

                val removed = store.runInTransaction { store.deleteFinished(it, "greet", t1.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isZero()
                assertThat(store.runInTransaction { store.find(it, other) }).isNotNull()
            }

        @Test
        fun `deleteFinished - limit below the expired count - removes only that many`() =
            runBlocking<Unit> {
                repeat(3) { finished("greet", guest(it), at = t1) }

                val removed = store.runInTransaction { store.deleteFinished(it, "greet", t1.plusSeconds(1), 2) }

                assertThat(removed).isEqualTo(2)
            }

        @Test
        fun `deleteFinished - only SUCCEEDED asked - the expired success goes, the expired cancellation stays`() =
            runBlocking<Unit> {
                // Arrange
                val succeeded = finished("greet", "Ada", at = t1)
                val cancelled =
                    store.runInTransaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Bob", status = TaskStatus.CANCELLED),
                            ).id
                    }

                val removed =
                    store.runInTransaction {
                        store.deleteFinished(it, "greet", setOf(TaskStatus.SUCCEEDED), t1.plusSeconds(1), 100)
                    }

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(store.runInTransaction { store.find(it, succeeded) }).isNull()
                assertThat(store.runInTransaction { store.find(it, cancelled) }).isNotNull()
            }

        @Test
        fun `archiveFinished - only CANCELLED asked - the expired cancellation moves, the expired success stays`() =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                val succeeded = finished("greet", "Ada", at = t1)
                val cancelled =
                    store.runInTransaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Bob", status = TaskStatus.CANCELLED),
                            ).id
                    }

                val moved =
                    store.runInTransaction {
                        store.archiveFinished(it, "greet", setOf(TaskStatus.CANCELLED), t1.plusSeconds(1), 100, archive)
                    }

                // Assert
                assertThat(moved).isEqualTo(1)
                assertThat(store.runInTransaction { store.find(it, cancelled) }).isNull()
                assertThat(store.runInTransaction { store.find(it, succeeded) }).isNotNull()
                assertThat(archivedCount(archive)).isEqualTo(1)
            }

        @Test
        fun `archiveFinished - another type, a younger task and one without a finish time - moves none of them`() =
            runBlocking<Unit> {
                // Arrange: the task without a finish time was created at t0, after the cut-off
                val archive = createArchiveTable()
                finished("remind", "Ada", at = t0.minusSeconds(60))
                finished("greet", "Bob", at = t1)
                store.runInTransaction { store.insert(it, pending("greet", "Cleo", status = TaskStatus.CANCELLED)) }

                val moved =
                    store.runInTransaction { store.archiveFinished(it, "greet", t0.minusSeconds(1), 100, archive) }

                assertThat(moved).isZero()
            }

        @Test
        fun `archiveFinished - limit below the expired count - moves only that many`() =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                repeat(3) { finished("greet", guest(it), at = t1) }

                val moved =
                    store.runInTransaction { store.archiveFinished(it, "greet", t1.plusSeconds(1), 2, archive) }

                assertThat(moved).isEqualTo(2)
            }

        @Test
        fun `archiveFinished - expired task - is moved to the archive table with its columns`() =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                val id = finished("greet", "Ada", at = t1)

                val moved =
                    store.runInTransaction {
                        store.archiveFinished(
                            it,
                            "greet",
                            t1.plusSeconds(1),
                            100,
                            archive,
                        )
                    }

                // Assert
                assertThat(moved).isEqualTo(1)
                assertThat(store.runInTransaction { store.find(it, id) }).isNull()
                assertThat(archivedCount(archive)).isEqualTo(1)
            }

        /** One row per finished status and a held one, created at t0; the id of the held row. */
        private suspend fun insertInEveryFinishedStatusAndHeld(): Long =
            store.runInTransaction { transaction ->
                store.insert(transaction, pending("greet", "Ada", status = TaskStatus.SUCCEEDED))
                store.insert(transaction, pending("greet", "Cleo", status = TaskStatus.FAILED))
                store.insert(transaction, pending("greet", "Dan", status = TaskStatus.CANCELLED))
                store.insert(transaction, pending("greet", "Eve", status = TaskStatus.ON_HOLD)).id
            }

        private suspend fun finished(
            type: String,
            name: String,
            at: Instant,
        ): Long {
            val id = store.runInTransaction { store.insert(it, pending(type, name)).id }
            val claimed = store.runInTransaction { store.claim(it, "w1", setOf(type), 100, t0) }.single { it.id == id }
            store.runInTransaction { store.finish(it, id, claimed.version, TaskRunOutcome.Succeeded(), at) }
            return id
        }

        private suspend fun claimAndFail(id: Long) {
            val claimed =
                store
                    .runInTransaction {
                        store.claim(
                            it,
                            "w1",
                            setOf("greet"),
                            100,
                            t0,
                        )
                    }.single { it.id == id }
            store.runInTransaction { store.finish(it, id, claimed.version, TaskRunOutcome.Failed("broken"), t1) }
        }
    }

    @Nested
    inner class Results {
        @Test
        fun `finish - succeeded with a result and provenance - both are stored and read back`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val outcome = TaskRunOutcome.Succeeded("""{"score": 7}""", mapOf("model" to "m1"))

                val applied = store.runInTransaction { store.finish(it, claimed.id, claimed.version, outcome, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.runInTransaction { store.find(it, claimed.id) }!!
                assertThat(record.result!!.normalised()).isEqualTo("""{"score":7}""")
                assertThat(record.provenance).containsExactlyEntriesOf(mapOf("model" to "m1"))
            }

        @Test
        fun `finish - rejected - FAILED with result, reason and finish time`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val outcome = TaskRunOutcome.Rejected("""{"score": 500}""", "out of range")

                store.runInTransaction { store.finish(it, claimed.id, claimed.version, outcome, t1) }

                // Assert
                val record = store.runInTransaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.result!!.normalised()).isEqualTo("""{"score":500}""")
                assertThat(record.statusReason).isEqualTo("out of range")
                assertThat(record.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `insert - preview given - find reads it back`() =
            runBlocking<Unit> {
                val task = NewTask<Long>(null, "greet", json("{}"), t0, TaskStatus.PENDING, t0, preview = "Greet Ada")

                val id = store.runInTransaction { store.insert(it, task).id }

                assertThat(store.runInTransaction { store.find(it, id) }!!.preview).isEqualTo("Greet Ada")
            }
    }

    @Nested
    inner class Release {
        @Test
        fun `release - running task - PENDING without lock, attempts kept`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val released = store.runInTransaction { store.releaseClaim(it, claimed.id, claimed.version) }

                // Assert
                assertThat(released).isTrue()
                val record = store.runInTransaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.lockedBy).isNull()
                assertThat(record.attempts).isEqualTo(1)
            }

        @Test
        fun `release - version moved on - returns false and the row stays as it is`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val released = store.runInTransaction { store.releaseClaim(it, claimed.id, claimed.version + 1) }

                // Assert
                assertThat(released).isFalse()
                assertThat(store.runInTransaction { store.find(it, claimed.id) }!!.status).isEqualTo(TaskStatus.RUNNING)
            }
    }

    @Nested
    inner class ReadPayload {
        private suspend fun claimOne(): ClaimedTask<Long> {
            insert(pending("greet", "Ada"))
            return store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
        }

        @Test
        fun `claim - small payload - comes with the claim`() =
            runBlocking<Unit> {
                val claimed = claimOne()

                // Assert
                assertThat(claimed.isPayloadLeftOut).isFalse()
                assertThat(claimed.payload["payload"].toString().normalised()).isEqualTo("""{"name":"Ada"}""")
            }

        @Test
        fun `readPayload - running task with the version of the claim - returns what was enqueued`() =
            runBlocking<Unit> {
                // Arrange
                val claimed = claimOne()

                val payload = store.runInTransaction { store.readPayload(it, claimed.id, claimed.version) }

                assertThat(payload?.get("payload").toString().normalised()).isEqualTo("""{"name":"Ada"}""")
            }

        @Test
        fun `readPayload - another version - returns null`() =
            runBlocking<Unit> {
                // Arrange
                val claimed = claimOne()

                val payload = store.runInTransaction { store.readPayload(it, claimed.id, claimed.version + 1) }

                assertThat(payload).isNull()
            }

        @Test
        fun `readPayload - task cancelled since the claim - returns null`() =
            runBlocking<Unit> {
                // Arrange
                val claimed = claimOne()
                Pendenz.create { store(store).clock(Clock.fixed(t0, ZoneOffset.UTC)) }.cancel(claimed.id)

                val payload = store.runInTransaction { store.readPayload(it, claimed.id, claimed.version) }

                assertThat(payload).isNull()
            }
    }

    @Nested
    inner class Search {
        @Test
        fun `search - no filter - every task, newest first`() =
            runBlocking<Unit> {
                // Arrange
                val older = store.runInTransaction { store.insert(it, task("greet", createdAt = t0)).id }
                val newer = store.runInTransaction { store.insert(it, task("remind", createdAt = t1)).id }

                val found = store.runInTransaction { store.search(it, TaskQuery()) }

                assertThat(found.map { it.id }).containsExactly(newer, older)
            }

        @Test
        fun `search - no filter, the older task inserted last - newest by creation first, not by id`() =
            runBlocking<Unit> {
                // Arrange
                val newer = store.runInTransaction { store.insert(it, task("greet", createdAt = t1)).id }
                val older = store.runInTransaction { store.insert(it, task("greet", createdAt = t0)).id }

                val found = store.runInTransaction { store.search(it, TaskQuery()) }

                assertThat(found.map { it.id }).containsExactly(newer, older)
            }

        @Test
        fun `search - creator, type, status and correlation - only the task matching all four`() =
            runBlocking<Unit> {
                // Arrange
                val match =
                    store.runInTransaction {
                        store.insert(it, task("greet", createdBy = "ticket-agent", correlationId = "ticket-4711")).id
                    }
                store.runInTransaction {
                    store.insert(it, task("greet", createdBy = "billing-clerk", correlationId = "ticket-4711")).id
                    store.insert(it, task("remind", createdBy = "ticket-agent", correlationId = "ticket-4711")).id
                    store
                        .insert(
                            it,
                            task("greet", TaskStatus.SCHEDULED, "ticket-agent", correlationId = "ticket-4711"),
                        ).id
                    store.insert(it, task("greet", createdBy = "ticket-agent", correlationId = "ticket-0815")).id
                }
                val query =
                    TaskQuery(
                        createdBy = "ticket-agent",
                        types = setOf("greet"),
                        statuses = setOf(TaskStatus.PENDING, TaskStatus.ON_HOLD),
                        correlationId = "ticket-4711",
                    )

                val found = store.runInTransaction { store.search(it, query) }

                assertThat(found.map { it.id }).containsExactly(match)
            }

        @Test
        fun `search - more matches than the limit - the newest up to the limit`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { transaction ->
                    (0L..4L).forEach { store.insert(transaction, task("greet", createdAt = t0.plusSeconds(it))).id }
                }

                val found = store.runInTransaction { store.search(it, TaskQuery(limit = 2)) }

                assertThat(found.map { it.createdAt }).containsExactly(t0.plusSeconds(4), t0.plusSeconds(3))
            }

        @Test
        fun `search - lane and parent - only the follow-up of that parent in that lane`() =
            runBlocking<Unit> {
                // Arrange
                val parent = store.runInTransaction { store.insert(it, task("greet", lane = "october")).id }
                val followUp =
                    store.runInTransaction { store.insert(it, task("remind", lane = "october", parentId = parent)).id }
                store.runInTransaction { transaction ->
                    store.insert(transaction, task("remind", lane = "november", parentId = parent)).id
                    store.insert(transaction, task("remind", lane = "october")).id
                }

                val found = store.runInTransaction { store.search(it, TaskQuery(lane = "october", parentId = parent)) }

                assertThat(found.map { it.id }).containsExactly(followUp)
            }

        @Test
        fun `search - pages after the last task of the one before - every task once, in order, ties included`() =
            runBlocking<Unit> {
                // Arrange: three of five tasks share their creation time
                store.runInTransaction { transaction ->
                    listOf(
                        t0,
                        t1,
                        t1,
                        t1,
                        t1.plusSeconds(1),
                    ).forEach { store.insert(transaction, task("greet", createdAt = it)).id }
                }
                val all = store.runInTransaction { store.search(it, TaskQuery()) }
                val first = store.runInTransaction { store.search(it, TaskQuery(limit = 2)) }
                val second =
                    store.runInTransaction {
                        store.search(
                            it,
                            TaskQuery(limit = 2).continueAfter(first.last()),
                        )
                    }

                val third =
                    store.runInTransaction {
                        store.search(
                            it,
                            TaskQuery(limit = 2).continueAfter(second.last()),
                        )
                    }

                // Assert
                assertThat((first + second + third).map { it.id }).containsExactlyElementsOf(all.map { it.id })
                assertThat(third).hasSize(1)
            }

        @Suppress("LongParameterList") // one parameter per column a search test filters on
        private fun task(
            type: String,
            status: TaskStatus = TaskStatus.PENDING,
            createdBy: String? = null,
            correlationId: String? = null,
            createdAt: Instant = t0,
            lane: String? = null,
            parentId: Long? = null,
        ) = NewTask(
            null,
            type,
            json("{}"),
            t0,
            status,
            createdAt,
            createdBy = createdBy,
            correlationId = correlationId,
            lane = lane,
            parentId = parentId,
            statusReason = HELD_REASON.takeIf { status == TaskStatus.ON_HOLD },
        )
    }

    @Nested
    inner class Backlog {
        @Test
        fun `readBacklog - tasks in open and finished statuses - counts the open ones per type and status`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { transaction ->
                    store.insert(transaction, pending("greet", "Ada")).id
                    store.insert(transaction, pending("greet", "Bob")).id
                    store.insert(transaction, pending("greet", "Cleo", status = TaskStatus.ON_HOLD)).id
                    store.insert(transaction, pending("greet", "Dan", status = TaskStatus.SUCCEEDED)).id
                    store.insert(transaction, pending("greet", "Gus", status = TaskStatus.FAILED)).id
                    store.insert(transaction, pending("remind", "Eve", status = TaskStatus.ON_HOLD)).id
                    store.insert(transaction, pending("archive", "Fay", status = TaskStatus.CANCELLED)).id
                }

                val backlog = store.runInTransaction { store.readBacklog(it, t0) }

                // Assert
                assertThat(backlog.map { it.taskType }).containsExactly("greet", "remind")
                val greet = backlog.first { it.taskType == "greet" }
                assertThat(greet.getCount(TaskStatus.PENDING)).isEqualTo(2)
                assertThat(greet.getCount(TaskStatus.ON_HOLD)).isEqualTo(1)
                assertThat(greet.getCount(TaskStatus.RUNNING)).isZero()
                assertThat(greet.countByStatus.keys)
                    .doesNotContain(TaskStatus.SUCCEEDED, TaskStatus.FAILED, TaskStatus.CANCELLED)
                assertThat(backlog.first { it.taskType == "remind" }.getCount(TaskStatus.ON_HOLD)).isEqualTo(1)
            }

        @Test
        fun `readBacklog - retry and deferral waiting for their run time - both counted under SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                retriedAndDeferred(runAt = t0.plusSeconds(30))

                val backlog = store.runInTransaction { store.readBacklog(it, t1) }.single()

                assertThat(backlog.getCount(TaskStatus.SCHEDULED)).isEqualTo(2)
            }

        @Test
        fun `readBacklog - pending task and an overdue scheduled one not yet promoted - oldestDue is its run time`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { transaction ->
                    store.insert(transaction, pending("greet", "Ada", runAt = t0.plusSeconds(30))).id
                    store.insert(transaction, pending("greet", "Bob", runAt = t0, status = TaskStatus.SCHEDULED)).id
                }

                val backlog = store.runInTransaction { store.readBacklog(it, t1) }.single()

                assertThat(backlog.oldestDueAt).isEqualTo(t0)
            }

        @Test
        fun `readBacklog - scheduled task ahead and a running one - oldestDue is null`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { transaction ->
                    store.insert(transaction, pending("greet", "Ada")).id
                    store.insert(transaction, pending("greet", "Bob", runAt = t1, status = TaskStatus.SCHEDULED)).id
                }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }

                val backlog = store.runInTransaction { store.readBacklog(it, t0) }.single()

                // Assert
                assertThat(backlog.getCount(TaskStatus.RUNNING)).isEqualTo(1)
                assertThat(backlog.getCount(TaskStatus.SCHEDULED)).isEqualTo(1)
                assertThat(backlog.oldestDueAt).isNull()
            }
    }

    @Test
    fun `operation - transaction handle from another store - throws IllegalArgumentException`() {
        val foreign = object : StoreTransaction {}

        val attempt = ThrowingCallable { store.find(foreign, 1L) }

        assertThatThrownBy(attempt).isInstanceOf(IllegalArgumentException::class.java)
    }

    @Nested
    inner class OperatorMoves {
        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
        fun `move - finished task to PENDING - PENDING without a finish time, returns the status left`(
            status: TaskStatus,
        ) = runBlocking<Unit> {
            // Arrange
            val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
            store.runInTransaction { store.move(it, id, setOf(TaskStatus.PENDING), status, null, t0) }

            val from = TaskStatusTransitionUtils.restartableStatuses
            val moved = store.runInTransaction { store.move(it, id, from, TaskStatus.PENDING, null, t1) }

            // Assert
            assertThat(moved).isEqualTo(status)
            val record = store.runInTransaction { store.find(it, id) }!!
            assertThat(record.status).isEqualTo(TaskStatus.PENDING)
            assertThat(record.finishedAt).isNull()
        }

        @Test
        fun `move - running task to CANCELLED - keeps the lock and raises the version by one`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                store.runInTransaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.lockedBy).isEqualTo("w1")
                assertThat(record.version).isEqualTo(claimed.version + 1)
            }

        @Test
        fun `move - cancelled task that still has its lock - changes nothing and returns null`() =
            runBlocking<Unit> {
                // Arrange: claimed by w1, then cancelled; the cancel keeps the lock
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }
                store.runInTransaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }
                val cancelled = store.runInTransaction { store.find(it, id) }!!

                val moved =
                    store.runInTransaction {
                        store.move(it, id, TaskStatusTransitionUtils.restartableStatuses, TaskStatus.PENDING, null, t1)
                    }

                // Assert
                assertThat(moved).isNull()
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.lockedBy).isEqualTo("w1")
                assertThat(record.version).isEqualTo(cancelled.version)
            }

        @Test
        fun `move - task in a source status - writes status, reason and finish time, returns the status left`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }

                val moved =
                    store.runInTransaction {
                        store.move(
                            it,
                            id,
                            setOf(TaskStatus.PENDING),
                            TaskStatus.CANCELLED,
                            "duplicate",
                            t1,
                        )
                    }

                // Assert
                assertThat(moved).isEqualTo(TaskStatus.PENDING)
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.statusReason).isEqualTo("duplicate")
                assertThat(record.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `move - running task to an open status without a reason - clears the lock and keeps the last error`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                store.runInTransaction {
                    store.finish(
                        it,
                        id,
                        claimed.version,
                        TaskRunOutcome.Retry(t0, "timeout"),
                        t0,
                    )
                }
                store.runInTransaction { store.lockDueIdsAndPromote(it, t0) }
                val again = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                store.runInTransaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.PENDING, null, t1) }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.lockedBy).isNull()
                assertThat(record.lockedUntil).isNull()
                assertThat(record.lastError).isEqualTo("timeout")
                assertThat(record.finishedAt).isNull()
                assertThat(record.version).isGreaterThan(again.version)
            }

        @Test
        fun `move - to PENDING with a run time ahead - the run time becomes now, a past one stays`() =
            runBlocking<Unit> {
                // Arrange
                val later = t1.plusSeconds(3600)
                val (ahead, past) =
                    store.runInTransaction { transaction ->
                        listOf(
                            store
                                .insert(
                                    transaction,
                                    pending("greet", "Ada", runAt = later, status = TaskStatus.CANCELLED),
                                ).id,
                            store.insert(transaction, pending("greet", "Bob", status = TaskStatus.CANCELLED)).id,
                        )
                    }

                // Act
                store.runInTransaction { transaction ->
                    listOf(ahead, past).forEach {
                        store.move(transaction, it, setOf(TaskStatus.CANCELLED), TaskStatus.PENDING, null, t1)
                    }
                }

                // Assert
                val runAt =
                    store.runInTransaction { transaction ->
                        listOf(ahead, past).map { store.find(transaction, it)!!.runAt }
                    }
                assertThat(runAt).containsExactly(t1, t0)
            }

        @Test
        fun `move - running task cancelled - CANCELLED with a finish time, the worker's lock kept`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }
                store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0, lockedUntil = t1) }

                store.runInTransaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.finishedAt).isEqualTo(t0)
                assertThat(record.lockedBy).isEqualTo("w1")
                assertThat(record.lockedUntil).isEqualTo(t1)
            }

        @Test
        fun `move - task in another status - returns null and leaves the row unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("greet", "Ada")).id }

                val moved =
                    store.runInTransaction {
                        store.move(
                            it,
                            id,
                            setOf(TaskStatus.FAILED),
                            TaskStatus.CANCELLED,
                            "duplicate",
                            t1,
                        )
                    }

                // Assert
                assertThat(moved).isNull()
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.version).isZero()
            }
    }

    @Nested
    inner class Hold {
        @Test
        fun `insert - task on hold - stores the reason, without an error or a finish time`() =
            runBlocking<Unit> {
                val id =
                    store.runInTransaction {
                        store
                            .insert(
                                it,
                                pending("refund", "Ada", status = TaskStatus.ON_HOLD),
                            ).id
                    }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo(HELD_REASON)
                assertThat(record.lastError).isNull()
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `insertAll - one task on hold, one pending - only the held one has a reason`() =
            runBlocking<Unit> {
                // Arrange
                val tasks = listOf(pending("refund", "Ada", status = TaskStatus.ON_HOLD), pending("refund", "Bob"))

                val ids = store.runInTransaction { transaction -> store.insertAll(transaction, tasks).map { it.id } }

                // Assert
                val reasons =
                    store.runInTransaction { transaction ->
                        ids.map { store.find(transaction, it)!!.statusReason }
                    }
                assertThat(reasons).containsExactly(HELD_REASON, null)
            }

        @Test
        fun `resume - held task that is due - PENDING, the reason cleared, actor and time stored`() =
            runBlocking<Unit> {
                // Arrange
                val id =
                    store.runInTransaction {
                        store
                            .insert(
                                it,
                                pending("refund", "Ada", status = TaskStatus.ON_HOLD),
                            ).id
                    }

                val resumed = store.runInTransaction { store.resume(it, id, "grace", t1) }

                // Assert
                assertThat(resumed).isTrue()
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.statusReason).isNull()
                assertThat(record.resumedBy).isEqualTo("grace")
                assertThat(record.resumedAt).isEqualTo(t1)
                assertThat(record.version).isOne()
            }

        @Test
        fun `resume - two held tasks, one named - the other stays ON_HOLD`() =
            runBlocking<Unit> {
                // Arrange
                val (first, second) =
                    store.runInTransaction { transaction ->
                        listOf("Ada", "Bob").map {
                            store.insert(transaction, pending("refund", it, status = TaskStatus.ON_HOLD)).id
                        }
                    }

                store.runInTransaction { store.resume(it, first, "grace", t1) }

                assertThat(listOf(statusOf(first), statusOf(second)))
                    .containsExactly(TaskStatus.PENDING, TaskStatus.ON_HOLD)
            }

        @Test
        fun `resume - held task with a later run time - SCHEDULED with that run time`() =
            runBlocking<Unit> {
                // Arrange
                val later = pending("refund", "Ada", runAt = t1, status = TaskStatus.ON_HOLD)
                val id = store.runInTransaction { store.insert(it, later).id }

                store.runInTransaction { store.resume(it, id, "grace", t0) }

                // Assert
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(t1)
            }

        @Test
        fun `resume - task not held - returns false and leaves it PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("refund", "Ada")).id }

                val resumed = store.runInTransaction { store.resume(it, id, "grace", t1) }

                // Assert
                assertThat(resumed).isFalse()
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.resumedBy).isNull()
            }

        @Test
        fun `move - pending task to ON_HOLD with a reason - stores the reason, no finish time, no lock`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.runInTransaction { store.insert(it, pending("refund", "Ada")).id }

                val left =
                    store.runInTransaction {
                        store.move(it, id, setOf(TaskStatus.PENDING), TaskStatus.ON_HOLD, "address unclear", t1)
                    }

                // Assert
                assertThat(left).isEqualTo(TaskStatus.PENDING)
                val record = store.runInTransaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("address unclear")
                assertThat(record.finishedAt).isNull()
                assertThat(record.lockedBy).isNull()
            }

        @Test
        fun `move - held task to CANCELLED with and without a reason - the reason given, or the one of the hold`() =
            runBlocking<Unit> {
                // Arrange
                val (withReason, without) =
                    store.runInTransaction { transaction ->
                        listOf(
                            "Ada",
                            "Bob",
                        ).map { store.insert(transaction, pending("refund", it, status = TaskStatus.ON_HOLD)).id }
                    }

                // Act
                store.runInTransaction { transaction ->
                    store.move(
                        transaction,
                        withReason,
                        setOf(TaskStatus.ON_HOLD),
                        TaskStatus.CANCELLED,
                        "duplicate claim",
                        t1,
                    )
                    store.move(transaction, without, setOf(TaskStatus.ON_HOLD), TaskStatus.CANCELLED, null, t1)
                }

                // Assert
                val reasons =
                    store.runInTransaction { transaction ->
                        listOf(withReason, without).map { store.find(transaction, it)!!.statusReason }
                    }
                assertThat(reasons).containsExactly("duplicate claim", HELD_REASON)
            }

        @Test
        fun `resumeLane - held task that was cancelled and keeps the reason - stays CANCELLED`() =
            runBlocking<Unit> {
                // Arrange
                val held = pending("refund", "Ada", status = TaskStatus.ON_HOLD).inLane("batch-7")
                val id = store.runInTransaction { store.insert(it, held).id }
                store.runInTransaction { store.move(it, id, setOf(TaskStatus.ON_HOLD), TaskStatus.CANCELLED, null, t0) }

                val resumed = store.runInTransaction { store.resumeLane(it, "batch-7", HELD_REASON, "grace", t1) }

                // Assert
                assertThat(resumed).isZero()
                assertThat(statusOf(id)).isEqualTo(TaskStatus.CANCELLED)
            }

        @Test
        fun `resumeLane - tasks held with the reason, another reason, another lane - resumes only the first`() =
            runBlocking<Unit> {
                // Arrange
                val held = TaskStatus.ON_HOLD
                // In this order: the same reason, another type with it, another reason, another lane
                val ids =
                    store.runInTransaction { transaction ->
                        val other = store.insert(transaction, pending("refund", "Cleo").inLane("batch-7")).id
                        store.move(transaction, other, setOf(TaskStatus.PENDING), held, "address unclear", t0)
                        listOf(
                            store.insert(transaction, pending("refund", "Ada", status = held).inLane("batch-7")).id,
                            store.insert(transaction, pending("notify", "Bob", status = held).inLane("batch-7")).id,
                            other,
                            store.insert(transaction, pending("refund", "Dan", status = held).inLane("batch-8")).id,
                        )
                    }

                val resumed = store.runInTransaction { store.resumeLane(it, "batch-7", HELD_REASON, "grace", t1) }

                // Assert
                assertThat(resumed).isEqualTo(2)
                val tasks =
                    store.runInTransaction { transaction -> ids.map { store.find(transaction, it)!! } }
                assertThat(tasks.map { it.status }).containsExactly(TaskStatus.PENDING, TaskStatus.PENDING, held, held)
                assertThat(tasks.map { it.resumedBy }).containsExactly("grace", "grace", null, null)
                assertThat(tasks.map { it.statusReason }).containsExactly(null, null, "address unclear", HELD_REASON)
            }
    }

    /** What each operation leaves in the status reason column and in the error column (ADR 0056). */
    @Nested
    inner class StatusReason {
        /** A task whose first attempt failed with [DOWN], claimed for its second run at [t0]. */
        private suspend fun runningAgain(): ClaimedTask<Long> =
            store.runInTransaction { transaction ->
                store.insert(transaction, pending("greet", "Ada"))
                val first = store.claim(transaction, "w1", setOf("greet"), 1, t0).single()
                store.finish(transaction, first.id, first.version, TaskRunOutcome.Retry(t0, DOWN), t0)
                store.lockDueIdsAndPromote(transaction, t0)
                store.claim(transaction, "w1", setOf("greet"), 1, t0).single()
            }

        /** A task whose first attempt failed with [DOWN] and that waits for its next one at [t1]. */
        private suspend fun failedOnce(): Long =
            store.runInTransaction { transaction ->
                store.insert(transaction, pending("greet", "Ada"))
                val first = store.claim(transaction, "w1", setOf("greet"), 1, t0).single()
                store.finish(transaction, first.id, first.version, TaskRunOutcome.Retry(t1, DOWN), t0)
                first.id
            }

        /** A task whose first attempt failed with [DOWN] and whose second run was deferred until [runAt]. */
        private suspend fun deferredAfterAFailure(runAt: Instant): Long {
            val again = runningAgain()
            store.runInTransaction {
                store.finish(
                    it,
                    again.id,
                    again.version,
                    TaskRunOutcome.Deferred(runAt, QUOTA),
                    t0,
                )
            }
            return again.id
        }

        private suspend fun find(id: Long) = store.runInTransaction { store.find(it, id) }!!

        @Test
        fun `finish - handed over after a failed attempt - the reason beside the error of that attempt`() =
            runBlocking<Unit> {
                // Arrange
                val again = runningAgain()
                val handedOver = TaskRunOutcome.HandedOver("lines do not add up")

                store.runInTransaction { store.finish(it, again.id, again.version, handedOver, t1) }

                // Assert
                val record = find(again.id)
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("lines do not add up")
                assertThat(record.lastError).isEqualTo(DOWN)
            }

        @Test
        fun `finish - deferred after a failed attempt - the reason beside the error of that attempt`() =
            runBlocking<Unit> {
                // Arrange
                val again = runningAgain()
                val deferred = TaskRunOutcome.Deferred(t1, QUOTA)

                store.runInTransaction { store.finish(it, again.id, again.version, deferred, t0) }

                // Assert
                val record = find(again.id)
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.statusReason).isEqualTo(QUOTA)
                assertThat(record.lastError).isEqualTo(DOWN)
            }

        @Test
        fun `finish - blocked after a failed attempt - PENDING now, the reason beside the error, attempt taken back`() =
            runBlocking<Unit> {
                // Arrange
                val again = runningAgain()
                val blocked = TaskRunOutcome.Blocked(QUOTA, mapOf("model" to "m-1"))

                store.runInTransaction { store.finish(it, again.id, again.version, blocked, t1) }

                // Assert
                val record = find(again.id)
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.runAt).isEqualTo(t1)
                assertThat(record.statusReason).isEqualTo(QUOTA)
                assertThat(record.lastError).isEqualTo(DOWN)
                assertThat(record.attempts).isOne()
                assertThat(record.lockedBy).isNull()
                assertThat(record.finishedAt).isNull()
                assertThat(record.provenance).containsEntry("model", "m-1")
            }

        @ParameterizedTest
        @CsvSource("oldest,", "group,", "group, tenant-a")
        fun `claim - task that waited behind its block - RUNNING without a reason, the error kept`(
            claimedBy: String,
            lane: String?,
        ) = runBlocking<Unit> {
            // Arrange
            val task = pending("greet", "Ada").inLane(lane)
            val request = StoreClaimRequest("w1", t0, t1)
            store.runInTransaction { transaction ->
                store.insert(transaction, task)
                val first = store.claim(transaction, setOf("greet"), 1, request).single()
                store.finish(transaction, first.id, first.version, TaskRunOutcome.Retry(t0, DOWN), t0)
                store.lockDueIdsAndPromote(transaction, t0)
                val second = store.claim(transaction, setOf("greet"), 1, request).single()
                store.finish(transaction, second.id, second.version, TaskRunOutcome.Blocked(QUOTA), t0)
            }

            // Act
            val claimed =
                store
                    .runInTransaction { transaction ->
                        if (claimedBy == "oldest") {
                            store.claim(transaction, setOf("greet"), 1, request)
                        } else {
                            store.claimFromGroup(transaction, ClaimGroup(0, "greet", lane), 1, request)
                        }
                    }.single()

            // Assert
            val record = find(claimed.id)
            assertThat(record.status).isEqualTo(TaskStatus.RUNNING)
            assertThat(record.statusReason).isNull()
            assertThat(record.lastError).isEqualTo(DOWN)
        }

        @Test
        fun `finish - handed over on the first run - the reason and no error`() =
            runBlocking<Unit> {
                // Arrange
                store.runInTransaction { store.insert(it, pending("greet", "Ada")) }
                val claimed = store.runInTransaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val handedOver = TaskRunOutcome.HandedOver("lines do not add up")

                store.runInTransaction { store.finish(it, claimed.id, claimed.version, handedOver, t1) }

                // Assert
                val record = find(claimed.id)
                assertThat(record.statusReason).isEqualTo("lines do not add up")
                assertThat(record.lastError).isNull()
            }

        @Test
        fun `finish - rejected after a failed attempt - the validator's reason, the error cleared`() =
            runBlocking<Unit> {
                // Arrange
                val again = runningAgain()
                val rejected = TaskRunOutcome.Rejected("""{"score": 500}""", "out of range")

                store.runInTransaction { store.finish(it, again.id, again.version, rejected, t1) }

                // Assert
                val record = find(again.id)
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.statusReason).isEqualTo("out of range")
                assertThat(record.lastError).isNull()
            }

        @Test
        fun `finish - failed attempt after a deferral, with and without a retry - the error, no reason`() =
            runBlocking<Unit> {
                // Arrange
                val outcomes = listOf(TaskRunOutcome.Retry(t1, "timeout"), TaskRunOutcome.Failed("timeout"))
                val claimed =
                    outcomes.map {
                        deferredAfterAFailure(t0)
                        store.runInTransaction { transaction ->
                            store.lockDueIdsAndPromote(transaction, t0)
                            store.claim(transaction, "w1", setOf("greet"), 1, t0).single()
                        }
                    }

                // Act
                store.runInTransaction { transaction ->
                    claimed.zip(outcomes).forEach { (task, outcome) ->
                        store.finish(transaction, task.id, task.version, outcome, t1)
                    }
                }

                // Assert
                val records = claimed.map { find(it.id) }
                assertThat(records.map { it.status }).containsExactly(TaskStatus.SCHEDULED, TaskStatus.FAILED)
                assertThat(records.map { it.statusReason }).containsOnlyNulls()
                assertThat(records.map { it.lastError }).containsOnly("timeout")
            }

        @Test
        fun `finish - succeeded after a deferral - neither a reason nor an error`() =
            runBlocking<Unit> {
                // Arrange
                val id = deferredAfterAFailure(t0)
                val claimed =
                    store.runInTransaction { transaction ->
                        store.lockDueIdsAndPromote(transaction, t0)
                        store.claim(transaction, "w1", setOf("greet"), 1, t0).single()
                    }

                store.runInTransaction { store.finish(it, id, claimed.version, TaskRunOutcome.Succeeded(), t1) }

                // Assert
                val record = find(id)
                assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(record.statusReason).isNull()
                assertThat(record.lastError).isNull()
            }

        @Test
        fun `promote - deferred task that is due - PENDING without a reason, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val id = deferredAfterAFailure(t1)

                store.runInTransaction { store.lockDueIdsAndPromote(it, t1) }

                // Assert
                val record = find(id)
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.statusReason).isNull()
                assertThat(record.lastError).isEqualTo(DOWN)
            }

        @Test
        fun `promote - deferred task that is not due - SCHEDULED with its reason`() =
            runBlocking<Unit> {
                // Arrange
                val id = deferredAfterAFailure(t1)

                store.runInTransaction { store.lockDueIdsAndPromote(it, t1.minusMillis(1)) }

                // Assert
                val record = find(id)
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.statusReason).isEqualTo(QUOTA)
            }

        @Test
        fun `move - task with an error to ON_HOLD - the reason beside the error`() =
            runBlocking<Unit> {
                // Arrange
                val id = failedOnce()

                store.runInTransaction {
                    store.move(it, id, setOf(TaskStatus.SCHEDULED), TaskStatus.ON_HOLD, "address unclear", t1)
                }

                // Assert
                val record = find(id)
                assertThat(record.statusReason).isEqualTo("address unclear")
                assertThat(record.lastError).isEqualTo(DOWN)
            }

        @Test
        fun `resume - held task with an error - the reason cleared, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val id = failedOnce()
                store.runInTransaction {
                    store.move(it, id, setOf(TaskStatus.SCHEDULED), TaskStatus.ON_HOLD, "address unclear", t0)
                }

                store.runInTransaction { store.resume(it, id, "grace", t0) }

                // Assert
                val record = find(id)
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.statusReason).isNull()
                assertThat(record.lastError).isEqualTo(DOWN)
            }

        @Test
        fun `move - task with an error to CANCELLED, with and without a reason - the reason or none, error kept`() =
            runBlocking<Unit> {
                // Arrange
                val withReason = failedOnce()
                val without = failedOnce()
                val waiting = setOf(TaskStatus.SCHEDULED)

                // Act
                store.runInTransaction { transaction ->
                    store.move(transaction, withReason, waiting, TaskStatus.CANCELLED, "customer withdrew", t1)
                    store.move(transaction, without, waiting, TaskStatus.CANCELLED, null, t1)
                }

                // Assert
                val records = listOf(withReason, without).map { find(it) }
                assertThat(records.map { it.statusReason }).containsExactly("customer withdrew", null)
                assertThat(records.map { it.lastError }).containsOnly(DOWN)
            }

        @Test
        fun `move - deferred task to CANCELLED without a reason - the reason of the deferral stays`() =
            runBlocking<Unit> {
                // Arrange
                val id = deferredAfterAFailure(t1)

                store.runInTransaction {
                    store.move(
                        it,
                        id,
                        setOf(TaskStatus.SCHEDULED),
                        TaskStatus.CANCELLED,
                        null,
                        t1,
                    )
                }

                // Assert
                val record = find(id)
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.statusReason).isEqualTo(QUOTA)
            }

        @Test
        fun `move - deferred task to PENDING - no reason, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val id = deferredAfterAFailure(t1)

                store.runInTransaction { store.move(it, id, setOf(TaskStatus.SCHEDULED), TaskStatus.PENDING, null, t0) }

                // Assert
                val record = find(id)
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.statusReason).isNull()
                assertThat(record.lastError).isEqualTo(DOWN)
            }

        @Test
        fun `move - cancelled task to PENDING, held task to SUCCEEDED - no reason, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val cancelled = failedOnce()
                val held = failedOnce()
                store.runInTransaction { transaction ->
                    val waiting = setOf(TaskStatus.SCHEDULED)
                    store.move(transaction, cancelled, waiting, TaskStatus.CANCELLED, "customer withdrew", t0)
                    store.move(transaction, held, waiting, TaskStatus.ON_HOLD, "address unclear", t0)
                }

                // Act
                store.runInTransaction { transaction ->
                    store.move(transaction, cancelled, setOf(TaskStatus.CANCELLED), TaskStatus.PENDING, null, t1)
                    store.move(transaction, held, setOf(TaskStatus.ON_HOLD), TaskStatus.SUCCEEDED, null, t1)
                }

                // Assert
                val records = listOf(cancelled, held).map { find(it) }
                assertThat(records.map { it.status }).containsExactly(TaskStatus.PENDING, TaskStatus.SUCCEEDED)
                assertThat(records.map { it.statusReason }).containsOnlyNulls()
                assertThat(records.map { it.lastError }).containsOnly(DOWN)
            }

        @Test
        fun `insert - key taken, replacing a deferred task, held or not - the rule's reason or none, error kept`() =
            runBlocking<Unit> {
                // Arrange
                val ids =
                    listOf("t-1", "t-2").map { key ->
                        store.runInTransaction { transaction ->
                            store.insert(transaction, pending("greet", "Ada").withKey(key))
                            val first = store.claim(transaction, "w1", setOf("greet"), 1, t0).single()
                            store.finish(transaction, first.id, first.version, TaskRunOutcome.Retry(t0, DOWN), t0)
                            store.lockDueIdsAndPromote(transaction, t0)
                            val again = store.claim(transaction, "w1", setOf("greet"), 1, t0).single()
                            store.finish(transaction, again.id, again.version, TaskRunOutcome.Deferred(t1, QUOTA), t0)
                            again.id
                        }
                    }

                // Act
                store.runInTransaction { transaction ->
                    store.insert(transaction, replacing("greet", "Bob", t1, TaskStatus.ON_HOLD).withKey("t-1"))
                    store.insert(transaction, replacing("greet", "Bob", t1).withKey("t-2"))
                }

                // Assert
                val records = ids.map { find(it) }
                assertThat(records.map { it.status }).containsExactly(TaskStatus.ON_HOLD, TaskStatus.SCHEDULED)
                assertThat(records.map { it.statusReason }).containsExactly(HELD_REASON, null)
                assertThat(records.map { it.lastError }).containsOnly(DOWN)
            }

        @Test
        fun `resumeLaneAfterPause - task with an error held by the pause - the reason cleared, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val cycleStore = store.cycles!!
                val cycle =
                    store.runInTransaction {
                        cycleStore.insertCycle(it, NewCycle.started(null, "invoice-run", "October", t0, "ops"))
                    }
                val lane = CycleLaneCodec.encode(cycle)
                val id =
                    store.runInTransaction { transaction ->
                        store.insert(transaction, pending("greet", "Ada").inLane(lane))
                        val first = store.claim(transaction, "w1", setOf("greet"), 1, t0).single()
                        store.finish(transaction, first.id, first.version, TaskRunOutcome.Retry(t1, DOWN), t0)
                        first.id
                    }
                store.runInTransaction { cycleStore.holdLane(it, lane, CycleStore.PAUSED_REASON, t0) }
                val paused = find(id)

                store.runInTransaction { cycleStore.resumeLaneAfterPause(it, lane, CycleStore.PAUSED_REASON, t0) }

                // Assert
                val record = find(id)
                assertThat(paused.statusReason).isEqualTo(CycleStore.PAUSED_REASON)
                assertThat(paused.lastError).isEqualTo(DOWN)
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.statusReason).isNull()
                assertThat(record.lastError).isEqualTo(DOWN)
            }
    }

    private fun replacing(
        type: String,
        name: String,
        runAt: Instant,
        status: TaskStatus = TaskStatus.SCHEDULED,
    ) = NewTask<Long>(
        null,
        type,
        json("""{"name":"$name"}"""),
        runAt,
        status,
        t0,
        isReplacingWaiting = true,
        statusReason = HELD_REASON.takeIf { status == TaskStatus.ON_HOLD },
    )

    private fun NewTask<Long>.withKey(key: String) =
        NewTask(
            id,
            type,
            payload,
            runAt,
            status,
            createdAt,
            idempotencyKey = key,
            isReplacingWaiting = isReplacingWaiting,
            statusReason = statusReason,
        )

    private suspend fun statusOf(id: Long): TaskStatus = store.runInTransaction { store.find(it, id) }!!.status

    /** Two tasks claimed at [t0]: one whose attempt failed and one that was deferred, both to run at [runAt]. */
    private suspend fun retriedAndDeferred(runAt: Instant): List<Long> =
        store.runInTransaction { transaction ->
            store.insert(transaction, pending("greet", "Ada"))
            store.insert(transaction, pending("greet", "Bob"))
            val (first, second) = store.claim(transaction, "w1", setOf("greet"), 2, t0)
            store.finish(transaction, first.id, first.version, TaskRunOutcome.Retry(runAt, "downstream is down"), t0)
            store.finish(transaction, second.id, second.version, TaskRunOutcome.Deferred(runAt, "quota used up"), t0)
            listOf(first.id, second.id)
        }

    /** jsonb normalises whitespace; the in-memory store keeps the text. Both forms are the same document. */
    private fun String.normalised(): String = replace(": ", ":")

    companion object {
        const val DOWN = "downstream is down"
        const val QUOTA = "quota used up"

        @JvmStatic
        fun everyOperationOnEveryStatus(): List<Arguments> =
            Operation.entries.flatMap { operation -> TaskStatus.entries.map { Arguments.of(operation, it) } }
    }
}
