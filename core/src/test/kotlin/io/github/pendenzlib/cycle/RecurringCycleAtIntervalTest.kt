package io.github.pendenzlib.cycle

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Recurring cycles at a fixed interval (ADR 0069) through the in-memory mode: cycles start at an anchor and
 * every interval after it, whatever the length of a run. The rules all recurrences share are in
 * [RecurringCycleTest].
 */
class RecurringCycleAtIntervalTest {
    @Serializable
    data class Repository(
        val name: String,
    )

    private val clock = MutableClock(Instant.parse("2026-12-19T10:00:00Z"))
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val scanRepositoriesType = TaskType.withJsonPayload<Repository>("scan-repositories")
    private val repositories = listOf(Repository("pendenz"), Repository("invoicing"))
    private val fourteenDays = Duration.ofDays(14)
    private val firstMonday = Instant.parse("2027-01-04T03:00:00Z")
    private val secondMonday = Instant.parse("2027-01-18T03:00:00Z")
    private val everySecondMonday = CycleRecurrence.atInterval(fourteenDays, firstMonday)

    /** A queue on the store of the test with the one task type and a source of two payloads. */
    private fun pendenz(
        clock: Clock = this.clock,
        configure: Pendenz.Builder<Long>.() -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(scanRepositoriesType) { _, _ -> }
            cycleSource(scanRepositoriesType) { CycleTaskDefinition.of(repositories) }
            configure()
        }

    private fun at(time: String) {
        clock.now = Instant.parse(time)
    }

    /** Every cycle of the store, in the order of their ids; the in-memory store counts them from 1. */
    private suspend fun Pendenz<Long>.allCycles(): List<CycleRecord<Long>> = (1L..20L).mapNotNull { cycles.find(it) }

    /** Runs the tasks that are due, then one pass: a cycle whose tasks have all run is finished by it. */
    private suspend fun Pendenz<Long>.runAndPass() {
        runPending()
        runMaintenance()
    }

    /** A queue whose recurrence every second Monday has planned its first cycle, for the anchor. */
    private suspend fun plannedForTheAnchor(): Pendenz<Long> {
        val pendenz = pendenz()
        pendenz.cycles.setRecurrence(scanRepositoriesType, everySecondMonday)
        pendenz.runMaintenance()
        return pendenz
    }

    /** A queue whose first cycle was started at [start] and is ACTIVE, its tasks not run yet. */
    private suspend fun runningSinceTheAnchor(start: String = "2027-01-04T03:00:00Z"): Pendenz<Long> {
        val pendenz = plannedForTheAnchor()
        at(start)
        pendenz.runMaintenance()
        return pendenz
    }

    /** A queue whose first cycle ran from [start] to [end], so that the pass at [end] has planned the second. */
    private suspend fun afterTheFirstCycle(
        start: String = "2027-01-04T03:00:00Z",
        end: String = "2027-01-04T06:00:00Z",
    ): Pendenz<Long> {
        val pendenz = runningSinceTheAnchor(start)
        at(end)
        pendenz.runAndPass()
        return pendenz
    }

    @Nested
    inner class Rules {
        @ParameterizedTest
        @ValueSource(strings = ["PT0S", "PT-1H", "PT0.0009S"])
        fun `atInterval - interval below a millisecond - IllegalArgumentException`(interval: String) {
            assertThatThrownBy { CycleRecurrence.atInterval(Duration.parse(interval), firstMonday) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `atInterval - interval of a millisecond - accepted`() {
            assertThatCode { CycleRecurrence.atInterval(Duration.ofMillis(1), firstMonday) }.doesNotThrowAnyException()
        }

        @Test
        fun `atInterval - interval of one and a half milliseconds - equal to the rule with one millisecond`() {
            val rule = CycleRecurrence.atInterval(Duration.ofNanos(1_500_000), firstMonday)

            assertThat(rule).isEqualTo(CycleRecurrence.atInterval(Duration.ofMillis(1), firstMonday))
        }

        @Test
        fun `atInterval - anchor with nanoseconds - the anchor is cut to microseconds`() {
            val rule = CycleRecurrence.atInterval(fourteenDays, Instant.parse("2027-01-04T03:00:00.123456789Z"))

            assertThat(
                (rule as CycleRecurrence.AtInterval).anchor,
            ).isEqualTo(Instant.parse("2027-01-04T03:00:00.123456Z"))
        }

        @Test
        fun `atInterval - same interval and anchor twice - equal rules`() {
            val again = CycleRecurrence.atInterval(Duration.ofHours(336), Instant.parse("2027-01-04T03:00:00Z"))

            assertThat(again).isEqualTo(everySecondMonday).hasSameHashCodeAs(everySecondMonday)
        }

        @Test
        fun `toRecurrence - row with an interval and an anchor - the rule at that interval`() {
            val row = CycleRecurrenceSetting("scan-repositories", true, fourteenDays, null, null, anchor = firstMonday)

            assertThat(row.toRecurrence()).isEqualTo(everySecondMonday)
        }

        @Test
        fun `toRecurrence - row with an interval alone - the rule after the end`() {
            val row = CycleRecurrenceSetting("scan-repositories", true, fourteenDays, null, null)

            assertThat(row.toRecurrence()).isEqualTo(CycleRecurrence.afterEnd(fourteenDays))
        }

        @Test
        fun `toRecurrence - row with a cron and an anchor - IllegalArgumentException naming the anchor`() {
            val row = CycleRecurrenceSetting("scan-repositories", true, null, "0 3 * * *", null, anchor = firstMonday)

            assertThatThrownBy { row.toRecurrence() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("anchor")
        }
    }

    @Nested
    inner class FirstCycle {
        @Test
        fun `pass - anchor ahead, no cycle yet - plans one cycle for the anchor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scanRepositoriesType, everySecondMonday)

                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.allCycles().single()
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.startsAt).isEqualTo(firstMonday)
                assertThat(cycle.createdBy).isEqualTo("recurrence:scan-repositories")
            }

        @Test
        fun `pass - a minute before the anchor - the cycle stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheAnchor()
                at("2027-01-04T02:59:00Z")

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(1)!!.status).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - at the anchor - the cycle starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheAnchor()
                at("2027-01-04T03:00:00Z")

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(1)!!.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - row first read a microsecond before the anchor - plans the cycle for the anchor`() =
            runBlocking<Unit> {
                // Arrange
                at("2027-01-04T02:59:59.999999Z")
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scanRepositoriesType, everySecondMonday)

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles().single().startsAt).isEqualTo(firstMonday)
            }

        @Test
        fun `pass - row first read at the anchor - plans the cycle one interval after it`() =
            runBlocking<Unit> {
                // Arrange
                at("2027-01-04T03:00:00Z")
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scanRepositoriesType, everySecondMonday)

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles().single().startsAt).isEqualTo(secondMonday)
            }

        @Test
        fun `pass - anchor six days past, no cycle yet - plans for the next time on the grid, not due at once`() =
            runBlocking<Unit> {
                // Arrange
                at("2027-01-10T09:00:00Z")
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scanRepositoriesType, everySecondMonday)

                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.allCycles().single()
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.startsAt).isEqualTo(secondMonday)
            }

        @Test
        fun `builder - recurrence at an interval declared - the first pass inserts it and plans for the anchor`() =
            runBlocking<Unit> {
                val pendenz = pendenz { cycleRecurrence(scanRepositoriesType, everySecondMonday) }

                pendenz.runMaintenance()

                // Assert
                assertThat(
                    pendenz.cycles.readRecurrences().map { it.toRecurrence() },
                ).containsExactly(everySecondMonday)
                assertThat(pendenz.allCycles().single().startsAt).isEqualTo(firstMonday)
            }
    }

    @Nested
    inner class NextStart {
        @Test
        fun `pass - cycle ran from 03 00 to 06 00 - the next is planned for 03 00 fourteen days later`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = runningSinceTheAnchor()
                at("2027-01-04T06:00:00Z")

                pendenz.runAndPass()

                // Assert
                val cycles = pendenz.allCycles()
                assertThat(cycles.map { it.status }).containsExactly(CycleStatus.FINISHED, CycleStatus.PLANNED)
                assertThat(cycles.last().startsAt).isEqualTo(secondMonday)
            }

        @Test
        fun `pass - second cycle planned - it names the first as its predecessor with ANY`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = runningSinceTheAnchor()
                at("2027-01-04T06:00:00Z")

                pendenz.runAndPass()

                // Assert
                val second = pendenz.cycles.find(2)!!
                assertThat(second.predecessorId).isEqualTo(1L)
                assertThat(second.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.ANY)
            }

        @Test
        fun `pass - cycle for the anchor called off before the anchor - the next is planned one interval later`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheAnchor()
                pendenz.cycles.cancel(1)

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(2)!!.startsAt).isEqualTo(secondMonday)
            }

        @Test
        fun `pass - planned second cycle called off - the next is for the time on the grid after it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                at("2027-01-10T09:00:00Z")
                pendenz.cycles.cancel(2)

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(3)!!.startsAt).isEqualTo(Instant.parse("2027-02-01T03:00:00Z"))
            }

        @Test
        fun `pass - thirty days without a pass - one cycle runs and the next is for the time on the grid after it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheAnchor()
                at("2027-02-03T10:00:00Z")
                pendenz.runMaintenance()

                pendenz.runAndPass()

                // Assert
                val cycles = pendenz.allCycles()
                assertThat(cycles.map { it.status }).containsExactly(CycleStatus.FINISHED, CycleStatus.PLANNED)
                assertThat(cycles.last().startsAt).isEqualTo(Instant.parse("2027-02-15T03:00:00Z"))
            }

        @Test
        fun `pass - cycle moved to start two weeks early - it is followed by one for the anchor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheAnchor()
                at("2026-12-20T10:00:00Z")
                pendenz.cycles.replan(1, startsAt = clock.now)
                pendenz.runMaintenance()

                pendenz.runAndPass()

                // Assert
                assertThat(pendenz.cycles.find(1)!!.status).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.cycles.find(2)!!.startsAt).isEqualTo(firstMonday)
            }
    }

    @Nested
    inner class OneCycleAtATime {
        private val hourly = CycleRecurrence.atInterval(Duration.ofHours(1), Instant.parse("2026-12-19T11:00:00Z"))

        @Test
        fun `pass - hourly cycle ran from 11 00 to 13 20 - the next is for 14 00, none for 12 00 and 13 00`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scanRepositoriesType, hourly)
                pendenz.runMaintenance()
                at("2026-12-19T11:00:00Z")
                pendenz.runMaintenance()
                at("2026-12-19T13:20:00Z")

                pendenz.runAndPass()

                // Assert
                val starts = pendenz.allCycles().map { it.startsAt }
                assertThat(starts).containsExactly(
                    Instant.parse("2026-12-19T11:00:00Z"),
                    Instant.parse("2026-12-19T14:00:00Z"),
                )
            }

        @Test
        fun `pass - late cycle ends a minute before a time on the grid - the next starts at that time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle(start = "2027-01-18T02:50:00Z", end = "2027-01-18T02:59:00Z")
                at("2027-01-18T03:00:00Z")

                pendenz.runMaintenance()

                // Assert
                val second = pendenz.cycles.find(2)!!
                assertThat(second.startsAt).isEqualTo(secondMonday)
                assertThat(second.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - interval of a millisecond, six passes a second apart - at most one cycle per pass`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                val everyMillisecond = CycleRecurrence.atInterval(Duration.ofMillis(1), clock.now.minusSeconds(3600))
                pendenz.cycles.setRecurrence(scanRepositoriesType, everyMillisecond)

                // Act
                repeat(6) {
                    pendenz.runAndPass()
                    clock.advance(Duration.ofSeconds(1))
                }

                // Assert
                val starts = pendenz.allCycles().map { it.startsAt }
                assertThat(starts).hasSizeBetween(2, 6).doesNotHaveDuplicates()
            }

        @Test
        fun `pass - planned cycle paused, its time past - no further cycle is planned`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.cycles.pause(2)
                at("2027-02-20T10:00:00Z")

                repeat(2) { pendenz.runAndPass() }

                assertThat(
                    pendenz.allCycles().map { it.status },
                ).containsExactly(CycleStatus.FINISHED, CycleStatus.PLANNED)
            }
    }

    @Nested
    inner class TwoClocks {
        private val hourlyFromNine =
            CycleRecurrence.atInterval(Duration.ofHours(1), Instant.parse("2026-12-19T09:00:00Z"))

        @Test
        fun `pass - two queues ten seconds apart over four hours - no time on the grid is planned twice`() =
            runBlocking<Unit> {
                // Arrange
                val hourly = CycleRecurrence.atInterval(Duration.ofHours(1), Instant.parse("2026-12-19T11:00:00Z"))
                val behindClock = MutableClock(clock.now.minusSeconds(10))
                val ahead = pendenz()
                val behind = pendenz(behindClock)
                ahead.cycles.setRecurrence(scanRepositoriesType, hourly)

                // Act
                (11L..14L).forEach { hour ->
                    clock.now = Instant.parse("2026-12-19T00:00:05Z").plus(Duration.ofHours(hour))
                    behindClock.now = clock.now.minusSeconds(10)
                    behind.runAndPass()
                    ahead.runAndPass()
                }

                // Assert
                val starts = ahead.allCycles().map { it.startsAt }
                assertThat(starts).hasSizeGreaterThanOrEqualTo(3).doesNotHaveDuplicates()
            }

        @Test
        fun `pass - queue behind finishes the cycle the queue ahead started at 11 00 - the next is for 12 00`() =
            runBlocking<Unit> {
                // Arrange
                at("2026-12-19T10:30:05Z")
                val ahead = pendenz()
                val behind = pendenz(MutableClock(Instant.parse("2026-12-19T10:59:55Z")))
                ahead.cycles.setRecurrence(scanRepositoriesType, hourlyFromNine)
                ahead.runMaintenance()
                at("2026-12-19T11:00:05Z")
                ahead.runMaintenance()
                ahead.runPending()

                behind.runMaintenance()

                // Assert
                val starts = behind.allCycles().map { it.startsAt }
                assertThat(starts).containsExactly(
                    Instant.parse("2026-12-19T11:00:00Z"),
                    Instant.parse("2026-12-19T12:00:00Z"),
                )
            }

        @Test
        fun `pass - time on the grid between two clocks, the queue behind plans - that time is planned`() =
            runBlocking<Unit> {
                // Arrange
                val behind = pendenz(MutableClock(Instant.parse("2026-12-19T10:59:55Z")))
                behind.cycles.setRecurrence(scanRepositoriesType, hourlyFromNine)

                behind.runMaintenance()

                assertThat(behind.allCycles().single().startsAt).isEqualTo(Instant.parse("2026-12-19T11:00:00Z"))
            }

        @Test
        fun `pass - time on the grid between two clocks, the queue ahead plans - that time is skipped`() =
            runBlocking<Unit> {
                // Arrange
                val ahead = pendenz(MutableClock(Instant.parse("2026-12-19T11:00:05Z")))
                ahead.cycles.setRecurrence(scanRepositoriesType, hourlyFromNine)

                ahead.runMaintenance()

                assertThat(ahead.allCycles().single().startsAt).isEqualTo(Instant.parse("2026-12-19T12:00:00Z"))
            }
    }

    @Nested
    inner class ChangingTheRule {
        @Test
        fun `readRecurrences - rule at an interval set - lists the interval and the anchor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scanRepositoriesType, everySecondMonday)

                val listed = pendenz.cycles.readRecurrences().single()

                // Assert
                assertThat(listed.interval).isEqualTo(fourteenDays)
                assertThat(listed.anchor).isEqualTo(firstMonday)
            }

        @Test
        fun `pass - anchor changed to a later date - the planned cycle stays and the one after it is for the anchor`() =
            runBlocking<Unit> {
                // Arrange
                val march = Instant.parse("2027-03-01T03:00:00Z")
                val pendenz = plannedForTheAnchor()
                pendenz.cycles.setRecurrence(scanRepositoriesType, CycleRecurrence.atInterval(fourteenDays, march))
                at("2027-01-04T03:00:00Z")
                pendenz.runMaintenance()

                pendenz.runAndPass()

                // Assert
                assertThat(pendenz.allCycles().map { it.startsAt }).containsExactly(firstMonday, march)
            }

        @Test
        fun `pass - anchor moved by an hour, planned cycle called off - the next is the same day an hour later`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                at("2027-01-10T09:00:00Z")
                val anHourLater = CycleRecurrence.atInterval(fourteenDays, firstMonday.plus(Duration.ofHours(1)))
                pendenz.cycles.setRecurrence(scanRepositoriesType, anHourLater)
                pendenz.cycles.cancel(2)

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(3)!!.startsAt).isEqualTo(Instant.parse("2027-01-18T04:00:00Z"))
            }

        @Test
        fun `pass - rule changed to afterEnd before the cycle ends at 06 00 - the next is for 06 00 after it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheAnchor()
                pendenz.cycles.setRecurrence(scanRepositoriesType, CycleRecurrence.afterEnd(fourteenDays))
                at("2027-01-04T03:00:00Z")
                pendenz.runMaintenance()
                at("2027-01-04T06:00:00Z")

                pendenz.runAndPass()

                assertThat(pendenz.cycles.find(2)!!.startsAt).isEqualTo(Instant.parse("2027-01-18T06:00:00Z"))
            }

        @Test
        fun `pass - rule changed from afterEnd, its cycle has ended - the next is for the first time on the grid`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scanRepositoriesType, CycleRecurrence.afterEnd(fourteenDays))
                pendenz.runMaintenance()
                pendenz.cycles.setRecurrence(scanRepositoriesType, everySecondMonday)
                at("2026-12-19T10:30:00Z")

                pendenz.runAndPass()

                // Assert
                val cycles = pendenz.allCycles()
                assertThat(cycles.map { it.status }).containsExactly(CycleStatus.FINISHED, CycleStatus.PLANNED)
                assertThat(cycles.last().startsAt).isEqualTo(firstMonday)
            }

        @Test
        fun `pass - called-off cycle removed by retention before the next pass - its time is planned again`() =
            runBlocking<Unit> {
                // Arrange
                val weeklyType =
                    TaskType.withJsonPayload<Repository>(
                        "scan-weekly",
                        retention = Retention.delete(Duration.ofDays(7)),
                    )
                val pendenz =
                    pendenz {
                        register(weeklyType) { _, _ -> }
                        cycleSource(weeklyType) { CycleTaskDefinition.of(repositories) }
                    }
                val rule = CycleRecurrence.atInterval(fourteenDays, Instant.parse("2027-02-01T03:00:00Z"))
                pendenz.cycles.setRecurrence(weeklyType, rule)
                pendenz.runMaintenance()
                pendenz.cycles.cancel(1)
                pendenz.cycles.setRecurrence(weeklyType, rule, enabled = false)
                clock.advance(Duration.ofDays(8))
                pendenz.runMaintenance()
                pendenz.runMaintenance()
                pendenz.cycles.setRecurrence(weeklyType, rule)

                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.allCycles().single()
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.startsAt).isEqualTo(Instant.parse("2027-02-01T03:00:00Z"))
            }

        @Test
        fun `pass - recurrence at an interval set switched off - plans nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(scanRepositoriesType, everySecondMonday, enabled = false)

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles()).isEmpty()
            }
    }
}
