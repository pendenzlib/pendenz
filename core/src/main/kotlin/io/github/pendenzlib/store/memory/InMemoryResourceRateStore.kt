package io.github.pendenzlib.store.memory

import io.github.pendenzlib.resource.ResourceRate
import io.github.pendenzlib.store.LikePatternUtils.createLikeRegex
import io.github.pendenzlib.store.LikePatternUtils.escapeTrailingBackslash
import io.github.pendenzlib.store.ResourceExclusion
import io.github.pendenzlib.store.ResourceRateStore
import io.github.pendenzlib.store.StoreTransaction
import java.time.Instant
import java.util.TreeMap

/**
 * The rate half of [InMemoryTaskStore] (ADR 0040). The claims do not read
 * it: the poll counts the starts and hands the resources that used their
 * rate to the claims in their [ResourceExclusion], as with the database.
 *
 * @param requireOwnTransaction refuses a transaction handle of another store.
 */
internal class InMemoryResourceRateStore(
    private val requireOwnTransaction: (StoreTransaction) -> Unit,
) : ResourceRateStore {
    private val rows = TreeMap<String, ResourceRate>()
    private val starts = ArrayList<ResourceStartRow>()
    private val regexByPattern = HashMap<String, Regex>()

    /**
     * @property resource the resource of the task that was claimed, not the name of the rate.
     * @property startedAt the time of the claim, which says how long it counts.
     */
    private class ResourceStartRow(
        val resource: String,
        val startedAt: Instant,
    )

    private inline fun <T> runLocked(
        transaction: StoreTransaction,
        block: () -> T,
    ): T {
        requireOwnTransaction(transaction)
        return synchronized(rows, block)
    }

    override fun setRate(
        transaction: StoreTransaction,
        rate: ResourceRate,
    ): Unit = runLocked(transaction) { rows[rate.name] = rate }

    override fun seedRate(
        transaction: StoreTransaction,
        rate: ResourceRate,
    ): Unit = runLocked(transaction) { rows.putIfAbsent(rate.name, rate) }

    override fun removeRate(
        transaction: StoreTransaction,
        name: String,
    ): Boolean = runLocked(transaction) { rows.remove(name) != null }

    override fun readRates(transaction: StoreTransaction): List<ResourceRate> =
        runLocked(transaction) {
            rows.values.toList()
        }

    override fun countStartsPerResource(
        transaction: StoreTransaction,
        now: Instant,
    ): Map<String, Int> =
        runLocked(transaction) {
            starts
                .filter { start ->
                    findRate(start.resource)?.let { start.startedAt.isAfter(now.minus(it.period)) } == true
                }.groupingBy { it.resource }
                .eachCount()
        }

    override fun recordStarts(
        transaction: StoreTransaction,
        resources: List<String>,
        now: Instant,
    ): Unit = runLocked(transaction) { resources.forEach { starts += ResourceStartRow(it, now) } }

    override fun deleteStartsBefore(
        transaction: StoreTransaction,
        startedBefore: Instant,
    ): Int =
        runLocked(transaction) {
            val size = starts.size
            starts.removeAll { !it.startedAt.isAfter(startedBefore) }
            size - starts.size
        }

    /** The longest matching rate, `LIKE` semantics with `%` and `_`, or null. */
    private fun findRate(resource: String): ResourceRate? =
        rows.values
            .filter { regexByPattern.getOrPut(it.name) { createLikeRegex(it.name) }.matches(resource) }
            .maxByOrNull { escapeTrailingBackslash(it.name).length }
}
