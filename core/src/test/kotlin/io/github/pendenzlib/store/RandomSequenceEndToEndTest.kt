package io.github.pendenzlib.store

import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.store.memory.InMemoryTaskStore
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.RandomStep
import io.github.pendenzlib.testing.RandomStepGenerator
import io.github.pendenzlib.testing.RandomStepRunner
import io.github.pendenzlib.testing.SharedConnectionDataSource
import io.github.pendenzlib.testing.createJdbcStore
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.util.stream.IntStream

/**
 * The in-memory store and PostgreSQL carry out the same random steps, one after the other, and have to give the
 * same answers, events, handler runs and rows (ADR 0006). Unlike the contract tests, which check one operation in a
 * situation somebody thought of, this meets the sequences nobody wrote down.
 *
 * The seeds are fixed, so a run repeats. `-Ppendenz.randomSequences=700` runs more of them.
 */
class RandomSequenceEndToEndTest {
    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    fun `random sequence - the same steps on both stores - the same answers, events and rows after every step`(
        seed: Int,
    ) = runBlocking<Unit> {
        val steps = RandomStepGenerator(seed).createSteps(STEP_COUNT)

        val difference = findDifference(steps)

        // Only a failure pays for the search of a shorter sequence
        val shortest = difference?.let { shorten(it) }
        assertThat(shortest?.inMemory)
            .describedAs("seed %d, shortest sequence that differs:%n%s", seed, shortest?.steps?.joinToString("\n"))
            .isEqualTo(shortest?.postgres)
    }

    /** The first step after which the stores differ, or null. */
    private suspend fun findDifference(steps: List<RandomStep>): StoreDifference? =
        SharedConnectionDataSource(database.dataSource).use { dataSource ->
            findDifference(steps, RandomStepRunner(database.createJdbcStore(storeDataSource = dataSource)))
        }

    private suspend fun findDifference(
        steps: List<RandomStep>,
        postgres: RandomStepRunner,
    ): StoreDifference? {
        val inMemory = RandomStepRunner(InMemoryTaskStore(IdType.BIGINT))
        steps.forEachIndexed { index, step ->
            val postgresLines = postgres.run(step)
            val inMemoryLines = inMemory.run(step)
            if (postgresLines != inMemoryLines) {
                return StoreDifference(
                    steps.take(index + 1),
                    postgresLines - inMemoryLines.toSet(),
                    inMemoryLines - postgresLines.toSet(),
                )
            }
        }
        return null
    }

    /** Leaves out every step without which the stores still differ, the last first. */
    private suspend fun shorten(difference: StoreDifference): StoreDifference {
        var shortest = difference
        for (index in difference.steps.indices.reversed()) {
            // A shorter sequence can differ at an earlier step, and the steps after it are gone already
            if (index >= shortest.stepCount) continue
            val remainingSteps = shortest.steps.filterIndexed { position, _ -> position != index }
            findDifference(remainingSteps)?.let { shortest = it }
        }
        return shortest
    }

    /**
     * Where the two stores part.
     *
     * @property steps the steps up to the one that shows the difference.
     * @property postgres the lines only PostgreSQL gives after that step.
     * @property inMemory the lines only the in-memory store gives after it.
     */
    private data class StoreDifference(
        val steps: List<RandomStep>,
        val postgres: List<String>,
        val inMemory: List<String>,
    ) {
        val stepCount get() = steps.size
    }

    private companion object {
        const val STEP_COUNT = 60
        const val DEFAULT_SEQUENCE_COUNT = 20

        @JvmField
        @RegisterExtension
        val database = PostgresDatabase()

        @JvmStatic
        fun seeds(): IntStream =
            IntStream.rangeClosed(1, Integer.getInteger("pendenz.randomSequences", DEFAULT_SEQUENCE_COUNT))
    }
}
