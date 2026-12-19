package io.github.pendenzlib.worker

import io.github.pendenzlib.RefusedWriteDetector
import io.github.pendenzlib.store.TaskStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.time.Clock
import java.time.Instant

/**
 * Finds the rows a failed promotion is due to (ADR 0050): the batch of
 * the poll is promoted in halves, each in a transaction of its own, and a
 * half that throws is halved again, the longer due half first, down to
 * single rows. A single row whose promotion throws is set aside.
 *
 * A pass sets aside at most [TaskPromoter.MAX_PROMOTED_PER_PASS] rows and ends when the
 * worker has [TaskPromoter.MAX_SET_ASIDE] set aside.
 */
internal class PromotionPass<ID : Any>(
    private val store: TaskStore<ID>,
    private val promoter: TaskPromoter<ID>,
    private val clock: Clock,
) {
    /** What decides about the passes of one poll, which may be repeated several times. */
    fun createRepair(): Repair = Repair()

    /** The passes that follow one poll and its repetitions. */
    inner class Repair {
        private var passes = 0
        private var lastPromoted = 0

        /** The rows every pass of this poll has set aside; their time aside begins anew when a pass ends. */
        private val setAside = ArrayList<ID>()

        /**
         * Runs a pass after a poll that failed at the promotion with
         * [failure]. Returns true when the poll is to be repeated, false
         * when the worker is stopping. Throws when no pass follows and the
         * poll fails: the database did not answer, the worker is at its
         * bound, or an earlier pass of this poll promoted nothing or was
         * the last of [TaskPromoter.MAX_PASSES_IN_A_ROW].
         */
        suspend fun runAfterFailedPoll(failure: Exception): Boolean {
            val now = clock.instant()
            // Taken before anything can throw, so the ids are not kept when no pass follows
            val batch = promoter.takeFailedBatch()
            // After a pass that promoted a row the database writes, so what is left are refusals of rows
            val mayFollow = passes == 0 || (lastPromoted > 0 && passes < TaskPromoter.MAX_PASSES_IN_A_ROW)
            val noPass =
                when {
                    !RefusedWriteDetector.isAnswer(failure) -> failure
                    promoter.isAtBound -> PromotionBoundException(failure)
                    !mayFollow -> failure
                    else -> null
                }
            if (noPass != null) throw noPass
            promoter.logFailedPoll(failure, batch.size, now)
            val pass = Pass(now)
            try {
                pass.promote(batch)
            } finally {
                // Also the rows of the passes before: several passes in a row can outlast a short time aside
                setAside += pass.setAside
                promoter.keepAsideFrom(setAside, clock.instant())
            }
            passes++
            lastPromoted = pass.promoted
            return !pass.stopped
        }
    }

    /** One pass over the batch of a failed poll. */
    private inner class Pass(
        private val now: Instant,
    ) {
        var promoted = 0
        var stopped = false
        val setAside = ArrayList<ID>()

        /**
         * Promotes [ids] in halves, or alone when it is one. Returns false
         * when the pass is over: a bound is reached or the worker is
         * stopping. Throws what the store threw without an answer of the
         * database; the rows set aside before stay set aside.
         */
        suspend fun promote(ids: List<ID>): Boolean =
            if (ids.size <= 1) {
                tryPromote(ids)
            } else {
                val middle = ids.size / 2
                tryPromote(ids.subList(0, middle)) && tryPromote(ids.subList(middle, ids.size))
            }

        private suspend fun tryPromote(ids: List<ID>): Boolean =
            when {
                ids.isEmpty() -> {
                    true
                }

                setAside.size >= TaskPromoter.MAX_PROMOTED_PER_PASS || promoter.isAtBound -> {
                    false
                }

                !currentCoroutineContext().isActive -> {
                    stopped = true
                    false
                }

                else -> {
                    write(ids)
                }
            }

        @Suppress("TooGenericExceptionCaught") // whatever the store throws, the pass must decide about the rows
        private suspend fun write(ids: List<ID>): Boolean =
            try {
                // The transaction runs to its end even when the worker is being cancelled, like the poll's
                promoted +=
                    withContext(NonCancellable) {
                        store.runInTransaction { transaction ->
                            store.promote(transaction, ids, now)
                        }
                    }
                true
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                if (!RefusedWriteDetector.isAnswer(exception)) throw exception
                if (ids.size == 1) {
                    promoter.setAside(ids.single(), now, exception)
                    setAside += ids.single()
                    true
                } else {
                    promote(ids)
                }
            }
    }
}
