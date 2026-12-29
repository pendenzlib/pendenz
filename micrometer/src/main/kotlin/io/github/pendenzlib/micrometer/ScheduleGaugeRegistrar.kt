package io.github.pendenzlib.micrometer

import io.github.pendenzlib.micrometer.PendenzMetrics.Companion.SCHEDULE
import io.github.pendenzlib.micrometer.PendenzMetrics.Companion.SCHEDULE_LAST_SUCCESS
import io.github.pendenzlib.micrometer.PendenzMetrics.Companion.SCHEDULE_NEXT_RUN
import io.github.pendenzlib.micrometer.PendenzMetrics.Companion.TYPE
import io.github.pendenzlib.schedule.ScheduleState
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.TimeGauge
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The gauges per schedule (ADR 0034). Like [BacklogGaugeRegistrar] they keep the
 * instants read at the last [update] and compute the distance from now at
 * every scrape, so an overdue occurrence keeps growing between updates.
 *
 * @param meterRegistry where the gauges are registered.
 * @param tags added to every gauge, beside the name of the schedule.
 * @param clock gives the time of the scrape, from which the distance is computed.
 */
internal class ScheduleGaugeRegistrar(
    private val meterRegistry: MeterRegistry,
    private val tags: Tags,
    private val clock: Clock,
) {
    // The map holds the gauges' state objects; Micrometer itself keeps only weak references.
    private val gauges = ConcurrentHashMap<String, ScheduleGaugeState>()

    fun update(schedules: List<ScheduleState<*>>) {
        schedules.forEach { schedule ->
            val state = gauges.computeIfAbsent(schedule.name) { registerGauges(it, schedule.taskType) }
            state.nextRunTime.set(schedule.nextRunTime)
            state.lastSucceededAt.set(schedule.lastSucceededOccurrence?.finishedAt)
        }
    }

    private fun registerGauges(
        name: String,
        taskType: String,
    ): ScheduleGaugeState {
        val state = ScheduleGaugeState()
        TimeGauge
            .builder(SCHEDULE_NEXT_RUN, state.nextRunTime, TimeUnit.MILLISECONDS) { calculateMillisUntil(it.get()) }
            .description("Time until the schedule's open occurrence is due; negative when overdue, NaN when none")
            .tags(tags)
            .tags(SCHEDULE, name, TYPE, taskType)
            .register(meterRegistry)
        TimeGauge
            .builder(
                SCHEDULE_LAST_SUCCESS,
                state.lastSucceededAt,
                TimeUnit.MILLISECONDS,
            ) { calculateMillisSince(it.get()) }
            .description("Time since an occurrence of the schedule last succeeded; NaN when none did")
            .tags(tags)
            .tags(SCHEDULE, name, TYPE, taskType)
            .register(meterRegistry)
        return state
    }

    private fun calculateMillisUntil(nextRunTime: Instant?): Double =
        nextRunTime?.let { Duration.between(clock.instant(), it).toMillis().toDouble() } ?: Double.NaN

    private fun calculateMillisSince(finishedAt: Instant?): Double =
        finishedAt?.let { Duration.between(it, clock.instant()).toMillis().toDouble() } ?: Double.NaN

    private class ScheduleGaugeState {
        val nextRunTime = AtomicReference<Instant?>()
        val lastSucceededAt = AtomicReference<Instant?>()
    }
}
