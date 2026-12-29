package io.github.pendenzlib.cycle

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Recurring cycles (ADR 0059) through the in-memory mode: a recurrence of a task type keeps one planned
 * cycle ahead, which the pass of `runMaintenance` plans and starts.
 */
class RecurringCycleTest {
    @Serializable
    data class Invoice(
        val number: Int,
    )

    private val clock = MutableClock(Instant.parse("2026-10-19T12:00:00Z"))
    private val store = InMemoryTaskStore(IdType.BIGINT)
    private val events = CopyOnWriteArrayList<String>()
    private val sendInvoiceType = TaskType.withJsonPayload<Invoice>("send-invoice")
    private val sendReminderType = TaskType.withJsonPayload<Invoice>("send-reminder")
    private val invoices = (1..3).map { Invoice(it) }
    private val twoHours = CycleRecurrence.afterEnd(Duration.ofHours(2))
    private val atThree = CycleRecurrence.cron("0 3 * * *")
    private val byRecurrence = "recurrence:send-invoice"

    /** A queue with two task types, each with a source of three payloads, and whatever [configure] adds. */
    private fun pendenz(
        invoiceType: TaskType<Invoice> = sendInvoiceType,
        configure: Pendenz.Builder<Long>.() -> Unit = {},
    ): Pendenz<Long> =
        Pendenz.create {
            store(store)
            clock(clock)
            register(invoiceType) { _, _ -> }
            register(sendReminderType) { _, _ -> }
            cycleSource(invoiceType) { CycleTaskDefinition.of(invoices) }
            cycleSource(sendReminderType) { CycleTaskDefinition.of(invoices) }
            listener(
                object : TaskListener<Long> {
                    override fun onCycleMoved(event: CycleEvent<Long>) {
                        events += "${event.operation} #${event.id} ${event.taskType} by ${event.actor}"
                    }
                },
            )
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

    /**
     * A queue whose recurrence every two hours has had its first cycle, FINISHED at 12:10, and whose second
     * cycle is PLANNED for 14:10.
     */
    private suspend fun afterTheFirstCycle(): Pendenz<Long> {
        val pendenz = pendenz()
        pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)
        pendenz.runMaintenance()
        at("2026-10-19T12:10:00Z")
        pendenz.runAndPass()
        return pendenz
    }

    @Nested
    inner class Rules {
        @ParameterizedTest
        @ValueSource(strings = ["PT0S", "PT-1H", "PT0.0009S"])
        fun `afterEnd - interval below a millisecond - IllegalArgumentException`(interval: String) {
            assertThatThrownBy { CycleRecurrence.afterEnd(Duration.parse(interval)) }
                .isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `afterEnd - interval of one and a half milliseconds - equal to the rule with one millisecond`() {
            val rule = CycleRecurrence.afterEnd(Duration.ofNanos(1_500_000))

            assertThat(rule).isEqualTo(CycleRecurrence.afterEnd(Duration.ofMillis(1)))
        }

        @ParameterizedTest
        @ValueSource(strings = ["", "0 3 * *", "61 3 * * *", "every night"])
        fun `cron - expression that Schedule cron refuses - IllegalArgumentException`(expression: String) {
            assertThatThrownBy { CycleRecurrence.cron(expression) }.isInstanceOf(IllegalArgumentException::class.java)
        }
    }

    @Nested
    inner class AfterEnd {
        @Test
        fun `pass - recurrence without a cycle yet - plans one that is due at once and starts it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)

                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.allCycles().single()
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.createdBy).isEqualTo(byRecurrence)
                assertThat(cycle.startsAt).isEqualTo(clock.now)
                assertThat(store.getTasks()).hasSize(3).allMatch { it.createdBy == byRecurrence }
            }

        @Test
        fun `pass - recurrence plans a cycle - the listener hears PLAN_CYCLE with the recurrence as actor`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)

                pendenz.runMaintenance()

                assertThat(events).containsExactly("PLAN_CYCLE #1 send-invoice by recurrence:send-invoice")
            }

        @Test
        fun `pass - the cycle of the recurrence is ACTIVE - plans no second one`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)
                pendenz.runMaintenance()
                clock.advance(Duration.ofHours(5))

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles()).hasSize(1)
            }

        @Test
        fun `pass - the cycle of the recurrence is PAUSED - plans no second one`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)
                pendenz.runMaintenance()
                pendenz.cycles.pause(1)
                clock.advance(Duration.ofHours(5))

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles()).hasSize(1)
            }

        @Test
        fun `pass - the cycle of the recurrence is PLANNED - plans no second one`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles().map { it.status })
                    .containsExactly(CycleStatus.FINISHED, CycleStatus.PLANNED)
            }

        @Test
        fun `pass - the cycle FINISHED at 12 10 - the next is planned for 14 10 after it, with ANY`() =
            runBlocking<Unit> {
                val pendenz = afterTheFirstCycle()

                // Assert
                val (first, second) = pendenz.allCycles()
                assertThat(first.predecessorId).isNull()
                assertThat(second.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(second.startsAt).isEqualTo(Instant.parse("2026-10-19T14:10:00Z"))
                assertThat(second.predecessorId).isEqualTo(first.id)
                assertThat(second.awaitedPredecessorEnd).isEqualTo(AwaitedPredecessorEnd.ANY)
            }

        @Test
        fun `pass - 14 09, the next cycle planned for 14 10 - it stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                at("2026-10-19T14:09:59.999Z")

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(2)!!.status).isEqualTo(CycleStatus.PLANNED)
            }

        @Test
        fun `pass - 14 10, the next cycle planned for 14 10 - it starts`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                at("2026-10-19T14:10:00Z")

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(2)!!.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - the planned cycle cancelled at 13 00 - the next is planned for 15 00`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                at("2026-10-19T13:00:00Z")
                pendenz.cycles.cancel(2)

                pendenz.runMaintenance()

                // Assert
                val third = pendenz.cycles.find(3)!!
                assertThat(third.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(third.startsAt).isEqualTo(Instant.parse("2026-10-19T15:00:00Z"))
                assertThat(third.predecessorId).isEqualTo(2L)
            }

        @Test
        fun `pass - interval changed to one hour - the planned cycle keeps 14 10, the next follows the new rule`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.cycles.setRecurrence(sendInvoiceType, CycleRecurrence.afterEnd(Duration.ofHours(1)))
                at("2026-10-19T14:10:00Z")
                pendenz.runMaintenance()

                pendenz.runAndPass()

                // Assert
                assertThat(pendenz.cycles.find(2)!!.startsAt).isEqualTo(Instant.parse("2026-10-19T14:10:00Z"))
                assertThat(pendenz.cycles.find(3)!!.startsAt).isEqualTo(Instant.parse("2026-10-19T15:10:00Z"))
            }
    }

    /** The planned cycle of a recurrence that an operator pauses (ADR 0064). */
    @Nested
    inner class PausedPlannedCycle {
        @Test
        fun `pass - planned cycle paused, its time long past - stays PLANNED and no further cycle is planned`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.cycles.pause(2)
                at("2026-10-19T20:00:00Z")

                repeat(2) { pendenz.runAndPass() }

                // Assert
                val cycles = pendenz.allCycles()
                assertThat(cycles.map { it.status }).containsExactly(CycleStatus.FINISHED, CycleStatus.PLANNED)
                assertThat(cycles.last().paused).isTrue()
            }

        @Test
        fun `pass - paused cycle resumed at 20 00 - starts at once, and one next cycle is planned for 22 00`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.cycles.pause(2)
                at("2026-10-19T20:00:00Z")
                pendenz.runAndPass()

                // Act
                pendenz.cycles.resume(2)
                pendenz.runMaintenance()
                val afterTheResume = pendenz.cycles.find(2)!!.status
                pendenz.runAndPass()

                // Assert
                val cycles = pendenz.allCycles()
                assertThat(afterTheResume).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycles.map { it.status })
                    .containsExactly(CycleStatus.FINISHED, CycleStatus.FINISHED, CycleStatus.PLANNED)
                assertThat(cycles.last().startsAt).isEqualTo(Instant.parse("2026-10-19T22:00:00Z"))
            }
    }

    @Nested
    inner class RestartInTheLastCycle {
        @Test
        fun `pass - last cycle ACTIVE again by a restart, start time reached - the planned one stays PLANNED`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.restart(store.getTasks().first().id)
                at("2026-10-19T14:10:00Z")

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.find(1)!!.status).isEqualTo(CycleStatus.ACTIVE)
                val planned = pendenz.cycles.find(2)!!
                assertThat(planned.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(planned.startsAt).isEqualTo(Instant.parse("2026-10-19T14:10:00Z"))
            }

        @Test
        fun `pass - restarted last cycle is FINISHED again - the planned one starts in that pass`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.restart(store.getTasks().first().id)
                at("2026-10-19T14:30:00Z")
                pendenz.runMaintenance()

                pendenz.runAndPass()

                // Assert
                assertThat(pendenz.cycles.find(1)!!.status).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.cycles.find(2)!!.status).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `pass - planned cycle cancelled at 13 00, restarted last cycle ends at 16 00 - the next is for 18 00`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.restart(store.getTasks().first().id)
                at("2026-10-19T13:00:00Z")
                pendenz.cycles.cancel(2)
                at("2026-10-19T16:00:00Z")

                pendenz.runAndPass()

                // Assert
                val next = pendenz.cycles.find(3)!!
                assertThat(next.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(next.startsAt).isEqualTo(Instant.parse("2026-10-19T18:00:00Z"))
                assertThat(next.predecessorId).isEqualTo(2L)
            }

        @Test
        fun `pass - cron, planned cycle cancelled, restarted last cycle ends later - that night stays skipped`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, atThree)
                pendenz.runMaintenance()
                at("2026-10-20T03:00:00Z")
                pendenz.runMaintenance()
                pendenz.runAndPass()
                pendenz.restart(store.getTasks().first().id)
                pendenz.cycles.cancel(2)
                at("2026-10-20T09:00:00Z")

                pendenz.runAndPass()

                assertThat(pendenz.cycles.find(3)!!.startsAt).isEqualTo(Instant.parse("2026-10-22T03:00:00Z"))
            }

        @Test
        fun `pass - replan removed the predecessor, last cycle restarted - the planned one starts beside it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.cycles.replan(2, startsAt = Instant.parse("2026-10-19T14:10:00Z"))
                pendenz.restart(store.getTasks().first().id)
                at("2026-10-19T14:10:00Z")

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles().map { it.status })
                    .containsExactly(CycleStatus.ACTIVE, CycleStatus.ACTIVE)
            }
    }

    @Nested
    inner class Cron {
        /** A queue whose recurrence at three has planned its first cycle, for the night of 20 October. */
        private suspend fun plannedForTheNight(): Pendenz<Long> {
            val pendenz = pendenz()
            pendenz.cycles.setRecurrence(sendInvoiceType, atThree)
            pendenz.runMaintenance()
            return pendenz
        }

        @Test
        fun `pass - cron at three without a zone, no cycle yet - plans one for three in UTC and does not start it`() =
            runBlocking<Unit> {
                val pendenz = plannedForTheNight()

                // Assert
                val cycle = pendenz.allCycles().single()
                assertThat(cycle.status).isEqualTo(CycleStatus.PLANNED)
                assertThat(cycle.startsAt).isEqualTo(Instant.parse("2026-10-20T03:00:00Z"))
            }

        @Test
        fun `pass - cron at three in Berlin - plans the cycle for one in UTC during summer time`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(
                    sendInvoiceType,
                    CycleRecurrence.cron("0 3 * * *", ZoneId.of("Europe/Berlin")),
                )

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(1)!!.startsAt).isEqualTo(Instant.parse("2026-10-20T01:00:00Z"))
            }

        @Test
        fun `pass - the cycle ran at three - the next is planned for three the next day`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheNight()
                at("2026-10-20T03:00:00Z")
                pendenz.runMaintenance()

                pendenz.runAndPass()

                // Assert
                assertThat(pendenz.cycles.find(1)!!.status).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.cycles.find(2)!!.startsAt).isEqualTo(Instant.parse("2026-10-21T03:00:00Z"))
            }

        @Test
        fun `pass - the planned cycle cancelled before three - the next is planned for the next day, not the same`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheNight()
                pendenz.cycles.cancel(1)

                pendenz.runMaintenance()

                assertThat(pendenz.cycles.find(2)!!.startsAt).isEqualTo(Instant.parse("2026-10-21T03:00:00Z"))
            }

        @Test
        fun `pass - two days without a pass - one cycle starts and the next is planned for the coming night`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheNight()
                at("2026-10-22T10:00:00Z")
                pendenz.runMaintenance()

                pendenz.runAndPass()

                // Assert
                val cycles = pendenz.allCycles()
                assertThat(cycles.map { it.status }).containsExactly(CycleStatus.FINISHED, CycleStatus.PLANNED)
                assertThat(cycles.last().startsAt).isEqualTo(Instant.parse("2026-10-23T03:00:00Z"))
            }

        @Test
        fun `pass - cycle for three started the evening before - it is followed by one for three that night`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = plannedForTheNight()
                at("2026-10-19T22:00:00Z")
                pendenz.cycles.replan(1, startsAt = clock.now)
                pendenz.runMaintenance()

                pendenz.runAndPass()

                // Assert
                assertThat(pendenz.cycles.find(1)!!.status).isEqualTo(CycleStatus.FINISHED)
                assertThat(pendenz.cycles.find(2)!!.startsAt).isEqualTo(Instant.parse("2026-10-20T03:00:00Z"))
            }
    }

    @Nested
    inner class SwitchedOff {
        @Test
        fun `pass - recurrence switched off - the planned cycle still starts and none follows it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours, enabled = false)
                at("2026-10-19T14:10:00Z")
                pendenz.runMaintenance()

                pendenz.runAndPass()

                assertThat(pendenz.allCycles().map { it.status })
                    .containsExactly(CycleStatus.FINISHED, CycleStatus.FINISHED)
            }

        @Test
        fun `pass - recurrence removed - the planned cycle still starts and none follows it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = afterTheFirstCycle()
                pendenz.cycles.removeRecurrence("send-invoice")
                at("2026-10-19T14:10:00Z")
                pendenz.runMaintenance()

                pendenz.runAndPass()

                assertThat(pendenz.allCycles().map { it.status })
                    .containsExactly(CycleStatus.FINISHED, CycleStatus.FINISHED)
            }

        @Test
        fun `pass - recurrence set switched off, no cycle yet - plans nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours, enabled = false)

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles()).isEmpty()
            }

        @Test
        fun `runPending - recurrence without a cycle - plans nothing`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)

                pendenz.runPending()

                assertThat(pendenz.allCycles()).isEmpty()
            }
    }

    @Nested
    inner class WhatCounts {
        @Test
        fun `pass - cycle of the type started by hand is ACTIVE - the recurrence plans its own beside it`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices)) { createdBy = "billing-run" }
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)

                pendenz.runMaintenance()

                assertThat(pendenz.allCycles().map { it.createdBy }).containsExactly("billing-run", byRecurrence)
            }

        @Test
        fun `pass - cycle by hand finished after the recurrence's last - the next is counted from the recurrence's`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)
                pendenz.runMaintenance()
                at("2026-10-19T12:10:00Z")
                pendenz.runPending()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours, enabled = false)
                pendenz.runMaintenance()
                at("2026-10-19T12:40:00Z")
                pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices)) { createdBy = "billing-run" }
                pendenz.runAndPass()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)

                pendenz.runMaintenance()

                // Assert
                val planned = pendenz.cycles.find(3)!!
                assertThat(planned.startsAt).isEqualTo(Instant.parse("2026-10-19T14:10:00Z"))
                assertThat(planned.predecessorId).isEqualTo(1L)
            }

        @Test
        fun `pass - sixteen passes of two queues at once on one store - one cycle is planned`() =
            runBlocking<Unit> {
                // Arrange
                val queues = listOf(pendenz(), pendenz())
                queues.first().cycles.setRecurrence(sendInvoiceType, atThree)

                // Act
                (1..16).map { run -> async(Dispatchers.Default) { queues[run % 2].runMaintenance() } }.awaitAll()

                assertThat(queues.first().allCycles()).hasSize(1)
            }

        @Test
        fun `pass - clock ten seconds behind the one that planned the cancelled cycle - plans one cycle`() =
            runBlocking<Unit> {
                // Arrange
                val ahead = pendenz()
                ahead.cycles.setRecurrence(sendInvoiceType, atThree)
                ahead.runMaintenance()
                ahead.cycles.cancel(1)
                clock.advance(Duration.ofSeconds(-10))
                val behind = pendenz()
                behind.runMaintenance()

                behind.runMaintenance()

                assertThat(
                    behind.allCycles().map { it.status },
                ).containsExactly(CycleStatus.CANCELLED, CycleStatus.PLANNED)
            }

        @Test
        fun `pass - recurrence of a type without a source on this queue - plans nothing`() =
            runBlocking<Unit> {
                // Arrange
                pendenz().cycles.setRecurrence(sendInvoiceType, twoHours)
                val withoutSource =
                    Pendenz.create {
                        store(store)
                        clock(clock)
                        register(sendInvoiceType) { _, _ -> }
                    }

                withoutSource.runMaintenance()

                assertThat(withoutSource.cycles.find(1)).isNull()
            }

        @Test
        fun `pass - called-off cycle and its predecessor removed by retention - the next is due at once`() =
            runBlocking<Unit> {
                // Arrange
                val weeklyType =
                    TaskType.withJsonPayload<Invoice>(
                        "send-invoice",
                        retention = Retention.delete(Duration.ofDays(7)),
                    )
                val pendenz = pendenz(weeklyType)
                pendenz.cycles.setRecurrence(weeklyType, twoHours)
                pendenz.runMaintenance()
                pendenz.runAndPass()
                pendenz.cycles.cancel(2)
                pendenz.cycles.setRecurrence(weeklyType, twoHours, enabled = false)
                clock.advance(Duration.ofDays(8))
                pendenz.runMaintenance()
                pendenz.runMaintenance()
                pendenz.cycles.setRecurrence(weeklyType, twoHours)

                pendenz.runMaintenance()

                // Assert
                val cycle = pendenz.allCycles().single()
                assertThat(cycle.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(cycle.startsAt).isEqualTo(clock.now)
                assertThat(cycle.predecessorId).isNull()
            }
    }

    @Nested
    inner class RowsThatCannotBePlannedFor {
        private suspend fun row(setting: CycleRecurrenceSetting) =
            store.runInTransaction { transaction -> store.cycleRecurrences.setRecurrence(transaction, setting) }

        private suspend fun plannedTypes(setting: CycleRecurrenceSetting): List<String> {
            val pendenz = pendenz()
            pendenz.cycles.setRecurrence(sendReminderType, twoHours)
            row(setting)
            pendenz.runMaintenance()
            return pendenz.allCycles().map { it.taskType }
        }

        @Test
        fun `pass - cron that cannot be parsed - plans nothing for it and plans for the other type`() =
            runBlocking<Unit> {
                val planned = plannedTypes(CycleRecurrenceSetting("send-invoice", true, null, "every night", null))

                assertThat(planned).containsExactly("send-reminder")
            }

        @Test
        fun `pass - zone that is none - plans nothing for it and plans for the other type`() =
            runBlocking<Unit> {
                val onMars = CycleRecurrenceSetting("send-invoice", true, null, "0 3 * * *", "Mars/Olympus")

                val planned = plannedTypes(onMars)

                assertThat(planned).containsExactly("send-reminder")
            }

        @Test
        fun `pass - row with an interval and a cron - plans nothing for it and plans for the other type`() =
            runBlocking<Unit> {
                val both = CycleRecurrenceSetting("send-invoice", true, Duration.ofHours(2), "0 3 * * *", null)

                val planned = plannedTypes(both)

                assertThat(planned).containsExactly("send-reminder")
            }

        @Test
        fun `pass - row with neither interval nor cron - plans nothing for it and plans for the other type`() =
            runBlocking<Unit> {
                val planned = plannedTypes(CycleRecurrenceSetting("send-invoice", true, null, null, null))

                assertThat(planned).containsExactly("send-reminder")
            }

        @Test
        fun `readRecurrences - row that no rule can be read from - is listed as it stands`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                row(CycleRecurrenceSetting("send-invoice", true, null, "every night", null))

                val listed = pendenz.cycles.readRecurrences()

                // Assert
                assertThat(listed.map { it.cron }).containsExactly("every night")
                assertThatThrownBy { listed.single().toRecurrence() }.isInstanceOf(IllegalArgumentException::class.java)
            }
    }

    @Nested
    inner class Changing {
        @Test
        fun `setRecurrence - type without a cycle source - IllegalArgumentException`() =
            runBlocking<Unit> {
                // Arrange
                val archiveType = TaskType.withJsonPayload<Invoice>("archive")
                val pendenz = pendenz { register(archiveType) { _, _ -> } }

                val refused = runCatching { pendenz.cycles.setRecurrence(archiveType, twoHours) }

                assertThat(refused.exceptionOrNull())
                    .isInstanceOf(IllegalArgumentException::class.java)
                    .hasMessageContaining("has no cycle source")
            }

        @Test
        fun `setRecurrence - type that is not registered - IllegalArgumentException`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val refused =
                    runCatching { pendenz.cycles.setRecurrence(TaskType.withJsonPayload<Invoice>("archive"), twoHours) }

                assertThat(refused.exceptionOrNull())
                    .isInstanceOf(IllegalArgumentException::class.java)
                    .hasMessageContaining("is not registered")
            }

        @Test
        fun `readRecurrences - one by interval, one by cron with a zone - lists both by type`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(
                    sendReminderType,
                    CycleRecurrence.cron("0 3 * * *", ZoneId.of("Europe/Berlin")),
                )
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours, enabled = false)

                val listed = pendenz.cycles.readRecurrences()

                // Assert
                assertThat(listed.map { it.taskType }).containsExactly("send-invoice", "send-reminder")
                assertThat(listed.map { it.enabled }).containsExactly(false, true)
                assertThat(listed.map { it.toRecurrence() })
                    .containsExactly(twoHours, CycleRecurrence.cron("0 3 * * *", ZoneId.of("Europe/Berlin")))
            }

        @Test
        fun `removeRecurrence - type with and without a row - true, then false`() =
            runBlocking<Unit> {
                // Arrange
                val pendenz = pendenz()
                pendenz.cycles.setRecurrence(sendInvoiceType, twoHours)

                val removed = listOf("send-invoice", "send-reminder").map { pendenz.cycles.removeRecurrence(it) }

                // Assert
                assertThat(removed).containsExactly(true, false)
                assertThat(pendenz.cycles.readRecurrences()).isEmpty()
            }

        @Test
        fun `builder - recurrence declared, table without a row - the first pass inserts it and plans`() =
            runBlocking<Unit> {
                val pendenz = pendenz { cycleRecurrence(sendInvoiceType, twoHours) }

                pendenz.runMaintenance()

                // Assert
                assertThat(pendenz.cycles.readRecurrences().map { it.toRecurrence() }).containsExactly(twoHours)
                assertThat(pendenz.allCycles()).hasSize(1)
            }

        @Test
        fun `builder - recurrence declared, row exists switched off - the row stays as it is`() =
            runBlocking<Unit> {
                // Arrange
                pendenz().cycles.setRecurrence(sendInvoiceType, atThree, enabled = false)
                val pendenz = pendenz { cycleRecurrence(sendInvoiceType, twoHours) }

                pendenz.runPending()

                // Assert
                val row = pendenz.cycles.readRecurrences().single()
                assertThat(row.enabled).isFalse()
                assertThat(row.toRecurrence()).isEqualTo(atThree)
            }

        @Test
        fun `builder - recurrence declared for a type without a cycle source - IllegalArgumentException`() {
            val archiveType = TaskType.withJsonPayload<Invoice>("archive")

            val refused =
                runCatching {
                    Pendenz.create {
                        inMemory()
                        register(archiveType) { _, _ -> }
                        cycleRecurrence(archiveType, twoHours)
                    }
                }

            assertThat(refused.exceptionOrNull())
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("needs a cycle source")
        }
    }

    @Nested
    inner class ReservedCreator {
        @Test
        fun `enqueue - createdBy with the prefix of a recurrence - IllegalArgumentException`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val refused = runCatching { pendenz.enqueue(sendInvoiceType, Invoice(1)) { createdBy = byRecurrence } }

                assertThat(refused.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
            }

        @Test
        fun `start - createdBy with the prefix of a recurrence - IllegalArgumentException`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val refused =
                    runCatching {
                        pendenz.cycles.start(sendInvoiceType, CycleTaskDefinition.of(invoices)) {
                            createdBy = byRecurrence
                        }
                    }

                assertThat(refused.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
            }

        @Test
        fun `plan - createdBy with the prefix of a recurrence - IllegalArgumentException`() =
            runBlocking<Unit> {
                val pendenz = pendenz()

                val refused = runCatching { pendenz.cycles.plan(sendInvoiceType) { createdBy = byRecurrence } }

                assertThat(refused.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
            }
    }
}
