package io.github.pendenzlib.worker

import io.github.pendenzlib.CancellationUtils.rethrowWhenStopped
import io.github.pendenzlib.FailureLogLimiter
import io.github.pendenzlib.RuntimeSettingSeeder
import io.github.pendenzlib.WorkerOptions
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory

/**
 * Inserts what code declares when a worker starts, and repeats each insert every [WorkerOptions.pollInterval]
 * until it succeeds or the worker is stopped (ADR 0086). A failure is logged at most once per
 * [WorkerOptions.failureLogInterval]; an [Error] is the caller's.
 *
 * @param workerId names the worker in the log.
 * @param settingSeeder inserts what is missing.
 * @param workerOptions gives the pause between two tries and the interval of the failure log.
 */
internal class RuntimeSettingInsertRunner(
    private val workerId: String,
    private val settingSeeder: RuntimeSettingSeeder<*>,
    private val workerOptions: WorkerOptions,
) {
    private val log = LoggerFactory.getLogger(RuntimeSettingInsertRunner::class.java)
    private val failureLogLimiter = FailureLogLimiter(workerOptions.failureLogInterval)

    suspend fun insertLimitsAndRates() =
        runUntilSuccess("the declared limits and rates", "it claims no task until then") {
            settingSeeder.insertLimitsAndRates(workerOptions)
        }

    suspend fun insertRecurrences() =
        runUntilSuccess("the declared recurrences of cycles", "its tasks run meanwhile") {
            settingSeeder.insertRecurrences(workerOptions)
        }

    /**
     * Repeats [insert]. In the log [description] completes "could not insert", and [failureEffect] says what that
     * means for the tasks.
     */
    @Suppress("TooGenericExceptionCaught") // a worker outlives every exception, as in its other steps
    private suspend fun runUntilSuccess(
        description: String,
        failureEffect: String,
        insert: suspend () -> Unit,
    ) {
        while (true) {
            try {
                insert()
                failureLogLimiter.recordSuccess(description)?.let { leftOut ->
                    log.info(
                        "worker {} has inserted {}; ${FailureLogLimiter.RUNS_AGAIN}",
                        workerId,
                        description,
                        leftOut,
                    )
                }
                return
            } catch (exception: Exception) {
                rethrowWhenStopped(exception)
                failureLogLimiter.recordFailure(description)?.let { leftOut ->
                    log.error(
                        "worker {} could not insert {}, {}, retrying after {}{}",
                        workerId,
                        description,
                        failureEffect,
                        workerOptions.pollInterval,
                        FailureLogLimiter.formatLeftOut(leftOut),
                        exception,
                    )
                }
            }
            delay(workerOptions.pollInterval.toMillis())
        }
    }
}
