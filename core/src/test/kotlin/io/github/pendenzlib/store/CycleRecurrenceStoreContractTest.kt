package io.github.pendenzlib.store

import io.github.pendenzlib.cycle.CycleRecurrenceSetting
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.testing.StoreContract
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.time.Instant

/** The contract every [CycleRecurrenceStore] fulfils, run once per implementation. */
abstract class CycleRecurrenceStoreContractTest : StoreContract() {
    @Nested
    inner class CycleRecurrences {
        private val recurrences get() = store.cycleRecurrences!!
        private val cycleStore get() = store.cycles!!
        private val twoHours = Duration.ofHours(2)

        private fun every(
            type: String,
            enabled: Boolean = true,
        ) = CycleRecurrenceSetting(type, enabled, twoHours, null, null)

        private val monday = Instant.parse("2027-01-04T03:00:00Z")

        private fun anchored(type: String) = CycleRecurrenceSetting(type, true, twoHours, null, null, anchor = monday)

        private suspend fun anchors(): List<String> =
            store.runInTransaction { transaction ->
                recurrences.readRecurrences(transaction).map { "${it.taskType} ${it.interval} ${it.anchor}" }
            }

        private suspend fun set(vararg settings: CycleRecurrenceSetting) =
            store.runInTransaction { transaction -> settings.forEach { recurrences.setRecurrence(transaction, it) } }

        private suspend fun rows(): List<String> =
            store.runInTransaction { transaction ->
                recurrences
                    .readRecurrences(
                        transaction,
                    ).map { "${it.taskType} ${it.enabled} ${it.interval} ${it.cron} ${it.zone}" }
            }

        private suspend fun cycle(
            type: String,
            createdBy: String?,
            createdAt: Instant,
            status: CycleStatus = CycleStatus.ACTIVE,
        ): Long =
            store.runInTransaction {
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
        fun `setRecurrence - interval with an anchor - recurrences lists the anchor`() =
            runBlocking<Unit> {
                set(anchored("invoice-run"))

                assertThat(anchors()).containsExactly("invoice-run PT2H $monday")
            }

        @Test
        fun `setRecurrence - anchor with microseconds - recurrences returns it to the microsecond`() =
            runBlocking<Unit> {
                val precise = Instant.parse("2027-01-04T03:00:00.123456Z")

                set(CycleRecurrenceSetting("invoice-run", true, twoHours, null, null, anchor = precise))

                assertThat(anchors()).containsExactly("invoice-run PT2H $precise")
            }

        @Test
        fun `setRecurrence - interval alone - the row has no anchor`() =
            runBlocking<Unit> {
                set(every("invoice-run"))

                assertThat(anchors()).containsExactly("invoice-run PT2H null")
            }

        @Test
        fun `setRecurrence - interval alone over a row with an anchor - the anchor is cleared`() =
            runBlocking<Unit> {
                // Arrange
                set(anchored("invoice-run"))

                set(every("invoice-run"))

                assertThat(anchors()).containsExactly("invoice-run PT2H null")
            }

        @Test
        fun `setRecurrence - cron over a row with an anchor - the row holds the cron alone`() =
            runBlocking<Unit> {
                // Arrange
                set(anchored("invoice-run"))

                set(CycleRecurrenceSetting("invoice-run", true, null, "0 3 * * *", null))

                // Assert
                assertThat(rows()).containsExactly("invoice-run true null 0 3 * * * null")
                assertThat(anchors()).containsExactly("invoice-run null null")
            }

        @Test
        fun `seedRecurrence - type without a row, seed with an anchor - the row has the anchor`() =
            runBlocking<Unit> {
                store.runInTransaction { transaction ->
                    recurrences.seedRecurrence(transaction, anchored("invoice-run"))
                }

                assertThat(anchors()).containsExactly("invoice-run PT2H $monday")
            }

        @Test
        fun `seedRecurrence - row with an anchor exists, seed without one - the anchor stays`() =
            runBlocking<Unit> {
                // Arrange
                set(anchored("invoice-run"))

                store.runInTransaction { transaction -> recurrences.seedRecurrence(transaction, every("invoice-run")) }

                assertThat(anchors()).containsExactly("invoice-run PT2H $monday")
            }

        @Test
        fun `lockEnabledRecurrence - row with an anchor - the locked row carries the anchor`() =
            runBlocking<Unit> {
                // Arrange
                set(anchored("invoice-run"))

                val locked =
                    store.runInTransaction { transaction ->
                        recurrences.lockEnabledRecurrence(
                            transaction,
                            "invoice-run",
                        )
                    }

                assertThat(locked!!.anchor).isEqualTo(monday)
            }

        @Test
        fun `readRecurrences - interval of a fixed length - is not marked as one by the calendar`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val listed = store.runInTransaction { recurrences.readRecurrences(it) }

                assertThat(listed.single().isIntervalCalendarBased).isFalse()
            }

        @Test
        fun `seedRecurrence - type with a row and type without - only the missing row is inserted`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run", enabled = false))

                store.runInTransaction { transaction ->
                    recurrences.seedRecurrence(
                        transaction,
                        CycleRecurrenceSetting("invoice-run", true, null, "0 3 * * *", null),
                    )
                    recurrences.seedRecurrence(transaction, every("reminder-run"))
                }

                assertThat(
                    rows(),
                ).containsExactly("invoice-run false PT2H null null", "reminder-run true PT2H null null")
            }

        @Test
        fun `setRecurrence - row that is on, set again as off with another zone - the row holds the new values`() =
            runBlocking<Unit> {
                // Arrange
                set(CycleRecurrenceSetting("invoice-run", true, null, "0 3 * * *", "Europe/Berlin"))

                set(CycleRecurrenceSetting("invoice-run", false, null, "0 3 * * *", "Europe/London"))

                assertThat(rows()).containsExactly("invoice-run false null 0 3 * * * Europe/London")
            }

        @Test
        fun `removeRecurrence - rows of two types - the row of the other type stays`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"), every("reminder-run"))

                store.runInTransaction { recurrences.removeRecurrence(it, "invoice-run") }

                assertThat(rows()).containsExactly("reminder-run true PT2H null null")
            }

        @Test
        fun `removeRecurrence - type with and without a row - true, then false, and the row is gone`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val removed =
                    store.runInTransaction { transaction ->
                        listOf("invoice-run", "reminder-run").map { recurrences.removeRecurrence(transaction, it) }
                    }

                // Assert
                assertThat(removed).containsExactly(true, false)
                assertThat(rows()).isEmpty()
            }

        @Test
        fun `readTypesWithoutOpenCycle - rows on and off, asked for and not - the asked ones that are on, by name`() =
            runBlocking<Unit> {
                // Arrange
                set(
                    every("reminder-run"),
                    every("invoice-run"),
                    every("archive-run", enabled = false),
                    every("export-run"),
                )
                val asked = listOf("reminder-run", "invoice-run", "archive-run", "payroll-run")

                val types = store.runInTransaction { recurrences.readTypesWithoutOpenCycle(it, asked, "recurrence:") }

                assertThat(types).containsExactly("invoice-run", "reminder-run")
            }

        @Test
        fun `readTypesWithoutOpenCycle - no type asked for - empty`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val types =
                    store.runInTransaction {
                        recurrences.readTypesWithoutOpenCycle(
                            it,
                            emptyList(),
                            "recurrence:",
                        )
                    }

                assertThat(types).isEmpty()
            }

        @ParameterizedTest
        @EnumSource(CycleStatus::class)
        fun `readTypesWithoutOpenCycle - a cycle of the recurrence in a status - left out unless it ended`(
            status: CycleStatus,
        ) = runBlocking<Unit> {
            // Arrange
            set(every("invoice-run"))
            cycle("invoice-run", "recurrence:invoice-run", t0, status)

            val types =
                store.runInTransaction {
                    recurrences.readTypesWithoutOpenCycle(
                        it,
                        listOf("invoice-run"),
                        "recurrence:",
                    )
                }

            assertThat(
                types,
            ).describedAs("cycle %s", status).isEqualTo(if (status.isFinal) listOf("invoice-run") else emptyList())
        }

        @Test
        fun `readTypesWithoutOpenCycle - open cycles of another creator and another type - returns the type`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))
                cycle("invoice-run", "ops", t0)
                cycle("invoice-run", null, t0)
                cycle("invoice-run", "recurrence:reminder-run", t0)
                cycle("reminder-run", "recurrence:invoice-run", t0)

                val types =
                    store.runInTransaction {
                        recurrences.readTypesWithoutOpenCycle(
                            it,
                            listOf("invoice-run"),
                            "recurrence:",
                        )
                    }

                assertThat(types).containsExactly("invoice-run")
            }

        @Test
        fun `lockEnabledRecurrence - row switched on - returns the row`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val locked = store.runInTransaction { recurrences.lockEnabledRecurrence(it, "invoice-run") }

                // Assert
                assertThat(locked?.taskType).isEqualTo("invoice-run")
                assertThat(locked?.interval).isEqualTo(twoHours)
            }

        @ParameterizedTest
        @ValueSource(strings = ["archive-run", "payroll-run"])
        fun `lockEnabledRecurrence - row switched off or no row - null`(type: String) =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"), every("archive-run", enabled = false))

                val locked = store.runInTransaction { recurrences.lockEnabledRecurrence(it, type) }

                assertThat(locked).isNull()
            }

        @Test
        fun `runExclusivePlanning - block that reads and writes the store - runs once and returns its result`() =
            runBlocking<Unit> {
                // Arrange
                set(every("invoice-run"))

                val planned =
                    store.runInTransaction { transaction ->
                        recurrences.runExclusivePlanning(transaction, "invoice-run") {
                            recurrences.lockEnabledRecurrence(transaction, "invoice-run")
                            cycleStore.insertCycle(transaction, NewCycle.started(null, "invoice-run", null, t0, "ops"))
                        }
                    }

                assertThat(store.runInTransaction { cycleStore.findCycle(it, planned) }).isNotNull()
            }

        @Test
        fun `findNewestCycle - cycles of other types and creators around - the last created of type and creator`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                cycle("invoice-run", creator, t0)
                val newest = cycle("invoice-run", creator, t1)
                cycle("invoice-run", "ops", t1.plusSeconds(60))
                cycle("invoice-run", null, t1.plusSeconds(60))
                cycle("reminder-run", creator, t1.plusSeconds(60))

                val found = store.runInTransaction { cycleStore.findNewestCycle(it, "invoice-run", creator) }

                assertThat(found?.id).isEqualTo(newest)
            }

        @Test
        fun `findNewestCycle - two cycles created at the same instant - the one inserted last`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                cycle("invoice-run", creator, t0)
                val second = cycle("invoice-run", creator, t0)

                val found = store.runInTransaction { cycleStore.findNewestCycle(it, "invoice-run", creator) }

                assertThat(found?.id).isEqualTo(second)
            }

        @ParameterizedTest
        @EnumSource(CycleStatus::class, names = ["PLANNED", "ACTIVE", "PAUSED"])
        fun `findNewestCycle - open cycle created before an ended one - the open cycle`(open: CycleStatus) =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                val stillOpen = cycle("invoice-run", creator, t0, open)
                cycle("invoice-run", creator, t1, CycleStatus.CANCELLED)
                cycle("invoice-run", creator, t1.plusSeconds(60), CycleStatus.FINISHED)

                val found = store.runInTransaction { cycleStore.findNewestCycle(it, "invoice-run", creator) }

                assertThat(found?.id).describedAs("open cycle %s", open).isEqualTo(stillOpen)
            }

        @Test
        fun `findNewestCycle - ended cycles alone - the one created last`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                val last = cycle("invoice-run", creator, t1, CycleStatus.CANCELLED)
                cycle("invoice-run", creator, t0, CycleStatus.FINISHED)

                val found = store.runInTransaction { cycleStore.findNewestCycle(it, "invoice-run", creator) }

                assertThat(found?.id).isEqualTo(last)
            }

        @Test
        fun `findLatestCycleEnd - older cycle ended after the one created last - the end of the older cycle`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                val older = cycle("invoice-run", creator, t0)
                val newer = cycle("invoice-run", creator, t1)
                val open = cycle("invoice-run", creator, t1)
                val foreign = cycle("invoice-run", "ops", t1)
                val active = setOf(CycleStatus.ACTIVE)
                store.runInTransaction { transaction ->
                    cycleStore.updateCycleStatus(transaction, newer, active, CycleStatus.CANCELLED, t1.plusSeconds(60))
                    cycleStore.updateCycleStatus(transaction, older, active, CycleStatus.FINISHED, t1.plusSeconds(120))
                    cycleStore.updateCycleStatus(
                        transaction,
                        foreign,
                        active,
                        CycleStatus.FINISHED,
                        t1.plusSeconds(180),
                    )
                }

                val end = store.runInTransaction { cycleStore.findLatestCycleEnd(it, "invoice-run", creator) }

                // Assert
                assertThat(end).isEqualTo(t1.plusSeconds(120))
                assertThat(
                    store.runInTransaction { cycleStore.findCycle(it, open) }!!.status,
                ).isEqualTo(CycleStatus.ACTIVE)
            }

        @Test
        fun `findLatestCycleEnd - a cycle of another type ended later - the end of the type asked for`() =
            runBlocking<Unit> {
                // Arrange
                val creator = "recurrence:invoice-run"
                val own = cycle("invoice-run", creator, t0)
                val other = cycle("reminder-run", creator, t0)
                val active = setOf(CycleStatus.ACTIVE)
                store.runInTransaction { transaction ->
                    cycleStore.updateCycleStatus(transaction, own, active, CycleStatus.FINISHED, t0)
                    cycleStore.updateCycleStatus(transaction, other, active, CycleStatus.FINISHED, t1)
                }

                val end = store.runInTransaction { cycleStore.findLatestCycleEnd(it, "invoice-run", creator) }

                assertThat(end).isEqualTo(t0)
            }

        @Test
        fun `findLatestCycleEnd - no cycle of the creator has ended - null`() =
            runBlocking<Unit> {
                // Arrange
                cycle("invoice-run", "recurrence:invoice-run", t0)

                val end =
                    store.runInTransaction {
                        cycleStore.findLatestCycleEnd(
                            it,
                            "invoice-run",
                            "recurrence:invoice-run",
                        )
                    }

                assertThat(end).isNull()
            }

        @Test
        fun `findNewestCycle - no cycle of the creator - null`() =
            runBlocking<Unit> {
                // Arrange
                cycle("invoice-run", "ops", t0)

                val found =
                    store.runInTransaction {
                        cycleStore.findNewestCycle(
                            it,
                            "invoice-run",
                            "recurrence:invoice-run",
                        )
                    }

                assertThat(found).isNull()
            }
    }
}
