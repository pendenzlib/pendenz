package io.github.pendenzlib.examples.catalog

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.examples.catalog.Catalog.Classification
import io.github.pendenzlib.listener.TaskListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.sql.DataSource

/** Builds the queue the example runs. */
object CatalogQueueFactory {
    /** Bumped whenever the instructions to the model change, so results can be told apart in SQL. */
    private const val PROMPT_VERSION = "categories-v1"

    /**
     * The queue of the catalogue: cycles and resource limits enabled, and the
     * handler that asks the model for a product's category. The handler
     * refuses products it cannot classify; those end up FAILED with the answer kept.
     */
    fun createCatalogQueue(
        dataSource: DataSource,
        model: CategoryModel,
        listener: TaskListener<Long>,
    ): Pendenz<Long> {
        val products = ProductReader(dataSource)
        val categorizer = FaultInjectingCategorizer(model)
        return Pendenz.create(Catalog.TABLE) {
            dataSource(dataSource)
            enableCycles(Catalog.CYCLES)
            enableResourceLimits(Catalog.LIMITS)
            listener(listener)
            register(Catalog.CLASSIFY_TYPE, Catalog.KNOWN_CATEGORY) { ctx, task ->
                val product = checkNotNull(products.find(task.productId)) { "product ${task.productId} does not exist" }
                check(!product.recalled) { "product ${product.id} is recalled and must not be listed" }
                checkNotNull(product.description) { "product ${product.id} has no description to classify" }
                ctx.addProvenance("model", model.name)
                ctx.addProvenance("prompt", PROMPT_VERSION)
                val answer = withContext(Dispatchers.IO) { categorizer.categorise(product, ctx.attempt) }
                Classification(resolveCategory(answer))
            }
        }
    }

    /** The shop's spelling of a category the model named in another case; anything else stays as it was. */
    private fun resolveCategory(answer: String): String =
        Catalog.CATEGORIES.firstOrNull { it.equals(answer, ignoreCase = true) } ?: answer
}
