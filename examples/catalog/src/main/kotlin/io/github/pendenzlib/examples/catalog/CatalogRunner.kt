package io.github.pendenzlib.examples.catalog

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.examples.catalog.JdbcUtils.runQuery
import io.github.pendenzlib.examples.support.DatabaseAccess
import io.github.pendenzlib.micrometer.PendenzMetrics
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

private val log = LoggerFactory.getLogger("catalog")

/** How the run paces itself; the defaults suit a person watching, tests shorten them. */
data class RunOptions(
    /** How many generated products the catalogue gets, besides the three troublesome ones. */
    val products: Int = DEFAULT_PRODUCTS,
    val pollInterval: Duration = Duration.ofMillis(DEFAULT_POLL_MILLIS),
    /** The share of the run after which the operator pauses the cycle. */
    val pauseAt: Double = DEFAULT_PAUSE_AT,
    /** How long the cycle stays paused, to show that nothing new starts meanwhile. */
    val pauseFor: Duration = Duration.ofSeconds(DEFAULT_PAUSE_SECONDS),
    val progressEvery: Duration = Duration.ofSeconds(DEFAULT_PROGRESS_SECONDS),
    /** The longest the run waits for the model to work through the catalogue. */
    val settleWithin: Duration = Duration.ofHours(DEFAULT_SETTLE_HOURS),
) {
    companion object {
        const val DEFAULT_PRODUCTS = 60
        private const val DEFAULT_POLL_MILLIS = 200L
        private const val DEFAULT_PAUSE_AT = 0.3
        private const val DEFAULT_PAUSE_SECONDS = 5L
        private const val DEFAULT_PROGRESS_SECONDS = 15L
        private const val DEFAULT_SETTLE_HOURS = 2L
    }
}

/** What a run left behind, read from the tables and the meters. */
data class CatalogReport(
    val tasks: Int,
    val statuses: Map<TaskStatus, Int>,
    /** Tasks the pause put ON_HOLD, given back again on resume. */
    val setAsideByPause: Int,
    /** FAILED tasks, refused results among them, that the operator restarted with SQL. */
    val restartedByOperator: Int,
    /** Runs that ended in a retry, from the execution timer. */
    val retries: Long,
    /** Classified products whose category matches the expected category. */
    val correct: Int,
    val classified: Int,
)

/**
 * The demo cycle: a cycle classifies the whole catalogue through the
 * model, one request at a time. Midway an operator pauses and resumes it.
 * Injected faults cause retries and refused answers, three products fail
 * for reasons the handler cannot fix; once the model is done, the
 * operator repairs the data and restarts with SQL, and the cycle finishes
 * what is left. The recalled product's task stays FAILED: it is finished
 * and nobody runs it again.
 */
fun runCatalog(
    database: DatabaseAccess,
    model: CategoryModel,
    options: RunOptions = RunOptions(),
): CatalogReport =
    runBlocking {
        database.createDataSource(POOL_SIZE).use { dataSource ->
            // The catalogue: generated products and three troublesome ones
            database.migrate(dataSource, MIGRATIONS, mapOf("products" to options.products.toString()))
            val registry = SimpleMeterRegistry()
            val metrics = PendenzMetrics<Long>(registry, Tags.of("queue", "catalog"))
            val pendenz = CatalogQueueFactory.createCatalogQueue(dataSource, model, metrics)
            // The handler asks the model over blocking HTTP, so the worker runs on the IO dispatcher
            val worker = pendenz.startWorker(this + Dispatchers.IO, WorkerOptions(pollInterval = options.pollInterval))
            val watch = metrics.watchBacklog(pendenz, this, options.pollInterval)
            try {
                CatalogRunner(
                    pendenz,
                    dataSource,
                    registry,
                    options,
                ).run().also { log.info("meters: {}", registry.formatSummary()) }
            } finally {
                watch.cancelAndJoin()
                worker.cancelAndJoin()
            }
        }
    }

private class CatalogRunner(
    private val pendenz: Pendenz<Long>,
    private val dataSource: DataSource,
    private val registry: SimpleMeterRegistry,
    private val options: RunOptions,
) {
    private val operator = CatalogOperator(dataSource)

    suspend fun run(): CatalogReport {
        val cycle =
            pendenz.cycles.start(
                Catalog.CLASSIFY_TYPE,
                CycleTaskDefinition.query("SELECT id FROM product ORDER BY id"),
            ) {
                description = "Categorise the catalogue"
                createdBy = "catalog-run"
            }
        val tasks = readProgress(cycle).values.sum()
        log.info(
            "cycle {} started with {} tasks; limits in {}: {}",
            cycle,
            tasks,
            Catalog.LIMITS.name,
            pendenz.resources.readLimits(),
        )

        val pauseAt = (tasks * options.pauseAt).toInt()
        waitUntil(cycle, "pausing at $pauseAt") { countDone(it) >= pauseAt }
        check(pendenz.cycles.pause(cycle, actor = OPERATOR)) { "cycle $cycle could not be paused" }
        val setAside = readProgress(cycle)[TaskStatus.ON_HOLD] ?: 0
        log.info("operator paused the cycle: {} waiting tasks set aside, the running one finishes", setAside)
        delay(options.pauseFor.toMillis())
        logProgress(cycle, "while paused")
        check(pendenz.cycles.resume(cycle, actor = OPERATOR)) { "cycle $cycle could not be resumed" }
        log.info("operator resumed the cycle")

        waitUntil(cycle, "waiting for the rest") { countActive(it) == 0 }
        logProgress(cycle, "the model is through; these failed")
        operator.showFailed()
        val restarted = operator.repairAndRestart()

        waitUntil(cycle, "after the operator's restart") { countActive(it) == 0 }
        logProgress(cycle, "final")
        val (correct, classified) = operator.readAccuracy()
        log.info("{} of {} classified products got the expected category", correct, classified)
        return CatalogReport(
            tasks = tasks,
            statuses = readProgress(cycle),
            setAsideByPause = setAside,
            restartedByOperator = restarted,
            retries = registry.countRetries(),
            correct = correct,
            classified = classified,
        )
    }

    private suspend fun readProgress(cycle: Long): Map<TaskStatus, Int> = pendenz.cycles.readProgress(cycle)

    private fun countDone(progress: Map<TaskStatus, Int>): Int =
        progress.filterKeys { it !in ACTIVE && it != TaskStatus.ON_HOLD }.values.sum()

    private fun countActive(progress: Map<TaskStatus, Int>): Int = progress.filterKeys { it in ACTIVE }.values.sum()

    /** Polls the cycle's progress until [reached], logging how far it got every [RunOptions.progressEvery]. */
    private suspend fun waitUntil(
        cycle: Long,
        stage: String,
        reached: (Map<TaskStatus, Int>) -> Boolean,
    ) {
        val deadline = Instant.now().plus(options.settleWithin)
        var nextLog = Instant.now()
        while (true) {
            val progress = readProgress(cycle)
            if (reached(progress)) return
            check(Instant.now().isBefore(deadline)) { "the cycle did not get there within ${options.settleWithin}" }
            if (!Instant.now().isBefore(nextLog)) {
                log.info("{} of {} done, {}", countDone(progress), progress.values.sum(), stage)
                nextLog = Instant.now().plus(options.progressEvery)
            }
            delay(options.pollInterval.toMillis())
        }
    }

    private suspend fun logProgress(
        cycle: Long,
        headline: String,
    ) {
        val progress = readProgress(cycle).entries.sortedBy { it.key }.joinToString { "${it.key} ${it.value}" }
        log.info("{}: {}", headline, progress)
    }

    companion object {
        const val OPERATOR = "operator"
        val ACTIVE = setOf(TaskStatus.PENDING, TaskStatus.SCHEDULED, TaskStatus.RUNNING)
    }
}

/** What an operator does with SQL once the model is through; every statement is logged as it runs. */
private class CatalogOperator(
    private val dataSource: DataSource,
) {
    fun showFailed() {
        val query =
            """
            SELECT t.id, t.status, t.attempts, p.name, COALESCE(t.status_reason, t.last_error) AS cause
            FROM catalog_task t JOIN product p ON p.id = t.product_id
            WHERE t.status = 'FAILED' ORDER BY t.id
            """.trimIndent()
        dataSource.runQuery(query) { rs ->
            while (rs.next()) {
                log.info(
                    "  #{} {} after {} attempt(s), {}: {}",
                    rs.getLong("id"),
                    rs.getString("status"),
                    rs.getInt("attempts"),
                    rs.getString("name"),
                    rs.getString("cause"),
                )
            }
        }
    }

    /** Adds the missing descriptions, then restarts every FAILED task of a product still for sale. */
    fun repairAndRestart(): Int {
        update(
            """
            UPDATE product SET description = CASE name
                WHEN 'Mystery box' THEN 'A surprise box with three small toys for children from five years.'
                WHEN 'Desk lamp' THEN 'An adjustable LED lamp for a desk at work.'
            END
            WHERE description IS NULL
            """.trimIndent(),
        )
        return count(
            """
            SELECT count(*) FILTER (WHERE catalog_task_restart(t.id, t.version))
            FROM catalog_task t JOIN product p ON p.id = t.product_id
            WHERE t.status = 'FAILED' AND NOT p.recalled
            """.trimIndent(),
        )
    }

    /** How many succeeded classifications match the expected category, and how many there are. */
    fun readAccuracy(): Pair<Int, Int> =
        dataSource.runQuery(
            """
            SELECT count(*) FILTER (WHERE t.result ->> 'category' = p.expected_category) AS correct,
                   count(*) AS classified
            FROM catalog_task t JOIN product p ON p.id = t.product_id
            WHERE t.status = 'SUCCEEDED'
            """.trimIndent(),
        ) { rs ->
            rs.next()
            rs.getInt("correct") to rs.getInt("classified")
        }

    private fun update(sql: String) {
        log.info("operator runs:\n{}", sql)
        val changed = dataSource.connection.use { c -> c.createStatement().use { it.executeUpdate(sql) } }
        log.info("  {} row(s) changed", changed)
    }

    private fun count(sql: String): Int {
        log.info("operator runs:\n{}", sql)
        val changed =
            dataSource.runQuery(sql) { rs ->
                rs.next()
                rs.getInt(1)
            }
        log.info("  {} task(s) changed", changed)
        return changed
    }
}

private fun SimpleMeterRegistry.countRetries(): Long =
    find(PendenzMetrics.EXECUTION).tags("outcome", "retry").timers().sumOf { it.count() }

/** The execution timer's runs per outcome and the mean wait from due to claim, for the closing summary. */
internal fun SimpleMeterRegistry.formatSummary(): String {
    val outcomes =
        find(PendenzMetrics.EXECUTION)
            .timers()
            .groupBy { it.id.getTag("outcome") }
            .mapValues { (_, timers) -> timers.sumOf { it.count() } }
    val wait = find(PendenzMetrics.WAIT).timer()
    return "runs by outcome $outcomes, mean wait ${wait?.mean(TimeUnit.SECONDS)?.toLong()} s"
}

private const val POOL_SIZE = 10
private const val MIGRATIONS = "classpath:io/github/pendenzlib/examples/catalog/db/migration"
