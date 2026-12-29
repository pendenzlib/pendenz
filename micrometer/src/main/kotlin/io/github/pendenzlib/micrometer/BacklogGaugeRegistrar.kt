package io.github.pendenzlib.micrometer

import io.github.pendenzlib.Backlog
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.micrometer.PendenzMetrics.Companion.BACKLOG
import io.github.pendenzlib.micrometer.PendenzMetrics.Companion.BACKLOG_OLDEST
import io.github.pendenzlib.micrometer.PendenzMetrics.Companion.STATUS
import io.github.pendenzlib.micrometer.PendenzMetrics.Companion.TYPE
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.TimeGauge
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The backlog gauges. They read the last backlog handed to [update], so a
 * scrape never queries the database; the age of the oldest due task is
 * computed at the scrape and keeps growing between updates.
 *
 * @param meterRegistry where the gauges are registered.
 * @param tags added to every gauge, beside the task type.
 * @param clock gives the time of the scrape, from which the age is computed.
 */
internal class BacklogGaugeRegistrar(
    private val meterRegistry: MeterRegistry,
    private val tags: Tags,
    private val clock: Clock,
) {
    // The maps hold the gauges' state objects; Micrometer itself keeps only weak references.
    private val countByTypeAndStatus = ConcurrentHashMap<Pair<String, TaskStatus>, AtomicLong>()
    private val oldestDueAtByType = ConcurrentHashMap<String, AtomicReference<Instant?>>()

    fun update(backlog: List<Backlog>) {
        backlog.forEach { ofType ->
            ofType.countByStatus.forEach { (status, count) -> getCountValue(ofType.taskType, status).set(count) }
            getOldestDueAtValue(ofType.taskType).set(ofType.oldestDueAt)
        }
        // A type that drained reports 0 instead of its last value, so a dashboard shows the drain.
        val present = backlog.map { it.taskType }.toSet()
        countByTypeAndStatus.forEach { (key, count) -> if (key.first !in present) count.set(0) }
        oldestDueAtByType.forEach { (type, due) -> if (type !in present) due.set(null) }
    }

    private fun getCountValue(
        taskType: String,
        status: TaskStatus,
    ): AtomicLong =
        countByTypeAndStatus.computeIfAbsent(taskType to status) {
            AtomicLong().also { state ->
                Gauge
                    .builder(BACKLOG, state) { it.get().toDouble() }
                    .description("Tasks in a status that is not finished")
                    .baseUnit("tasks")
                    .tags(tags)
                    .tags(TYPE, taskType, STATUS, status.name)
                    .register(meterRegistry)
            }
        }

    private fun getOldestDueAtValue(taskType: String): AtomicReference<Instant?> =
        oldestDueAtByType.computeIfAbsent(taskType) {
            AtomicReference<Instant?>().also { state ->
                TimeGauge
                    .builder(BACKLOG_OLDEST, state, TimeUnit.MILLISECONDS) { calculateAgeMillis(it.get()) }
                    .description("How long the oldest due task has waited for a worker")
                    .tags(tags)
                    .tag(TYPE, taskType)
                    .register(meterRegistry)
            }
        }

    private fun calculateAgeMillis(due: Instant?): Double =
        due?.let {
            Duration
                .between(it, clock.instant())
                .toMillis()
                .coerceAtLeast(0)
                .toDouble()
        } ?: 0.0
}
