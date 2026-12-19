package io.github.pendenzlib.schema

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/** The builder of [TaskColumnMapping]: the same mapping as the constructor, one column at a time. */
class TaskColumnMappingTest {
    @Nested
    inner class Builder {
        @Test
        fun `builder - no column given - has the default names`() {
            val columns = TaskColumnMapping.builder().build()

            assertThat(columns.columnNames).isEqualTo(TaskColumnMapping().columnNames)
        }

        @Test
        fun `builder - three columns renamed - equals the constructor with those three names`() {
            val columns =
                TaskColumnMapping
                    .builder()
                    .id("job_id")
                    .type("kind")
                    .status("state")
                    .build()

            assertThat(
                columns.columnNames,
            ).isEqualTo(TaskColumnMapping(id = "job_id", type = "kind", status = "state").columnNames)
        }

        @Test
        fun `builder - columns from id to payload version renamed - each name is at its concept`() {
            val columns =
                TaskColumnMapping
                    .builder()
                    .id("c_id")
                    .type("c_type")
                    .status("c_status")
                    .runAt("c_runAt")
                    .attempts("c_attempts")
                    .lastError("c_lastError")
                    .lockedBy("c_lockedBy")
                    .lockedUntil("c_lockedUntil")
                    .version("c_version")
                    .createdAt("c_createdAt")
                    .idempotencyKey("c_idempotencyKey")
                    .createdBy("c_createdBy")
                    .payloadVersion("c_payloadVersion")
                    .build()

            val expected =
                TaskColumnMapping(
                    id = "c_id",
                    type = "c_type",
                    status = "c_status",
                    runAt = "c_runAt",
                    attempts = "c_attempts",
                    lastError = "c_lastError",
                    lockedBy = "c_lockedBy",
                    lockedUntil = "c_lockedUntil",
                    version = "c_version",
                    createdAt = "c_createdAt",
                    idempotencyKey = "c_idempotencyKey",
                    createdBy = "c_createdBy",
                    payloadVersion = "c_payloadVersion",
                )
            assertThat(columns.columnNames).isEqualTo(expected.columnNames)
        }

        @Test
        fun `builder - columns from finished at to status reason renamed - each name is at its concept`() {
            val columns =
                TaskColumnMapping
                    .builder()
                    .finishedAt("c_finishedAt")
                    .lane("c_lane")
                    .priority("c_priority")
                    .resource("c_resource")
                    .resumedBy("c_resumedBy")
                    .resumedAt("c_resumedAt")
                    .parentId("c_parentId")
                    .correlationId("c_correlationId")
                    .result("c_result")
                    .provenance("c_provenance")
                    .preview("c_preview")
                    .statusReason("c_statusReason")
                    .build()

            val expected =
                TaskColumnMapping(
                    finishedAt = "c_finishedAt",
                    lane = "c_lane",
                    priority = "c_priority",
                    resource = "c_resource",
                    resumedBy = "c_resumedBy",
                    resumedAt = "c_resumedAt",
                    parentId = "c_parentId",
                    correlationId = "c_correlationId",
                    result = "c_result",
                    provenance = "c_provenance",
                    preview = "c_preview",
                    statusReason = "c_statusReason",
                )
            assertThat(columns.columnNames).isEqualTo(expected.columnNames)
        }

        @Test
        fun `builder - two concepts on one column - build throws IllegalArgumentException`() {
            val builder = TaskColumnMapping.builder().lastError("note").statusReason("note")

            assertThatThrownBy { builder.build() }
                .isInstanceOf(IllegalArgumentException::class.java)
                .hasMessageContaining("distinct")
        }

        @Test
        fun `toBuilder - one more column renamed - keeps the names the mapping had`() {
            val renamed = TaskColumnMapping(id = "job_id", status = "state")

            val columns = renamed.toBuilder().type("kind").build()

            assertThat(
                columns.columnNames,
            ).isEqualTo(TaskColumnMapping(id = "job_id", type = "kind", status = "state").columnNames)
        }
    }
}
