package io.github.pendenzlib.schema

import io.github.pendenzlib.HoldOnEnqueueRule
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.cycle.CycleStatus
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.testing.PostgresDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.time.Duration
import java.time.Instant

/** The generated operator views and functions against PostgreSQL, driven through runPending and SQL. */
class PostgresOperatorDdlGeneratorEndToEndTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    private val greetType = TaskType.withJsonPayload<Greeting>("greet", retryPolicy = NoRetryPolicy)
    private val vettedType =
        TaskType.withJsonPayload<Greeting>(
            "vetted",
            holdOnEnqueueRule = HoldOnEnqueueRule.always(SECOND_PAIR_OF_EYES),
        )
    private val scoredType = TaskType.withJsonPayload<Greeting>("scored", retryPolicy = NoRetryPolicy)
    private val shortNames =
        TaskResultConfig.forJson<Greeting, Greeting> { _, greeting ->
            if (greeting.name.length <= SHORT) TaskResultVerdict.accept() else TaskResultVerdict.reject(NAME_TOO_LONG)
        }
    private val previewedType =
        TaskType.withJsonPayload<Greeting>(
            "previewed",
            holdOnEnqueueRule =
                HoldOnEnqueueRule.always(
                    SECOND_PAIR_OF_EYES,
                ),
            preview = {
                "Greet ${it.name}"
            },
        )
    private lateinit var table: TaskTable<Long>
    private lateinit var cycleTable: CycleTable<Long>
    private lateinit var pendenz: Pendenz<Long>

    @BeforeEach
    fun createSchema() {
        val suffix = db.uniqueSuffix()
        table = TaskTable(name = "task_$suffix")
        cycleTable = CycleTable(name = "cycle_$suffix")
        db.sql(PostgresDdlGenerator.createTable(table, greetType, vettedType, previewedType, scoredType))
        db.sql(PostgresDdlGenerator.createCycleTable(cycleTable))
        db.sql(PostgresOperatorDdlGenerator.createViews(table, stuckTolerance = Duration.ofMinutes(2)))
        db.sql(PostgresOperatorDdlGenerator.createFunctions(table, cycleTable))
        pendenz =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                enableCycles(cycleTable)
                register(greetType) { _, greeting -> check(greeting.name != "Mallory") { "refused: ${greeting.name}" } }
                register(vettedType) { _, _ -> }
                register(previewedType) { _, _ -> }
                register(scoredType, shortNames) { _, greeting ->
                    check(greeting.name != "Mallory") { "refused: ${greeting.name}" }
                    greeting
                }
            }
    }

    private val t get() = "\"${table.name}\""
    private val c get() = "\"${cycleTable.name}\""

    /** A row as SQL writes it, with version 0; [lane] is an SQL expression. */
    private fun insertTask(
        status: TaskStatus,
        lane: String = "NULL",
    ): Long =
        db.long(
            """
            INSERT INTO $t (task_type, status, run_at, payload, lane)
            VALUES ('greet', '${status.name}', now(), '{"name":"Ada"}', $lane) RETURNING id
            """.trimIndent(),
        )

    private fun call(
        function: String,
        arguments: String,
    ): Long = db.long("""SELECT "$function"($arguments)::int""")

    @Nested
    inner class Views {
        @Test
        fun `failures view - two tasks failed with the same error - one row counting both`() =
            runBlocking<Unit> {
                // Arrange
                repeat(2) { pendenz.enqueue(greetType, Greeting("Mallory")) }
                pendenz.enqueue(greetType, Greeting("Ada"))

                // Act
                pendenz.runPending()

                // Assert
                assertThat(db.count("""SELECT count(*) FROM "${table.name}_failures"""")).isEqualTo(1)
                assertThat(db.long("""SELECT task_count FROM "${table.name}_failures"""")).isEqualTo(2)
            }

        @Test
        fun `failures view - two results refused for one reason, one failed handler - a row for the two, one apart`() =
            runBlocking<Unit> {
                // Arrange
                listOf("Alexander", "Bartholomew", "Mallory").forEach { pendenz.enqueue(scoredType, Greeting(it)) }

                // Act
                pendenz.runPending()

                // Assert
                val failures = "\"${table.name}_failures\""
                assertThat(db.count("SELECT count(*) FROM $failures")).isEqualTo(2)
                assertThat(
                    db.long("SELECT task_count FROM $failures WHERE status_reason = '$NAME_TOO_LONG'"),
                ).isEqualTo(2)
                assertThat(db.long("SELECT task_count FROM $failures WHERE status_reason IS NULL")).isEqualTo(1)
            }

        @Test
        fun `failures view - two tasks failed at different times - the first and the last of them`() =
            runBlocking<Unit> {
                // Arrange
                val first = pendenz.enqueue(greetType, Greeting("Mallory"))
                val last = pendenz.enqueue(greetType, Greeting("Mallory"))
                pendenz.runPending()
                db.sql("UPDATE $t SET finished_at = '2026-10-01 08:00:00+00' WHERE id = $first")
                db.sql("UPDATE $t SET finished_at = '2026-10-03 08:00:00+00' WHERE id = $last")

                // Act
                val found =
                    db.count(
                        """SELECT count(*) FROM "${table.name}_failures" """ +
                            "WHERE first_failed_at = '2026-10-01 08:00:00+00' " +
                            "AND last_failed_at = '2026-10-03 08:00:00+00'",
                    )

                // Assert
                assertThat(found).isEqualTo(1)
            }

        @Test
        fun `stuck view - lock expired ten minutes ago - says how long ago, not how long past the tolerance`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                db.sql(
                    "UPDATE $t SET status = 'RUNNING', locked_by = 'w', " +
                        "locked_until = now() - interval '10 minutes' WHERE id = $id",
                )

                // Act
                val minutes =
                    db.long(
                        """SELECT extract(minute FROM lock_overdue_duration)::int FROM "${table.name}_stuck" """,
                    )

                // Assert
                assertThat(minutes).isEqualTo(10)
            }

        @Test
        fun `stuck view - lock expired ten minutes ago - is listed, a live lock is not`() =
            runBlocking<Unit> {
                // Arrange
                val stale = pendenz.enqueue(greetType, Greeting("Ada"))
                val fresh = pendenz.enqueue(greetType, Greeting("Bob"))
                val running = "UPDATE $t SET status = 'RUNNING', locked_by = 'w'"
                db.sql("$running, locked_until = now() - interval '10 minutes' WHERE id = $stale")
                db.sql("$running, locked_until = now() + interval '1 minute' WHERE id = $fresh")

                // Act
                val stuck = db.count("""SELECT count(*) FROM "${table.name}_stuck"""")

                // Assert
                assertThat(stuck).isEqualTo(1)
                assertThat(db.long("""SELECT id FROM "${table.name}_stuck"""")).isEqualTo(stale)
            }

        @Test
        fun `stuck view - RUNNING without a deadline - is listed without a duration`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Ada"))
                db.sql("UPDATE $t SET status = 'RUNNING', locked_by = 'w', locked_until = NULL WHERE id = $id")

                // Act
                val listed =
                    db.count(
                        """SELECT count(*) FROM "${table.name}_stuck" """ +
                            "WHERE id = $id AND locked_until IS NULL AND lock_overdue_duration IS NULL",
                    )

                // Assert
                assertThat(listed).isEqualTo(1)
            }

        @Test
        fun `stuck view - PENDING without a deadline, RUNNING expired within the tolerance - lists neither`() =
            runBlocking<Unit> {
                // Arrange
                pendenz.enqueue(greetType, Greeting("Ada"))
                val recent = pendenz.enqueue(greetType, Greeting("Bob"))
                db.sql(
                    "UPDATE $t SET status = 'RUNNING', locked_by = 'w', " +
                        "locked_until = now() - interval '1 minute' WHERE id = $recent",
                )

                val stuck = db.count("""SELECT count(*) FROM "${table.name}_stuck"""")

                assertThat(stuck).isZero()
            }

        @Test
        fun `on_hold view - task held by the rule, with a preview - shows the preview and the reason`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(previewedType, Greeting("Ada")) { createdBy = "ada" }

                // Act
                val preview = db.string("""SELECT preview FROM "${table.name}_on_hold" WHERE id = $id""")

                // Assert
                assertThat(preview).isEqualTo("Greet Ada")
                assertThat(
                    db.string("""SELECT status_reason FROM "${table.name}_on_hold" WHERE id = $id"""),
                ).isEqualTo(SECOND_PAIR_OF_EYES)
            }

        @Test
        fun `on_hold view - a held task beside a failed and a scheduled one - lists only the held one`() =
            runBlocking<Unit> {
                // Arrange
                val later = Instant.now().plusSeconds(3600)
                pendenz.enqueue(greetType, Greeting("Mallory"))
                val held = pendenz.enqueue(greetType, Greeting("Ada")) { runAt = later }
                pendenz.hold(held, "address unclear")
                pendenz.enqueue(greetType, Greeting("Bob")) { runAt = later }
                pendenz.runPending()

                // Act
                val listed = db.long("""SELECT id FROM "${table.name}_on_hold"""")

                // Assert
                assertThat(listed).isEqualTo(held)
                assertThat(db.count("""SELECT count(*) FROM "${table.name}_on_hold"""")).isEqualTo(1)
            }
    }

    @Nested
    inner class Functions {
        @Test
        fun `restart - FAILED task with the version the caller saw - returns true and the task is PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Mallory"))
                pendenz.runPending()
                val version = pendenz.find(id)!!.version

                // Act
                val restarted = call("${table.name}_restart", "$id, $version")

                // Assert
                assertThat(restarted).isEqualTo(1)
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.version).isEqualTo(version + 1)
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `restart - stale version - returns false and changes nothing`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Mallory"))
                pendenz.runPending()
                val version = pendenz.find(id)!!.version

                // Act
                val restarted = call("${table.name}_restart", "$id, ${version - 1}")

                // Assert
                assertThat(restarted).isZero()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.FAILED)
            }

        @Test
        fun `restart - PENDING task - returns false, only a finished task is restarted`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                // Act
                val restarted = call("${table.name}_restart", "$id, 0")

                // Assert
                assertThat(restarted).isZero()
            }

        @Test
        fun `complete - FAILED task - SUCCEEDED with a finish time`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Mallory"))
                pendenz.runPending()
                val version = pendenz.find(id)!!.version

                // Act
                val completed = call("${table.name}_complete", "$id, $version")

                // Assert
                assertThat(completed).isEqualTo(1)
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(record.finishedAt).isNotNull()
            }

        @Test
        fun `hold - PENDING task with a reason - ON_HOLD carrying the reason`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                // Act
                val held = call("${table.name}_hold", "$id, 0, 'ticket #123'")

                // Assert
                assertThat(held).isEqualTo(1)
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.statusReason).isEqualTo("ticket #123")
                assertThat(record.finishedAt).isNull()
            }

        @Test
        fun `hold - task held already - returns false and the first reason stays`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }

                // Act
                val held = call("${table.name}_hold", "$id, 0, 'later'")

                // Assert
                assertThat(held).isZero()
                assertThat(pendenz.find(id)!!.statusReason).isEqualTo(SECOND_PAIR_OF_EYES)
            }

        @Test
        fun `cancel - PENDING task without a reason - CANCELLED with a finish time and no reason`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                // Act
                val cancelled = call("${table.name}_cancel", "$id, 0, NULL")

                // Assert
                assertThat(cancelled).isEqualTo(1)
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.finishedAt).isNotNull()
                assertThat(record.statusReason).isNull()
            }

        @Test
        fun `cancel - held task with a reason - CANCELLED with that reason`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }

                // Act
                val cancelled = call("${table.name}_cancel", "$id, 0, 'not this month'")

                // Assert
                assertThat(cancelled).isEqualTo(1)
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.CANCELLED)
                assertThat(record.statusReason).isEqualTo("not this month")
            }

        @Test
        fun `resume - held task - PENDING, the reason cleared, actor and time in the row`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }

                // Act
                val resumed = call("${table.name}_resume", "$id, 0, 'bob'")

                // Assert
                assertThat(resumed).isEqualTo(1)
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.PENDING)
                assertThat(record.statusReason).isNull()
                assertThat(record.resumedBy).isEqualTo("bob")
                assertThat(record.resumedAt).isNotNull()
            }

        @Test
        fun `resume - held task with a run time ahead - SCHEDULED`() =
            runBlocking<Unit> {
                // Arrange
                val later = Instant.now().plusSeconds(3600)
                val id = pendenz.enqueue(vettedType, Greeting("Ada")) { runAt = later }

                // Act
                val resumed = call("${table.name}_resume", "$id, 0, 'bob'")

                // Assert
                assertThat(resumed).isEqualTo(1)
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.SCHEDULED)
            }

        @Test
        fun `resume - NULL actor - returns false and the task stays ON_HOLD, nobody resumed it`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }

                // Act
                val resumed = call("${table.name}_resume", "$id, 0, NULL")

                // Assert
                assertThat(resumed).isZero()
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.ON_HOLD)
                assertThat(record.resumedBy).isNull()
            }

        @Test
        fun `resume - PENDING task - returns false and records nobody`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Ada"))

                // Act
                val resumed = call("${table.name}_resume", "$id, 0, 'bob'")

                // Assert
                assertThat(resumed).isZero()
                assertThat(pendenz.find(id)!!.resumedBy).isNull()
            }

        @Test
        fun `hold - NULL reason - returns false and the task stays PENDING`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(greetType, Greeting("Bob"))

                // Act
                val held = call("${table.name}_hold", "$id, 0, NULL")

                // Assert
                assertThat(held).isZero()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.PENDING)
            }

        @Test
        fun `restart - held task - returns false, a held task is resumed`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }

                // Act
                val restarted = call("${table.name}_restart", "$id, 0")

                // Assert
                assertThat(restarted).isZero()
                assertThat(pendenz.find(id)!!.status).isEqualTo(TaskStatus.ON_HOLD)
            }

        @Test
        fun `complete - held task - SUCCEEDED with a finish time`() =
            runBlocking<Unit> {
                // Arrange
                val id = pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }

                // Act
                val completed = call("${table.name}_complete", "$id, 0")

                // Assert
                assertThat(completed).isEqualTo(1)
                val record = pendenz.find(id)!!
                assertThat(record.status).isEqualTo(TaskStatus.SUCCEEDED)
                assertThat(record.finishedAt).isNotNull()
            }

        @Test
        fun `cycle cancel - cycle in any status - cancels only one that has not ended`() {
            // Arrange
            val ids =
                CycleStatus.entries.associateWith {
                    db.long("""INSERT INTO $c (task_type, status) VALUES ('greet', '${it.name}') RETURNING id""")
                }

            // Act
            val cancelled = ids.filter { (_, id) -> call("${cycleTable.name}_cancel", "$id, 0") == 1L }.keys

            // Assert
            assertThat(cancelled).containsExactly(CycleStatus.PLANNED, CycleStatus.ACTIVE, CycleStatus.PAUSED)
        }

        @Test
        fun `cycle cancel - tasks in every status, another cycle with one - cancels its own unfinished tasks`() =
            runBlocking<Unit> {
                // Arrange
                val cycle = pendenz.cycles.start(greetType, CycleTaskDefinition.of(emptyList()))
                val other = pendenz.cycles.start(greetType, CycleTaskDefinition.of(listOf(Greeting("Ada"))))
                val ids = TaskStatus.entries.associateWith { insertTask(it, "'cycle:$cycle'") }

                // Act
                call("${cycleTable.name}_cancel", "$cycle, 0")

                // Assert
                val changed = ids.filterValues { pendenz.find(it)!!.version == 1L }.keys
                assertThat(changed).containsExactlyInAnyOrder(
                    TaskStatus.PENDING,
                    TaskStatus.SCHEDULED,
                    TaskStatus.ON_HOLD,
                    TaskStatus.RUNNING,
                )
                assertThat(changed.map { pendenz.find(ids.getValue(it))!!.status }).containsOnly(TaskStatus.CANCELLED)
                assertThat(pendenz.cycles.readProgress(other)).containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 1))
                assertThat(pendenz.cycles.find(cycle)!!.version).isOne()
            }

        @Test
        fun `cycle cancel - stale version - returns false, cycle and tasks unchanged`() =
            runBlocking<Unit> {
                // Arrange
                val cycle =
                    pendenz.cycles.start(
                        greetType,
                        CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Bob"))),
                    )

                // Act
                val cancelled = call("${cycleTable.name}_cancel", "$cycle, 7")

                // Assert
                assertThat(cancelled).isZero()
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.ACTIVE)
                assertThat(pendenz.cycles.readProgress(cycle)).containsExactlyEntriesOf(mapOf(TaskStatus.PENDING to 2))
            }

        @Test
        fun `cycle cancel - ACTIVE cycle with pending tasks - cycle and tasks CANCELLED`() =
            runBlocking<Unit> {
                // Arrange
                val cycle =
                    pendenz.cycles.start(
                        greetType,
                        CycleTaskDefinition.of(listOf(Greeting("Ada"), Greeting("Bob"))),
                    )

                // Act
                val cancelled = call("${cycleTable.name}_cancel", "$cycle, 0")

                // Assert
                assertThat(cancelled).isEqualTo(1)
                assertThat(pendenz.cycles.find(cycle)!!.status).isEqualTo(CycleStatus.CANCELLED)
                assertThat(
                    pendenz.cycles.readProgress(cycle),
                ).containsExactlyEntriesOf(mapOf(TaskStatus.CANCELLED to 2))
            }
    }

    /** Which row a function for tasks changes, and from which statuses. */
    @Nested
    inner class TaskFunctionConditions {
        @ParameterizedTest
        @EnumSource(TaskFunction::class)
        fun `task function - task in any status - changes it only from a source status of the move`(
            function: TaskFunction,
        ) {
            // Arrange
            val ids = TaskStatus.entries.associateWith { insertTask(it) }

            // Act
            val changed = ids.filter { (_, id) -> call(function, id, version = 0) == 1L }.keys

            // Assert
            assertThat(changed).containsExactlyInAnyOrderElementsOf(function.fromStatuses)
        }

        @ParameterizedTest
        @EnumSource(TaskFunction::class)
        fun `task function - two tasks alike, one named - the other keeps its status and version`(
            function: TaskFunction,
        ) = runBlocking<Unit> {
            // Arrange
            val status = function.fromStatuses.first()
            val named = insertTask(status)
            val other = insertTask(status)

            // Act
            call(function, named, version = 0)

            // Assert
            val record = pendenz.find(other)!!
            assertThat(record.status).isEqualTo(status)
            assertThat(record.version).isZero()
        }

        @ParameterizedTest
        @EnumSource(TaskFunction::class)
        fun `task function - version the task does not have - returns false`(function: TaskFunction) {
            // Arrange
            val id = insertTask(function.fromStatuses.first())

            // Act
            val changed = call(function, id, version = 1)

            // Assert
            assertThat(changed).isZero()
        }

        @Test
        fun `restart - task of an active cycle beside a cancelled cycle - returns true`() {
            // Arrange: the cancelled cycle and its task are the first rows of their tables
            val cancelled = insertCycle(CycleStatus.CANCELLED)
            val active = insertCycle(CycleStatus.ACTIVE)
            insertTask(TaskStatus.CANCELLED, "'cycle:$cancelled'")
            val failed = insertTask(TaskStatus.FAILED, "'cycle:$active'")

            // Act
            val restarted = call(TaskFunction.RESTART, failed, version = 0)

            // Assert
            assertThat(restarted).isOne()
        }

        private fun insertCycle(status: CycleStatus): Long =
            db.long("""INSERT INTO $c (task_type, status) VALUES ('greet', '${status.name}') RETURNING id""")

        private fun call(
            function: TaskFunction,
            id: Long,
            version: Long,
        ): Long = call(table.name + function.suffix, "$id, $version${function.lastArgument}")
    }

    /** Each operator function beside the API call it mirrors (ADR 0031). */
    @Nested
    inner class SameRowAsTheApi {
        private suspend fun arrange(move: Move): Long =
            when (move) {
                Move.RESTART, Move.COMPLETE -> {
                    pendenz.enqueue(greetType, Greeting("Mallory")).also { pendenz.runPending() }
                }

                Move.RESTART_CANCELLED -> {
                    val ahead = Instant.now().plusSeconds(3600)
                    pendenz
                        .enqueue(greetType, Greeting("Ada")) { runAt = ahead }
                        .also { pendenz.cancel(it, reason = "not this month") }
                }

                Move.HOLD, Move.CANCEL, Move.CANCEL_WITH_REASON -> {
                    pendenz.enqueue(greetType, Greeting("Ada"))
                }

                Move.RESUME, Move.CANCEL_HELD, Move.CANCEL_HELD_WITH_REASON, Move.COMPLETE_HELD -> {
                    pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }
                }

                Move.RESUME_AHEAD -> {
                    pendenz.enqueue(vettedType, Greeting("Ada")) { runAt = Instant.now().plusSeconds(3600) }
                }

                Move.HOLD_WITH_AN_ERROR, Move.CANCEL_WITH_AN_ERROR -> {
                    pendenz.enqueue(greetType, Greeting("Ada")).also { withAnError(it) }
                }

                Move.RESUME_WITH_AN_ERROR -> {
                    pendenz.enqueue(vettedType, Greeting("Ada")) { createdBy = "ada" }.also { withAnError(it) }
                }
            }

        /** The row as an earlier attempt left it: no generated function may write this column (ADR 0056). */
        private fun withAnError(id: Long) {
            db.sql("UPDATE $t SET last_error = 'refused: an earlier attempt' WHERE id = $id")
        }

        private suspend fun throughApi(
            move: Move,
            id: Long,
        ): Boolean =
            when (move) {
                Move.RESTART, Move.RESTART_CANCELLED -> {
                    pendenz.restart(id)
                }

                Move.COMPLETE, Move.COMPLETE_HELD -> {
                    pendenz.complete(id)
                }

                Move.HOLD, Move.HOLD_WITH_AN_ERROR -> {
                    pendenz.hold(id, "held for ticket #123")
                }

                Move.CANCEL, Move.CANCEL_HELD -> {
                    pendenz.cancel(id)
                }

                Move.CANCEL_WITH_REASON, Move.CANCEL_HELD_WITH_REASON, Move.CANCEL_WITH_AN_ERROR -> {
                    pendenz.cancel(id, reason = "not this month")
                }

                Move.RESUME, Move.RESUME_AHEAD, Move.RESUME_WITH_AN_ERROR -> {
                    pendenz.resume(id, "bob")
                }
            }

        private fun throughSql(
            move: Move,
            id: Long,
            version: Long,
        ): Long =
            when (move) {
                Move.RESTART, Move.RESTART_CANCELLED -> {
                    call("${table.name}_restart", "$id, $version")
                }

                Move.COMPLETE, Move.COMPLETE_HELD -> {
                    call("${table.name}_complete", "$id, $version")
                }

                Move.HOLD, Move.HOLD_WITH_AN_ERROR -> {
                    call("${table.name}_hold", "$id, $version, 'held for ticket #123'")
                }

                Move.CANCEL, Move.CANCEL_HELD -> {
                    call("${table.name}_cancel", "$id, $version, NULL")
                }

                Move.CANCEL_WITH_REASON, Move.CANCEL_HELD_WITH_REASON, Move.CANCEL_WITH_AN_ERROR -> {
                    call("${table.name}_cancel", "$id, $version, 'not this month'")
                }

                Move.RESUME, Move.RESUME_AHEAD, Move.RESUME_WITH_AN_ERROR -> {
                    call("${table.name}_resume", "$id, $version, 'bob'")
                }
            }

        /** What a move writes, with times reduced to whether they are set or ahead. */
        private suspend fun written(id: Long): List<Any?> {
            val task = pendenz.find(id)!!
            val now = Instant.now()
            return listOf(
                task.status,
                task.version,
                task.lastError,
                task.statusReason,
                task.lockedBy,
                task.lockedUntil,
                task.finishedAt != null,
                task.runAt.isAfter(now),
                task.attempts,
                task.resumedBy,
                task.resumedAt != null,
            )
        }

        @ParameterizedTest
        @EnumSource(Move::class)
        fun `operator function - task the API moved alike - leaves the same row`(move: Move) =
            runBlocking<Unit> {
                // Arrange
                val reference = arrange(move)
                val id = arrange(move)
                check(throughApi(move, reference))
                val version = pendenz.find(id)!!.version

                // Act
                val changed = throughSql(move, id, version)

                // Assert
                assertThat(changed).isEqualTo(1)
                assertThat(written(id)).isEqualTo(written(reference))
            }
    }

    enum class TaskFunction(
        val suffix: String,
        val lastArgument: String,
        val fromStatuses: Set<TaskStatus>,
    ) {
        RESTART("_restart", "", setOf(TaskStatus.SUCCEEDED, TaskStatus.FAILED, TaskStatus.CANCELLED)),
        COMPLETE("_complete", "", setOf(TaskStatus.ON_HOLD, TaskStatus.FAILED)),
        HOLD("_hold", ", 'address unclear'", setOf(TaskStatus.PENDING, TaskStatus.SCHEDULED)),
        RESUME("_resume", ", 'bob'", setOf(TaskStatus.ON_HOLD)),
        CANCEL(
            "_cancel",
            ", NULL",
            setOf(TaskStatus.PENDING, TaskStatus.SCHEDULED, TaskStatus.ON_HOLD, TaskStatus.RUNNING),
        ),
    }

    enum class Move {
        RESTART,
        RESTART_CANCELLED,
        COMPLETE,
        COMPLETE_HELD,
        HOLD,
        CANCEL,
        CANCEL_WITH_REASON,
        CANCEL_HELD,
        CANCEL_HELD_WITH_REASON,
        RESUME,
        RESUME_AHEAD,
        HOLD_WITH_AN_ERROR,
        CANCEL_WITH_AN_ERROR,
        RESUME_WITH_AN_ERROR,
    }

    companion object {
        const val SECOND_PAIR_OF_EYES = "second pair of eyes"
        const val NAME_TOO_LONG = "name too long"
        const val SHORT = 5

        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
