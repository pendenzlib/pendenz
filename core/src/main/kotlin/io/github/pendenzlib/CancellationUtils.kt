package io.github.pendenzlib

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/** Tells the cancellation of a coroutine of the queue from one that the store or code of the application throws. */
internal object CancellationUtils {
    /**
     * Rethrows [exception] when it is a [CancellationException] and the calling
     * coroutine was itself cancelled. One that the store throws while the
     * caller is still active, a timeout of its own, is a failure like any
     * other and is left to the caller: it must not end a part of a worker
     * for good.
     *
     * A `catch` around a suspending call calls this first. One around a call
     * that does not suspend, a retry policy for example, needs no such check:
     * the cancellation of the caller cannot arrive there.
     */
    suspend fun rethrowWhenStopped(exception: Throwable) {
        if (exception is CancellationException && !currentCoroutineContext().isActive) throw exception
    }
}
