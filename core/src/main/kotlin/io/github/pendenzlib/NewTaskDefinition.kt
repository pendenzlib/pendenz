package io.github.pendenzlib

import io.github.pendenzlib.store.NewTask
import java.time.Instant

/**
 * The optional parts of an enqueue, shared by `Pendenz.enqueue`, cycles and follow-ups.
 *
 * @property resource the resource of the task; null leaves it to the task type.
 * @property isWithoutResource the task has no resource, and the type is not asked (ADR 0074).
 */
@Suppress("LongParameterList") // one field per concept the caller may set, by design
internal class NewTaskDefinition<ID : Any>(
    val runAt: Instant? = null,
    val id: ID? = null,
    val idempotencyKey: String? = null,
    val createdBy: String? = null,
    val lane: String? = null,
    val priority: Int = 0,
    val resource: String? = null,
    val parentId: ID? = null,
    val correlationId: String? = null,
    val isWithoutResource: Boolean = false,
)

/**
 * The row for [payload] at [now]: status by hold rule and run time, resource by definition or type. A taken key
 * replaces a waiting row when the type says so and [replaceable] allows it (ADR 0044).
 */
internal fun <ID : Any, P : Any> TaskType<P>.createNewTask(
    payload: P,
    definition: NewTaskDefinition<ID>,
    now: Instant,
    replaceable: Boolean = true,
): NewTask<ID> {
    val due = definition.runAt ?: now
    val reason = holdOnEnqueueRule.evaluateChecked(definition.createdBy, payload)
    val status =
        when {
            reason != null -> TaskStatus.ON_HOLD
            !due.isAfter(now) -> TaskStatus.PENDING
            else -> TaskStatus.SCHEDULED
        }
    return NewTask(
        id = definition.id,
        type = name,
        payload = encode(payload),
        runAt = due,
        status = status,
        createdAt = now,
        idempotencyKey = definition.idempotencyKey,
        createdBy = definition.createdBy,
        payloadVersion = version,
        lane = definition.lane,
        priority = definition.priority,
        resource = if (definition.isWithoutResource) null else definition.resource ?: resource.resolveResource(payload),
        parentId = definition.parentId,
        correlationId = definition.correlationId,
        preview = preview?.invoke(payload),
        isReplacingWaiting =
            replaceable && duplicateKeyAction == DuplicateKeyAction.REPLACE && definition.idempotencyKey != null,
        statusReason = reason,
    )
}
