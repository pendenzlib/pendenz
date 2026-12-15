package io.github.pendenzlib.javaapi

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import java.lang.reflect.UndeclaredThrowableException
import java.sql.SQLException

/**
 * [runBlocking] for a method of the facade: no checked exception leaves
 * it, see [unchecked].
 */
@Suppress("TooGenericExceptionCaught") // every checked exception is translated, whatever its type
internal fun <T> blocking(block: suspend CoroutineScope.() -> T): T =
    try {
        runBlocking(block = block)
    } catch (e: Exception) {
        throw unchecked(e)
    }

/**
 * Tells [job] to stop and waits until it has: what `close` and `stop` do (ADR 0066). The job is cancelled
 * before the wait, so that it stops also when the wait is cut off. On an interrupted thread the call throws
 * before it waits. The flag is read here because `runBlocking` reads it only when it has to park: a job that
 * has ended by then would let the call return, and whether it throws would depend on the timing.
 */
internal fun stopAndJoin(job: Job) {
    job.cancel()
    if (Thread.currentThread().isInterrupted) throw unchecked(InterruptedException())
    blocking { job.join() }
}

/**
 * Calls the core for a method that takes the caller's connection and
 * declares [SQLException]: that exception passes, any other checked one
 * is wrapped as in [unchecked].
 */
@Suppress("TooGenericExceptionCaught") // every checked exception is translated, whatever its type
internal inline fun <T> jdbc(block: () -> T): T =
    try {
        block()
    } catch (e: SQLException) {
        throw e
    } catch (e: Exception) {
        throw unchecked(e)
    }

/**
 * What a method of the facade throws for [e] (ADR 0066): an unchecked
 * exception as it is, an [SQLException] as [PendenzSqlException], any
 * other checked exception as [UndeclaredThrowableException]. An
 * [InterruptedException] sets the interrupt flag of the thread again,
 * which `runBlocking` has cleared when it threw.
 */
internal fun unchecked(e: Exception): RuntimeException =
    when (e) {
        is RuntimeException -> {
            e
        }

        is SQLException -> {
            PendenzSqlException(e)
        }

        else -> {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            UndeclaredThrowableException(e, e.toString())
        }
    }
