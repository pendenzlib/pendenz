package io.github.pendenzlib.store

import io.github.pendenzlib.TaskQuery
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import io.github.pendenzlib.cycle.CycleLaneCodec
import io.github.pendenzlib.cycle.CycleQuery
import io.github.pendenzlib.cycle.CycleRecord
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.testing.StoreContract
import io.github.pendenzlib.testing.claim
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * The contract every [CycleStore] fulfils: cycles, planned cycles and the wait of a planned cycle for the
 * handlers of its predecessor. Run once per implementation.
 */
abstract class CycleStoreContractTest : StoreContract() {
    /** A planned cycle waits for the handlers of its predecessor: cancelled tasks that still have a lock (ADR 0061). */
    @Nested
    inner class HandlersOfAPredecessor {
        private val cycleStore get() = store.cycles!!
        private val types = setOf("reminder-run")

        /** A cycle that was started at [t0] and has left ACTIVE for [status]. */
        private suspend fun cycleIn(status: CycleStatus): Long =
            store.runInTransaction { transaction ->
                val id =
                    cycleStore.insertCycle(
                        transaction,
                        NewCycle.started(null, "invoice-run", "October", t0, "ops"),
                    )
                cycleStore.updateCycleStatus(transaction, id, setOf(CycleStatus.ACTIVE), status, t0)
                id
            }

        /** A planned cycle of the other type that starts after [predecessor]. */
        private suspend fun plannedBehind(
            predecessor: Long?,
            end: AwaitedPredecessorEnd?,
        ): Long =
            store.runInTransaction {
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
            val id =
                store.runInTransaction {
                    store
                        .insert(
                            it,
                            pending("invoice", "Ada").inLane(CycleLaneCodec.encode(cycle)),
                        ).id
                }
            store.runInTransaction { store.claim(it, "w1", setOf("invoice"), 1, t0, lockedUntil = t1) }
            store.runInTransaction { store.move(it, id, setOf(TaskStatus.RUNNING), TaskStatus.CANCELLED, null, t0) }
            return id
        }

        private suspend fun dueIds(now: Instant = t0): List<Long> =
            store.runInTransaction { transaction -> cycleStore.readDueCycles(transaction, types, now).map { it.id } }

        private suspend fun lockedDue(
            id: Long,
            now: Instant = t0,
        ): Long? = store.runInTransaction { cycleStore.lockDueCycle(it, id, now)?.id }

        @Test
        fun `readDueCycles - cancelled predecessor, a cancelled task of it has a lock - not due, not locked`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                cancelledRunningTask(predecessor)
                val successor = plannedBehind(predecessor, AwaitedPredecessorEnd.ANY)

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).isEmpty()
                assertThat(lockedDue(successor)).isNull()
            }

        @Test
        fun `readDueCycles - cancelled predecessor, the worker has cleared the lock - due and locked`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                val task = cancelledRunningTask(predecessor)
                val successor = plannedBehind(predecessor, AwaitedPredecessorEnd.ANY)
                store.runInTransaction { store.unlockCancelled(it, task, "w1") }

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(successor)
                assertThat(lockedDue(successor)).isEqualTo(successor)
            }

        @Test
        fun `readDueCycles - lock of the cancelled task expired, sweep not yet run - not due`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                cancelledRunningTask(predecessor)
                plannedBehind(predecessor, AwaitedPredecessorEnd.ANY)
                val afterTheLock = t1.plusSeconds(60)

                // Act
                val due = dueIds(afterTheLock)

                // Assert
                assertThat(due).isEmpty()
            }

        @Test
        fun `readDueCycles - lock of the cancelled task expired and the sweep has cleared it - due`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                cancelledRunningTask(predecessor)
                val successor = plannedBehind(predecessor, AwaitedPredecessorEnd.ANY)
                val afterTheLock = t1.plusSeconds(60)
                store.runInTransaction { store.unlockExpiredCancelled(it, afterTheLock) }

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
            val predecessor = store.runInTransaction { cycleStore.insertCycle(it, started) }
            val lane = CycleLaneCodec.encode(predecessor)
            store.runInTransaction { store.insert(it, pending("invoice", "Ada").inLane(lane)) }
            store.runInTransaction { store.claim(it, "w1", setOf("invoice"), 1, t0, lockedUntil = t1) }
            store.runInTransaction { transaction ->
                val active = setOf(CycleStatus.ACTIVE)
                cycleStore.updateCycleStatus(transaction, predecessor, active, CycleStatus.CANCELLED, at)
                cycleStore.cancelLane(transaction, lane, at)
            }
            return plannedBehind(predecessor, AwaitedPredecessorEnd.ANY)
        }

        @Test
        fun `readDueCycles - task had an expired lock when its cycle was cancelled, sweep not yet run - not due`() =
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
        fun `readDueCycles - task had an expired lock when its cycle was cancelled, the sweep has run - due`() =
            runBlocking<Unit> {
                // Arrange
                val afterTheLock = t1.plusSeconds(60)
                val successor = plannedBehindACycleCancelledAfterItsLockExpired(afterTheLock)
                store.runInTransaction { store.unlockExpiredCancelled(it, afterTheLock) }

                // Act
                val due = dueIds(afterTheLock)

                // Assert
                assertThat(due).containsExactly(successor)
            }

        @ParameterizedTest
        @EnumSource(AwaitedPredecessorEnd::class)
        fun `readDueCycles - finished predecessor, a cancelled task of it has a lock - not due`(
            end: AwaitedPredecessorEnd,
        ) = runBlocking<Unit> {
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
        @EnumSource(AwaitedPredecessorEnd::class)
        fun `readDueCycles - finished predecessor, the worker has cleared the lock - due`(end: AwaitedPredecessorEnd) =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.FINISHED)
                val task = cancelledRunningTask(predecessor)
                val successor = plannedBehind(predecessor, end)
                store.runInTransaction { store.unlockCancelled(it, task, "w1") }

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(successor)
            }

        @Test
        fun `readDueCycles - the locked cancelled task belongs to another cycle - due`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                cancelledRunningTask(cycleIn(CycleStatus.CANCELLED))
                val successor = plannedBehind(predecessor, AwaitedPredecessorEnd.ANY)

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(successor)
            }

        @Test
        fun `readDueCycles - cancelled predecessor whose cancelled tasks never ran - due`() =
            runBlocking<Unit> {
                // Arrange
                val predecessor = cycleIn(CycleStatus.CANCELLED)
                val lane = CycleLaneCodec.encode(predecessor)
                val neverRan = pending("invoice", "Ada", status = TaskStatus.CANCELLED).inLane(lane)
                store.runInTransaction { store.insert(it, neverRan) }
                val successor = plannedBehind(predecessor, AwaitedPredecessorEnd.ANY)

                // Act
                val due = dueIds()

                // Assert
                assertThat(due).containsExactly(successor)
            }

        @Test
        fun `readDueCycles - no predecessor, a cancelled task of some cycle has a lock - due`() =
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
    inner class Cycles {
        private val cycleStore get() = store.cycles!!

        private suspend fun startCycle(): Long =
            store.runInTransaction {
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
                val cycle = store.runInTransaction { cycleStore.findCycle(it, id) }!!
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
                    store.runInTransaction {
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
                val cycle = store.runInTransaction { cycleStore.findCycle(it, id) }!!
                assertThat(cycle.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(cycle.finishedAt).isEqualTo(t1)
            }

        @Test
        fun `updateCycleStatus - cycle not in the source status - returns null`() =
            runBlocking<Unit> {
                // Arrange
                val id = startCycle()

                val changed =
                    store.runInTransaction {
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
        fun `holdLane and resumeLaneAfterPause - waiting, running and held tasks - move only the waiting ones back`() =
            runBlocking<Unit> {
                // Arrange
                val lane = CycleLaneCodec.encode(startCycle())
                val (waiting, running, heldOtherwise) =
                    store.runInTransaction { transaction ->
                        listOf(
                            store.insert(transaction, pending("invoice", "Ada").inLane(lane)).id,
                            store.insert(transaction, pending("invoice", "Bob").inLane(lane, priority = 1)).id,
                            store
                                .insert(
                                    transaction,
                                    pending("invoice", "Cleo", status = TaskStatus.ON_HOLD).inLane(lane),
                                ).id,
                        )
                    }
                store.runInTransaction { store.claim(it, "w1", setOf("invoice"), 1, t0) }
                val held = store.runInTransaction { cycleStore.holdLane(it, lane, CycleStore.PAUSED_REASON, t0) }

                val released =
                    store.runInTransaction {
                        cycleStore.resumeLaneAfterPause(
                            it,
                            lane,
                            CycleStore.PAUSED_REASON,
                            t1,
                        )
                    }

                // Assert
                assertThat(held).isEqualTo(1)
                assertThat(released).isEqualTo(1)
                val statuses =
                    store.runInTransaction { transaction ->
                        listOf(waiting, running, heldOtherwise).map { store.find(transaction, it)!!.status }
                    }
                assertThat(statuses).containsExactly(TaskStatus.PENDING, TaskStatus.RUNNING, TaskStatus.ON_HOLD)
            }

        @Test
        fun `holdLane - waiting task - its version is raised by one`() =
            runBlocking<Unit> {
                // Arrange
                val lane = CycleLaneCodec.encode(startCycle())
                val id = store.runInTransaction { store.insert(it, pending("invoice", "Ada").inLane(lane)).id }

                store.runInTransaction { cycleStore.holdLane(it, lane, CycleStore.PAUSED_REASON, t0) }

                assertThat(store.runInTransaction { store.find(it, id) }!!.version).isOne()
            }

        @Test
        fun `resumeLaneAfterPause - task of the pause that was cancelled and keeps the reason - stays CANCELLED`() =
            runBlocking<Unit> {
                // Arrange
                val lane = CycleLaneCodec.encode(startCycle())
                val id = store.runInTransaction { store.insert(it, pending("invoice", "Ada").inLane(lane)).id }
                store.runInTransaction { transaction ->
                    cycleStore.holdLane(transaction, lane, CycleStore.PAUSED_REASON, t0)
                    store.move(transaction, id, setOf(TaskStatus.ON_HOLD), TaskStatus.CANCELLED, null, t0)
                }

                val released =
                    store.runInTransaction {
                        cycleStore.resumeLaneAfterPause(it, lane, CycleStore.PAUSED_REASON, t1)
                    }

                // Assert
                assertThat(released).isZero()
                assertThat(store.runInTransaction { store.find(it, id) }!!.status).isEqualTo(TaskStatus.CANCELLED)
            }

        @Test
        fun `resumeLaneAfterPause - one task due, one with a run time ahead - PENDING and SCHEDULED, run times kept`() =
            runBlocking<Unit> {
                // Arrange
                val lane = CycleLaneCodec.encode(startCycle())
                val later = t1.plusSeconds(3600)
                val (due, ahead) =
                    store.runInTransaction { transaction ->
                        listOf(
                            store.insert(transaction, pending("invoice", "Ada").inLane(lane)).id,
                            store
                                .insert(
                                    transaction,
                                    pending("invoice", "Bob", runAt = later, TaskStatus.SCHEDULED).inLane(lane),
                                ).id,
                        )
                    }
                store.runInTransaction { cycleStore.holdLane(it, lane, CycleStore.PAUSED_REASON, t0) }

                store.runInTransaction { cycleStore.resumeLaneAfterPause(it, lane, CycleStore.PAUSED_REASON, t1) }

                // Assert
                val tasks =
                    store.runInTransaction { transaction ->
                        listOf(due, ahead).map { store.find(transaction, it)!! }
                    }
                assertThat(tasks.map { it.status }).containsExactly(TaskStatus.PENDING, TaskStatus.SCHEDULED)
                assertThat(tasks.map { it.runAt }).containsExactly(t0, later)
            }

        @Test
        fun `lockCycle - lane of a cycle - returns the cycle as findCycle reads it`() =
            runBlocking<Unit> {
                val id = startCycle()

                val locked = store.runInTransaction { cycleStore.lockCycle(it, CycleLaneCodec.encode(id)) }

                // Assert
                val found = store.runInTransaction { cycleStore.findCycle(it, id) }
                assertThat(locked).usingRecursiveComparison().isEqualTo(found)
            }

        @ParameterizedTest
        @ValueSource(strings = ["tenant-7", "cycle:999999", "cycle:not-an-id"])
        fun `lockCycle - lane of no cycle that exists - returns null`(lane: String) =
            runBlocking<Unit> {
                startCycle()

                val locked = store.runInTransaction { cycleStore.lockCycle(it, lane) }

                assertThat(locked).isNull()
            }

        @Test
        fun `updateCycleStatus - FINISHED cycle back to ACTIVE - clears the finish time`() =
            runBlocking<Unit> {
                // Arrange
                val id = startCycle()
                store.runInTransaction { cycleStore.finishCycles(it, t0) }

                val left =
                    store.runInTransaction {
                        cycleStore.updateCycleStatus(it, id, setOf(CycleStatus.FINISHED), CycleStatus.ACTIVE, t1)
                    }

                // Assert
                assertThat(left).isEqualTo(CycleStatus.FINISHED)
                val cycle = store.runInTransaction { cycleStore.findCycle(it, id) }!!
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.finishedAt).isNull()
            }

        @Test
        fun `finishCycles - no cycle at all - returns nothing`() =
            runBlocking<Unit> {
                val finished = store.runInTransaction { cycleStore.finishCycles(it, t1) }

                assertThat(finished).isEmpty()
            }

        @Test
        fun `finishCycles - two cycles whose tasks are finished - returns both, each with its failed tasks`() =
            runBlocking<Unit> {
                // Arrange
                val twoFailed = startCycle()
                val noneFailed = startCycle()
                store.runInTransaction { transaction ->
                    listOf(TaskStatus.FAILED, TaskStatus.FAILED, TaskStatus.SUCCEEDED, TaskStatus.CANCELLED).forEach {
                        store.insert(
                            transaction,
                            pending("invoice", "Ada", status = it).inLane(CycleLaneCodec.encode(twoFailed)),
                        )
                    }
                    val succeeded = pending("invoice", "Bob", status = TaskStatus.SUCCEEDED)
                    store.insert(transaction, succeeded.inLane(CycleLaneCodec.encode(noneFailed)))
                }

                val finished = store.runInTransaction { cycleStore.finishCycles(it, t1) }

                // Assert
                assertThat(finished.map { it.id to it.failedTaskCount }).containsExactlyInAnyOrder(
                    twoFailed to 2,
                    noneFailed to 0,
                )
                assertThat(finished).allSatisfy { cycle ->
                    assertThat(cycle.taskType).isEqualTo("invoice-run")
                    assertThat(cycle.finishedAt).isEqualTo(t1)
                }
            }

        @Test
        fun `finishCycles - cycle without tasks - returns it with no failed task`() =
            runBlocking<Unit> {
                val empty = startCycle()

                val finished = store.runInTransaction { cycleStore.finishCycles(it, t1) }

                assertThat(finished.map { it.id to it.failedTaskCount }).containsExactly(empty to 0)
            }

        @ParameterizedTest
        @EnumSource(CycleStatus::class, names = ["PLANNED", "PAUSED", "CANCELLED"])
        fun `finishCycles - cycle without tasks that is not ACTIVE - returns nothing and leaves its status`(
            status: CycleStatus,
        ) = runBlocking<Unit> {
            // Arrange
            val id =
                store.runInTransaction { transaction ->
                    if (status == CycleStatus.PLANNED) {
                        val planned =
                            NewCycle<Long>(
                                null,
                                "invoice-run",
                                "November",
                                t0,
                                "ops",
                                status,
                                null,
                                null,
                                null,
                                null,
                                false,
                            )
                        cycleStore.insertCycle(transaction, planned)
                    } else {
                        val started =
                            cycleStore.insertCycle(
                                transaction,
                                NewCycle.started(null, "invoice-run", "October", t0, "ops"),
                            )
                        cycleStore.updateCycleStatus(transaction, started, setOf(CycleStatus.ACTIVE), status, t0)
                        started
                    }
                }

            val finished = store.runInTransaction { cycleStore.finishCycles(it, t1) }

            // Assert
            assertThat(finished).describedAs("%s", status).isEmpty()
            assertThat(store.runInTransaction { cycleStore.findCycle(it, id) }!!.status).isEqualTo(status)
        }

        @Test
        fun `finishCycles - second call after a cycle was finished - returns nothing`() =
            runBlocking<Unit> {
                // Arrange
                startCycle()
                store.runInTransaction { cycleStore.finishCycles(it, t0) }

                val again = store.runInTransaction { cycleStore.finishCycles(it, t1) }

                assertThat(again).isEmpty()
            }

        @Test
        fun `cancelLane - open and finished tasks in the lane - cancels the open ones, finished ones keep theirs`() =
            runBlocking<Unit> {
                // Arrange
                val lane = CycleLaneCodec.encode(startCycle())
                store.runInTransaction { transaction ->
                    store.insert(transaction, pending("invoice", "Ada").inLane(lane)).id
                    store.insert(transaction, pending("invoice", "Bob", status = TaskStatus.FAILED).inLane(lane)).id
                    store.insert(transaction, pending("invoice", "Cleo", status = TaskStatus.SUCCEEDED).inLane(lane)).id
                }

                val cancelled = store.runInTransaction { cycleStore.cancelLane(it, lane, t1) }

                // Assert
                assertThat(cancelled).isEqualTo(1)
                val counts = store.runInTransaction { cycleStore.countTasksByStatus(it, lane) }
                assertThat(counts).containsExactlyInAnyOrderEntriesOf(
                    mapOf(TaskStatus.CANCELLED to 1, TaskStatus.FAILED to 1, TaskStatus.SUCCEEDED to 1),
                )
            }

        @Test
        fun `finishCycles - another cycle was finished before - returns the new one alone`() =
            runBlocking<Unit> {
                // Arrange
                startCycle()
                store.runInTransaction { cycleStore.finishCycles(it, t0) }
                val second = startCycle()

                val finished = store.runInTransaction { cycleStore.finishCycles(it, t1) }

                assertThat(finished.map { it.id }).containsExactly(second)
            }

        @Test
        fun `finishCycles - one cycle with only finished tasks, one with an open task - returns the first only`() =
            runBlocking<Unit> {
                // Arrange
                val done = startCycle()
                val open = startCycle()
                store.runInTransaction { transaction ->
                    store
                        .insert(
                            transaction,
                            pending(
                                "invoice",
                                "Ada",
                                status = TaskStatus.SUCCEEDED,
                            ).inLane(CycleLaneCodec.encode(done)),
                        ).id
                    val failed = pending("invoice", "Cleo", status = TaskStatus.FAILED)
                    store.insert(transaction, failed.inLane(CycleLaneCodec.encode(done))).id
                    store.insert(transaction, pending("invoice", "Bob").inLane(CycleLaneCodec.encode(open))).id
                }

                val finished = store.runInTransaction { cycleStore.finishCycles(it, t1) }

                // Assert
                assertThat(finished.map { it.id to it.failedTaskCount }).containsExactly(done to 1)
                val statuses =
                    store.runInTransaction { transaction ->
                        listOf(done, open).map { cycleStore.findCycle(transaction, it)!!.status }
                    }
                assertThat(statuses).containsExactly(CycleStatus.FINISHED, CycleStatus.ACTIVE)
            }

        @Test
        fun `deleteFinishedCycles - expired cycle of another type - keeps it`() =
            runBlocking<Unit> {
                // Arrange
                val october = startCycle()
                store.runInTransaction { cycleStore.finishCycles(it, t0) }

                val deleted = store.runInTransaction { cycleStore.deleteFinishedCycles(it, "reminder-run", t1, 10) }

                // Assert
                assertThat(deleted).isZero()
                assertThat(store.runInTransaction { cycleStore.findCycle(it, october) }).isNotNull()
            }

        @Test
        fun `deleteFinishedCycles - three expired and limit 2 - deletes two`() =
            runBlocking<Unit> {
                // Arrange
                repeat(3) { startCycle() }
                store.runInTransaction { cycleStore.finishCycles(it, t0) }

                val deleted = store.runInTransaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 2) }

                assertThat(deleted).isEqualTo(2)
            }

        @Test
        fun `deleteFinishedCycles - finished cycles with and without tasks left - deletes only the empty one`() =
            runBlocking<Unit> {
                // Arrange
                val empty = startCycle()
                val withTask = startCycle()
                store.runInTransaction { transaction ->
                    store
                        .insert(
                            transaction,
                            pending(
                                "invoice",
                                "Ada",
                                status = TaskStatus.SUCCEEDED,
                            ).inLane(CycleLaneCodec.encode(withTask)),
                        ).id
                    cycleStore.finishCycles(transaction, t0)
                }

                val deleted = store.runInTransaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isEqualTo(1)
                assertThat(store.runInTransaction { cycleStore.findCycle(it, empty) }).isNull()
                assertThat(store.runInTransaction { cycleStore.findCycle(it, withTask) }).isNotNull()
            }
    }

    /** Planned cycles (ADR 0057): what is due, the start as one step, a changed plan, and retention. */
    @Nested
    inner class PlannedCycles {
        private val cycleStore get() = store.cycles!!
        private val types = setOf("invoice-run")

        private suspend fun plan(
            startsAt: Instant? = null,
            predecessorId: Long? = null,
            awaitedPredecessorEnd: AwaitedPredecessorEnd? = null,
            type: String = "invoice-run",
            paused: Boolean = false,
            createdBy: String = "ops",
        ): Long =
            store.runInTransaction {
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
                        predecessorId,
                        awaitedPredecessorEnd,
                        null,
                        paused,
                    ),
                )
            }

        private suspend fun pause(
            id: Long,
            paused: Boolean = true,
        ): Boolean = store.runInTransaction { cycleStore.updatePausedMark(it, id, paused) }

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
                AwaitedPredecessorEnd.FINISHED,
                null,
                false,
            )

        /** A cycle that was started at [t0] and has left ACTIVE for [status] at [t0]. */
        private suspend fun cycleIn(status: CycleStatus): Long =
            store.runInTransaction { transaction ->
                val id =
                    cycleStore.insertCycle(
                        transaction,
                        NewCycle.started(null, "invoice-run", "October", t0, "ops"),
                    )
                if (status != CycleStatus.ACTIVE) {
                    cycleStore.updateCycleStatus(transaction, id, setOf(CycleStatus.ACTIVE), status, t0)
                }
                id
            }

        private suspend fun cycle(id: Long): CycleRecord<Long>? =
            store.runInTransaction { cycleStore.findCycle(it, id) }

        private suspend fun dueIds(now: Instant): List<Long> =
            store.runInTransaction { transaction -> cycleStore.readDueCycles(transaction, types, now).map { it.id } }

        @Test
        fun `insertCycle - plan with a start time and a predecessor - findCycle reads it back as PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.ACTIVE)

                val november =
                    plan(startsAt = t1, predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY)

                // Assert
                val planned = cycle(november)!!
                assertThat(planned.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(planned.startsAt).isEqualTo(t1)
                assertThat(planned.predecessorId).isEqualTo(october)
                assertThat(planned.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.ANY)
                assertThat(planned.startedAt).isNull()
            }

        @ParameterizedTest(name = "now {0} microseconds from the start time: due {1}")
        @CsvSource("-1, false", "0, true", "1, true")
        fun `readDueCycles - now one microsecond around the start time - due from the start time on`(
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
        fun `readDueCycles - plan without a start time and without a predecessor - due`() =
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
        fun `readDueCycles - predecessor in a status, plan asks for an end - due once the predecessor ended that way`(
            predecessor: CycleStatus,
            end: AwaitedPredecessorEnd,
            due: Boolean,
        ) = runBlocking<Unit> {
            // Arrange
            val october = cycleIn(predecessor)
            val november = plan(predecessorId = october, awaitedPredecessorEnd = end)

            val listed = dueIds(t1)

            assertThat(listed).isEqualTo(if (due) listOf(november) else emptyList())
        }

        @Test
        fun `readDueCycles - predecessor is itself still planned - only the predecessor is due`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                plan(predecessorId = november, awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY)

                val listed = dueIds(t1)

                assertThat(listed).containsExactly(november)
            }

        @Test
        fun `readDueCycles - predecessor cancelled, plan names no end - not due`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.CANCELLED)
                plan(predecessorId = october, awaitedPredecessorEnd = null)

                val listed = dueIds(t1)

                assertThat(listed).isEmpty()
            }

        @Test
        fun `readDueCycles - predecessor finished, start time still ahead - not due`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                plan(startsAt = t1, predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED)

                val listed = dueIds(t0)

                assertThat(listed).isEmpty()
            }

        @Test
        fun `readDueCycles - due plans of two task types, one type asked for - lists that type with its name`() =
            runBlocking<Unit> {
                // Arrange
                val invoices = plan()
                plan(type = "reminder-run")

                val listed = store.runInTransaction { cycleStore.readDueCycles(it, types, t0) }

                // Assert
                assertThat(listed.map { it.id }).containsExactly(invoices)
                assertThat(listed.single().taskType).isEqualTo("invoice-run")
            }

        @Test
        fun `readDueCycles - three due plans and one ahead between them - the due ones in the order of their ids`() =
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
        fun `readDueCycles - cycle that has started - no longer listed`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                store.runInTransaction { cycleStore.startPlannedCycle(it, november, t0) }

                val listed = dueIds(t1)

                assertThat(listed).isEmpty()
            }

        @Test
        fun `lockDueCycle - planned cycle that is due - returns it as findCycle reads it`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                val november =
                    plan(startsAt = t0, predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED)

                val locked = store.runInTransaction { cycleStore.lockDueCycle(it, november, t0) }

                // Assert
                assertThat(locked).isNotNull()
                assertThat(locked).usingRecursiveComparison().isEqualTo(cycle(november))
            }

        @Test
        fun `lockDueCycle - start time one microsecond ahead - null`() =
            runBlocking<Unit> {
                val november = plan(startsAt = t1)

                val locked = store.runInTransaction { cycleStore.lockDueCycle(it, november, t1.minusNanos(1_000)) }

                assertThat(locked).isNull()
            }

        @Test
        fun `lockDueCycle - predecessor has not ended, another cycle has and another plan is due - null`() =
            runBlocking<Unit> {
                // Arrange
                cycleIn(CycleStatus.FINISHED)
                plan()
                val october = cycleIn(CycleStatus.ACTIVE)
                val november = plan(predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY)

                val locked = store.runInTransaction { cycleStore.lockDueCycle(it, november, t1) }

                assertThat(locked).isNull()
            }

        @Test
        fun `lockDueCycle - cycle that has started - null`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                store.runInTransaction { cycleStore.startPlannedCycle(it, november, t0) }

                val locked = store.runInTransaction { cycleStore.lockDueCycle(it, november, t1) }

                assertThat(locked).isNull()
            }

        @Test
        fun `lockDueCycle - no cycle with that id - null`() =
            runBlocking<Unit> {
                val locked = store.runInTransaction { cycleStore.lockDueCycle(it, 999_999L, t1) }

                assertThat(locked).isNull()
            }

        /** The version tells a reader that the row has changed, so no write may leave it alone. */
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = ["start", "replan", "change of status", "finish"])
        fun `cycle write - cycle that the write changes - its version is raised by one`(write: String) =
            runBlocking<Unit> {
                // Arrange
                val id = if (write == "finish") cycleIn(CycleStatus.ACTIVE) else plan(startsAt = t0)
                val before = cycle(id)!!.version

                // Act
                store.runInTransaction { transaction ->
                    when (write) {
                        "start" -> {
                            cycleStore.startPlannedCycle(transaction, id, t1)
                        }

                        "replan" -> {
                            cycleStore.replanCycle(transaction, id, t1, null, null)
                        }

                        "change of status" -> {
                            val from = setOf(CycleStatus.PLANNED)
                            cycleStore.updateCycleStatus(transaction, id, from, CycleStatus.CANCELLED, t1)
                        }

                        else -> {
                            cycleStore.finishCycles(transaction, t1)
                        }
                    }
                }

                // Assert
                assertThat(cycle(id)!!.version).isEqualTo(before + 1)
            }

        @Test
        fun `startPlannedCycle - planned cycle - true, ACTIVE with the start time, the plan stays readable`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(startsAt = t0)

                val started = store.runInTransaction { cycleStore.startPlannedCycle(it, november, t1) }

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
                store.runInTransaction { cycleStore.startPlannedCycle(it, november, t0) }

                val startedAgain = store.runInTransaction { cycleStore.startPlannedCycle(it, november, t1) }

                // Assert
                assertThat(startedAgain).isFalse()
                assertThat(cycle(november)!!.startedAt).isEqualTo(t0)
            }

        @Test
        fun `startPlannedCycle - planned cycle that was cancelled - false, stays CANCELLED`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                store.runInTransaction {
                    cycleStore.updateCycleStatus(it, november, setOf(CycleStatus.PLANNED), CycleStatus.CANCELLED, t0)
                }

                val started = store.runInTransaction { cycleStore.startPlannedCycle(it, november, t1) }

                // Assert
                assertThat(started).isFalse()
                assertThat(cycle(november)!!.status).isEqualTo(CycleStatus.CANCELLED)
            }

        @Test
        fun `runExclusiveCycleStart - start that locks, inserts two tasks and starts - ACTIVE with both, returns 2`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                val lane = CycleLaneCodec.encode(november)

                val inserted =
                    store.runInTransaction { transaction ->
                        cycleStore.runExclusiveCycleStart(transaction, november) {
                            cycleStore.lockDueCycle(transaction, november, t1)
                            store.insert(transaction, pending("invoice", "Ada").inLane(lane))
                            store.insert(transaction, pending("invoice", "Bob").inLane(lane))
                            cycleStore.startPlannedCycle(transaction, november, t1)
                            2
                        }
                    }

                // Assert
                assertThat(inserted).isEqualTo(2)
                assertThat(cycle(november)!!.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(store.runInTransaction { cycleStore.countTasksByStatus(it, lane) })
                    .containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 2))
            }

        @Test
        fun `runExclusiveCycleStart - start throws after it inserted a task - no task left, still PLANNED and due`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                val lane = CycleLaneCodec.encode(november)

                val failure =
                    runCatching {
                        store.runInTransaction { transaction ->
                            cycleStore.runExclusiveCycleStart(transaction, november) {
                                cycleStore.lockDueCycle(transaction, november, t1)
                                store.insert(transaction, pending("invoice", "Ada").inLane(lane))
                                error("the source of the invoices is down")
                            }
                        }
                    }.exceptionOrNull()

                // Assert
                assertThat(failure).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("is down")
                assertThat(store.runInTransaction { cycleStore.countTasksByStatus(it, lane) }).isEmpty()
                assertThat(cycle(november)!!.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(dueIds(t1)).containsExactly(november)
            }

        @Test
        fun `runExclusiveCycleStart - start throws, the lane held a task before - that task stays, the new one goes`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                val lane = CycleLaneCodec.encode(november)
                val before = insert(pending("invoice", "Ada").inLane(lane))

                val failure =
                    runCatching {
                        store.runInTransaction { transaction ->
                            cycleStore.runExclusiveCycleStart(transaction, november) {
                                store.insert(transaction, pending("invoice", "Bob").inLane(lane))
                                error("the source of the invoices is down")
                            }
                        }
                    }.exceptionOrNull()

                // Assert
                assertThat(failure).hasMessageContaining("is down")
                val left = store.runInTransaction { store.search(it, TaskQuery(lane = lane)) }
                assertThat(left.map { it.id }).containsExactly(before)
            }

        @Test
        fun `runExclusiveCycleStart - start throws after a task and a cycle planned behind it - leaves neither`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan()
                val lane = CycleLaneCodec.encode(november)
                val successor = AtomicReference<Long>()

                val failure =
                    runCatching {
                        store.runInTransaction { transaction ->
                            cycleStore.runExclusiveCycleStart(transaction, november) {
                                cycleStore.lockDueCycle(transaction, november, t1)
                                store.insert(transaction, pending("invoice", "Ada").inLane(lane))
                                successor.set(cycleStore.insertCycle(transaction, behind(november)))
                                error("the source of the invoices is down")
                            }
                        }
                    }.exceptionOrNull()

                // Assert
                assertThat(failure).hasMessageContaining("is down")
                assertThat(store.runInTransaction { cycleStore.countTasksByStatus(it, lane) }).isEmpty()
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
                val afterFinished = AwaitedPredecessorEnd.FINISHED
                val fits = plan(predecessorId = cancelled, awaitedPredecessorEnd = afterFinished, createdBy = byRule)
                val withoutAnEnd = plan(predecessorId = cancelled, type = "reminder-run", createdBy = byRule)
                val staying =
                    mapOf(
                        "asks for ANY" to
                            plan(
                                predecessorId = cancelled,
                                awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY,
                                createdBy = byRule,
                            ),
                        "planned by a caller" to plan(predecessorId = cancelled, awaitedPredecessorEnd = afterFinished),
                        "paused" to plan(predecessorId = cancelled, paused = true, createdBy = byRule),
                        "behind a finished cycle" to plan(predecessorId = finished, createdBy = byRule),
                        "behind an active cycle" to plan(predecessorId = active, createdBy = byRule),
                        "without a predecessor" to plan(createdBy = byRule),
                    )

                val calledOff = store.runInTransaction { cycleStore.callOffSuccessors(it, "successor:", t1) }

                // Assert
                assertThat(calledOff.map { Triple(it.id, it.taskType, it.createdBy) }).containsExactlyInAnyOrder(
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
                assertThat(store.runInTransaction { cycleStore.callOffSuccessors(it, "successor:", t1) }).isEmpty()
            }

        @Test
        fun `replan - planned cycle, another time, predecessor and end - true, writes all three`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.ACTIVE)
                val november = plan(startsAt = t0)

                val replanned =
                    store.runInTransaction {
                        cycleStore.replanCycle(
                            it,
                            november,
                            t1,
                            october,
                            AwaitedPredecessorEnd.ANY,
                        )
                    }

                // Assert
                assertThat(replanned).isTrue()
                val planned = cycle(november)!!
                assertThat(planned.startsAt).isEqualTo(t1)
                assertThat(planned.predecessorId).isEqualTo(october)
                assertThat(planned.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.ANY)
            }

        @Test
        fun `replan - every condition given as null - removes them and the cycle is due`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.ACTIVE)
                val november =
                    plan(startsAt = t1, predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED)

                store.runInTransaction { cycleStore.replanCycle(it, november, null, null, null) }

                // Assert
                val planned = cycle(november)!!
                assertThat(
                    listOf(planned.startsAt, planned.predecessorId, planned.awaitedPredecessorEnd),
                ).containsOnlyNulls()
                assertThat(dueIds(t0)).containsExactly(november)
            }

        @Test
        fun `replan - cycle that has started - false, keeps the plan it started with`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(startsAt = t0)
                store.runInTransaction { cycleStore.startPlannedCycle(it, november, t0) }

                val replanned = store.runInTransaction { cycleStore.replanCycle(it, november, t1, null, null) }

                // Assert
                assertThat(replanned).isFalse()
                assertThat(cycle(november)!!.startsAt).isEqualTo(t0)
            }

        @Test
        fun `replan - no cycle with that id - false`() =
            runBlocking<Unit> {
                val replanned = store.runInTransaction { cycleStore.replanCycle(it, 999_999L, t1, null, null) }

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
        fun `readDueCycles - plan without conditions that is paused - not due, and lockDueCycle returns null`() =
            runBlocking<Unit> {
                val november = plan(paused = true)

                val listed = dueIds(t1)

                assertThat(listed).isEmpty()
                assertThat(store.runInTransaction { cycleStore.lockDueCycle(it, november, t1) }).isNull()
            }

        @Test
        fun `readDueCycles - paused plan that is resumed - due, and lockDueCycle returns it`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(paused = true)
                pause(november, paused = false)

                val listed = dueIds(t0)

                assertThat(listed).containsExactly(november)
                assertThat(store.runInTransaction { cycleStore.lockDueCycle(it, november, t0) }?.id).isEqualTo(november)
            }

        @Test
        fun `readDueCycles - plan behind a paused plan - neither is due`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(paused = true)
                plan(predecessorId = november, awaitedPredecessorEnd = AwaitedPredecessorEnd.ANY)

                val listed = dueIds(t1)

                assertThat(listed).isEmpty()
            }

        @Test
        fun `updatePausedMark - planned cycle - true, marks it and raises the version`() =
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
        fun `updatePausedMark - cycle has the value already - false, keeps the version`(paused: Boolean) =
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
        fun `updatePausedMark - cycle that is not PLANNED - false, no mark`(status: CycleStatus) =
            runBlocking<Unit> {
                val october = cycleIn(status)

                val changed = pause(october)

                assertThat(changed).isFalse()
                assertThat(cycle(october)!!.paused).isFalse()
            }

        @Test
        fun `updatePausedMark - no cycle with that id - false`() =
            runBlocking<Unit> {
                val changed = pause(4711)

                assertThat(changed).isFalse()
            }

        @Test
        fun `replan - paused cycle, every condition given as null - true, keeps the mark and is not due`() =
            runBlocking<Unit> {
                // Arrange
                val november = plan(startsAt = t1, paused = true)

                val changed = store.runInTransaction { cycleStore.replanCycle(it, november, null, null, null) }

                assertThat(changed).isTrue()
                assertThat(cycle(november)!!.paused).isTrue()
                assertThat(dueIds(t1)).isEmpty()
            }

        @Test
        fun `lockPredecessor - cycle that exists - returns it as findCycle reads it`() =
            runBlocking<Unit> {
                val october = cycleIn(CycleStatus.FINISHED)

                val locked = store.runInTransaction { cycleStore.lockPredecessor(it, october) }

                // Assert
                assertThat(locked).isNotNull()
                assertThat(locked).usingRecursiveComparison().isEqualTo(cycle(october))
            }

        @Test
        fun `lockPredecessor - no cycle with that id - null`() =
            runBlocking<Unit> {
                val locked = store.runInTransaction { cycleStore.lockPredecessor(it, 999_999L) }

                assertThat(locked).isNull()
            }

        @Test
        fun `deleteFinishedCycles - finished cycle that a planned cycle names - keeps it`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                plan(predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED)

                val deleted = store.runInTransaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isZero()
                assertThat(cycle(october)).isNotNull()
            }

        @Test
        fun `deleteFinishedCycles - finished cycle that a paused planned cycle names - keeps it`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                plan(predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED, paused = true)

                val deleted = store.runInTransaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isZero()
                assertThat(cycle(october)).isNotNull()
            }

        @Test
        fun `deleteFinishedCycles - the cycle that named it has started - deletes the predecessor`() =
            runBlocking<Unit> {
                // Arrange
                val october = cycleIn(CycleStatus.FINISHED)
                val november = plan(predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED)
                store.runInTransaction { cycleStore.startPlannedCycle(it, november, t1) }

                val deleted = store.runInTransaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

                // Assert
                assertThat(deleted).isEqualTo(1)
                assertThat(cycle(october)).isNull()
            }

        @Test
        fun `deleteFinishedCycles - the cycle that named it was cancelled - deletes the predecessor`() =
            runBlocking<Unit> {
                // Arrange: the plan is cancelled at t1, so its own row is not yet past the bound of the retention
                val october = cycleIn(CycleStatus.FINISHED)
                val november = plan(predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED)
                store.runInTransaction {
                    cycleStore.updateCycleStatus(it, november, setOf(CycleStatus.PLANNED), CycleStatus.CANCELLED, t1)
                }

                val deleted = store.runInTransaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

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
                val november = plan(predecessorId = october, awaitedPredecessorEnd = AwaitedPredecessorEnd.FINISHED)
                store.runInTransaction { cycleStore.replanCycle(it, november, t1, null, null) }

                val deleted = store.runInTransaction { cycleStore.deleteFinishedCycles(it, "invoice-run", t1, 10) }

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
                    store.runInTransaction {
                        cycleStore.deleteFinishedCycles(it, "invoice-run", t1.plus(Duration.ofDays(365)), 10)
                    }

                // Assert
                assertThat(deleted).isZero()
                assertThat(cycle(november)).isNotNull()
            }
    }

    /** The list of cycles (ADR 0075). */
    @Nested
    inner class SearchCycles {
        private val cycleStore get() = store.cycles!!
        private val started = setOf(CycleStatus.ACTIVE, CycleStatus.PAUSED, CycleStatus.FINISHED)

        private suspend fun insertCycle(
            createdAt: Instant = t0,
            type: String = "invoice-run",
            createdBy: String? = "ops",
            status: CycleStatus = CycleStatus.ACTIVE,
        ): Long =
            store.runInTransaction { transaction ->
                val id =
                    cycleStore.insertCycle(transaction, NewCycle.started(null, type, "October", createdAt, createdBy))
                if (status != CycleStatus.ACTIVE) {
                    cycleStore.updateCycleStatus(transaction, id, setOf(CycleStatus.ACTIVE), status, createdAt)
                }
                id
            }

        private suspend fun insertPlan(
            createdAt: Instant,
            startsAt: Instant,
        ): Long {
            val planned = CycleStatus.PLANNED
            val plan =
                NewCycle<Long>(null, "invoice-run", null, createdAt, "ops", planned, startsAt, null, null, null, false)
            return store.runInTransaction { cycleStore.insertCycle(it, plan) }
        }

        private suspend fun search(query: CycleQuery): List<CycleRecord<Long>> =
            store.runInReadTransaction { cycleStore.searchCycles(it, query) }

        private suspend fun searchIds(query: CycleQuery = CycleQuery()): List<Long> = search(query).map { it.id }

        @Test
        fun `searchCycles - no cycle at all - returns an empty list`() =
            runBlocking<Unit> {
                assertThat(searchIds()).isEmpty()
            }

        @Test
        fun `searchCycles - one cycle - returns it with every column as findCycle reads it`() =
            runBlocking<Unit> {
                // Arrange
                val id = insertPlan(t0, startsAt = t1)
                val expected = store.runInTransaction { cycleStore.findCycle(it, id) }

                // Act
                val found = search(CycleQuery())

                // Assert
                assertThat(found).usingRecursiveFieldByFieldElementComparator().containsExactly(expected)
            }

        @Test
        fun `searchCycles - cycles of two types, statuses and creators - each filter returns those that match`() =
            runBlocking<Unit> {
                // Arrange
                val invoice = insertCycle()
                val reminder = insertCycle(type = "reminder-run")
                val paused = insertCycle(status = CycleStatus.PAUSED)
                val finished = insertCycle(status = CycleStatus.FINISHED)
                val recurring = insertCycle(createdBy = "recurrence:invoice-run")
                val unnamed = insertCycle(createdBy = null)
                val bothTypes = setOf("invoice-run", "reminder-run")

                val expectedIdsByQuery =
                    listOf(
                        CycleQuery() to listOf(unnamed, recurring, finished, paused, reminder, invoice),
                        CycleQuery(taskTypes = setOf("reminder-run")) to listOf(reminder),
                        CycleQuery(taskTypes = bothTypes) to
                            listOf(unnamed, recurring, finished, paused, reminder, invoice),
                        CycleQuery(statuses = setOf(CycleStatus.PAUSED, CycleStatus.FINISHED)) to
                            listOf(finished, paused),
                        CycleQuery(createdBy = "recurrence:invoice-run") to listOf(recurring),
                        CycleQuery(createdBy = "recurrence:") to emptyList(),
                        CycleQuery(setOf("invoice-run"), setOf(CycleStatus.ACTIVE), "ops") to listOf(invoice),
                        CycleQuery(setOf("reminder-run"), setOf(CycleStatus.PAUSED), "ops") to emptyList(),
                    )

                // Act
                val foundIds = expectedIdsByQuery.map { (query, _) -> searchIds(query) }

                // Assert
                expectedIdsByQuery.zip(foundIds).forEach { (case, found) ->
                    val (query, expected) = case
                    assertThat(found)
                        .describedAs("types ${query.taskTypes}, statuses ${query.statuses}, creator ${query.createdBy}")
                        .isEqualTo(expected)
                }
            }

        @Test
        fun `searchCycles - inserted out of order, two of one creation time - newest first, then the larger id`() =
            runBlocking<Unit> {
                // Arrange
                val middle = insertCycle(t1)
                val oldest = insertCycle(t0)
                val newest = insertCycle(t1.plusSeconds(1))
                val middleWithLargerId = insertCycle(t1)

                // Act
                val found = searchIds()

                // Assert
                assertThat(found).containsExactly(newest, middleWithLargerId, middle, oldest)
            }

        @Test
        fun `searchCycles - pages of two, one creation time across the break - every cycle once, in order`() =
            runBlocking<Unit> {
                // Arrange
                val oldest = insertCycle(t0)
                val tied = List(3) { insertCycle(t1) }
                val newest = insertCycle(t1.plusSeconds(1))
                val query = CycleQuery(limit = 2)

                // Act
                val first = search(query)
                val second = search(query.continueAfter(first.last()))
                val third = search(query.continueAfter(second.last()))

                // Assert
                assertThat(first.map { it.id }).containsExactly(newest, tied[2])
                assertThat(second.map { it.id }).containsExactly(tied[1], tied[0])
                assertThat(third.map { it.id }).containsExactly(oldest)
            }

        @Test
        fun `searchCycles - a cycle starts and the last of the page is deleted before the next - no gap, no repeat`() =
            runBlocking<Unit> {
                // Arrange
                val oldest = insertCycle(t0)
                insertCycle(t0.plusSeconds(1), "reminder-run", status = CycleStatus.FINISHED)
                insertCycle(t0.plusSeconds(2))
                val query = CycleQuery(limit = 2)
                val first = search(query)
                insertCycle(t0.plusSeconds(3))
                val deleted =
                    store.runInTransaction { cycleStore.deleteFinishedCycles(it, "reminder-run", t1, 10) }

                // Act
                val second = searchIds(query.continueAfter(first.last()))

                // Assert
                assertThat(deleted).isEqualTo(1)
                assertThat(second).containsExactly(oldest)
            }

        @Test
        fun `searchCycles - planned cycle with a later start - sorted by its creation`() =
            runBlocking<Unit> {
                // Arrange
                val planned = insertPlan(t0, startsAt = t1.plusSeconds(3600))
                val running = insertCycle(t1)

                // Act
                val found = searchIds()

                // Assert
                assertThat(found).containsExactly(running, planned)
            }

        @Test
        fun `searchCycles - planned first, started after a cycle created later - keeps its place by creation`() =
            runBlocking<Unit> {
                // Arrange
                val startTime = t1.plusSeconds(3600)
                val planned = insertPlan(t0, startsAt = startTime)
                val byHand = insertCycle(t1)
                store.runInTransaction { cycleStore.startPlannedCycle(it, planned, startTime) }

                // Act
                val found = search(CycleQuery(statuses = started))

                // Assert
                assertThat(found.map { it.id }).containsExactly(byHand, planned)
                assertThat(found.maxBy { it.startedAt!! }.id).isEqualTo(planned)
            }

        @Test
        fun `searchCycles - newer planned cycle, statuses of a started one, limit 1 - returns the running one`() =
            runBlocking<Unit> {
                // Arrange
                val running = insertCycle(t0)
                insertPlan(t1, startsAt = t1.plusSeconds(3600))

                // Act
                val found = searchIds(CycleQuery(setOf("invoice-run"), started, limit = 1))

                // Assert
                assertThat(found).containsExactly(running)
            }
    }
}
