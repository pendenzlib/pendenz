package io.github.pendenzlib.examples.catalog

import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.TaskResultConfig
import io.github.pendenzlib.TaskResultVerdict
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import kotlinx.serialization.Serializable
import java.time.Duration

/**
 * The catalogue's domain: products in a table of their own, and one task
 * type that asks a language model for a product's category. A cycle runs
 * it over the whole table; the model is a shared resource with a limit.
 */
object Catalog {
    val TABLE = TaskTable(name = "catalog_task")
    val CYCLES = CycleTable(name = "catalog_cycle")
    val LIMITS = ResourceLimitTable()

    /** The categories the shop knows; anything else the model says is refused. */
    val CATEGORIES = listOf("Kitchen", "Garden", "Electronics", "Toys", "Books", "Sports", "Clothing", "Office")

    /** The language model, the bottleneck every classification goes through. */
    const val MODEL_RESOURCE = "language-model"

    /** One at a time: a local model server answers one request after the other anyway. */
    private const val MODEL_SLOTS = 1

    // Retried quickly for the demo; a real service would back off for minutes.
    private const val MAX_ATTEMPTS = 3
    private val RETRY_DELAY = Duration.ofSeconds(1)

    /** Stored as the column `product_id`, so SQL can join the tasks to the products. */
    data class ClassifyProduct(
        val productId: Long,
    )

    /** What the model decided, stored as the task's result. */
    @Serializable
    data class Classification(
        val category: String,
    )

    val CLASSIFY_TYPE =
        TaskType.withColumnPayload<ClassifyProduct>(
            "classify-product",
            columns = listOf(PayloadColumn("product_id", SqlType.BIGINT)),
            toColumnValues = { mapOf("product_id" to it.productId) },
            toPayload = { ClassifyProduct(it.getLong("product_id")) },
            retryPolicy =
                ExponentialBackoffRetryPolicy(
                    maxAttempts = MAX_ATTEMPTS,
                    initialDelay = RETRY_DELAY,
                    jitter = 0.0,
                ),
            resource = TaskResourceAssignment.fixed(MODEL_RESOURCE, maxRunning = MODEL_SLOTS),
        )

    /** A category outside [CATEGORIES] is refused: the task is FAILED with the result kept instead of being retried. */
    val KNOWN_CATEGORY =
        TaskResultConfig.forJson<ClassifyProduct, Classification> { _, classification ->
            if (classification.category in CATEGORIES) {
                TaskResultVerdict.accept()
            } else {
                TaskResultVerdict.reject("'${classification.category}' is not a category of this shop")
            }
        }
}
