package io.github.pendenzlib.cycle

import io.github.pendenzlib.TaskType
import io.github.pendenzlib.schedule.ScheduleCreatorUtils

/**
 * A rule of `Builder.cycleAfter` (ADR 0067): after every cycle of the task type [predecessor] a cycle of
 * [taskType] is planned, which waits until its predecessor has ended as
 * [awaitedPredecessorEnd] asks.
 *
 * @property predecessor the name of the task type whose cycles are followed.
 * @property taskType the name of the task type whose cycle is planned.
 * @property awaitedPredecessorEnd how the cycle of the predecessor has to end before the planned one starts.
 */
internal class CycleSuccessorRule(
    val predecessor: String,
    val taskType: String,
    val awaitedPredecessorEnd: AwaitedPredecessorEnd,
)

/**
 * A rule as the builder took it, before the queue is built: the two types as instances.
 *
 * @property predecessor the type whose cycles are followed.
 * @property taskType the type whose cycle is planned.
 * @property awaitedPredecessorEnd how the cycle of the predecessor has to end before the planned one starts.
 */
internal class DeclaredCycleSuccessorRule(
    val predecessor: TaskType<*>,
    val taskType: TaskType<*>,
    val awaitedPredecessorEnd: AwaitedPredecessorEnd,
)

/**
 * The `successor:` prefix that marks the cycles a rule plans, and their
 * tasks, in `created_by`; nobody else may use it, because the pass for
 * cycles finds by it the successors it calls off (ADR 0067).
 */
internal object SuccessorCreatorUtils {
    const val CREATOR_PREFIX: String = "successor:"

    /** The creator of every cycle that a rule plans behind a cycle of the type [predecessor]. */
    fun formatCreator(predecessor: String): String = CREATOR_PREFIX + predecessor

    fun requireUnreservedPrefix(
        valueName: String,
        value: String?,
    ) {
        require(value?.startsWith(CREATOR_PREFIX) != true) {
            "$valueName '$value' starts with '$CREATOR_PREFIX', which the successors of cycles reserve"
        }
    }
}

/** The creators the queue writes by itself: no caller may pass one (ADR 0033, ADR 0059, ADR 0067). */
internal object ReservedCreatorCheck {
    fun requireNotReserved(createdBy: String?) {
        ScheduleCreatorUtils.requireUnreservedPrefix("createdBy", createdBy)
        RecurrenceCreatorUtils.requireUnreservedPrefix("createdBy", createdBy)
        SuccessorCreatorUtils.requireUnreservedPrefix("createdBy", createdBy)
    }
}

/** The rules of a queue, checked when it is built (ADR 0067). */
internal object CycleSuccessorRuleCheck {
    /**
     * The rules by the name of their predecessor type, in the order they were declared.
     *
     * @param isRegistered whether a type is registered on the builder as this instance.
     * @param hasSource whether a type has a cycle source on the builder.
     * @throws IllegalArgumentException for a rule that names a type that is not registered, a successor type
     *   without a cycle source, a rule on a queue without cycles, and rules that form a circle.
     */
    fun checkRules(
        declaredRules: List<DeclaredCycleSuccessorRule>,
        isRegistered: (TaskType<*>) -> Boolean,
        hasSource: (TaskType<*>) -> Boolean,
        cyclesEnabled: Boolean,
    ): Map<String, List<CycleSuccessorRule>> {
        if (declaredRules.isEmpty()) return emptyMap()
        // First: without cycles, a missing source would name the wrong step
        require(cyclesEnabled) {
            "cycleAfter() plans cycles, but cycles are not enabled; call enableCycles()"
        }
        declaredRules.forEach { rule ->
            val ruleText =
                "the rule that a cycle of '${rule.taskType.name}' follows every cycle of '${rule.predecessor.name}'"
            listOf(rule.predecessor, rule.taskType).forEach {
                require(isRegistered(it)) {
                    "$ruleText needs task type '${it.name}' registered as this instance; " +
                        "register it with register()"
                }
            }
            require(hasSource(rule.taskType)) {
                "$ruleText needs a cycle source for '${rule.taskType.name}', which gives the planned cycle its " +
                    "tasks; register one with cycleSource()"
            }
        }
        val rules =
            declaredRules
                .map { CycleSuccessorRule(it.predecessor.name, it.taskType.name, it.awaitedPredecessorEnd) }
                .groupBy { it.predecessor }
        requireNoCircle(rules)
        return rules
    }

    /** Follows the rules from every type and refuses a way that comes back to a type it has passed. */
    private fun requireNoCircle(rules: Map<String, List<CycleSuccessorRule>>) {
        val clear = HashSet<String>()

        fun visitSuccessors(
            type: String,
            way: List<String>,
        ) {
            require(type !in way) {
                val circle = (way.dropWhile { it != type } + type).joinToString(" -> ")
                "the rules of cycleAfter() form a circle: $circle; the cycles would follow each other without end"
            }
            if (type in clear) return
            rules[type].orEmpty().forEach { visitSuccessors(it.taskType, way + type) }
            clear += type
        }
        rules.keys.forEach { visitSuccessors(it, emptyList()) }
    }
}
