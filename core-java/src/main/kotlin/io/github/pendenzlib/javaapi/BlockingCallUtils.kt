package io.github.pendenzlib.javaapi

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.lang.reflect.UndeclaredThrowableException
import java.sql.SQLException

/** What the methods of the facade share: a blocking call into the core and the exceptions that leave it. */
internal object BlockingCallUtils {
    /**
     * [runBlocking] for a method of the facade: no checked exception leaves
     * it, see [toUncheckedException].
     */
    @Suppress("TooGenericExceptionCaught") // every checked exception is translated, whatever its type
    fun <T> runBlockingUnchecked(block: suspend CoroutineScope.() -> T): T =
        try {
            runBlocking(block = block)
        } catch (exception: Exception) {
            throw toUncheckedException(exception)
        }

    /**
     * Tells [job] to stop and waits until it has: what `close` and `stop` do (ADR 0066). The job is cancelled
     * before the wait, so that it stops also when the wait is cut off. On an interrupted thread the call throws
     * before it waits. The flag is read here because `runBlocking` reads it only when it has to park: a job that
     * has ended by then would let the call return, and whether it throws would depend on the timing.
     */
    fun stopAndJoin(job: Job) {
        job.cancel()
        if (Thread.currentThread().isInterrupted) throw toUncheckedException(InterruptedException())
        runBlockingUnchecked { job.join() }
    }

    /**
     * Calls the core for a method that takes the caller's connection and
     * declares [SQLException]: that exception passes, any other checked one
     * is wrapped as in [toUncheckedException].
     */
    @Suppress("TooGenericExceptionCaught") // every checked exception is translated, whatever its type
    inline fun <T> runJdbcCall(block: () -> T): T =
        try {
            block()
        } catch (exception: SQLException) {
            throw exception
        } catch (exception: Exception) {
            throw toUncheckedException(exception)
        }

    /**
     * What a method of the facade throws for [exception] (ADR 0066): an unchecked
     * exception as it is, an [SQLException] as [PendenzSqlException], any
     * other checked exception as [UndeclaredThrowableException]. An
     * [InterruptedException] sets the interrupt flag of the thread again,
     * which `runBlocking` has cleared when it threw.
     */
    fun toUncheckedException(exception: Exception): RuntimeException =
        when (exception) {
            is RuntimeException -> {
                exception
            }

            is SQLException -> {
                PendenzSqlException(exception)
            }

            else -> {
                if (exception is InterruptedException) Thread.currentThread().interrupt()
                UndeclaredThrowableException(exception, exception.toString())
            }
        }
}
