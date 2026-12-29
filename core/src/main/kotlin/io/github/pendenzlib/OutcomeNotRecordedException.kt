package io.github.pendenzlib

import io.github.pendenzlib.listener.LastErrorFormatter
import io.github.pendenzlib.store.TaskRunOutcome
import java.sql.SQLException

/**
 * What a retry policy sees as the cause when a handler ended without
 * failing, but its outcome could not be written: a follow-up that
 * violates a constraint, a cycle query that fails, a result the table
 * refuses. The attempt counts as failed; the handler's result and its
 * follow-ups are not stored (ADR 0048).
 *
 * The message names the outcome that was intended and the first line of what the write reported, which for a constraint
 * violation names the constraint and leaves out the values of the row. The whole exception of the write is the [cause],
 * for a listener or a [LastErrorFormatter].
 *
 * @param message the intended outcome and the first line of what the write reported.
 * @property isRefused true when the database refused the statement: a SQL state of class 22, 23 or 42. Running
 *   the handler again then ends in the same refusal until its cause is removed, and
 *   [ExponentialBackoffRetryPolicy] gives up. False for any other failure, such as a connection pool that stayed
 *   exhausted.
 * @param cause the exception of the write.
 */
public class OutcomeNotRecordedException(
    message: String,
    public val isRefused: Boolean,
    cause: Throwable,
) : RuntimeException(message, cause) {
    internal companion object {
        /** The exception for [intendedOutcome], an outcome that is no failure, whose write ended with [failure]. */
        fun of(
            intendedOutcome: TaskRunOutcome,
            failure: Throwable,
        ): OutcomeNotRecordedException {
            val what =
                when (intendedOutcome) {
                    is TaskRunOutcome.Succeeded -> TaskStatus.SUCCEEDED.name
                    is TaskRunOutcome.Rejected -> TaskStatus.FAILED.name
                    is TaskRunOutcome.HandedOver -> TaskStatus.ON_HOLD.name
                    is TaskRunOutcome.Deferred, is TaskRunOutcome.Blocked -> "deferral"
                    is TaskRunOutcome.Retry -> TaskStatus.SCHEDULED.name
                    is TaskRunOutcome.Failed -> TaskStatus.FAILED.name
                }
            val databaseFailure = RefusedWriteDetector.resolveDatabaseFailure(failure)
            val firstLine =
                databaseFailure.message
                    .orEmpty()
                    .lineSequence()
                    .first()
            val message = "outcome $what could not be recorded: ${databaseFailure.javaClass.name}: $firstLine"
            return OutcomeNotRecordedException(message, RefusedWriteDetector.isRefused(failure), failure)
        }
    }
}

/**
 * Tells a write the database refused from one that failed for another
 * reason (ADR 0048). Refused means a [SQLException] among the causes
 * whose SQL state is of class 22 (data exception), 23 (integrity
 * constraint violation) or 42 (syntax error or access rule violation):
 * the classes of the SQL standard, so no dialect is asked. The causes
 * are the cause chain and, for every [SQLException] in it, the
 * exceptions it links with [SQLException.getNextException], where a
 * driver may keep the server's error of a batch.
 */
internal object RefusedWriteDetector {
    private const val MAX_CHAIN_LENGTH = 20
    private const val CLASS_LENGTH = 2
    private const val CONNECTION_CLASS = "08"
    private val REFUSED_CLASSES = setOf("22", "23", "42")
    private const val LOCK_NOT_AVAILABLE_STATE = "55P03"
    private const val IDLE_TRANSACTION_ENDED_STATE = "25P03"

    fun isRefused(failure: Throwable): Boolean =
        findSqlExceptions(failure).any { it.sqlState?.take(CLASS_LENGTH) in REFUSED_CLASSES }

    /**
     * Whether the failure can come from the row that was written: the database answered with an SQL state
     * outside class 08, the connection exceptions (ADR 0049). An idle transaction that reached its limit and
     * a wait for a lock as [isLockWaitError] knows it are answers too and say nothing about the row (ADR 0084).
     */
    fun isRowError(failure: Throwable): Boolean {
        val states = findSqlExceptions(failure).mapNotNull { it.sqlState }
        return states.any { !it.startsWith(CONNECTION_CLASS) } &&
            IDLE_TRANSACTION_ENDED_STATE !in states &&
            !isLockWaitError(failure)
    }

    /**
     * Whether the database ended the statement because it waited for a lock up to the limit of the worker's
     * transaction. The SQL state alone does not say so: `NOWAIT` in a trigger answers with the same one at once,
     * and then the row can be the cause. [markLockWait] has told the two apart.
     */
    fun isLockWaitError(failure: Throwable): Boolean =
        findSqlExceptions(failure).any { exception -> exception.suppressed.any { it is LockWaitLimitException } }

    /**
     * Marks [failure] as a wait for a lock that reached its limit, if its SQL state is that of a lock not
     * available. The mark is on the [SQLException] itself, so it stays when a store or a provider wraps it.
     */
    fun markLockWait(failure: Throwable) =
        findSqlExceptions(failure)
            .filter { it.sqlState == LOCK_NOT_AVAILABLE_STATE }
            .forEach { it.addSuppressed(LockWaitLimitException()) }

    /** Whether an [SQLException] among the causes carries this SQL [state]. */
    fun hasSqlState(
        failure: Throwable,
        state: String,
    ): Boolean = findSqlExceptions(failure).any { it.sqlState == state }

    /**
     * What the database reported: the innermost [SQLException] among the
     * causes, since a batch wraps the server's error in one that quotes the
     * statement. [failure] itself when there is none.
     */
    fun resolveDatabaseFailure(failure: Throwable): Throwable = findSqlExceptions(failure).lastOrNull() ?: failure

    /** Outermost first; the linked exceptions of one follow it, before its own cause. */
    private fun findSqlExceptions(failure: Throwable): List<SQLException> =
        generateSequence(failure) { it.cause }
            .take(MAX_CHAIN_LENGTH)
            .filterIsInstance<SQLException>()
            .flatMap { generateSequence(it) { linked -> linked.nextException }.take(MAX_CHAIN_LENGTH) }
            .distinct()
            .toList()
}
