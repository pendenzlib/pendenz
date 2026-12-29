package io.github.pendenzlib.store.jdbc

import io.github.pendenzlib.PauseSetting
import io.github.pendenzlib.store.PauseStoreContractTest
import io.github.pendenzlib.store.TaskStore
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.createJdbcStore
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Runs the contract of the [io.github.pendenzlib.store.PauseStore] against the JDBC store on PostgreSQL, and two
 * callers at once.
 */
class JdbcPauseStoreTest : PauseStoreContractTest() {
    override fun newStore(): TaskStore<Long> = db.createJdbcStore()

    @Nested
    inner class TwoCallersAtOnce {
        private val queue = PauseSetting.WHOLE_QUEUE

        private fun Connection.pause(reason: String): Boolean =
            store.pauses!!.pause(store.wrapConnection(this), queue, reason, null, t0)

        /** [action] on a connection of its own that has reached a wait for a lock when this returns. */
        private fun startWaiting(action: Connection.() -> Boolean): CompletableFuture<Boolean> {
            val name = db.uniqueName("waiting")
            val result =
                CompletableFuture.supplyAsync {
                    db.dataSource.connection.use {
                        it.createStatement().use { statement -> statement.execute("SET application_name = '$name'") }
                        it.action()
                    }
                }
            await atMost Duration.ofSeconds(10) untilAsserted {
                val waiting = "application_name = '$name' AND wait_event_type = 'Lock'"
                assertThat(db.count("SELECT count(*) FROM pg_stat_activity WHERE $waiting")).isEqualTo(1)
            }
            return result
        }

        @Test
        fun `pause - beside an open pause that commits - returns false, the first reason stays`() {
            db.dataSource.connection.use { first ->
                // Arrange
                first.autoCommit = false
                first.pause("migration")
                val second = startWaiting { pause("partner is down") }

                // Act
                first.commit()

                // Assert
                assertThat(second.get(10, TimeUnit.SECONDS)).isFalse()
                assertThat(store.pauses!!.readPauses(store.wrapConnection(first)).map { it.reason })
                    .containsExactly("migration")
            }
        }

        @ParameterizedTest
        @CsvSource("true, true, partner is down", "false, false, migration")
        fun `pause - beside an open resume - a row of its own only when the resume commits`(
            resumeCommits: Boolean,
            expected: Boolean,
            reason: String,
        ) {
            db.dataSource.connection.use { first ->
                // Arrange
                first.pause("migration")
                first.autoCommit = false
                store.pauses!!.resume(store.wrapConnection(first), queue)
                val second = startWaiting { pause("partner is down") }

                // Act
                if (resumeCommits) first.commit() else first.rollback()

                // Assert
                assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(expected)
                assertThat(store.pauses!!.readPauses(store.wrapConnection(first)).map { it.reason })
                    .containsExactly(reason)
            }
        }
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
