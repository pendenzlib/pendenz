package io.github.pendenzlib.store

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskStatusTransitions
import io.github.pendenzlib.cycle.CycleLane
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.PredecessorEnd
import io.github.pendenzlib.resource.ResourceLimit
import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.testing.claim
import io.github.pendenzlib.testing.claimFromGroup
import io.github.pendenzlib.testing.dueGroups
import io.github.pendenzlib.testing.expiredLocks
import io.github.pendenzlib.testing.guest
import io.github.pendenzlib.testing.promoteDue
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.junit.jupiter.api.BeforeEach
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
import java.util.concurrent.atomic.AtomicReference

/**
 * The contract every [TaskStore] fulfils, run once per implementation.
 * Subclasses provide a fresh, empty store with `bigint` ids per test.
 */
abstract class TaskStoreContractTest {
    protected abstract fun newStore(): TaskStore<Long>

    protected abstract fun createArchiveTable(): String

    protected abstract fun archivedCount(archiveTable: String): Long

    private lateinit var store: TaskStore<Long>
    private val t0 = Instant.parse("2026-10-19T09:00:00Z")
    private val t1 = t0.plusSeconds(90)

    @BeforeEach
    fun createStore() {
        store = newStore()
    }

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
            store.transaction {
                cycles.insertCycle(
                    it,
                    NewCycle.started(null, "invoice", "October", t0, "ops"),
                )
            }
        val lane = CycleLane.of(cycle)
        val id = store.transaction { store.insert(it, pending("invoice", "Ada", runAt = t1, status).inLane(lane)).id }
        store.transaction { tx ->
            if (operation == Operation.RESUME_CYCLE) {
                cycles.updateCycleStatus(tx, cycle, setOf(CycleStatus.ACTIVE), CycleStatus.PAUSED, t0)
            }
        }

        // Act
        pendenz.perform(operation, id, cycle)

        // Assert
        val after = store.transaction { store.find(it, id) }!!.status
        if (after != status) {
            assertThat(TaskStatusTransitions.isAllowed(status, after))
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
            Operation.RESUME_HELD -> cycles.resumeHeld(cycle, HELD_REASON, "grace")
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
                val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }

                // Assert
                val record = store.transaction { store.find(it, id) }!!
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

                val id = store.transaction { store.insert(it, byAgent).id }

                // Assert
                assertThat(store.transaction { store.find(it, id) }!!.createdBy).isEqualTo("triage-agent")
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                assertThat(claimed.createdBy).isEqualTo("triage-agent")
            }

        @Test
        fun `find - unknown id - returns null`() =
            runBlocking<Unit> {
                val record = store.transaction { store.find(it, 404L) }

                assertThat(record).isNull()
            }
    }

    @Nested
    inner class IdempotencyKey {
        @Test
        fun `insert - key already used for the type - inserts nothing, returns the existing id as not new`() =
            runBlocking<Unit> {
                // Arrange
                val first = pending("greet", "Ada").withKey("ticket-4711")
                val existing = store.transaction { store.insert(it, first) }

                val repeat = pending("greet", "Bob").withKey("ticket-4711")
                val returned = store.transaction { store.insert(it, repeat) }

                // Assert
                assertThat(existing.isNew).isTrue()
                assertThat(returned.id).isEqualTo(existing.id)
                assertThat(returned.isNew).isFalse()
                val record = store.transaction { store.find(it, existing.id) }!!
                assertThat(record.payload["payload"].toString()).contains("Ada")
                assertThat(record.idempotencyKey).isEqualTo("ticket-4711")
            }

        @Test
        fun `insert - same key for another type - inserts a second task`() =
            runBlocking<Unit> {
                // Arrange
                val mail = store.transaction { store.insert(it, pending("mail", "Ada").withKey("ticket-4711")).id }

                val credit = store.transaction { store.insert(it, pending("credit", "Ada").withKey("ticket-4711")).id }

                assertThat(credit).isNotEqualTo(mail)
            }

        @Test
        fun `insert - no key twice - inserts two tasks`() =
            runBlocking<Unit> {
                val first = store.transaction { store.insert(it, pending("greet", "Ada")).id }

                val second = store.transaction { store.insert(it, pending("greet", "Ada")).id }

                assertThat(second).isNotEqualTo(first)
            }

        @ParameterizedTest(name = "{0}")
        @EnumSource(TaskStatus::class)
        fun `insert - key taken, replacing - replaces the row only while PENDING or SCHEDULED`(status: TaskStatus) =
            runBlocking<Unit> {
                // Arrange
                val first = store.transaction { store.insert(it, pending("greet", "Ada", t1, status).withKey("t-1")) }
                val repeat = replacing("greet", "Bob", runAt = t1.plusSeconds(60)).withKey("t-1")

                val returned = store.transaction { store.insert(it, repeat) }

                // Assert
                val waiting = status == TaskStatus.PENDING || status == TaskStatus.SCHEDULED
                val record = store.transaction { store.find(it, first.id) }!!
                assertThat(returned.id).isEqualTo(first.id)
                assertThat(returned.isNew).isFalse()
                assertThat(returned.replaced).describedAs("replaced from %s", status).isEqualTo(waiting)
                assertThat(record.payload["payload"].toString())
                    .describedAs("payload after a repeat on %s", status)
                    .contains(if (waiting) "Bob" else "Ada")
                assertThat(record.status).isEqualTo(if (waiting) TaskStatus.SCHEDULED else status)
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
                val id = store.transaction { store.insert(it, first) }.id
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
                        replaceWaiting = true,
                    )

                store.transaction { store.insert(it, repeat) }

                // Assert
                val record = store.transaction { store.find(it, id) }!!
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
                val id = store.transaction { store.insert(it, pending("greet", "Ada").withKey("t-1")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val retry = Outcome.Retry(t0.plusSeconds(30), "downstream is down")
                store.transaction { store.finish(it, id, claimed.version, retry, t0) }
                val repeat = replacing("greet", "Bob", runAt = t1).withKey("t-1")

                val inserted = store.transaction { store.insert(it, repeat) }

                // Assert
                assertThat(inserted.id).isEqualTo(id)
                val record = store.transaction { store.find(it, id) }!!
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
                        .transaction {
                            store.insert(it, pending("greet", "Ada", t1, TaskStatus.ON_HOLD).withKey("t-1"))
                        }.id
                store.transaction { store.resume(it, id, "ops@example.com", t0) }
                val repeat = replacing("greet", "Bob", runAt = t1, status = TaskStatus.ON_HOLD).withKey("t-1")

                store.transaction { store.insert(it, repeat) }

                // Assert
                val record = store.transaction { store.find(it, id) }!!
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
                    store.transaction {
                        store.insertAll(
                            it,
                            listOf(pending("greet", "Ada"), pending("greet", "Bob"), pending("mail", "Cy")),
                        )
                    }

                // Assert
                assertThat(inserted).allMatch { it.isNew }
                assertThat(inserted.map { it.id }).isSorted().doesNotHaveDuplicates()
                val payloads =
                    store.transaction { tx ->
                        inserted.map {
                            store
                                .find(tx, it.id)!!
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
                val existing = store.transaction { store.insert(it, pending("greet", "Ada").withKey("t-1")) }.id
                val tasks =
                    listOf(
                        pending("greet", "Ada again").withKey("t-1"),
                        pending("mail", "Ada").withKey("t-1"),
                        pending("greet", "Bob"),
                        pending("greet", "Cy").withKey("t-2"),
                        pending("greet", "Cy again").withKey("t-2"),
                        pending("greet", "Dee"),
                    )

                val inserted = store.transaction { store.insertAll(it, tasks) }

                // Assert
                assertThat(inserted.map { it.isNew }).containsExactly(false, true, true, true, false, true)
                assertThat(inserted[0].id).isEqualTo(existing)
                assertThat(inserted[4].id).isEqualTo(inserted[3].id)
                val stored = store.transaction { tx -> inserted.map { store.find(tx, it.id)!! } }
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

                val inserted = store.transaction { store.insertAll(it, tasks) }

                // Assert
                assertThat(inserted.map { it.id }.distinct()).hasSize(1)
                assertThat(inserted.map { it.isNew }).containsExactly(true, false)
                assertThat(inserted[1].replaced).isTrue()
                val record = store.transaction { store.find(it, inserted[0].id) }!!
                assertThat(record.payload["payload"].toString()).contains("Bob")
                assertThat(record.runAt).isEqualTo(t1.plusSeconds(60))
            }

        @Test
        fun `insertAll - empty list - returns an empty list`() =
            runBlocking<Unit> {
                val inserted = store.transaction { store.insertAll(it, emptyList()) }

                assertThat(inserted).isEmpty()
            }
    }

    @Nested
    inner class Claim {
        @Test
        fun `claim - task created at t0, due a minute later - carries its creation time beside the due time`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada", runAt = t0.plusSeconds(60))) }

                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t1) }.single()

                // Assert
                assertThat(claimed.createdAt).isEqualTo(t0)
                assertThat(claimed.runAt).isEqualTo(t0.plusSeconds(60))
            }

        @Test
        fun `claim - two pending tasks and limit 1 - claims the one due first as RUNNING, locked until the deadline`() =
            runBlocking<Unit> {
                // Arrange
                val later =
                    store.transaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Bob", runAt = t0.plusSeconds(1)),
                            ).id
                    }
                val earlier = store.transaction { store.insert(it, pending("greet", "Ada", runAt = t0)).id }

                val claimed =
                    store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0.plusSeconds(5), t1) }

                // Assert
                assertThat(claimed.map { it.id }).containsExactly(earlier)
                assertThat(claimed.single().attempt).isEqualTo(1)
                val record = store.transaction { store.find(it, earlier) }!!
                assertThat(record.status).isEqualTo(TaskStatus.RUNNING)
                assertThat(record.lockedBy).isEqualTo("w1")
                assertThat(record.lockedUntil).isEqualTo(t1)
                assertThat(record.version).isEqualTo(claimed.single().version)
                assertThat(store.transaction { store.find(it, later) }!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `claim - task of a type the worker does not handle - is left PENDING`() =
            runBlocking<Unit> {
                val id = store.transaction { store.insert(it, pending("other", "Ada")).id }

                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 10, t0) }

                // Assert
                assertThat(claimed).isEmpty()
                assertThat(store.transaction { store.find(it, id) }!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `claim - pending task not yet due - is left alone`() =
            runBlocking<Unit> {
                store.transaction { store.insert(it, pending("greet", "Ada", runAt = t0.plusSeconds(60))).id }

                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 10, t0) }

                assertThat(claimed).isEmpty()
            }

        @Test
        fun `claim - task due 90 seconds before the claim - returns its due time and the claim time`() =
            runBlocking<Unit> {
                store.transaction { store.insert(it, pending("greet", "Ada", runAt = t0)).id }

                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t1) }.single()

                // Assert
                assertThat(claimed.runAt).isEqualTo(t0)
                assertThat(claimed.claimedAt).isEqualTo(t1)
            }
    }

    @Nested
    inner class Lanes {
        @Test
        fun `dueGroups - two lanes, two priorities, another type - each group once, highest priority first`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada").inLane("cycle-1")).id }
                store.transaction { store.insert(it, pending("greet", "Bob").inLane("cycle-1")).id }
                store.transaction { store.insert(it, pending("greet", "Cleo")).id }
                store.transaction { store.insert(it, pending("greet", "Dan").inLane("cycle-2", priority = 5)).id }
                store.transaction { store.insert(it, pending("other", "Eve")).id }
                store.transaction { store.insert(it, pending("greet", "Fay", runAt = t0.plusSeconds(60))).id }

                val groups = store.transaction { store.dueGroups(it, setOf("greet"), t0) }

                // Assert
                assertThat(groups).containsExactly(
                    ClaimGroup(5, "greet", "cycle-2"),
                    ClaimGroup(0, "greet", "cycle-1"),
                    ClaimGroup(0, "greet", null),
                )
            }

        @Test
        fun `claimFromGroup - two tasks in the lane and one outside - takes the lane's oldest only`() =
            runBlocking<Unit> {
                // Arrange
                val single = store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val first = store.transaction { store.insert(it, pending("greet", "Bob").inLane("cycle-1")).id }
                store.transaction { store.insert(it, pending("greet", "Cleo").inLane("cycle-1")).id }

                val claimed =
                    store.transaction {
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
                assertThat(store.transaction { store.find(it, single) }!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `claimFromGroup - the singles group - takes tasks without a lane only`() =
            runBlocking<Unit> {
                // Arrange
                val single = store.transaction { store.insert(it, pending("greet", "Ada")).id }
                store.transaction { store.insert(it, pending("greet", "Bob").inLane("cycle-1")).id }

                val claimed = store.transaction { store.claimFromGroup(it, "w1", ClaimGroup(0, "greet", null), 5, t0) }

                assertThat(claimed.map { it.id }).containsExactly(single)
            }

        @Test
        fun `claim - a later task with higher priority - comes first even in arrival order`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val urgent =
                    store.transaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Bob").inLane(null, priority = 9),
                            ).id
                    }

                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }

                // Assert
                assertThat(claimed.map { it.id }).containsExactly(urgent)
                assertThat(store.transaction { store.find(it, urgent) }!!.priority).isEqualTo(9)
            }
    }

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

    @Nested
    inner class ResourceRates {
        private val rates get() = store.resourceRates!!
        private val minute = Duration.ofMinutes(1)

        @Test
        fun `startsPerResource - starts inside and outside the window - counts the ones after now minus per`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { rates.setRate(it, ResourceRate("partner-api", 10, minute)) }
                store.transaction { rates.recordStarts(it, listOf("partner-api"), t0.minusSeconds(60)) }
                store.transaction { rates.recordStarts(it, listOf("partner-api", "partner-api"), t0.minusSeconds(59)) }

                val starts = store.transaction { rates.startsPerResource(it, t0) }

                assertThat(starts).containsExactlyEntriesOf(mapOf("partner-api" to 2))
            }

        @Test
        fun `startsPerResource - a pattern and a longer name - each value counted in its own rate's window`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { rates.setRate(it, ResourceRate("partner:%", 10, Duration.ofHours(1))) }
                store.transaction { rates.setRate(it, ResourceRate("partner:acme", 10, minute)) }
                store.transaction {
                    rates.recordStarts(it, listOf("partner:acme", "partner:globex"), t0.minusSeconds(600))
                }

                val starts = store.transaction { rates.startsPerResource(it, t0) }

                assertThat(starts).containsExactlyEntriesOf(mapOf("partner:globex" to 1))
            }

        @Test
        fun `startsPerResource - starts of a resource without a rate - left out`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { rates.setRate(it, ResourceRate("partner-api", 10, minute)) }
                store.transaction { rates.recordStarts(it, listOf("mail-server"), t0) }

                val starts = store.transaction { rates.startsPerResource(it, t0.plusSeconds(1)) }

                assertThat(starts).isEmpty()
            }

        @Test
        fun `seedRate - name with a row - the row stays as it was`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { rates.setRate(it, ResourceRate("partner-api", 30, minute)) }

                store.transaction { rates.seedRate(it, ResourceRate("partner-api", 10, minute)) }

                val listed = store.transaction { rates.rates(it) }
                assertThat(listed).containsExactly(ResourceRate("partner-api", 30, minute))
            }

        @Test
        fun `deleteStartsBefore - one start at the instant, one after - deletes the one at the instant`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { rates.setRate(it, ResourceRate("partner-api", 10, Duration.ofHours(1))) }
                store.transaction { rates.recordStarts(it, listOf("partner-api"), t0) }
                store.transaction { rates.recordStarts(it, listOf("partner-api"), t1) }

                val deleted = store.transaction { rates.deleteStartsBefore(it, t0) }

                // Assert
                assertThat(deleted).isOne()
                assertThat(store.transaction { rates.startsPerResource(it, t1) }).containsExactlyEntriesOf(
                    mapOf("partner-api" to 1),
                )
            }

        @Test
        fun `removeRate - existing rate and a name without one - true, then false`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { rates.setRate(it, ResourceRate("partner-api", 10, minute)) }

                val removed = store.transaction { rates.removeRate(it, "partner-api") }

                // Assert
                assertThat(removed).isTrue()
                assertThat(store.transaction { rates.removeRate(it, "partner-api") }).isFalse()
            }
    }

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

    @Nested
    inner class Promotion {
        @Test
        fun `dueIds - two scheduled tasks whose run time passed - both, the longest due first`() =
            runBlocking<Unit> {
                // Arrange
                val later = insert(pending("greet", "Ada", t0.plusSeconds(30), TaskStatus.SCHEDULED))
                val earlier = insert(pending("greet", "Bob", t0.plusSeconds(10), TaskStatus.SCHEDULED))

                val ids = store.transaction { store.dueIds(it, t0.plusSeconds(31), 10, emptyList()) }

                assertThat(ids).containsExactly(earlier, later)
            }

        @Test
        fun `dueIds - retry and deferral before their run time - returns none of them`() =
            runBlocking<Unit> {
                // Arrange
                retriedAndDeferred(runAt = t0.plusSeconds(30))

                val ids = store.transaction { store.dueIds(it, t0.plusSeconds(29), 10, emptyList()) }

                assertThat(ids).isEmpty()
            }

        @Test
        fun `promote - retry and deferral whose run time has come - both PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val (retried, deferred) = retriedAndDeferred(runAt = t0.plusSeconds(30))
                val due = t0.plusSeconds(30)

                val changed = store.transaction { store.promote(it, store.dueIds(it, due, 10, emptyList()), due) }

                // Assert
                assertThat(changed).isEqualTo(2)
                assertThat(statusOf(retried)).isEqualTo(TaskStatus.PENDING)
                assertThat(statusOf(deferred)).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `dueIds - task still ahead, pending task and succeeded task - returns none of them`() =
            runBlocking<Unit> {
                // Arrange
                insert(pending("greet", "Ada", runAt = t1, status = TaskStatus.SCHEDULED))
                insert(pending("greet", "Bob"))
                insert(pending("greet", "Cleo", status = TaskStatus.SUCCEEDED))

                val ids = store.transaction { store.dueIds(it, t0.plusSeconds(1), 10, emptyList()) }

                assertThat(ids).isEmpty()
            }

        @Test
        fun `dueIds - three due and limit 2 - the two that are due longest`() =
            runBlocking<Unit> {
                // Arrange
                val third = insert(pending("greet", "Ada", runAt = t0.plusSeconds(3), status = TaskStatus.SCHEDULED))
                val first = insert(pending("greet", "Bob", runAt = t0.plusSeconds(1), status = TaskStatus.SCHEDULED))
                val second = insert(pending("greet", "Cleo", runAt = t0.plusSeconds(2), status = TaskStatus.SCHEDULED))

                val ids = store.transaction { store.dueIds(it, t1, 2, emptyList()) }

                // Assert
                assertThat(ids).containsExactly(first, second)
                assertThat(ids).doesNotContain(third)
            }

        @Test
        fun `dueIds - the longest due id is to be left out - returns the ones after it up to the limit`() =
            runBlocking<Unit> {
                // Arrange
                val first = insert(pending("greet", "Ada", runAt = t0.plusSeconds(1), status = TaskStatus.SCHEDULED))
                val second = insert(pending("greet", "Bob", runAt = t0.plusSeconds(2), status = TaskStatus.SCHEDULED))
                val third = insert(pending("greet", "Cleo", runAt = t0.plusSeconds(3), status = TaskStatus.SCHEDULED))

                val ids = store.transaction { store.dueIds(it, t1, 2, listOf(first)) }

                assertThat(ids).containsExactly(second, third)
            }

        @Test
        fun `promote - ids of two due scheduled tasks - both PENDING, returns 2`() =
            runBlocking<Unit> {
                // Arrange
                val first = insert(pending("greet", "Ada", status = TaskStatus.SCHEDULED))
                val second = insert(pending("greet", "Bob", status = TaskStatus.SCHEDULED))

                val changed = store.transaction { store.promote(it, listOf(first, second), t0.plusSeconds(1)) }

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

                val changed = store.transaction { store.promote(it, listOf(given), t0.plusSeconds(1)) }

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

                val changed = store.transaction { store.promote(it, listOf(ahead, done), t0.plusSeconds(1)) }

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
                val before = store.transaction { store.find(it, id) }!!.version

                val changed = store.transaction { store.promote(it, listOf(id, id), t0.plusSeconds(1)) }

                // Assert
                assertThat(changed).isOne()
                assertThat(store.transaction { store.find(it, id) }!!.version).isEqualTo(before + 1)
            }

        @Test
        fun `promote - a promoted task - its version is raised by one`() =
            runBlocking<Unit> {
                // Arrange
                val id = insert(pending("greet", "Ada", status = TaskStatus.SCHEDULED))
                val before = store.transaction { store.find(it, id) }!!.version

                store.transaction { store.promote(it, listOf(id), t0.plusSeconds(1)) }

                assertThat(store.transaction { store.find(it, id) }!!.version).isEqualTo(before + 1)
            }
    }

    @Nested
    inner class ExpiredLocks {
        @Test
        fun `expiredLocks - lock deadline passed - returns the row with holder and deadline, still RUNNING`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }
                store.transaction { store.claim(it, "dead-worker", setOf("greet"), 1, t0, t0.plusSeconds(60)) }

                val expired = store.transaction { store.expiredLocks(it, setOf("greet"), t0.plusSeconds(61), 10) }

                // Assert
                val lock = expired.single()
                assertThat(lock.task.id).isEqualTo(id)
                assertThat(lock.task.attempt).isEqualTo(1)
                assertThat(lock.lockedBy).isEqualTo("dead-worker")
                assertThat(lock.lockedUntil).isEqualTo(t0.plusSeconds(60))
                assertThat(store.transaction { store.find(it, id) }!!.status).isEqualTo(TaskStatus.RUNNING)
            }

        @Test
        fun `expiredLocks - lock deadline still ahead - returns nothing`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0, t0.plusSeconds(60)) }

                val expired = store.transaction { store.expiredLocks(it, setOf("greet"), t0.plusSeconds(59), 10) }

                assertThat(expired).isEmpty()
            }

        @Test
        fun `expiredLocks - expired lock of a type not asked for - returns nothing`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("invoice", "Ada")).id }
                store.transaction { store.claim(it, "dead-worker", setOf("invoice"), 1, t0, t0.plusSeconds(60)) }

                val expired = store.transaction { store.expiredLocks(it, setOf("greet"), t0.plusSeconds(61), 10) }

                assertThat(expired).isEmpty()
            }

        @Test
        fun `expiredLocks - three expired and limit 2 - returns the two whose deadline passed first`() =
            runBlocking<Unit> {
                // Arrange
                listOf("Ada", "Bob", "Cleo").forEach { name ->
                    store.transaction { store.insert(it, pending("greet", name)).id }
                }
                listOf(30L, 10L, 20L).forEach { seconds ->
                    store.transaction { store.claim(it, "dead-worker", setOf("greet"), 1, t0, t0.plusSeconds(seconds)) }
                }

                val expired = store.transaction { store.expiredLocks(it, setOf("greet"), t0.plusSeconds(61), 2) }

                // Assert
                assertThat(expired.map { it.lockedUntil }).containsExactly(t0.plusSeconds(10), t0.plusSeconds(20))
            }

        @Test
        fun `expiredLocks - the longest expired id is to be left out - returns the ones after it up to the limit`() =
            runBlocking<Unit> {
                // Arrange
                val ids = listOf("Ada", "Bob", "Cleo").map { name -> insert(pending("greet", name)) }
                listOf(10L, 20L, 30L).forEach { seconds ->
                    store.transaction { store.claim(it, "dead-worker", setOf("greet"), 1, t0, t0.plusSeconds(seconds)) }
                }

                val expired =
                    store.transaction { store.expiredLocks(it, setOf("greet"), t0.plusSeconds(61), 2, listOf(ids[0])) }

                assertThat(expired.map { it.task.id }).containsExactly(ids[1], ids[2])
            }
    }

    @Nested
    inner class Heartbeat {
        @Test
        fun `heartbeat - running task with matching version - moves the lock deadline on and returns true`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val alive = store.transaction { store.heartbeat(it, claimed.id, claimed.version, t0.plusSeconds(65)) }

                // Assert
                assertThat(alive).isTrue()
                assertThat(store.transaction { store.find(it, claimed.id) }!!.lockedUntil).isEqualTo(t0.plusSeconds(65))
            }

        @Test
        fun `heartbeat - version moved on - returns false`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val alive = store.transaction { store.heartbeat(it, claimed.id, claimed.version + 1, t0) }

                assertThat(alive).isFalse()
            }
    }

    @Nested
    inner class CancelledWhileRunning {
        /** A task w1 claimed with a lock until [t1], then cancelled by an operator. */
        private suspend fun cancelledRunningTask(name: String = "Ada"): Long {
            val id = store.transaction { store.insert(it, pending("greet", name)).id }
            store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0, lockedUntil = t1) }
            store.transaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }
            return id
        }

        @Test
        fun `holdCancelled - the worker that ran it - moves the lock on`() =
            runBlocking<Unit> {
                val id = cancelledRunningTask()

                val held = store.transaction { store.holdCancelled(it, id, "w1", t1.plusSeconds(60)) }

                // Assert
                assertThat(held).isTrue()
                assertThat(store.transaction { store.find(it, id) }!!.lockedUntil).isEqualTo(t1.plusSeconds(60))
            }

        @Test
        fun `holdCancelled - another worker, or a task not cancelled - returns false, lock unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val cancelled = cancelledRunningTask()
                val running = store.transaction { store.insert(it, pending("greet", "Bob")).id }
                store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0, lockedUntil = t1) }

                // Act
                val held =
                    store.transaction { tx ->
                        listOf(
                            store.holdCancelled(tx, cancelled, "w2", t1.plusSeconds(60)),
                            store.holdCancelled(tx, running, "w1", t1.plusSeconds(60)),
                        )
                    }

                // Assert
                assertThat(held).containsExactly(false, false)
                val locks =
                    store.transaction { tx ->
                        listOf(cancelled, running).map { store.find(tx, it)!!.lockedUntil }
                    }
                assertThat(locks).containsExactly(t1, t1)
            }

        @Test
        fun `unlockCancelled - the worker that ran it - clears the lock, the task stays CANCELLED`() =
            runBlocking<Unit> {
                val id = cancelledRunningTask()

                val unlocked = store.transaction { store.unlockCancelled(it, id, "w1") }

                // Assert
                assertThat(unlocked).isTrue()
                val record = store.transaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.lockedBy).isNull()
                assertThat(record.lockedUntil).isNull()
            }

        @Test
        fun `unlockExpiredCancelled - one lock expired, one still held - clears the expired one only`() =
            runBlocking<Unit> {
                // Arrange
                val expired = cancelledRunningTask("Ada")
                val held = cancelledRunningTask("Bob")
                store.transaction { store.holdCancelled(it, held, "w1", t1.plusSeconds(60)) }

                val cleared = store.transaction { store.unlockExpiredCancelled(it, t1.plusSeconds(1)) }

                // Assert
                assertThat(cleared).isEqualTo(1)
                val owners = store.transaction { tx -> listOf(expired, held).map { store.find(tx, it)!!.lockedBy } }
                assertThat(owners).containsExactly(null, "w1")
            }
    }

    /** A planned cycle waits for the handlers of its predecessor: cancelled tasks that still have a lock (ADR 0061). */
    @Nested
    inner class HandlersOfAPredecessor {
        private val cycleStore get() = store.cycles!!
        private val types = setOf("reminder-run")

        /** A cycle that was started at [t0] and has left ACTIVE for [status]. */
        private suspend fun cycleIn(status: CycleStatus): Long =
            store.transaction { tx ->
                val id = cycleStore.insertCycle(tx, NewCycle.started(null, "invoice-run", "October", t0, "ops"))
                cycleStore.updateCycleStatus(tx, id, setOf(CycleStatus.ACTIVE), status, t0)
                id
            }

        /** A planned cycle of the other type that starts after [predecessor]. */
        private suspend fun plannedBehind(
            predecessor: Long?,
            end: PredecessorEnd?,
        ): Long =
            store.transaction {
                val planned = CycleStatus.PLANNED
                cycleStore.insertCycle(
                    it,
                    NewCycle(
                        null,
                        "reminder-run",
                        "Reminders",
                        t0,
                        "ops",
                        planned,
                        null,
                        predecessor,
                        end,
                        null,
                        false,
                    ),
                )
            }

        /** A task of [cycle] that w1 claimed with a lock until [t1] and an operator cancelled while it ran. */
        private suspend fun cancelledRunningTask(cycle: Long): Long {
            val id = store.transaction { store.insert(it, pending("invoice", "Ada").inLane(CycleLane.of(cycle))).id }
            store.transaction { store.claim(it, "w1", setOf("invoice"), 1, t0, lockedUntil = t1) }
            store.transaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }
            return id
        }

        private suspend fun dueIds(now: Instant = t0): List<Long> =
            store.transaction { tx -> cycleStore.dueCycles(tx, types, now).map { it.id } }

        private suspend fun lockedDue(
            id: Long,
            now: Instant = t0,
        ): Long? = store.transaction { cycleStore.lockDueCycle(it, id, now)?.id }

        @Test
        fun `dueCycles - cancelled predecessor, a cancelled task of it has a lock - not due, not locked`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                cancelledRunningTask(predecessor)
                val successor = plannedBehind(predecessor, PredecessorEnd.ANY)

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).isEmpty()
                assertThat(lockedDue(successor)).isNull()
            }

        @Test
        fun `dueCycles - cancelled predecessor, the worker has cleared the lock - due and locked`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                val task = cancelledRunningTask(predecessor)
                val successor = plannedBehind(predecessor, PredecessorEnd.ANY)
                store.transaction { store.unlockCancelled(it, task, "w1") }

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(successor)
                assertThat(lockedDue(successor)).isEqualTo(successor)
            }

        @Test
        fun `dueCycles - lock of the cancelled task expired, sweep not yet run - not due`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                cancelledRunningTask(predecessor)
                plannedBehind(predecessor, PredecessorEnd.ANY)
                val afterTheLock = t1.plusSeconds(60)

                // Act
                val due = dueIds(afterTheLock)

                // Assert
                assertThat(due).isEmpty()
            }

        @Test
        fun `dueCycles - lock of the cancelled task expired and the sweep has cleared it - due`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                cancelledRunningTask(predecessor)
                val successor = plannedBehind(predecessor, PredecessorEnd.ANY)
                val afterTheLock = t1.plusSeconds(60)
                store.transaction { store.unlockExpiredCancelled(it, afterTheLock) }

                // Act
                val due = dueIds(afterTheLock)

                // Assert
                assertThat(due).containsExactly(successor)
            }

        /**
         * A planned cycle behind a cycle that was cancelled at [at], after the lock of its one running task
         * had expired: the worker that ran the task was gone before the cancel. Returns the planned cycle.
         */
        private suspend fun plannedBehindACycleCancelledAfterItsLockExpired(at: Instant): Long {
            val started = NewCycle.started<Long>(null, "invoice-run", null, t0, "ops")
            val predecessor = store.transaction { cycleStore.insertCycle(it, started) }
            val lane = CycleLane.of(predecessor)
            store.transaction { store.insert(it, pending("invoice", "Ada").inLane(lane)) }
            store.transaction { store.claim(it, "w1", setOf("invoice"), 1, t0, lockedUntil = t1) }
            store.transaction { tx ->
                val active = setOf(CycleStatus.ACTIVE)
                cycleStore.updateCycleStatus(tx, predecessor, active, CycleStatus.CANCELLED, at)
                cycleStore.cancelLane(tx, lane, at)
            }
            return plannedBehind(predecessor, PredecessorEnd.ANY)
        }

        @Test
        fun `dueCycles - task had an expired lock when its cycle was cancelled, sweep not yet run - not due`() =
            runBlocking<Unit> {
                // Arrange
                val afterTheLock = t1.plusSeconds(60)
                plannedBehindACycleCancelledAfterItsLockExpired(afterTheLock)

                // Act
                val due = dueIds(afterTheLock)

                // Assert
                assertThat(due).isEmpty()
            }

        @Test
        fun `dueCycles - task had an expired lock when its cycle was cancelled, the sweep has run - due`() =
            runBlocking<Unit> {
                // Arrange
                val afterTheLock = t1.plusSeconds(60)
                val successor = plannedBehindACycleCancelledAfterItsLockExpired(afterTheLock)
                store.transaction { store.unlockExpiredCancelled(it, afterTheLock) }

                // Act
                val due = dueIds(afterTheLock)

                // Assert
                assertThat(due).containsExactly(successor)
            }

        @ParameterizedTest
        @EnumSource(PredecessorEnd::class)
        fun `dueCycles - finished predecessor, a cancelled task of it has a lock - not due`(end: PredecessorEnd) =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.FINISHED)
                cancelledRunningTask(predecessor)
                plannedBehind(predecessor, end)

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).isEmpty()
            }

        @ParameterizedTest
        @EnumSource(PredecessorEnd::class)
        fun `dueCycles - finished predecessor, the worker has cleared the lock - due`(end: PredecessorEnd) =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.FINISHED)
                val task = cancelledRunningTask(predecessor)
                val successor = plannedBehind(predecessor, end)
                store.transaction { store.unlockCancelled(it, task, "w1") }

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(successor)
            }

        @Test
        fun `dueCycles - the locked cancelled task belongs to another cycle - due`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                cancelledRunningTask(cycleIn(CycleStatus.CANCELLED))
                val successor = plannedBehind(predecessor, PredecessorEnd.ANY)

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(successor)
            }

        @Test
        fun `dueCycles - cancelled predecessor whose cancelled tasks never ran - due`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                val lane = CycleLane.of(predecessor)
                val neverRan = pending("invoice", "Ada", status = TaskStatus.CANCELLED).inLane(lane)
                store.transaction { store.insert(it, neverRan) }
                val successor = plannedBehind(predecessor, PredecessorEnd.ANY)

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(successor)
            }

        @Test
        fun `dueCycles - no predecessor, a cancelled task of some cycle has a lock - due`() =
            runBlocking<Unit> {
                // Arrange
                cancelledRunningTask(cycleIn(CycleStatus.CANCELLED))
                val alone = plannedBehind(null, null)

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(alone)
            }
    }

    @Nested
    inner class Finish {
        @Test
        fun `finish - retry of a restarted task that had a result - result and finish time are cleared`() =
            runBlocking<Unit> {
                // Arrange: rejected with a result, restarted by an operator, claimed again
                val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val first = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val rejected = Outcome.Rejected("""{"sentences":0}""", "empty")
                store.transaction { store.finish(it, id, first.version, rejected, t0) }
                store.transaction { store.move(it, id, setOf(TaskStatus.FAILED), TaskStatus.PENDING, null, t0) }
                val second = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                store.transaction { store.finish(it, id, second.version, Outcome.Retry(t1, "mail server down"), t0) }

                // Assert
                val record = store.transaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.result).isNull()
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `finish - succeeded - SUCCEEDED without lock or error and a bumped version`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val applied =
                    store.transaction {
                        store.finish(
                            it,
                            claimed.id,
                            claimed.version,
                            Outcome.Succeeded(),
                            t1,
                        )
                    }

                // Assert
                assertThat(applied).isTrue()
                val record = store.transaction { store.find(it, claimed.id) }!!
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
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val outcome = Outcome.Retry(t0.plusSeconds(30), "downstream is down")

                val applied = store.transaction { store.finish(it, claimed.id, claimed.version, outcome, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.transaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(t0.plusSeconds(30))
                assertThat(record.lastError).isEqualTo("downstream is down")
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `finish - deferred - SCHEDULED at the run time with the reason, the claim's attempt taken back`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val deferred = Outcome.Deferred(t0.plusSeconds(3600), "quota used up")

                val applied = store.transaction { store.finish(it, claimed.id, claimed.version, deferred, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.transaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(t0.plusSeconds(3600))
                assertThat(record.statusReason).isEqualTo("quota used up")
                assertThat(record.attempts).isZero()
                assertThat(record.lockedBy).isNull()
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `finish - handed over - ON_HOLD with the reason, unlocked, without a finish time`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val handedOver = Outcome.HandedOver("lines do not add up")

                val applied = store.transaction { store.finish(it, claimed.id, claimed.version, handedOver, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.transaction { store.find(it, claimed.id) }!!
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
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val failed = Outcome.Failed("gave up")
                val applied = store.transaction { store.finish(it, claimed.id, claimed.version, failed, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.transaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.runAt).isEqualTo(t0)
                assertThat(record.lastError).isEqualTo("gave up")
                assertThat(record.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `finish - version moved on - returns false and leaves the row as it is`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val applied =
                    store.transaction {
                        store.finish(
                            it,
                            claimed.id,
                            claimed.version + 1,
                            Outcome.Succeeded(),
                            t1,
                        )
                    }

                // Assert
                assertThat(applied).isFalse()
                assertThat(store.transaction { store.find(it, claimed.id) }!!.status).isEqualTo(TaskStatus.RUNNING)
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
                val pending = store.transaction { store.insert(it, pending("greet", "Dan")).id }

                val removed = store.transaction { store.deleteFinished(it, "greet", t1.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(store.transaction { store.find(it, old) }).isNull()
                assertThat(store.transaction { store.find(it, young) }).isNotNull()
                assertThat(store.transaction { store.find(it, pending) }).isNotNull()
            }

        @Test
        fun `deleteFinished - failed task older and younger than the cut-off - the older goes, the younger stays`() =
            runBlocking<Unit> {
                // Arrange: both fail at t1
                val failed = store.transaction { store.insert(it, pending("greet", "Cleo")).id }
                claimAndFail(failed)
                val later = store.transaction { store.insert(it, pending("greet", "Dan")).id }
                claimAndFail(later)

                val before = store.transaction { store.deleteFinished(it, "greet", t1, 100) }
                val after = store.transaction { store.deleteFinished(it, "greet", t1.plusSeconds(1), 100) }

                // Assert
                assertThat(before).isZero()
                assertThat(after).isEqualTo(2)
            }

        @Test
        fun `deleteFinished - cancelled by SQL without a finish time - expires by its creation time`() =
            runBlocking<Unit> {
                // Arrange: inserted CANCELLED as an SQL recipe might leave it, created at t0
                val cancelled = pending("greet", "Ada", status = TaskStatus.CANCELLED)
                val id = store.transaction { store.insert(it, cancelled).id }

                val removed = store.transaction { store.deleteFinished(it, "greet", t0.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(store.transaction { store.find(it, id) }).isNull()
            }

        @Test
        fun `deleteFinished - every finished status and a waiting task past the cut-off - the waiting one stays`() =
            runBlocking<Unit> {
                // Arrange
                val refused = store.transaction { store.insert(it, pending("greet", "Bob")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                store.transaction { store.finish(it, refused, claimed.version, Outcome.Rejected(null, "rude"), t0) }
                val waiting = insertInEveryFinishedStatusAndHeld()

                val removed = store.transaction { store.deleteFinished(it, "greet", t0.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isEqualTo(4)
                assertThat(store.transaction { store.search(it, TaskQuery()) }.map { it.id }).containsExactly(waiting)
            }

        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
        fun `deleteFinished - one finished status asked - only its expired row goes`(status: TaskStatus) =
            runBlocking<Unit> {
                insertInEveryFinishedStatusAndHeld()

                val removed =
                    store.transaction { store.deleteFinished(it, "greet", setOf(status), t0.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isEqualTo(1)
                val left = store.transaction { store.search(it, TaskQuery()) }.map { it.status }
                assertThat(left).hasSize(3).doesNotContain(status)
            }

        @Test
        fun `archiveFinished - every finished status and a waiting task past the cut-off - the waiting one stays`() =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                val waiting = insertInEveryFinishedStatusAndHeld()

                val moved = store.transaction { store.archiveFinished(it, "greet", t0.plusSeconds(1), 100, archive) }

                // Assert
                assertThat(moved).isEqualTo(3)
                assertThat(archivedCount(archive)).isEqualTo(3)
                assertThat(store.transaction { store.search(it, TaskQuery()) }.map { it.id }).containsExactly(waiting)
            }

        @ParameterizedTest
        @EnumSource(TaskStatus::class, names = ["SUCCEEDED", "FAILED", "CANCELLED"])
        fun `archiveFinished - one finished status asked - only its expired row moves`(status: TaskStatus) =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                insertInEveryFinishedStatusAndHeld()

                val moved =
                    store.transaction {
                        store.archiveFinished(it, "greet", setOf(status), t0.plusSeconds(1), 100, archive)
                    }

                // Assert
                assertThat(moved).isEqualTo(1)
                val left = store.transaction { store.search(it, TaskQuery()) }.map { it.status }
                assertThat(left).hasSize(3).doesNotContain(status)
            }

        @Test
        fun `deleteFinished - another task type - is left alone`() =
            runBlocking<Unit> {
                val other = finished("other", "Ada", at = t1)

                val removed = store.transaction { store.deleteFinished(it, "greet", t1.plusSeconds(1), 100) }

                // Assert
                assertThat(removed).isZero()
                assertThat(store.transaction { store.find(it, other) }).isNotNull()
            }

        @Test
        fun `deleteFinished - limit below the expired count - removes only that many`() =
            runBlocking<Unit> {
                repeat(3) { finished("greet", guest(it), at = t1) }

                val removed = store.transaction { store.deleteFinished(it, "greet", t1.plusSeconds(1), 2) }

                assertThat(removed).isEqualTo(2)
            }

        @Test
        fun `deleteFinished - only SUCCEEDED asked - the expired success goes, the expired cancellation stays`() =
            runBlocking<Unit> {
                // Arrange
                val succeeded = finished("greet", "Ada", at = t1)
                val cancelled =
                    store.transaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Bob", status = TaskStatus.CANCELLED),
                            ).id
                    }

                val removed =
                    store.transaction {
                        store.deleteFinished(it, "greet", setOf(TaskStatus.SUCCEEDED), t1.plusSeconds(1), 100)
                    }

                // Assert
                assertThat(removed).isEqualTo(1)
                assertThat(store.transaction { store.find(it, succeeded) }).isNull()
                assertThat(store.transaction { store.find(it, cancelled) }).isNotNull()
            }

        @Test
        fun `archiveFinished - only CANCELLED asked - the expired cancellation moves, the expired success stays`() =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                val succeeded = finished("greet", "Ada", at = t1)
                val cancelled =
                    store.transaction {
                        store
                            .insert(
                                it,
                                pending("greet", "Bob", status = TaskStatus.CANCELLED),
                            ).id
                    }

                val moved =
                    store.transaction {
                        store.archiveFinished(it, "greet", setOf(TaskStatus.CANCELLED), t1.plusSeconds(1), 100, archive)
                    }

                // Assert
                assertThat(moved).isEqualTo(1)
                assertThat(store.transaction { store.find(it, cancelled) }).isNull()
                assertThat(store.transaction { store.find(it, succeeded) }).isNotNull()
                assertThat(archivedCount(archive)).isEqualTo(1)
            }

        @Test
        fun `archiveFinished - expired task - is moved to the archive table with its columns`() =
            runBlocking<Unit> {
                // Arrange
                val archive = createArchiveTable()
                val id = finished("greet", "Ada", at = t1)

                val moved = store.transaction { store.archiveFinished(it, "greet", t1.plusSeconds(1), 100, archive) }

                // Assert
                assertThat(moved).isEqualTo(1)
                assertThat(store.transaction { store.find(it, id) }).isNull()
                assertThat(archivedCount(archive)).isEqualTo(1)
            }

        /** One row per finished status and a held one, created at t0; the id of the held row. */
        private suspend fun insertInEveryFinishedStatusAndHeld(): Long =
            store.transaction { tx ->
                store.insert(tx, pending("greet", "Ada", status = TaskStatus.SUCCEEDED))
                store.insert(tx, pending("greet", "Cleo", status = TaskStatus.FAILED))
                store.insert(tx, pending("greet", "Dan", status = TaskStatus.CANCELLED))
                store.insert(tx, pending("greet", "Eve", status = TaskStatus.ON_HOLD)).id
            }

        private suspend fun finished(
            type: String,
            name: String,
            at: Instant,
        ): Long {
            val id = store.transaction { store.insert(it, pending(type, name)).id }
            val claimed = store.transaction { store.claim(it, "w1", setOf(type), 100, t0) }.single { it.id == id }
            store.transaction { store.finish(it, id, claimed.version, Outcome.Succeeded(), at) }
            return id
        }

        private suspend fun claimAndFail(id: Long) {
            val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 100, t0) }.single { it.id == id }
            store.transaction { store.finish(it, id, claimed.version, Outcome.Failed("broken"), t1) }
        }
    }

    @Nested
    inner class Results {
        @Test
        fun `finish - succeeded with a result and provenance - both are stored and read back`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val outcome = Outcome.Succeeded("""{"score": 7}""", mapOf("model" to "m1"))

                val applied = store.transaction { store.finish(it, claimed.id, claimed.version, outcome, t1) }

                // Assert
                assertThat(applied).isTrue()
                val record = store.transaction { store.find(it, claimed.id) }!!
                assertThat(record.result!!.normalised()).isEqualTo("""{"score":7}""")
                assertThat(record.provenance).containsExactlyEntriesOf(mapOf("model" to "m1"))
            }

        @Test
        fun `finish - rejected - FAILED with result, reason and finish time`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val outcome = Outcome.Rejected("""{"score": 500}""", "out of range")

                store.transaction { store.finish(it, claimed.id, claimed.version, outcome, t1) }

                // Assert
                val record = store.transaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.FAILED)
                assertThat(record.result!!.normalised()).isEqualTo("""{"score":500}""")
                assertThat(record.statusReason).isEqualTo("out of range")
                assertThat(record.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `insert - preview given - find reads it back`() =
            runBlocking<Unit> {
                val task = NewTask<Long>(null, "greet", json("{}"), t0, TaskStatus.PENDING, t0, preview = "Greet Ada")

                val id = store.transaction { store.insert(it, task).id }

                assertThat(store.transaction { store.find(it, id) }!!.preview).isEqualTo("Greet Ada")
            }
    }

    @Nested
    inner class Release {
        @Test
        fun `release - running task - PENDING without lock, attempts kept`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val released = store.transaction { store.release(it, claimed.id, claimed.version) }

                // Assert
                assertThat(released).isTrue()
                val record = store.transaction { store.find(it, claimed.id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.lockedBy).isNull()
                assertThat(record.attempts).isEqualTo(1)
            }

        @Test
        fun `release - version moved on - returns false and the row stays as it is`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                val released = store.transaction { store.release(it, claimed.id, claimed.version + 1) }

                // Assert
                assertThat(released).isFalse()
                assertThat(store.transaction { store.find(it, claimed.id) }!!.status).isEqualTo(TaskStatus.RUNNING)
            }
    }

    @Nested
    inner class Search {
        @Test
        fun `search - no filter - every task, newest first`() =
            runBlocking<Unit> {
                // Arrange
                val older = store.transaction { store.insert(it, task("greet", createdAt = t0)).id }
                val newer = store.transaction { store.insert(it, task("remind", createdAt = t1)).id }

                val found = store.transaction { store.search(it, TaskQuery()) }

                assertThat(found.map { it.id }).containsExactly(newer, older)
            }

        @Test
        fun `search - creator, type, status and correlation - only the task matching all four`() =
            runBlocking<Unit> {
                // Arrange
                val match =
                    store.transaction {
                        store.insert(it, task("greet", createdBy = "ticket-agent", correlationId = "ticket-4711")).id
                    }
                store.transaction {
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

                val found = store.transaction { store.search(it, query) }

                assertThat(found.map { it.id }).containsExactly(match)
            }

        @Test
        fun `search - more matches than the limit - the newest up to the limit`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { tx ->
                    (0L..4L).forEach { store.insert(tx, task("greet", createdAt = t0.plusSeconds(it))).id }
                }

                val found = store.transaction { store.search(it, TaskQuery(limit = 2)) }

                assertThat(found.map { it.createdAt }).containsExactly(t0.plusSeconds(4), t0.plusSeconds(3))
            }

        @Test
        fun `search - lane and parent - only the follow-up of that parent in that lane`() =
            runBlocking<Unit> {
                // Arrange
                val parent = store.transaction { store.insert(it, task("greet", lane = "october")).id }
                val followUp =
                    store.transaction { store.insert(it, task("remind", lane = "october", parentId = parent)).id }
                store.transaction { tx ->
                    store.insert(tx, task("remind", lane = "november", parentId = parent)).id
                    store.insert(tx, task("remind", lane = "october")).id
                }

                val found = store.transaction { store.search(it, TaskQuery(lane = "october", parentId = parent)) }

                assertThat(found.map { it.id }).containsExactly(followUp)
            }

        @Test
        fun `search - pages after the last task of the one before - every task once, in order, ties included`() =
            runBlocking<Unit> {
                // Arrange: three of five tasks share their creation time
                store.transaction { tx ->
                    listOf(
                        t0,
                        t1,
                        t1,
                        t1,
                        t1.plusSeconds(1),
                    ).forEach { store.insert(tx, task("greet", createdAt = it)).id }
                }
                val all = store.transaction { store.search(it, TaskQuery()) }
                val first = store.transaction { store.search(it, TaskQuery(limit = 2)) }
                val second = store.transaction { store.search(it, TaskQuery(limit = 2).after(first.last())) }

                val third = store.transaction { store.search(it, TaskQuery(limit = 2).after(second.last())) }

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
        fun `backlog - tasks in open and finished statuses - counts the open ones per type and status`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { tx ->
                    store.insert(tx, pending("greet", "Ada")).id
                    store.insert(tx, pending("greet", "Bob")).id
                    store.insert(tx, pending("greet", "Cleo", status = TaskStatus.ON_HOLD)).id
                    store.insert(tx, pending("greet", "Dan", status = TaskStatus.SUCCEEDED)).id
                    store.insert(tx, pending("greet", "Gus", status = TaskStatus.FAILED)).id
                    store.insert(tx, pending("remind", "Eve", status = TaskStatus.ON_HOLD)).id
                    store.insert(tx, pending("archive", "Fay", status = TaskStatus.CANCELLED)).id
                }

                val backlog = store.transaction { store.backlog(it, t0) }

                // Assert
                assertThat(backlog.map { it.type }).containsExactly("greet", "remind")
                val greet = backlog.first { it.type == "greet" }
                assertThat(greet.count(TaskStatus.PENDING)).isEqualTo(2)
                assertThat(greet.count(TaskStatus.ON_HOLD)).isEqualTo(1)
                assertThat(greet.count(TaskStatus.RUNNING)).isZero()
                assertThat(greet.counts.keys)
                    .doesNotContain(TaskStatus.SUCCEEDED, TaskStatus.FAILED, TaskStatus.CANCELLED)
                assertThat(backlog.first { it.type == "remind" }.count(TaskStatus.ON_HOLD)).isEqualTo(1)
            }

        @Test
        fun `backlog - retry and deferral waiting for their run time - both counted under SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                retriedAndDeferred(runAt = t0.plusSeconds(30))

                val backlog = store.transaction { store.backlog(it, t1) }.single()

                assertThat(backlog.count(TaskStatus.SCHEDULED)).isEqualTo(2)
            }

        @Test
        fun `backlog - pending task and an overdue scheduled one not yet promoted - oldestDue is its run time`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { tx ->
                    store.insert(tx, pending("greet", "Ada", runAt = t0.plusSeconds(30))).id
                    store.insert(tx, pending("greet", "Bob", runAt = t0, status = TaskStatus.SCHEDULED)).id
                }

                val backlog = store.transaction { store.backlog(it, t1) }.single()

                assertThat(backlog.oldestDue).isEqualTo(t0)
            }

        @Test
        fun `backlog - scheduled task ahead and a running one - oldestDue is null`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { tx ->
                    store.insert(tx, pending("greet", "Ada")).id
                    store.insert(tx, pending("greet", "Bob", runAt = t1, status = TaskStatus.SCHEDULED)).id
                }
                store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }

                val backlog = store.transaction { store.backlog(it, t0) }.single()

                // Assert
                assertThat(backlog.count(TaskStatus.RUNNING)).isEqualTo(1)
                assertThat(backlog.count(TaskStatus.SCHEDULED)).isEqualTo(1)
                assertThat(backlog.oldestDue).isNull()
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
            val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }
            store.transaction { store.move(it, id, setOf(TaskStatus.PENDING), status, null, t0) }

            val from = TaskStatusTransitions.restartable
            val moved = store.transaction { store.move(it, id, from, TaskStatus.PENDING, null, t1) }

            // Assert
            assertThat(moved).isEqualTo(status)
            val record = store.transaction { store.find(it, id) }!!
            assertThat(record.status).isEqualTo(TaskStatus.PENDING)
            assertThat(record.finishedAt).isNull()
        }

        @Test
        fun `move - cancelled task that still has its lock - changes nothing and returns null`() =
            runBlocking<Unit> {
                // Arrange: claimed by w1, then cancelled; the cancel keeps the lock
                val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }
                store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }
                store.transaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }
                val cancelled = store.transaction { store.find(it, id) }!!

                val moved =
                    store.transaction {
                        store.move(it, id, TaskStatusTransitions.restartable, TaskStatus.PENDING, null, t1)
                    }

                // Assert
                assertThat(moved).isNull()
                val record = store.transaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.lockedBy).isEqualTo("w1")
                assertThat(record.version).isEqualTo(cancelled.version)
            }

        @Test
        fun `move - task in a source status - writes status, reason and finish time, returns the status left`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }

                val moved =
                    store.transaction {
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
                val record = store.transaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.statusReason).isEqualTo("duplicate")
                assertThat(record.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `move - running task to an open status without a reason - clears the lock and keeps the last error`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                store.transaction { store.finish(it, id, claimed.version, Outcome.Retry(t0, "timeout"), t0) }
                store.transaction { store.promoteDue(it, t0) }
                val again = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()

                store.transaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.PENDING, null, t1) }

                // Assert
                val record = store.transaction { store.find(it, id) }!!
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
                    store.transaction { tx ->
                        listOf(
                            store
                                .insert(
                                    tx,
                                    pending("greet", "Ada", runAt = later, status = TaskStatus.CANCELLED),
                                ).id,
                            store.insert(tx, pending("greet", "Bob", status = TaskStatus.CANCELLED)).id,
                        )
                    }

                // Act
                store.transaction { tx ->
                    listOf(ahead, past).forEach {
                        store.move(tx, it, setOf(TaskStatus.CANCELLED), TaskStatus.PENDING, null, t1)
                    }
                }

                // Assert
                val runAt = store.transaction { tx -> listOf(ahead, past).map { store.find(tx, it)!!.runAt } }
                assertThat(runAt).containsExactly(t1, t0)
            }

        @Test
        fun `move - running task cancelled - CANCELLED with a finish time, the worker's lock kept`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }
                store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0, lockedUntil = t1) }

                store.transaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }

                // Assert
                val record = store.transaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.finishedAt).isEqualTo(t0)
                assertThat(record.lockedBy).isEqualTo("w1")
                assertThat(record.lockedUntil).isEqualTo(t1)
            }

        @Test
        fun `move - task in another status - returns null and leaves the row unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.transaction { store.insert(it, pending("greet", "Ada")).id }

                val moved =
                    store.transaction {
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
                val record = store.transaction { store.find(it, id) }!!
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
                    store.transaction {
                        store
                            .insert(
                                it,
                                pending("refund", "Ada", status = TaskStatus.ON_HOLD),
                            ).id
                    }

                // Assert
                val record = store.transaction { store.find(it, id) }!!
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

                val ids = store.transaction { tx -> store.insertAll(tx, tasks).map { it.id } }

                // Assert
                val reasons = store.transaction { tx -> ids.map { store.find(tx, it)!!.statusReason } }
                assertThat(reasons).containsExactly(HELD_REASON, null)
            }

        @Test
        fun `resume - held task that is due - PENDING, the reason cleared, actor and time stored`() =
            runBlocking<Unit> {
                // Arrange
                val id =
                    store.transaction {
                        store
                            .insert(
                                it,
                                pending("refund", "Ada", status = TaskStatus.ON_HOLD),
                            ).id
                    }

                val resumed = store.transaction { store.resume(it, id, "grace", t1) }

                // Assert
                assertThat(resumed).isTrue()
                val record = store.transaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.statusReason).isNull()
                assertThat(record.resumedBy).isEqualTo("grace")
                assertThat(record.resumedAt).isEqualTo(t1)
                assertThat(record.version).isOne()
            }

        @Test
        fun `resume - held task with a later run time - SCHEDULED with that run time`() =
            runBlocking<Unit> {
                // Arrange
                val later = pending("refund", "Ada", runAt = t1, status = TaskStatus.ON_HOLD)
                val id = store.transaction { store.insert(it, later).id }

                store.transaction { store.resume(it, id, "grace", t0) }

                // Assert
                val record = store.transaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.runAt).isEqualTo(t1)
            }

        @Test
        fun `resume - task not held - returns false and leaves it PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.transaction { store.insert(it, pending("refund", "Ada")).id }

                val resumed = store.transaction { store.resume(it, id, "grace", t1) }

                // Assert
                assertThat(resumed).isFalse()
                val record = store.transaction { store.find(it, id) }!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.resumedBy).isNull()
            }

        @Test
        fun `move - pending task to ON_HOLD with a reason - stores the reason, no finish time, no lock`() =
            runBlocking<Unit> {
                // Arrange
                val id = store.transaction { store.insert(it, pending("refund", "Ada")).id }

                val left =
                    store.transaction {
                        store.move(it, id, setOf(TaskStatus.PENDING), TaskStatus.ON_HOLD, "address unclear", t1)
                    }

                // Assert
                assertThat(left).isEqualTo(TaskStatus.PENDING)
                val record = store.transaction { store.find(it, id) }!!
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
                    store.transaction { tx ->
                        listOf(
                            "Ada",
                            "Bob",
                        ).map { store.insert(tx, pending("refund", it, status = TaskStatus.ON_HOLD)).id }
                    }

                // Act
                store.transaction { tx ->
                    store.move(tx, withReason, setOf(TaskStatus.ON_HOLD), TaskStatus.CANCELLED, "duplicate claim", t1)
                    store.move(tx, without, setOf(TaskStatus.ON_HOLD), TaskStatus.CANCELLED, null, t1)
                }

                // Assert
                val reasons =
                    store.transaction { tx ->
                        listOf(withReason, without).map { store.find(tx, it)!!.statusReason }
                    }
                assertThat(reasons).containsExactly("duplicate claim", HELD_REASON)
            }

        @Test
        fun `resumeLane - tasks held with the reason, another reason, another lane - resumes only the first`() =
            runBlocking<Unit> {
                // Arrange
                val held = TaskStatus.ON_HOLD
                // In this order: the same reason, another type with it, another reason, another lane
                val ids =
                    store.transaction { tx ->
                        val other = store.insert(tx, pending("refund", "Cleo").inLane("batch-7")).id
                        store.move(tx, other, setOf(TaskStatus.PENDING), held, "address unclear", t0)
                        listOf(
                            store.insert(tx, pending("refund", "Ada", status = held).inLane("batch-7")).id,
                            store.insert(tx, pending("notify", "Bob", status = held).inLane("batch-7")).id,
                            other,
                            store.insert(tx, pending("refund", "Dan", status = held).inLane("batch-8")).id,
                        )
                    }

                val resumed = store.transaction { store.resumeLane(it, "batch-7", HELD_REASON, "grace", t1) }

                // Assert
                assertThat(resumed).isEqualTo(2)
                val tasks =
                    store.transaction { tx -> ids.map { store.find(tx, it)!! } }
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
            store.transaction { tx ->
                store.insert(tx, pending("greet", "Ada"))
                val first = store.claim(tx, "w1", setOf("greet"), 1, t0).single()
                store.finish(tx, first.id, first.version, Outcome.Retry(t0, DOWN), t0)
                store.promoteDue(tx, t0)
                store.claim(tx, "w1", setOf("greet"), 1, t0).single()
            }

        /** A task whose first attempt failed with [DOWN] and that waits for its next one at [t1]. */
        private suspend fun failedOnce(): Long =
            store.transaction { tx ->
                store.insert(tx, pending("greet", "Ada"))
                val first = store.claim(tx, "w1", setOf("greet"), 1, t0).single()
                store.finish(tx, first.id, first.version, Outcome.Retry(t1, DOWN), t0)
                first.id
            }

        /** A task whose first attempt failed with [DOWN] and whose second run was deferred until [runAt]. */
        private suspend fun deferredAfterAFailure(runAt: Instant): Long {
            val again = runningAgain()
            store.transaction { store.finish(it, again.id, again.version, Outcome.Deferred(runAt, QUOTA), t0) }
            return again.id
        }

        private suspend fun find(id: Long) = store.transaction { store.find(it, id) }!!

        @Test
        fun `finish - handed over after a failed attempt - the reason beside the error of that attempt`() =
            runBlocking<Unit> {
                // Arrange
                val again = runningAgain()
                val handedOver = Outcome.HandedOver("lines do not add up")

                store.transaction { store.finish(it, again.id, again.version, handedOver, t1) }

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
                val deferred = Outcome.Deferred(t1, QUOTA)

                store.transaction { store.finish(it, again.id, again.version, deferred, t0) }

                // Assert
                val record = find(again.id)
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.statusReason).isEqualTo(QUOTA)
                assertThat(record.lastError).isEqualTo(DOWN)
            }

        @Test
        fun `finish - handed over on the first run - the reason and no error`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { store.insert(it, pending("greet", "Ada")) }
                val claimed = store.transaction { store.claim(it, "w1", setOf("greet"), 1, t0) }.single()
                val handedOver = Outcome.HandedOver("lines do not add up")

                store.transaction { store.finish(it, claimed.id, claimed.version, handedOver, t1) }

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
                val rejected = Outcome.Rejected("""{"score": 500}""", "out of range")

                store.transaction { store.finish(it, again.id, again.version, rejected, t1) }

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
                val outcomes = listOf(Outcome.Retry(t1, "timeout"), Outcome.Failed("timeout"))
                val claimed =
                    outcomes.map {
                        deferredAfterAFailure(t0)
                        store.transaction { tx ->
                            store.promoteDue(tx, t0)
                            store.claim(tx, "w1", setOf("greet"), 1, t0).single()
                        }
                    }

                // Act
                store.transaction { tx ->
                    claimed.zip(outcomes).forEach { (task, outcome) ->
                        store.finish(tx, task.id, task.version, outcome, t1)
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
                    store.transaction { tx ->
                        store.promoteDue(tx, t0)
                        store.claim(tx, "w1", setOf("greet"), 1, t0).single()
                    }

                store.transaction { store.finish(it, id, claimed.version, Outcome.Succeeded(), t1) }

                // Assert
                val record = find(id)
                assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(record.statusReason).isNull()
                assertThat(record.lastError).isNull()
            }

        @Test
        fun `promoteDue - deferred task that is due - PENDING without a reason, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val id = deferredAfterAFailure(t1)

                store.transaction { store.promoteDue(it, t1) }

                // Assert
                val record = find(id)
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.statusReason).isNull()
                assertThat(record.lastError).isEqualTo(DOWN)
            }

        @Test
        fun `promoteDue - deferred task that is not due - SCHEDULED with its reason`() =
            runBlocking<Unit> {
                // Arrange
                val id = deferredAfterAFailure(t1)

                store.transaction { store.promoteDue(it, t1.minusMillis(1)) }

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

                store.transaction {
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
                store.transaction {
                    store.move(it, id, setOf(TaskStatus.SCHEDULED), TaskStatus.ON_HOLD, "address unclear", t0)
                }

                store.transaction { store.resume(it, id, "grace", t0) }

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
                store.transaction { tx ->
                    store.move(tx, withReason, waiting, TaskStatus.CANCELLED, "customer withdrew", t1)
                    store.move(tx, without, waiting, TaskStatus.CANCELLED, null, t1)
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

                store.transaction { store.move(it, id, setOf(TaskStatus.SCHEDULED), TaskStatus.CANCELLED, null, t1) }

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

                store.transaction { store.move(it, id, setOf(TaskStatus.SCHEDULED), TaskStatus.PENDING, null, t0) }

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
                store.transaction { tx ->
                    val waiting = setOf(TaskStatus.SCHEDULED)
                    store.move(tx, cancelled, waiting, TaskStatus.CANCELLED, "customer withdrew", t0)
                    store.move(tx, held, waiting, TaskStatus.ON_HOLD, "address unclear", t0)
                }

                // Act
                store.transaction { tx ->
                    store.move(tx, cancelled, setOf(TaskStatus.CANCELLED), TaskStatus.PENDING, null, t1)
                    store.move(tx, held, setOf(TaskStatus.ON_HOLD), TaskStatus.SUCCEEDED, null, t1)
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
                        store.transaction { tx ->
                            store.insert(tx, pending("greet", "Ada").withKey(key))
                            val first = store.claim(tx, "w1", setOf("greet"), 1, t0).single()
                            store.finish(tx, first.id, first.version, Outcome.Retry(t0, DOWN), t0)
                            store.promoteDue(tx, t0)
                            val again = store.claim(tx, "w1", setOf("greet"), 1, t0).single()
                            store.finish(tx, again.id, again.version, Outcome.Deferred(t1, QUOTA), t0)
                            again.id
                        }
                    }

                // Act
                store.transaction { tx ->
                    store.insert(tx, replacing("greet", "Bob", t1, TaskStatus.ON_HOLD).withKey("t-1"))
                    store.insert(tx, replacing("greet", "Bob", t1).withKey("t-2"))
                }

                // Assert
                val records = ids.map { find(it) }
                assertThat(records.map { it.status }).containsExactly(TaskStatus.ON_HOLD, TaskStatus.SCHEDULED)
                assertThat(records.map { it.statusReason }).containsExactly(HELD_REASON, null)
                assertThat(records.map { it.lastError }).containsOnly(DOWN)
            }

        @Test
        fun `releaseLane - task with an error held by the pause - the reason cleared, the error stays`() =
            runBlocking<Unit> {
                // Arrange
                val cycleStore = store.cycles!!
                val cycle =
                    store.transaction {
                        cycleStore.insertCycle(it, NewCycle.started(null, "invoice-run", "October", t0, "ops"))
                    }
                val lane = CycleLane.of(cycle)
                val id =
                    store.transaction { tx ->
                        store.insert(tx, pending("greet", "Ada").inLane(lane))
                        val first = store.claim(tx, "w1", setOf("greet"), 1, t0).single()
                        store.finish(tx, first.id, first.version, Outcome.Retry(t1, DOWN), t0)
                        first.id
                    }
                store.transaction { cycleStore.holdLane(it, lane, CycleStore.PAUSED_REASON, t0) }
                val paused = find(id)

                store.transaction { cycleStore.releaseLane(it, lane, CycleStore.PAUSED_REASON, t0) }

                // Assert
                val record = find(id)
                assertThat(paused.statusReason).isEqualTo(CycleStore.PAUSED_REASON)
                assertThat(paused.lastError).isEqualTo(DOWN)
                assertThat(record.status).isEqualTo(TaskStatus.SCHEDULED)
                assertThat(record.statusReason).isNull()
                assertThat(record.lastError).isEqualTo(DOWN)
            }
    }

    @Nested
    inner class ExecutionTimeouts {
        private val timeouts get() = store.executionTimeouts!!

        private suspend fun rows(): List<String> =
            store.transaction { tx -> timeouts.timeouts(tx).map { "${it.type} ${it.timeout} ${it.byCalendar}" } }

        @Test
        fun `setTimeout - two types - timeouts lists both by type, each of a fixed length`() =
            runBlocking<Unit> {
                store.transaction { tx ->
                    timeouts.setTimeout(tx, "send-invoice", Duration.ofMinutes(30))
                    timeouts.setTimeout(tx, "import-orders", Duration.ofMillis(1))
                }

                assertThat(rows()).containsExactly("import-orders PT0.001S false", "send-invoice PT30M false")
            }

        @Test
        fun `setTimeout - type that has a row - the row holds the new timeout`() =
            runBlocking<Unit> {
                store.transaction { timeouts.setTimeout(it, "import-orders", Duration.ofMinutes(30)) }

                store.transaction { timeouts.setTimeout(it, "import-orders", Duration.ofHours(36)) }

                assertThat(rows()).containsExactly("import-orders PT36H false")
            }

        @Test
        fun `removeTimeout - type with a row - returns true and leaves the row of the other type`() =
            runBlocking<Unit> {
                // Arrange
                store.transaction { tx ->
                    timeouts.setTimeout(tx, "send-invoice", Duration.ofMinutes(30))
                    timeouts.setTimeout(tx, "import-orders", Duration.ofMinutes(45))
                }

                val removed = store.transaction { timeouts.removeTimeout(it, "import-orders") }

                // Assert
                assertThat(removed).isTrue()
                assertThat(rows()).containsExactly("send-invoice PT30M false")
            }

        @Test
        fun `removeTimeout - type without a row - returns false`() =
            runBlocking<Unit> {
                val removed = store.transaction { timeouts.removeTimeout(it, "import-orders") }

                assertThat(removed).isFalse()
            }
    }

    @Nested
    inner class CycleRecurrences {
        private val recurrences get() = store.cycleRecurrences!!
        private val cycleStore get() = store.cycles!!
        private val twoHours = Duration.ofHours(2)

        private fun every(
            type: String,
            enabled: Boolean = true,
        ) = CycleRecurrenceSetting(type, enabled, twoHours, null, null)

        private suspend fun set(vararg settings: CycleRecurrenceSetting) =
            store.transaction { tx -> settings.forEach { recurrences.setRecurrence(tx, it) } }

        private suspend fun rows(): List<String> =
            store.transaction { tx ->
                recurrences.recurrences(tx).map { "${it.type} ${it.enabled} ${it.every} ${it.cron} ${it.zone}" }
            }

        private suspend fun cycle(
            type: String,
            createdBy: String?,
            createdAt: Instant,
            status: CycleStatus = CycleStatus.ACTIVE,
        ): Long =
            store.transaction {
                val started = createdAt.takeIf { status != CycleStatus.PLANNED }
                val new =
                    NewCycle<Long>(null, type, null, createdAt, createdBy, status, null, null, null, started, false)
                cycleStore.insertCycle(it, new)
            }

        @Test
        fun `setRecurrence - an interval and a cron with a zone - recurrences lists both by type`() =
            runBlocking<Unit> {
                set(
                    CycleRecurrenceSetting("reminder-run", false, null, "0 3 * * *", "Europe/Berlin"),
                    every("invoice-run"),
                )

                assertThat(rows()).containsExactly(
                    "invoice-run true PT2H null null",
                    "reminder-run false null 0 3 * * * Europe/Berlin",
                )
            }

        @Test
        fun `setRecurrence - type with an interval gets a cron - the row holds the cron alone`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                set(CycleRecurrenceSetting("invoice-run", true, null, "0 3 * * *", null))

                assertThat(rows()).containsExactly("invoice-run true null 0 3 * * * null")
            }

        @Test
        fun `recurrences - interval of a fixed length - is not marked as one by the calendar`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val listed = store.transaction { recurrences.recurrences(it) }

                assertThat(listed.single().everyByCalendar).isFalse()
            }

        @Test
        fun `seedRecurrence - type with a row and type without - only the missing row is inserted`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run", enabled = false))

                store.transaction { tx ->
                    recurrences.seedRecurrence(tx, CycleRecurrenceSetting("invoice-run", true, null, "0 3 * * *", null))
                    recurrences.seedRecurrence(tx, every("reminder-run"))
                }

                assertThat(
                    rows(),
                ).containsExactly("invoice-run false PT2H null null", "reminder-run true PT2H null null")
            }

        @Test
        fun `removeRecurrence - type with and without a row - true, then false, and the row is gone`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val removed =
                    store.transaction { tx ->
                        listOf("invoice-run", "reminder-run").map { recurrences.removeRecurrence(tx, it) }
                    }

                // Assert
                assertThat(removed).containsExactly(true, false)
                assertThat(rows()).isEmpty()
            }

        @Test
        fun `typesToPlanFor - rows switched on and off, asked for and not - the asked ones switched on, by name`() =
            runBlocking<Unit> {
                // Arrange
                set(
                    every("reminder-run"),
                    every("invoice-run"),
                    every("archive-run", enabled = false),
                    every("export-run"),
                )
                val asked = listOf("reminder-run", "invoice-run", "archive-run", "payroll-run")

                val types = store.transaction { recurrences.typesToPlanFor(it, asked, "recurrence:") }

                assertThat(types).containsExactly("invoice-run", "reminder-run")
            }

        @Test
        fun `typesToPlanFor - no type asked for - empty`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val types = store.transaction { recurrences.typesToPlanFor(it, emptyList(), "recurrence:") }

                assertThat(types).isEmpty()
            }

        @ParameterizedTest
        @EnumSource(CycleStatus::class)
        fun `typesToPlanFor - type with a cycle of its recurrence in a status - left out unless the cycle has ended`(
            status: CycleStatus,
        ) = runBlocking<Unit> {
            // Arrange
            set(every("invoice-run"))
            cycle("invoice-run", "recurrence:invoice-run", t0, status)

            val types = store.transaction { recurrences.typesToPlanFor(it, listOf("invoice-run"), "recurrence:") }

            assertThat(
                types,
            ).describedAs("cycle %s", status).isEqualTo(if (status.isFinal) listOf("invoice-run") else emptyList())
        }

        @Test
        fun `typesToPlanFor - open cycles of another creator and another type's recurrence - returns the type`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))
                cycle("invoice-run", "ops", t0)
                cycle("invoice-run", null, t0)
                cycle("invoice-run", "recurrence:reminder-run", t0)
                cycle("reminder-run", "recurrence:invoice-run", t0)

                val types = store.transaction { recurrences.typesToPlanFor(it, listOf("invoice-run"), "recurrence:") }

                assertThat(types).containsExactly("invoice-run")
            }

        @Test
        fun `lockEnabled - row switched on - returns the row`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val locked = store.transaction { recurrences.lockEnabled(it, "invoice-run") }

                // Assert
                assertThat(locked?.type).isEqualTo("invoice-run")
                assertThat(locked?.every).isEqualTo(twoHours)
            }

        @ParameterizedTest
        @ValueSource(strings = ["archive-run", "payroll-run"])
        fun `lockEnabled - row switched off or no row - null`(type: String) =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"), every("archive-run", enabled = false))

                val locked = store.transaction { recurrences.lockEnabled(it, type) }

                assertThat(locked).isNull()
            }

        @Test
        fun `planning - block that reads and writes the store - runs once and returns its result`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val planned =
                    store.transaction { tx ->
                        recurrences.planning(tx, "invoice-run") {
                            recurrences.lockEnabled(tx, "invoice-run")
                            cycleStore.insertCycle(tx, NewCycle.started(null, "invoice-run", null, t0, "ops"))
                        }
                    }

                assertThat(store.transaction { cycleStore.findCycle(it, planned) }).isNotNull()
            }

        @Test
        fun `newestCycle - cycles of other types and creators around - the last created of type and creator`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                cycle("invoice-run", creator, t0)
                val newest = cycle("invoice-run", creator, t1)
                cycle("invoice-run", "ops", t1.plusSeconds(60))
                cycle("invoice-run", null, t1.plusSeconds(60))
                cycle("reminder-run", creator, t1.plusSeconds(60))

                val found = store.transaction { cycleStore.newestCycle(it, "invoice-run", creator) }

                assertThat(found?.id).isEqualTo(newest)
            }

        @Test
        fun `newestCycle - two cycles created at the same instant - the one inserted last`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                cycle("invoice-run", creator, t0)
                val second = cycle("invoice-run", creator, t0)

                val found = store.transaction { cycleStore.newestCycle(it, "invoice-run", creator) }

                assertThat(found?.id).isEqualTo(second)
            }

        @ParameterizedTest
        @EnumSource(CycleStatus::class, names = ["PLANNED", "ACTIVE", "PAUSED"])
        fun `newestCycle - open cycle created before an ended one - the open cycle`(open: CycleStatus) =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                val stillOpen = cycle("invoice-run", creator, t0, open)
                cycle("invoice-run", creator, t1, CycleStatus.CANCELLED)
                cycle("invoice-run", creator, t1.plusSeconds(60), CycleStatus.FINISHED)

                val found = store.transaction { cycleStore.newestCycle(it, "invoice-run", creator) }

                assertThat(found?.id).describedAs("open cycle %s", open).isEqualTo(stillOpen)
            }

        @Test
        fun `newestCycle - ended cycles alone - the one created last`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                val last = cycle("invoice-run", creator, t1, CycleStatus.CANCELLED)
                cycle("invoice-run", creator, t0, CycleStatus.FINISHED)

                val found = store.transaction { cycleStore.newestCycle(it, "invoice-run", creator) }

                assertThat(found?.id).isEqualTo(last)
            }

        @Test
        fun `latestCycleEnd - older cycle ended after the one created last - the end of the older cycle`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                val older = cycle("invoice-run", creator, t0)
                val newer = cycle("invoice-run", creator, t1)
                val open = cycle("invoice-run", creator, t1)
                val foreign = cycle("invoice-run", "ops", t1)
                val active = setOf(CycleStatus.ACTIVE)
                store.transaction { tx ->
                    cycleStore.updateCycleStatus(tx, newer, active, CycleStatus.CANCELLED, t1.plusSeconds(60))
                    cycleStore.updateCycleStatus(tx, older, active, CycleStatus.FINISHED, t1.plusSeconds(120))
                    cycleStore.updateCycleStatus(tx, foreign, active, CycleStatus.FINISHED, t1.plusSeconds(180))
                }

                val end = store.transaction { cycleStore.latestCycleEnd(it, "invoice-run", creator) }

                // Assert
                assertThat(end).isEqualTo(t1.plusSeconds(120))
                assertThat(store.transaction { cycleStore.findCycle(it, open) }!!.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `latestCycleEnd - no cycle of the creator has ended - null`() =
            runBlocking<Unit> {
                // Arrange
                cycle("invoice-run", "recurrence:invoice-run", t0)

                val end = store.transaction { cycleStore.latestCycleEnd(it, "invoice-run", "recurrence:invoice-run") }

                assertThat(end).isNull()
            }

        @Test
        fun `newestCycle - no cycle of the creator - null`() =
            runBlocking<Unit> {
                // Arrange
                cycle("invoice-run", "ops", t0)

                val found = store.transaction { cycleStore.newestCycle(it, "invoice-run", "recurrence:invoice-run") }

                assertThat(found).isNull()
            }
    }

    @Nested
    inner class Cycles {
        private val cycleStore get() = store.cycles!!

        private suspend fun startCycle(): Long =
            store.transaction {
                cycleStore.insertCycle(
                    it,
                    NewCycle.started(null, "invoice-run", "October", t0, "ops"),
                )
            }

        @Test
        fun `insertCycle - new cycle - findCycle reads it back as ACTIVE`() =
            runBlocking<Unit> {
                val id = startCycle()

                // Assert
                val cycle = store.transaction { cycleStore.findCycle(it, id) }!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.description).isEqualTo("October")
                assertThat(cycle.createdBy).isEqualTo("ops")
                assertThat(cycle.finishedAt).isNull()
            }

        @Test
        fun `updateCycleStatus - status among sources, final target - writes status, finish time, returns old`() =
            runBlocking<Unit> {
                // Arrange
                val id = startCycle()

                val changed =
                    store.transaction {
                        cycleStore.updateCycleStatus(
                            it,
                            id,
                            setOf(CycleStatus.ACTIVE, CycleStatus.PAUSED),
                            CycleStatus.CANCELLED,
                            t1,
                        )
                    }

                // Assert
                assertThat(changed).isEqualTo(CycleStatus.ACTIVE)
                val cycle = store.transaction { cycleStore.findCycle(it, id) }!!
                assertThat(cycle.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(cycle.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `updateCycleStatus - cycle not in the source status - returns null`() =
            runBlocking<Unit> {
                // Arrange
                val id = startCycle()

                val changed =
                    store.transaction {
                        cycleStore.updateCycleStatus(
                            it,
                            id,
                            setOf(CycleStatus.PAUSED),
                            CycleStatus.ACTIVE,
                            t1,
                        )
                    }

                assertThat(changed).isNull()
            }

        @Test
        fun `holdLane and releaseLane - waiting, running and otherwise held tasks - move only the waiting ones back`() =
            runBlocking<Unit> {
                // Arrange
                val lane = CycleLane.of(startCycle())
                val (waiting, running, heldOtherwise) =
                    store.transaction { tx ->
                        listOf(
                            store.insert(tx, pending("invoice", "Ada").inLane(lane)).id,
                            store.insert(tx, pending("invoice", "Bob").inLane(lane, priority = 1)).id,
                            store
                                .insert(
                                    tx,
                                    pending("invoice", "Cleo", status = TaskStatus.ON_HOLD).inLane(lane),
                                ).id,
                        )
                    }
                store.transaction { store.claim(it, "w1", setOf("invoice"), 1, t0) }
                val held = store.transaction { cycleStore.holdLane(it, lane, CycleStore.PAUSED_REASON, t0) }

                val released = store.transaction { cycleStore.releaseLane(it, lane, CycleStore.PAUSED_REASON, t1) }

                // Assert
                assertThat(held).isEqualTo(1)
                assertThat(released).isEqualTo(1)
                val statuses =
                    store.transaction { tx ->
                        listOf(waiting, running, heldOtherwise).map { store.find(tx, it)!!.status }
                    }
                assertThat(statuses).containsExactly(TaskStatus.PENDING, TaskStatus.RUNNING, TaskStatus.ON_HOLD)
            }

        @Test
        fun `releaseLane - one task due, one with a run time ahead - PENDING and SCHEDULED, run times kept`() =
            runBlocking<Unit> {
                // Arrange
                val lane = CycleLane.of(startCycle())
                val later = t1.plusSeconds(3600)
                val (due, ahead) =
                    store.transaction { tx ->
                        listOf(
                            store.insert(tx, pending("invoice", "Ada").inLane(lane)).id,
                            store
                                .insert(
                                    tx,
                                    pending("invoice", "Bob", runAt = later, TaskStatus.SCHEDULED).inLane(lane),
                                ).id,
                        )
                    }
                store.transaction { cycleStore.holdLane(it, lane, CycleStore.PAUSED_REASON, t0) }

                store.transaction { cycleStore.releaseLane(it, lane, CycleStore.PAUSED_REASON, t1) }

                // Assert
                val tasks = store.transaction { tx -> listOf(due, ahead).map { store.find(tx, it)!! } }
                assertThat(tasks.map { it.status }).containsExactly(TaskStatus.PENDING, TaskStatus.SCHEDULED)
                assertThat(tasks.map { it.runAt }).containsExactly(t0, later)
            }

        @Test
        fun `lockCycle - lane of a cycle - returns the cycle as findCycle reads it`() =
            runBlocking<Unit> {
                val id = startCycle()

                val locked = store.transaction { cycleStore.lockCycle(it, CycleLane.of(id)) }

                // Assert
                val found = store.transaction { cycleStore.findCycle(it, id) }
                assertThat(locked).usingRecursiveComparison().isEqualTo(found)
            }

        @ParameterizedTest
        @ValueSource(strings = ["tenant-7", "cycle:999999", "cycle:not-an-id"])
        fun `lockCycle - lane of no cycle that exists - returns null`(lane: String) =
            runBlocking<Unit> {
                startCycle()

                val locked = store.transaction { cycleStore.lockCycle(it, lane) }

                assertThat(locked).isNull()
            }

        @Test
        fun `updateCycleStatus - FINISHED cycle back to ACTIVE - clears the finish time`() =
            runBlocking<Unit> {
                // Arrange
                val id = startCycle()
                store.transaction { cycleStore.finishCycles(it, t0) }

                val left =
                    store.transaction {
                        cycleStore.updateCycleStatus(it, id, setOf(CycleStatus.FINISHED), CycleStatus.ACTIVE, t1)
                    }

                // Assert
                assertThat(left).isEqualTo(CycleStatus.FINISHED)
                val cycle = store.transaction { cycleStore.findCycle(it, id) }!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.finishedAt).isNull()
            }

        @Test
        fun `finishCycles - no cycle at all - returns zero`() =
            runBlocking<Unit> {
                val finished = store.transaction { cycleStore.finishCycles(it, t1) }

                assertThat(finished).isZero()
            }

        @Test
        fun `cancelLane - open and finished tasks in the lane - cancels the open ones, finished ones keep theirs`() =
            runBlocking<Unit> {
                // Arrange
                val lane = CycleLane.of(startCycle())
                store.transaction { tx ->
                    store.insert(tx, pending("invoice", "Ada").inLane(lane)).id
                    store.insert(tx, pending("invoice", "Bob", status = TaskStatus.FAILED).inLane(lane)).id
                    store.insert(tx, pending("invoice", "Cleo", status = TaskStatus.SUCCEEDED).inLane(lane)).id
                }

                val cancelled = store.transaction { cycleStore.cancelLane(it, lane, t1) }

                // Assert
                assertThat(cancelled).isEqualTo(1)
                val counts = store.transaction { cycleStore.countLane(it, lane) }
                assertThat(counts).containsExactlyInAnyOrderEntriesOf(
                    mapOf(TaskStatus.CANCELLED to 1, TaskStatus.FAILED to 1, TaskStatus.SUCCEEDED to 1),
                )
            }

        @Test
        fun `finishCycles - one cycle with only finished tasks, one with an open task - finishes the first only`() =
            runBlocking<Unit> {
                // Arrange
                val done = startCycle()
                val open = startCycle()
                store.transaction { tx ->
                    store
                        .insert(
                            tx,
                            pending("invoice", "Ada", status = TaskStatus.SUCCEEDED).inLane(CycleLane.of(done)),
                        ).id
                    val failed = pending("invoice", "Cleo", status = TaskStatus.FAILED)
                    store.insert(tx, failed.inLane(CycleLane.of(done))).id
                    store.insert(tx, pending("invoice", "Bob").inLane(CycleLane.of(open))).id
                }

                val finished = store.transaction { cycleStore.finishCycles(it, t1) }

                // Assert
                assertThat(finished).isEqualTo(1)
                val statuses =
                    store.transaction { tx ->
                        listOf(done, open).map { cycleStore.findCycle(tx, it)!!.status }
                    }
                assertThat(statuses).containsExactly(CycleStatus.FINISHED, CycleStatus.ACTIVE)
            }

        @Test
        fun `deleteFinishedCycles - finished cycles with and without tasks left - deletes only the empty one`() =
            runBlocking<Unit> {
                // Arrange
                val empty = startCycle()
                val withTask = startCycle()
                store.transaction { tx ->
                    store
                        .insert(
                            tx,
                            pending("invoice", "Ada", status = TaskStatus.SUCCEEDED).inLane(CycleLane.of(withTask)),
                        ).id
                    cycleStore.finishCycles(tx, t0)
                }

                val deleted = store.transaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isEqualTo(1)
                assertThat(store.transaction { cycleStore.findCycle(it, empty) }).isNull()
                assertThat(store.transaction { cycleStore.findCycle(it, withTask) }).isNotNull()
            }
    }

    /** Planned cycles (ADR 0057): what is due, the start as one step, a changed plan, and retention. */
    @Nested
    inner class PlannedCycles {
        private val cycleStore get() = store.cycles!!
        private val types = setOf("invoice-run")

        private suspend fun plan(
            startsAt: Instant? = null,
            startsAfter: Long? = null,
            startsAfterEnd: PredecessorEnd? = null,
            type: String = "invoice-run",
            paused: Boolean = false,
            createdBy: String = "ops",
        ): Long =
            store.transaction {
                cycleStore.insertCycle(
                    it,
                    NewCycle(
                        null,
                        type,
                        "November",
                        t0,
                        createdBy,
                        CycleStatus.PLANNED,
                        startsAt,
                        startsAfter,
                        startsAfterEnd,
                        null,
                        paused,
                    ),
                )
            }

        private suspend fun pause(
            id: Long,
            paused: Boolean = true,
        ): Boolean = store.transaction { cycleStore.pausePlannedCycle(it, id, paused) }

        /** A cycle of reminders as a rule plans it behind the cycle [predecessor]. */
        private fun behind(predecessor: Long): NewCycle<Long> =
            NewCycle(
                null,
                "reminder-run",
                null,
                t1,
                "successor:invoice-run",
                CycleStatus.PLANNED,
                null,
                predecessor,
                PredecessorEnd.FINISHED,
                null,
                false,
            )

        /** A cycle that was started at [t0] and has left ACTIVE for [status] at [t0]. */
        private suspend fun cycleIn(status: CycleStatus): Long =
            store.transaction { tx ->
                val id = cycleStore.insertCycle(tx, NewCycle.started(null, "invoice-run", "October", t0, "ops"))
                if (status != CycleStatus.ACTIVE) {
                    cycleStore.updateCycleStatus(tx, id, setOf(CycleStatus.ACTIVE), status, t0)
                }
                id
            }

        private suspend fun cycle(id: Long): CycleRecord<Long>? = store.transaction { cycleStore.findCycle(it, id) }

        private suspend fun dueIds(now: Instant): List<Long> =
            store.transaction { tx -> cycleStore.dueCycles(tx, types, now).map { it.id } }

        @Test
        fun `insertCycle - plan with a start time and a predecessor - findCycle reads it back as PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.ACTIVE)

                val november = plan(startsAt = t1, startsAfter = october, startsAfterEnd = PredecessorEnd.ANY)

                // Assert
                val planned = cycle(november)!!
                assertThat(planned.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(planned.startsAt).isEqualTo(t1)
                assertThat(planned.startsAfter).isEqualTo(october)
                assertThat(planned.startsAfterEnd).isEqualTo(PredecessorEnd.ANY)
                assertThat(planned.startedAt).isNull()
            }

        @ParameterizedTest(name = "now {0} microseconds from the start time: due {1}")
        @CsvSource("-1, false", "0, true", "1, true")
        fun `dueCycles - now one microsecond around the start time - due from the start time on`(
            microseconds: Long,
            due: Boolean,
        ) = runBlocking<Unit> {
            // Arrange
            val november = plan(startsAt = t1)
            val now = t1.plusNanos(microseconds * 1_000)

            val listed = dueIds(now)

            assertThat(listed).isEqualTo(if (due) listOf(november) else emptyList())
        }

        @Test
        fun `dueCycles - plan without a start time and without a predecessor - due`() =
            runBlocking<Unit> {
                val november = plan()

                val listed = dueIds(t0)

                assertThat(listed).containsExactly(november)
            }

        @ParameterizedTest(name = "predecessor {0}, plan asks for {1}: due {2}")
        @CsvSource(
            "ACTIVE, FINISHED, false",
            "ACTIVE, ANY, false",
            "PAUSED, FINISHED, false",
            "PAUSED, ANY, false",
            "FINISHED, FINISHED, true",
            "FINISHED, ANY, true",
            "CANCELLED, FINISHED, false",
            "CANCELLED, ANY, true",
        )
        fun `dueCycles - predecessor in a status, plan asks for an end - due once the predecessor ended that way`(
            predecessor: CycleStatus,
            end: PredecessorEnd,
            due: Boolean,
        ) = runBlocking<Unit> {
            // Arrange
            val october = cycleIn(predecessor)
            val november = plan(startsAfter = october, startsAfterEnd = end)

            val listed = dueIds(t1)

            assertThat(listed).isEqualTo(if (due) listOf(november) else emptyList())
        }

        @Test
        fun `dueCycles - predecessor is itself still planned - only the predecessor is due`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                plan(startsAfter = november, startsAfterEnd = PredecessorEnd.ANY)

                val listed = dueIds(t1)

                assertThat(listed).containsExactly(november)
            }

        @Test
        fun `dueCycles - predecessor cancelled, plan names no end - not due`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.CANCELLED)
                plan(startsAfter = october, startsAfterEnd = null)

                val listed = dueIds(t1)

                assertThat(listed).isEmpty()
            }

        @Test
        fun `dueCycles - predecessor finished, start time still ahead - not due`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                plan(startsAt = t1, startsAfter = october, startsAfterEnd = PredecessorEnd.FINISHED)

                val listed = dueIds(t0)

                assertThat(listed).isEmpty()
            }

        @Test
        fun `dueCycles - due plans of two task types, one type asked for - lists that type with its name`() =
            runBlocking<Unit> {
                // Arrange
                val invoices = plan()
                plan(type = "reminder-run")

                val listed = store.transaction { cycleStore.dueCycles(it, types, t0) }

                // Assert
                assertThat(listed.map { it.id }).containsExactly(invoices)
                assertThat(listed.single().type).isEqualTo("invoice-run")
            }

        @Test
        fun `dueCycles - three due plans and one ahead between them - the due ones in the order of their ids`() =
            runBlocking<Unit> {
                // Arrange
                val first = plan()
                val second = plan()
                plan(startsAt = t1)
                val fourth = plan()

                val listed = dueIds(t0)

                assertThat(listed).containsExactly(first, second, fourth)
            }

        @Test
        fun `dueCycles - cycle that has started - no longer listed`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                store.transaction { cycleStore.startPlannedCycle(it, november, t0) }

                val listed = dueIds(t1)

                assertThat(listed).isEmpty()
            }

        @Test
        fun `lockDueCycle - planned cycle that is due - returns it as findCycle reads it`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                val november = plan(startsAt = t0, startsAfter = october, startsAfterEnd = PredecessorEnd.FINISHED)

                val locked = store.transaction { cycleStore.lockDueCycle(it, november, t0) }

                // Assert
                assertThat(locked).isNotNull()
                assertThat(locked).usingRecursiveComparison().isEqualTo(cycle(november))
            }

        @Test
        fun `lockDueCycle - start time one microsecond ahead - null`() =
            runBlocking<Unit> {
                val november = plan(startsAt = t1)

                val locked = store.transaction { cycleStore.lockDueCycle(it, november, t1.minusNanos(1_000)) }

                assertThat(locked).isNull()
            }

        @Test
        fun `lockDueCycle - predecessor has not ended - null`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.ACTIVE)
                val november = plan(startsAfter = october, startsAfterEnd = PredecessorEnd.ANY)

                val locked = store.transaction { cycleStore.lockDueCycle(it, november, t1) }

                assertThat(locked).isNull()
            }

        @Test
        fun `lockDueCycle - cycle that has started - null`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                store.transaction { cycleStore.startPlannedCycle(it, november, t0) }

                val locked = store.transaction { cycleStore.lockDueCycle(it, november, t1) }

                assertThat(locked).isNull()
            }

        @Test
        fun `lockDueCycle - no cycle with that id - null`() =
            runBlocking<Unit> {
                val locked = store.transaction { cycleStore.lockDueCycle(it, 999_999L, t1) }

                assertThat(locked).isNull()
            }

        @Test
        fun `startPlannedCycle - planned cycle - true, ACTIVE with the start time, the plan stays readable`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(startsAt = t0)

                val started = store.transaction { cycleStore.startPlannedCycle(it, november, t1) }

                // Assert
                assertThat(started).isTrue()
                val active = cycle(november)!!
                assertThat(active.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(active.startedAt).isEqualTo(t1)
                assertThat(active.startsAt).isEqualTo(t0)
                assertThat(active.finishedAt).isNull()
            }

        @Test
        fun `startPlannedCycle - cycle that has started already - false, keeps its first start time`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                store.transaction { cycleStore.startPlannedCycle(it, november, t0) }

                val startedAgain = store.transaction { cycleStore.startPlannedCycle(it, november, t1) }

                // Assert
                assertThat(startedAgain).isFalse()
                assertThat(cycle(november)!!.startedAt).isEqualTo(t0)
            }

        @Test
        fun `startPlannedCycle - planned cycle that was cancelled - false, stays CANCELLED`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                store.transaction {
                    cycleStore.updateCycleStatus(it, november, setOf(CycleStatus.PLANNED), CycleStatus.CANCELLED, t0)
                }

                val started = store.transaction { cycleStore.startPlannedCycle(it, november, t1) }

                // Assert
                assertThat(started).isFalse()
                assertThat(cycle(november)!!.status).isEqualTo(CycleStatus.CANCELLED)
            }

        @Test
        fun `startOfPlannedCycle - start that locks, inserts two tasks and starts - ACTIVE with both, returns 2`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                val lane = CycleLane.of(november)

                val inserted =
                    store.transaction { tx ->
                        cycleStore.startOfPlannedCycle(tx, november) {
                            cycleStore.lockDueCycle(tx, november, t1)
                            store.insert(tx, pending("invoice", "Ada").inLane(lane))
                            store.insert(tx, pending("invoice", "Bob").inLane(lane))
                            cycleStore.startPlannedCycle(tx, november, t1)
                            2
                        }
                    }

                // Assert
                assertThat(inserted).isEqualTo(2)
                assertThat(cycle(november)!!.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(store.transaction { cycleStore.countLane(it, lane) })
                    .containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 2))
            }

        @Test
        fun `startOfPlannedCycle - start throws after it inserted a task - no task left, still PLANNED and due`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                val lane = CycleLane.of(november)

                val failure =
                    runCatching {
                        store.transaction { tx ->
                            cycleStore.startOfPlannedCycle(tx, november) {
                                cycleStore.lockDueCycle(tx, november, t1)
                                store.insert(tx, pending("invoice", "Ada").inLane(lane))
                                error("the source of the invoices is down")
                            }
                        }
                    }.exceptionOrNull()

                // Assert
                assertThat(failure).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("is down")
                assertThat(store.transaction { cycleStore.countLane(it, lane) }).isEmpty()
                assertThat(cycle(november)!!.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(dueIds(t1)).containsExactly(november)
            }

        @Test
        fun `startOfPlannedCycle - start throws, the lane held a task before - that task stays, the new one goes`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                val lane = CycleLane.of(november)
                val before = insert(pending("invoice", "Ada").inLane(lane))

                runCatching {
                    store.transaction { tx ->
                        cycleStore.startOfPlannedCycle(tx, november) {
                            store.insert(tx, pending("invoice", "Bob").inLane(lane))
                            error("the source of the invoices is down")
                        }
                    }
                }

                // Assert
                val left = store.transaction { store.search(it, TaskQuery(lane = lane)) }
                assertThat(left.map { it.id }).containsExactly(before)
            }

        @Test
        fun `startOfPlannedCycle - start throws after a task and a cycle planned behind it - leaves neither`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                val lane = CycleLane.of(november)
                val successor = AtomicReference<Long>()

                runCatching {
                    store.transaction { tx ->
                        cycleStore.startOfPlannedCycle(tx, november) {
                            cycleStore.lockDueCycle(tx, november, t1)
                            store.insert(tx, pending("invoice", "Ada").inLane(lane))
                            successor.set(cycleStore.insertCycle(tx, behind(november)))
                            error("the source of the invoices is down")
                        }
                    }
                }

                // Assert
                assertThat(store.transaction { cycleStore.countLane(it, lane) }).isEmpty()
                assertThat(cycle(november)!!.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle(successor.get())).isNull()
            }

        @Test
        fun `callOffSuccessors - planned cycles of every kind - cancels and returns those that fit, no other`() =
            runBlocking<Unit> {
                // Arrange
                val byRule = "successor:invoice-run"
                val cancelled = cycleIn(CycleStatus.CANCELLED)
                val finished = cycleIn(CycleStatus.FINISHED)
                val active = cycleIn(CycleStatus.ACTIVE)
                val afterFinished = PredecessorEnd.FINISHED
                val fits = plan(startsAfter = cancelled, startsAfterEnd = afterFinished, createdBy = byRule)
                val withoutAnEnd = plan(startsAfter = cancelled, type = "reminder-run", createdBy = byRule)
                val staying =
                    mapOf(
                        "asks for ANY" to
                            plan(startsAfter = cancelled, startsAfterEnd = PredecessorEnd.ANY, createdBy = byRule),
                        "planned by a caller" to plan(startsAfter = cancelled, startsAfterEnd = afterFinished),
                        "paused" to plan(startsAfter = cancelled, paused = true, createdBy = byRule),
                        "behind a finished cycle" to plan(startsAfter = finished, createdBy = byRule),
                        "behind an active cycle" to plan(startsAfter = active, createdBy = byRule),
                        "without a predecessor" to plan(createdBy = byRule),
                    )

                val calledOff = store.transaction { cycleStore.callOffSuccessors(it, "successor:", t1) }

                // Assert
                assertThat(calledOff.map { Triple(it.id, it.type, it.createdBy) }).containsExactlyInAnyOrder(
                    Triple(fits, "invoice-run", byRule),
                    Triple(withoutAnEnd, "reminder-run", byRule),
                )
                listOf(fits, withoutAnEnd).forEach { id ->
                    val record = cycle(id)!!
                    assertThat(record.status).describedAs("cycle %s", id).isEqualTo(CycleStatus.CANCELLED)
                    assertThat(record.finishedAt).describedAs("cycle %s", id).isEqualTo(t1)
                    assertThat(record.version).describedAs("cycle %s", id).isEqualTo(1)
                }
                staying.forEach { (situation, id) ->
                    assertThat(cycle(id)!!.status).describedAs(situation).isEqualTo(CycleStatus.PLANNED)
                }
                assertThat(store.transaction { cycleStore.callOffSuccessors(it, "successor:", t1) }).isEmpty()
            }

        @Test
        fun `replan - planned cycle, another time, predecessor and end - true, writes all three`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.ACTIVE)
                val november = plan(startsAt = t0)

                val replanned =
                    store.transaction { cycleStore.replanCycle(it, november, t1, october, PredecessorEnd.ANY) }

                // Assert
                assertThat(replanned).isTrue()
                val planned = cycle(november)!!
                assertThat(planned.startsAt).isEqualTo(t1)
                assertThat(planned.startsAfter).isEqualTo(october)
                assertThat(planned.startsAfterEnd).isEqualTo(PredecessorEnd.ANY)
            }

        @Test
        fun `replan - every condition given as null - removes them and the cycle is due`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.ACTIVE)
                val november = plan(startsAt = t1, startsAfter = october, startsAfterEnd = PredecessorEnd.FINISHED)

                store.transaction { cycleStore.replanCycle(it, november, null, null, null) }

                // Assert
                val planned = cycle(november)!!
                assertThat(listOf(planned.startsAt, planned.startsAfter, planned.startsAfterEnd)).containsOnlyNulls()
                assertThat(dueIds(t0)).containsExactly(november)
            }

        @Test
        fun `replan - cycle that has started - false, keeps the plan it started with`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(startsAt = t0)
                store.transaction { cycleStore.startPlannedCycle(it, november, t0) }

                val replanned = store.transaction { cycleStore.replanCycle(it, november, t1, null, null) }

                // Assert
                assertThat(replanned).isFalse()
                assertThat(cycle(november)!!.startsAt).isEqualTo(t0)
            }

        @Test
        fun `replan - no cycle with that id - false`() =
            runBlocking<Unit> {
                val replanned = store.transaction { cycleStore.replanCycle(it, 999_999L, t1, null, null) }

                assertThat(replanned).isFalse()
            }

        @Test
        fun `insertCycle - plan that is paused - findCycle reads the mark`() =
            runBlocking<Unit> {
                val november = plan(paused = true)

                val planned = cycle(november)!!

                assertThat(planned.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(planned.paused).isTrue()
            }

        @Test
        fun `dueCycles - plan without conditions that is paused - not due, and lockDueCycle returns null`() =
            runBlocking<Unit> {
                val november = plan(paused = true)

                val listed = dueIds(t1)

                assertThat(listed).isEmpty()
                assertThat(store.transaction { cycleStore.lockDueCycle(it, november, t1) }).isNull()
            }

        @Test
        fun `dueCycles - paused plan that is resumed - due, and lockDueCycle returns it`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(paused = true)
                pause(november, paused = false)

                val listed = dueIds(t0)

                assertThat(listed).containsExactly(november)
                assertThat(store.transaction { cycleStore.lockDueCycle(it, november, t0) }?.id).isEqualTo(november)
            }

        @Test
        fun `dueCycles - plan behind a paused plan - neither is due`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(paused = true)
                plan(startsAfter = november, startsAfterEnd = PredecessorEnd.ANY)

                val listed = dueIds(t1)

                assertThat(listed).isEmpty()
            }

        @Test
        fun `pausePlannedCycle - planned cycle - true, marks it and raises the version`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(startsAt = t1)
                val before = cycle(november)!!.version

                val changed = pause(november)

                // Assert
                val planned = cycle(november)!!
                assertThat(changed).isTrue()
                assertThat(planned.paused).isTrue()
                assertThat(planned.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(planned.startsAt).isEqualTo(t1)
                assertThat(planned.version).isGreaterThan(before)
            }

        @ParameterizedTest(name = "mark {0} written a second time")
        @CsvSource("true", "false")
        fun `pausePlannedCycle - cycle has the value already - false, keeps the version`(paused: Boolean) =
            runBlocking<Unit> {
                // Arrange
                val november = plan(paused = paused)
                val before = cycle(november)!!.version

                val changed = pause(november, paused)

                assertThat(changed).isFalse()
                assertThat(cycle(november)!!.version).isEqualTo(before)
            }

        @ParameterizedTest(name = "cycle is {0}")
        @EnumSource(CycleStatus::class, names = ["PLANNED"], mode = EnumSource.Mode.EXCLUDE)
        fun `pausePlannedCycle - cycle that is not PLANNED - false, no mark`(status: CycleStatus) =
            runBlocking<Unit> {
                val october = cycleIn(status)

                val changed = pause(october)

                assertThat(changed).isFalse()
                assertThat(cycle(october)!!.paused).isFalse()
            }

        @Test
        fun `pausePlannedCycle - no cycle with that id - false`() =
            runBlocking<Unit> {
                val changed = pause(4711)

                assertThat(changed).isFalse()
            }

        @Test
        fun `replan - paused cycle, every condition given as null - true, keeps the mark and is not due`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(startsAt = t1, paused = true)

                val changed = store.transaction { cycleStore.replanCycle(it, november, null, null, null) }

                assertThat(changed).isTrue()
                assertThat(cycle(november)!!.paused).isTrue()
                assertThat(dueIds(t1)).isEmpty()
            }

        @Test
        fun `lockPredecessor - cycle that exists - returns it as findCycle reads it`() =
            runBlocking<Unit> {
                val october = cycleIn(CycleStatus.FINISHED)

                val locked = store.transaction { cycleStore.lockPredecessor(it, october) }

                // Assert
                assertThat(locked).isNotNull()
                assertThat(locked).usingRecursiveComparison().isEqualTo(cycle(october))
            }

        @Test
        fun `lockPredecessor - no cycle with that id - null`() =
            runBlocking<Unit> {
                val locked = store.transaction { cycleStore.lockPredecessor(it, 999_999L) }

                assertThat(locked).isNull()
            }

        @Test
        fun `deleteFinishedCycles - finished cycle that a planned cycle names - keeps it`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                plan(startsAfter = october, startsAfterEnd = PredecessorEnd.FINISHED)

                val deleted = store.transaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isZero()
                assertThat(cycle(october)).isNotNull()
            }

        @Test
        fun `deleteFinishedCycles - finished cycle that a paused planned cycle names - keeps it`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                plan(startsAfter = october, startsAfterEnd = PredecessorEnd.FINISHED, paused = true)

                val deleted = store.transaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isZero()
                assertThat(cycle(october)).isNotNull()
            }

        @Test
        fun `deleteFinishedCycles - the cycle that named it has started - deletes the predecessor`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                val november = plan(startsAfter = october, startsAfterEnd = PredecessorEnd.FINISHED)
                store.transaction { cycleStore.startPlannedCycle(it, november, t1) }

                val deleted = store.transaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isEqualTo(1)
                assertThat(cycle(october)).isNull()
            }

        @Test
        fun `deleteFinishedCycles - the cycle that named it was cancelled - deletes the predecessor`() =
            runBlocking<Unit> {
                // Arrange: the plan is cancelled at t1, so its own row is not yet past the bound of the retention
                val october = cycleIn(CycleStatus.FINISHED)
                val november = plan(startsAfter = october, startsAfterEnd = PredecessorEnd.FINISHED)
                store.transaction {
                    cycleStore.updateCycleStatus(it, november, setOf(CycleStatus.PLANNED), CycleStatus.CANCELLED, t1)
                }

                val deleted = store.transaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isEqualTo(1)
                assertThat(cycle(october)).isNull()
                assertThat(cycle(november)).isNotNull()
            }

        @Test
        fun `deleteFinishedCycles - the plan was changed to name no predecessor - deletes the former predecessor`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                val november = plan(startsAfter = october, startsAfterEnd = PredecessorEnd.FINISHED)
                store.transaction { cycleStore.replanCycle(it, november, t1, null, null) }

                val deleted = store.transaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isEqualTo(1)
                assertThat(cycle(october)).isNull()
            }

        @Test
        fun `deleteFinishedCycles - planned cycle created long before the bound - keeps it`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()

                val deleted =
                    store.transaction {
                        cycleStore.deleteFinishedCycles(it, "invoice-run", t1.plus(Duration.ofDays(365)), 10)
                    }

                // Assert
                assertThat(deleted).isZero()
                assertThat(cycle(november)).isNotNull()
            }
    }

    private fun NewTask<Long>.inLane(
        lane: String?,
        priority: Int = 0,
    ) = NewTask(
        id,
        type,
        payload,
        runAt,
        status,
        createdAt,
        idempotencyKey,
        createdBy,
        payloadVersion,
        lane,
        priority,
        statusReason = statusReason,
    )

    private fun NewTask<Long>.against(resource: String) =
        NewTask(
            id,
            type,
            payload,
            runAt,
            status,
            createdAt,
            idempotencyKey,
            createdBy,
            payloadVersion,
            lane,
            priority,
            resource,
            statusReason = statusReason,
        )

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
        replaceWaiting = true,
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
            replaceWaiting = replaceWaiting,
            statusReason = statusReason,
        )

    private suspend fun insert(task: NewTask<Long>): Long = store.transaction { store.insert(it, task).id }

    private suspend fun statusOf(id: Long): TaskStatus = store.transaction { store.find(it, id) }!!.status

    /** Two tasks claimed at [t0]: one whose attempt failed and one that was deferred, both to run at [runAt]. */
    private suspend fun retriedAndDeferred(runAt: Instant): List<Long> =
        store.transaction { tx ->
            store.insert(tx, pending("greet", "Ada"))
            store.insert(tx, pending("greet", "Bob"))
            val (first, second) = store.claim(tx, "w1", setOf("greet"), 2, t0)
            store.finish(tx, first.id, first.version, Outcome.Retry(runAt, "downstream is down"), t0)
            store.finish(tx, second.id, second.version, Outcome.Deferred(runAt, "quota used up"), t0)
            listOf(first.id, second.id)
        }

    protected fun pending(
        type: String,
        name: String,
        runAt: Instant = t0,
        status: TaskStatus = TaskStatus.PENDING,
    ): NewTask<Long> =
        NewTask(
            null,
            type,
            json("""{"name":"$name"}"""),
            runAt,
            status,
            createdAt = t0,
            statusReason = HELD_REASON.takeIf { status == TaskStatus.ON_HOLD },
        )

    protected fun json(document: String): Map<String, Any?> = mapOf("payload" to document)

    /** jsonb normalises whitespace; the in-memory store keeps the text. Both forms are the same document. */
    private fun String.normalised(): String = replace(": ", ":")

    companion object {
        const val HELD_REASON = "second pair of eyes"
        const val DOWN = "downstream is down"
        const val QUOTA = "quota used up"

        @JvmStatic
        fun everyOperationOnEveryStatus(): List<Arguments> =
            Operation.entries.flatMap { operation -> TaskStatus.entries.map { Arguments.of(operation, it) } }
    }
}
