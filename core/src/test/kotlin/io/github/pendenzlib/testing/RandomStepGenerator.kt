package io.github.pendenzlib.testing

import io.github.pendenzlib.cycle.AwaitedPredecessorEnd
import kotlin.random.Random

/**
 * Creates the steps of one random sequence. The same [seed] gives the same steps. Few values per attribute, so that
 * keys collide, lanes fill and limits apply within a short sequence.
 *
 * Each sequence leaves some kinds of steps out and has more of others. With one mix for all, a difference that needs
 * several steps of one kind would hardly come up.
 *
 * @param seed decides everything random.
 */
class RandomStepGenerator(
    seed: Int,
) {
    private val random = Random(seed)
    private val factories = FACTORIES.map { (weight, create) -> weight * drawEmphasis(weight) to create }
    private var errandCount = 0
    private var cycleCount = 0

    fun createSteps(count: Int): List<RandomStep> = List(count) { createStep() }

    private fun createStep(): RandomStep {
        var ticket = random.nextInt(factories.sumOf { it.first })
        return factories.first { (weight, _) -> (ticket < weight).also { ticket -= weight } }.second(this)
    }

    /** The two most frequent kinds enqueue and run tasks; without them the others have nothing to act on. */
    private fun drawEmphasis(weight: Int): Int = if (weight == MAX_WEIGHT) 1 else pick(0, 1, 1, 5)

    private fun createEnqueueStep() = RandomStep.EnqueueStep(List(pick(1, 1, 1, 3)) { createTask() })

    private fun createTask() =
        RandomTask(
            taskType = pick(*TASK_TYPES),
            errand = createErrand(),
            delaySeconds = pick(null, null, 5L, 90L, 4_000L),
            idempotencyKey = pick(null, null, "order-1", "order-2"),
            lane = pick(null, null, "north", "south"),
            priority = pick(0, 0, 0, 5),
            resource = pick(null, *RESOURCES),
        )

    private fun createErrand() = Errand("errand-${++errandCount}", List(random.nextInt(MAX_RUNS)) { createRun() })

    private fun createRun() =
        ErrandRun(
            List(pick(0, 0, 0, 1, 2)) { RunInterruptionKind.entries.random(random) },
            if (random.nextInt(3) == 0) RunOutcomeKind.FAIL else RunOutcomeKind.entries.random(random),
        )

    private fun createTaskMoveStep() =
        RandomStep.TaskMoveStep(
            TaskOperationKind.entries.random(random),
            random.nextInt(INDEX_BOUND),
            isAimed = pick(true, true, true, false),
        )

    private fun createCycleMoveStep() =
        RandomStep.CycleMoveStep(
            CycleOperationKind.entries.random(random),
            random.nextInt(INDEX_BOUND),
            isAimed = pick(true, true, true, false),
        )

    private fun createCycleStartStep() =
        RandomStep.CycleStartStep(
            taskType = pick(*TASK_TYPES),
            cycleId = createCycleId(),
            errands = List(random.nextInt(MAX_CYCLE_SIZE)) { createErrand() },
            priority = pick(0, 5),
            resource = pick(null, *RESOURCES),
        )

    private fun createCyclePlanStep() =
        RandomStep.CyclePlanStep(
            taskType = pick(*TASK_TYPES),
            cycleId = createCycleId(),
            errands = List(random.nextInt(MAX_CYCLE_SIZE)) { createErrand() },
            conditions = createConditions(),
            isPaused = random.nextInt(5) == 0,
        )

    private fun createConditions(): RandomCycleConditions {
        val predecessorIndex = pick(null, random.nextInt(INDEX_BOUND))
        return RandomCycleConditions(
            delaySeconds = pick(null, null, 60L, 600L),
            predecessorIndex = predecessorIndex,
            awaitedPredecessorEnd = predecessorIndex?.let { pick(null, *AwaitedPredecessorEnd.entries.toTypedArray()) },
        )
    }

    /** Far above the ids the store generates for the cycles that handlers, rules and recurrences create. */
    private fun createCycleId(): Long = FIRST_CYCLE_ID + cycleCount++

    private fun <T> pick(vararg values: T): T = values.random(random)

    companion object {
        /** The names of the task types [RandomStepRunner] registers. */
        val TASK_TYPES = arrayOf("deliver", "survey")

        private val RESOURCES = arrayOf("smtp:a", "smtp:b", "crm")
        private val RESOURCE_NAMES = arrayOf("smtp:a", "smtp:%", "crm")
        private const val MAX_WEIGHT = 30
        private const val MAX_RUNS = 4
        private const val MAX_CYCLE_SIZE = 4
        private const val INDEX_BOUND = 1_000
        private const val FIRST_CYCLE_ID = 1_000L

        /** How often each kind of step comes, and what creates it. */
        private val FACTORIES: List<Pair<Int, RandomStepGenerator.() -> RandomStep>> =
            listOf(
                MAX_WEIGHT to { createEnqueueStep() },
                MAX_WEIGHT to { RandomStep.RunPendingStep },
                15 to { RandomStep.ClockStep(pick(1L, 10L, 120L, 1_200L)) },
                10 to { RandomStep.MaintenanceStep },
                25 to { createTaskMoveStep() },
                5 to { createCycleStartStep() },
                5 to { createCyclePlanStep() },
                3 to { RandomStep.CycleReplanStep(random.nextInt(INDEX_BOUND), createConditions()) },
                8 to { createCycleMoveStep() },
                // Resumed more often than paused, so that most of a sequence runs tasks
                2 to { RandomStep.PauseStep(pick(null, *TASK_TYPES), isPaused = true) },
                8 to { RandomStep.PauseStep(pick(null, *TASK_TYPES), isPaused = false) },
                3 to { RandomStep.LimitStep(pick(*RESOURCE_NAMES), pick(null, null, 0, 1, 2)) },
                3 to { RandomStep.RateStep(pick(*RESOURCE_NAMES), pick(null, 1, 2), pick(1L, 30L)) },
                3 to { RandomStep.BlockStep(pick(*RESOURCE_NAMES), pick(null, null, 30L, 900L)) },
                2 to { RandomStep.RecurrenceStep(pick(*TASK_TYPES), pick(null, 5L)) },
            )
    }
}
