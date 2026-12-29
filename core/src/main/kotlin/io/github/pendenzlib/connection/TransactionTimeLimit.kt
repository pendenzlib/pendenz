package io.github.pendenzlib.connection

import io.github.pendenzlib.WorkerOptions
import java.time.Duration
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * How long a statement, a wait for a lock and a pause between two statements may take in the transaction
 * that [ConnectionProvider.runInTransaction] or [ConnectionProvider.runInReadTransaction] is called for.
 *
 * A worker puts it into the coroutine context of the calls for its own transactions, with the value of
 * [WorkerOptions.transactionTimeout]. [DataSourceConnectionProvider] applies it. A provider that opens transactions of
 * its own finds it with `currentCoroutineContext()[TransactionTimeLimit]`; one that wraps another provider has nothing
 * to do. Without it in the context there is no limit, as for the calls of the application and for transactions in which
 * a query of the application runs. See ADR 0084.
 *
 * @property duration the limit, longer than zero.
 * @throws IllegalArgumentException when [duration] is zero or negative.
 */
public class TransactionTimeLimit(
    public val duration: Duration,
) : AbstractCoroutineContextElement(TransactionTimeLimit) {
    init {
        require(!duration.isNegative && !duration.isZero) { "duration must be longer than zero, was $duration" }
    }

    override fun toString(): String = "TransactionTimeLimit($duration)"

    /** The key of the limit in a coroutine context. */
    public companion object Key : CoroutineContext.Key<TransactionTimeLimit>
}
