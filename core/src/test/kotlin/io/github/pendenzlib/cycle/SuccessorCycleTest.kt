package io.github.pendenzlib.cycle

import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.CycleStore
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Successor cycles (ADR 0067) through the in-memory mode: a rule of the builder plans a cycle of one type
 * behind every cycle of another when that one starts, and the pass calls the successor off behind a
 * cancelled predecessor.
 */
class SuccessorCycleTest {
    @Serializable
    data class Repository(
        val name: String,
    )

    private val clock = MutableClock()
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val ran = CopyOnWriteArrayList<String>()
    private val events = CopyOnWriteArrayList<String>()
    private val scan = TaskType.json<Repository>("scan-repositories")
    private val trends = TaskType.json<Repository>("compute-trends")
    private val report = TaskType.json<Repository>("publish-report")
    private val startScan = TaskType.json<Repository>("start-scan", retryPolicy = NoRetryPolicy)
    private val repositories = listOf(Repository("pendenz"), Repository("pruefstand"))
    private val bySuccessor = "successor:scan-repositories"

    private val recording =
        object : TaskListener<Long> {
            override fun onCycleStarted(event: CycleEvent<Long>) {
                events += "START_CYCLE #${event.id} ${event.type}"
            }

            override fun onCycleMoved(event: CycleEvent<Long>) {
                events +=
                    "${event.operation} #${event.id} ${event.type} ${event.fromStatus} -> ${event.toStatus} " +
                    "by ${event.actor}"
            }
        }

    /**
     * A queue with three task types, each with a source of two payloads, and the rules [rules] declares:
     * a cycle of `compute-trends` behind every cycle of `scan-repositories` unless given.
     */
    private fun pendenz(rules: Pendenz.Builder<Long>.() -> Unit = { cycleAfter(scan, trends) }): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(scan) { _, repository -> ran += "scan ${repository.name}" }
            register(trends) { _, repository -> ran += "trends ${repository.name}" }
            register(report) { _, repository -> ran += "report ${repository.name}" }
            cycleSource(scan) { CycleTaskDefinition.of(repositories) }
            cycleSource(trends) { CycleTaskDefinition.of(repositories) }
            cycleSource(report) { CycleTaskDefinition.of(repositories) }
            listener(recording)
            rules()
        }

    /** Every cycle of the store, in the order of their ids; the in-memory store counts them from 1. */
    private suspend fun Pendenz<Long>.allCycles(): List<CycleRecord<Long>> = (1L..20L).mapNotNull { cycles.find(it) }

    private suspend fun Pendenz<Long>.cyclesOf(type: TaskType<*>): List<CycleRecord<Long>> =
        allCycles().filter { it.type == type.name }

    private suspend fun Pendenz<Long>.statusOf(id: Long): CycleStatus = cycles.find(id)!!.status

    private suspend fun Pendenz<Long>.startScan(): Long = cycles.start(scan, CycleTaskDefinition.of(repositories))

    /** Runs the tasks that are due, then one pass: a cycle whose tasks have all run is finished by it. */
    private suspend fun Pendenz<Long>.runAndPass() {
        runPending()
        runMaintenance()
    }

    @Nested
    inner class Plan {
        @Test
        fun `start - type with a rule - a cycle of the successor type is PLANNED behind it by the rule`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val started = pendenz.startScan()

                // Assert
                val successor = pendenz.cyclesOf(trends).single()
                assertThat(successor.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(successor.startsAfter).isEqualTo(started)
                assertThat(successor.startsAfterEnd).isEqualTo(PredecessorEnd.FINISHED)
                assertThat(successor.createdBy).isEqualTo(bySuccessor)
                assertThat(successor.startsAt).isNull()
                assertThat(successor.paused).isFalse()
                assertThat(successor.createdAt).isEqualTo(clock.now)
            }

        @Test
        fun `start - type without a rule - no second cycle`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                pendenz.cycles.start(report, CycleTaskDefinition.of(repositories))

                assertThat(pendenz.allCycles().map { it.type }).containsExactly("publish-report")
            }

        @Test
        fun `start - rule with ANY - the successor asks for ANY`() =
            runBlocking<Unit> {
                val pendenz = pendenz { cycleAfter(scan, trends, PredecessorEnd.ANY) }

                pendenz.startScan()

                assertThat(pendenz.cyclesOf(trends).single().startsAfterEnd).isEqualTo(PredecessorEnd.ANY)
            }

        @Test
        fun `start - two rules for one type - both successors are planned`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        cycleAfter(scan, trends)
                        cycleAfter(scan, report)
                    }

                val started = pendenz.startScan()

                // Assert
                val successors = pendenz.allCycles().filter { it.startsAfter == started }
                assertThat(successors.map { it.type }).containsExactly("compute-trends", "publish-report")
                assertThat(successors).allSatisfy { assertThat(it.createdBy).isEqualTo(bySuccessor) }
            }

        @Test
        fun `start - queue without the rule on the same store - no successor`() =
            runBlocking<Unit> {
                // Arrange
                pendenz()
                val withoutTheRule = pendenz {}

                withoutTheRule.startScan()

                assertThat(withoutTheRule.cyclesOf(trends)).isEmpty()
            }

        @Test
        fun `pass - planned cycle of a type with a rule - has no successor before its start and one after`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val planned = pendenz.cycles.plan(scan) { startsAt = clock.now.plus(Duration.ofHours(1)) }
                pendenz.runMaintenance()
                val before = pendenz.cyclesOf(trends)
                clock.advance(Duration.ofHours(1))

                pendenz.runMaintenance()

                // Assert
                assertThat(before).isEmpty()
                assertThat(pendenz.statusOf(planned)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cyclesOf(trends).single().startsAfter).isEqualTo(planned)
            }

        @Test
        fun `pass - planned cycle of a type with a rule that was called off - no successor is planned`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.cancel(pendenz.cycles.plan(scan))

                pendenz.runMaintenance()

                assertThat(pendenz.cyclesOf(trends)).isEmpty()
            }

        @Test
        fun `pass - stopped after tasks and successor were stored - the cycle is PLANNED and neither is left`() =
            runBlocking<Unit> {
                // Arrange
                val pass = AtomicReference<Job>()
                val pendenz =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(scan) { _, _ -> }
                        register(trends) { _, _ -> }
                        // The stop arrives while the source answers; the pass asks for it after the inserts
                        cycleSource(scan) {
                            pass.get().cancel()
                            CycleTaskDefinition.of(repositories)
                        }
                        cycleSource(trends) { CycleTaskDefinition.of(repositories) }
                        cycleAfter(scan, trends)
                    }
                val planned = pendenz.cycles.plan(scan)
                pass.set(launch(start = CoroutineStart.LAZY) { pendenz.runMaintenance() })

                pass.get().join()

                // Assert
                assertThat(pendenz.statusOf(planned)).isEqualTo(CycleStatus.PLANNED)
                assertThat(store.getTasks()).isEmpty()
                assertThat(pendenz.cyclesOf(trends)).isEmpty()
            }

        @Test
        fun `pass - cycles a recurrence planned - each gets a successor of its own when it starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scan, CycleRecurrence.afterEnd(Duration.ofHours(2)))
                pendenz.runMaintenance()
                pendenz.runAndPass()
                clock.advance(Duration.ofHours(2))

                pendenz.runMaintenance()

                // Assert
                val scans = pendenz.cyclesOf(scan).map { it.id }
                assertThat(scans).hasSize(2)
                assertThat(pendenz.cyclesOf(trends).map { it.startsAfter }).containsExactlyElementsOf(scans)
            }
    }

    @Nested
    inner class StartFromAHandler {
        private fun queueWhoseHandler(handler: (TaskContext<Long>) -> Unit): Pendenz<Long> =
            pendenz {
                register(startScan) { ctx, _ -> handler(ctx) }
                cycleAfter(scan, trends)
            }

        @Test
        fun `context startCycle - handler of a type with a rule succeeds - the successor is planned`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = queueWhoseHandler { ctx -> ctx.startCycle(scan, CycleTaskDefinition.of(repositories)) }
                val starting = pendenz.enqueue(startScan, Repository("pendenz"))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(starting)!!.status).isEqualTo(TaskStatus.SUCCEEDED)
                val started = pendenz.cyclesOf(scan).single()
                assertThat(pendenz.cyclesOf(trends).single().startsAfter).isEqualTo(started.id)
            }

        @Test
        fun `context startCycle - handler fails afterwards - neither cycle exists`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    queueWhoseHandler { ctx ->
                        ctx.startCycle(scan, CycleTaskDefinition.of(repositories))
                        error("the scan cannot be started today")
                    }
                val starting = pendenz.enqueue(startScan, Repository("pendenz"))

                pendenz.runPending()

                // Assert
                assertThat(pendenz.find(starting)!!.status).isEqualTo(TaskStatus.FAILED)
                assertThat(pendenz.allCycles()).isEmpty()
            }
    }

    @Nested
    inner class Run {
        @Test
        fun `pass - the predecessor's tasks are done - starts the successor with its source's tasks`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.startScan()
                pendenz.runPending()

                pendenz.runMaintenance()

                // Assert
                val successor = pendenz.cyclesOf(trends).single()
                assertThat(successor.status).isEqualTo(CycleStatus.ACTIVE)
                val tasks = store.getTasks().filter { it.type == "compute-trends" }
                assertThat(tasks).hasSize(2).allSatisfy { task ->
                    assertThat(task.lane).isEqualTo("cycle:${successor.id}")
                    assertThat(task.createdBy).isEqualTo(bySuccessor)
                }
            }

        @Test
        fun `pass - predecessor still ACTIVE - the successor stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.startScan()

                pendenz.runMaintenance()

                assertThat(pendenz.cyclesOf(trends).single().status).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - chain of two rules - three cycles run one after the other`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        cycleAfter(scan, trends)
                        cycleAfter(trends, report)
                    }
                pendenz.startScan()

                repeat(3) { pendenz.runAndPass() }

                // Assert
                assertThat(ran).containsExactly(
                    "scan pendenz",
                    "scan pruefstand",
                    "trends pendenz",
                    "trends pruefstand",
                    "report pendenz",
                    "report pruefstand",
                )
                assertThat(pendenz.allCycles().map { it.status }).containsOnly(CycleStatus.FINISHED)
            }

        @Test
        fun `start - middle type of a chain - plans the third type only`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        cycleAfter(scan, trends)
                        cycleAfter(trends, report)
                    }

                val started = pendenz.cycles.start(trends, CycleTaskDefinition.of(repositories))

                // Assert
                val others = pendenz.allCycles().filter { it.id != started }
                assertThat(others.map { it.type }).containsExactly("publish-report")
                assertThat(others.single().createdBy).isEqualTo("successor:compute-trends")
            }

        @Test
        fun `pass - predecessor without tasks - the pass that finishes it starts the successor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val empty = pendenz.cycles.start(scan, CycleTaskDefinition.of(emptyList()))

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.statusOf(empty)).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.cyclesOf(trends).single().status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - rule with ANY, predecessor CANCELLED - the successor starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz { cycleAfter(scan, trends, PredecessorEnd.ANY) }
                val cancelled = pendenz.startScan()
                pendenz.cycles.cancel(cancelled)

                pendenz.runMaintenance()

                assertThat(pendenz.cyclesOf(trends).single().status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `restart - task of the finished predecessor - one successor, PLANNED while that is ACTIVE again`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val started = pendenz.startScan()
                val successor = pendenz.cyclesOf(trends).single().id
                val inAnHour = clock.now.plus(Duration.ofHours(1))
                pendenz.cycles.replan(successor, startsAt = inAnHour, startsAfter = started)
                pendenz.runAndPass()
                val finished = pendenz.statusOf(started)
                pendenz.restart(store.getTasks().first().id)
                clock.advance(Duration.ofHours(1))

                pendenz.runMaintenance()

                // Assert
                assertThat(finished).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.statusOf(started)).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cyclesOf(trends).map { it.status }).containsExactly(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - successor cancelled while it was planned - the predecessor ends, nothing of its type runs`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val started = pendenz.startScan()
                pendenz.cycles.cancel(pendenz.cyclesOf(trends).single().id)

                repeat(2) { pendenz.runAndPass() }

                // Assert
                assertThat(pendenz.statusOf(started)).isEqualTo(CycleStatus.FINISHED)
                assertThat(ran).containsExactly("scan pendenz", "scan pruefstand")
                assertThat(pendenz.cyclesOf(trends).map { it.status }).containsExactly(CycleStatus.CANCELLED)
            }
    }

    @Nested
    inner class CallOff {
        /** A scan that was started and cancelled, with the successor its start planned. */
        private suspend fun Pendenz<Long>.cancelledScan(): Pair<Long, Long> {
            val started = startScan()
            val successor = cyclesOf(trends).single().id
            cycles.cancel(started)
            return started to successor
        }

        @Test
        fun `pass - predecessor CANCELLED - the successor is CANCELLED with a finish time and a higher version`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val (_, successor) = pendenz.cancelledScan()
                val before = pendenz.cycles.find(successor)!!
                clock.advance(Duration.ofMinutes(5))

                pendenz.runMaintenance()

                // Assert
                val after = pendenz.cycles.find(successor)!!
                assertThat(before.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(after.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(after.finishedAt).isEqualTo(clock.now)
                assertThat(after.version).isGreaterThan(before.version)
                assertThat(store.getTasks().filter { it.type == "compute-trends" }).isEmpty()
            }

        @Test
        fun `pass - two passes after the cancel - the listener hears one CANCEL_CYCLE by the creator`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val (_, successor) = pendenz.cancelledScan()
                events.clear()

                repeat(2) { pendenz.runMaintenance() }

                assertThat(events)
                    .containsExactly("CANCEL_CYCLE #$successor compute-trends PLANNED -> CANCELLED by $bySuccessor")
            }

        @Test
        fun `pass - successor replanned to ANY, predecessor then CANCELLED - is started, not called off`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val started = pendenz.startScan()
                val successor = pendenz.cyclesOf(trends).single().id
                pendenz.cycles.replan(successor, startsAfter = started, startsAfterEnd = PredecessorEnd.ANY)
                pendenz.cycles.cancel(started)

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - cycle planned by a caller behind the cancelled cycle - stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val started = pendenz.startScan()
                val byHand =
                    pendenz.cycles.plan(report) {
                        startsAfter = started
                        createdBy = "release-manager"
                    }
                pendenz.cycles.cancel(started)

                repeat(2) { pendenz.runMaintenance() }

                assertThat(pendenz.statusOf(byHand)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - successor replanned behind another cycle without an end, that one CANCELLED - called off`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.startScan()
                val successor = pendenz.cyclesOf(trends).single().id
                val other = pendenz.cycles.start(report, CycleTaskDefinition.of(repositories))
                pendenz.cycles.replan(successor, startsAfter = other)
                pendenz.cycles.cancel(other)

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.CANCELLED)
            }

        @Test
        fun `pass - paused successor behind a cancelled predecessor - stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val started = pendenz.startScan()
                val successor = pendenz.cyclesOf(trends).single().id
                pendenz.cycles.pause(successor)
                pendenz.cycles.cancel(started)

                repeat(2) { pendenz.runMaintenance() }

                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - paused successor is resumed behind the cancelled predecessor - called off`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val started = pendenz.startScan()
                val successor = pendenz.cyclesOf(trends).single().id
                pendenz.cycles.pause(successor)
                pendenz.cycles.cancel(started)
                pendenz.runMaintenance()
                pendenz.cycles.resume(successor)

                pendenz.runMaintenance()

                assertThat(pendenz.statusOf(successor)).isEqualTo(CycleStatus.CANCELLED)
            }

        @Test
        fun `pass - queue without a rule on the same store - calls nothing off`() =
            runBlocking<Unit> {
                // Arrange
                val (_, successor) = pendenz().cancelledScan()
                val withoutARule = pendenz {}

                withoutARule.runMaintenance()

                assertThat(withoutARule.statusOf(successor)).isEqualTo(CycleStatus.PLANNED)
            }
    }

    @Nested
    inner class ReservedCreator {
        private val reserved = "successor:scan-repositories"

        private fun refused(call: suspend (Pendenz<Long>) -> Unit): Throwable? {
            val pendenz = pendenz()
            return catchThrowable { runBlocking { call(pendenz) } }
        }

        @Test
        fun `enqueue - createdBy that starts with the successor prefix - throws IllegalArgumentException`() {
            val thrown = refused { it.enqueue(scan, Repository("pendenz")) { createdBy = reserved } }

            assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("successor:")
            assertThat(store.getTasks()).isEmpty()
        }

        @Test
        fun `start - createdBy that starts with the successor prefix - throws IllegalArgumentException`() {
            val thrown =
                refused { it.cycles.start(report, CycleTaskDefinition.of(repositories)) { createdBy = reserved } }

            assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("successor:")
            assertThat(store.getTasks()).isEmpty()
        }

        @Test
        fun `plan - createdBy that starts with the successor prefix - throws IllegalArgumentException`() {
            val thrown = refused { it.cycles.plan(report) { createdBy = reserved } }

            assertThat(thrown).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("successor:")
        }
    }

    @Nested
    inner class ListenerEvents {
        private val plan = "PLAN_CYCLE #2 compute-trends null -> PLANNED by $bySuccessor"

        @Test
        fun `listener - start of a type with a rule - hears the start, then PLAN_CYCLE by the creator`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                pendenz.startScan()

                assertThat(events).containsExactly("START_CYCLE #1 scan-repositories", plan)
            }

        @Test
        fun `listener - handler starts a cycle of a type with a rule - hears the start, then PLAN_CYCLE`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz =
                    pendenz {
                        register(startScan) { ctx, _ -> ctx.startCycle(scan, CycleTaskDefinition.of(repositories)) }
                        cycleAfter(scan, trends)
                    }
                pendenz.enqueue(startScan, Repository("pendenz"))

                pendenz.runPending()

                assertThat(events).containsExactly("START_CYCLE #1 scan-repositories", plan)
            }

        @Test
        fun `listener - pass starts a planned cycle of a type with a rule - hears the start, then PLAN_CYCLE`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.plan(scan)
                events.clear()

                pendenz.runMaintenance()

                assertThat(events).containsExactly("START_CYCLE #1 scan-repositories", plan)
            }
    }

    @Nested
    inner class Rules {
        private fun building(rules: Pendenz.Builder<Long>.() -> Unit): Throwable? = catchThrowable { pendenz(rules) }

        @Test
        fun `build - successor type without a cycle source - throws IllegalArgumentException`() {
            val building = building { cycleAfter(scan, startScan.also { register(it) { _, _ -> } }) }

            assertThat(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("start-scan")
                .hasMessageContaining("cycleSource()")
        }

        @Test
        fun `build - predecessor type that is not registered - throws IllegalArgumentException`() {
            val building = building { cycleAfter(startScan, trends) }

            assertThat(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("start-scan")
                .hasMessageContaining("register()")
        }

        @Test
        fun `build - successor type that is not registered - throws IllegalArgumentException`() {
            val building = building { cycleAfter(scan, startScan) }

            assertThat(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("start-scan")
                .hasMessageContaining("register()")
        }

        @Test
        fun `cycleAfter - the same pair twice - throws IllegalArgumentException`() {
            val building =
                building {
                    cycleAfter(scan, trends)
                    cycleAfter(scan, trends, PredecessorEnd.ANY)
                }

            assertThat(building).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("twice")
        }

        @Test
        fun `build - circle of two rules - throws IllegalArgumentException that names the circle`() {
            val building =
                building {
                    cycleAfter(scan, trends)
                    cycleAfter(trends, scan)
                }

            assertThat(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("scan-repositories -> compute-trends -> scan-repositories")
        }

        @Test
        fun `build - circle of three rules - throws IllegalArgumentException`() {
            val building =
                building {
                    cycleAfter(scan, trends)
                    cycleAfter(trends, report)
                    cycleAfter(report, scan)
                }

            assertThat(building).isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("circle")
        }

        @Test
        fun `build - type after itself - throws IllegalArgumentException`() {
            val building = building { cycleAfter(scan, scan) }

            assertThat(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("scan-repositories -> scan-repositories")
        }

        @Test
        fun `build - rule on a store without cycles - throws IllegalArgumentException`() {
            // Arrange
            val noCycles =
                object : TaskStore<Long> by store {
                    override val cycles: CycleStore<Long>? = null
                }

            val building =
                catchThrowable {
                    Pendenz.create {
                        store(noCycles)
                        register(scan) { _, _ -> }
                        register(trends) { _, _ -> }
                        cycleAfter(scan, trends)
                    }
                }

            assertThat(building)
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("cycleAfter()")
                .hasMessageContaining("enableCycles()")
        }

        @Test
        fun `build - two successors of one type and a rule between them - the queue is built`() {
            val building =
                building {
                    cycleAfter(scan, trends)
                    cycleAfter(scan, report)
                    cycleAfter(trends, report)
                }

            assertThat(building).isNull()
        }
    }
}
