package io.github.pendenzlib.schema

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** The builder of [CycleColumns]: the same mapping as the constructor, one column at a time. */
class CycleColumnsTest {
    @Nested
    inner class Builder {
        @Test
        fun `builder - no column given - has the default names`() {
            val columns = CycleColumns.builder().build()

            assertThat(columns.all).isEqualTo(CycleColumns().all)
        }

        @Test
        fun `builder - every column renamed - each name is at its concept`() {
            val columns =
                CycleColumns
                    .builder()
                    .id("c_id")
                    .type("c_type")
                    .status("c_status")
                    .description("c_description")
                    .createdAt("c_created_at")
                    .createdBy("c_created_by")
                    .finishedAt("c_finished_at")
                    .version("c_version")
                    .startsAt("c_starts_at")
                    .startsAfter("c_starts_after")
                    .startsAfterEnd("c_starts_after_end")
                    .startedAt("c_started_at")
                    .paused("c_paused")
                    .build()

            val expected =
                CycleColumns(
                    id = "c_id",
                    type = "c_type",
                    status = "c_status",
                    description = "c_description",
                    createdAt = "c_created_at",
                    createdBy = "c_created_by",
                    finishedAt = "c_finished_at",
                    version = "c_version",
                    startsAt = "c_starts_at",
                    startsAfter = "c_starts_after",
                    startsAfterEnd = "c_starts_after_end",
                    startedAt = "c_started_at",
                    paused = "c_paused",
                )
            assertThat(columns.all).isEqualTo(expected.all)
        }

        @Test
        fun `builder - a blank column name - build throws IllegalArgumentException`() {
            val builder = CycleColumns.builder().description(" ")

            assertThatThrownBy { builder.build() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("blank")
        }

        @Test
        fun `toBuilder - one more column renamed - keeps the names the mapping had`() {
            val renamed = CycleColumns(id = "run_id", status = "state")

            val columns = renamed.toBuilder().description("note").build()

            assertThat(columns.all).isEqualTo(CycleColumns(id = "run_id", status = "state", description = "note").all)
        }
    }
}
