package io.github.pendenzlib

import io.github.pendenzlib.payload.KotlinxJsonPayloadCodec
import io.github.pendenzlib.payload.PayloadMigrator
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration

class TaskTypeTest {
    @Serializable
    data class Greeting(
        val name: String,
    )

    @Test
    fun `task type - name with half of a surrogate pair - throws IllegalArgumentException naming the surrogate`() {
        assertThatThrownBy { TaskType.withJsonPayload<Greeting>("greet \ud83d") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("surrogate")
    }

    @Test
    fun `task type - name with a whole surrogate pair - keeps the name`() {
        val taskType = TaskType.withJsonPayload<Greeting>("greet \ud83d\ude00")

        assertThat(taskType.name).isEqualTo("greet \ud83d\ude00")
    }

    @Test
    fun `task type - execution timeout below a millisecond - throws IllegalArgumentException naming it`() {
        assertThatThrownBy { TaskType.withJsonPayload<Greeting>("greet", executionTimeout = Duration.ofNanos(999_999)) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("executionTimeout")
    }

    @Test
    fun `task type - negative refusedWriteRetryPeriod - throws IllegalArgumentException naming it`() {
        assertThatThrownBy {
            TaskType.withJsonPayload<Greeting>(
                "greet",
                refusedWriteRetryPeriod = Duration.ofMillis(-1),
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("refusedWriteRetryPeriod")
    }

    @Test
    fun `task type - migrator from its own version - throws IllegalArgumentException naming the versions that fit`() {
        assertThatThrownBy {
            TaskType.withJsonPayload<Greeting>(
                "greet",
                version = 3,
                payloadMigrators = mapOf(3 to PayloadMigrator { it }),
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("a migrator starts at a version from 1 to 2")
    }

    @Nested
    inner class Builder {
        private val codec = KotlinxJsonPayloadCodec.of<Greeting>()

        @Test
        fun `toBuilder - type with a refusedWriteRetryPeriod, name changed - the variant keeps the value`() {
            val patientType = TaskType.builder("greet", codec).refusedWriteRetryPeriod(Duration.ofSeconds(20)).build()

            val variant = patientType.toBuilder().name("greet-again").build()

            assertThat(variant.refusedWriteRetryPeriod).isEqualTo(Duration.ofSeconds(20))
        }

        @Test
        fun `build - claim batch size of zero - throws IllegalArgumentException as the constructor does`() {
            val builderType = TaskType.builder("greet", codec).claimBatchSize(0)

            assertThatThrownBy { builderType.build() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("claimBatchSize")
        }

        @Test
        fun `toBuilder - variant under another name - fails without retry like the original with NoRetryPolicy`() =
            runBlocking<Unit> {
                // Arrange
                val greetType = TaskType.builder("greet", codec).retryPolicy(NoRetryPolicy).build()
                val remind = greetType.toBuilder().name("remind").build()
                val pendenz =
                    Pendenz.create {
                        inMemory()
                        register(remind) { _, _ -> error("mail server down") }
                    }
                val id = pendenz.enqueue(remind, Greeting("Ada"))

                pendenz.runPending()

                // Assert
                val task = pendenz.find(id)!!
                assertThat(task.type).isEqualTo("remind")
                assertThat(task.status).isEqualTo(TaskStatus.FAILED)
            }
    }
}
