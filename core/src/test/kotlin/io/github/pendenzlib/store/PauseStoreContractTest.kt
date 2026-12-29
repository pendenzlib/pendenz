package io.github.pendenzlib.store

import io.github.pendenzlib.PauseSetting
import io.github.pendenzlib.testing.StoreContract
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Instant

/** The contract every [PauseStore] fulfils, run once per implementation (ADR 0087). */
abstract class PauseStoreContractTest : StoreContract() {
    @Nested
    inner class PauseAndResume {
        private val pauses get() = store.pauses!!

        private suspend fun pause(
            type: String,
            reason: String = "partner is down",
            pausedBy: String? = "ada",
            now: Instant = t0,
        ): Boolean = store.runInTransaction { pauses.pause(it, type, reason, pausedBy, now) }

        private suspend fun rows(): List<String> =
            store.runInTransaction { transaction ->
                pauses.readPauses(transaction).map { "${it.taskType} ${it.reason} ${it.pausedBy} ${it.pausedAt}" }
            }

        @Test
        fun `pause - a type and the whole queue - readPauses lists both by type, readPausedTypes names them`() =
            runBlocking<Unit> {
                // Act
                val paused = listOf(pause("send-invoice"), pause(PauseSetting.WHOLE_QUEUE, "migration", null, t1))

                // Assert
                assertThat(paused).containsOnly(true)
                assertThat(rows()).containsExactly("* migration null $t1", "send-invoice partner is down ada $t0")
                assertThat(store.runInTransaction { pauses.readPausedTypes(it) }).containsOnly("*", "send-invoice")
            }

        @Test
        fun `pause - type that is paused - returns false and keeps the first reason, actor and time`() =
            runBlocking<Unit> {
                pause("send-invoice")

                val paused = pause("send-invoice", "migration", "grace", t1)

                // Assert
                assertThat(paused).isFalse()
                assertThat(rows()).containsExactly("send-invoice partner is down ada $t0")
            }

        @Test
        fun `resume - type with a pause - returns true and leaves the pause of the queue`() =
            runBlocking<Unit> {
                // Arrange
                pause("send-invoice")
                pause(PauseSetting.WHOLE_QUEUE)

                val resumed = store.runInTransaction { pauses.resume(it, "send-invoice") }

                // Assert
                assertThat(resumed).isTrue()
                assertThat(rows()).containsExactly("* partner is down ada $t0")
            }

        @Test
        fun `resume - type without a pause - returns false`() =
            runBlocking<Unit> {
                val resumed = store.runInTransaction { pauses.resume(it, "send-invoice") }

                assertThat(resumed).isFalse()
            }
    }
}
