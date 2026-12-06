package io.github.pendenzlib

import java.time.Duration

/**
 * What happens to a task type's rows once they are finished: SUCCEEDED,
 * FAILED or CANCELLED. Rows that wait for a person are never touched.
 * See ADR 0011 and ADR 0053.
 */
public sealed class Retention {
    /** Rows stay forever. The default. */
    public object Keep : Retention() {
        override fun toString(): String = "Retention.keep()"
    }

    /** Finished rows are deleted [after] they finished. */
    public class Delete(
        public val after: Duration,
    ) : Retention() {
        init {
            require(!after.isNegative) { "retention period must not be negative" }
        }

        override fun toString(): String = "Retention.delete(after=$after)"
    }

    /**
     * Finished rows are moved to [table] [after] they finished. The archive
     * table has the same columns in the same order as the task table.
     */
    public class Archive(
        public val after: Duration,
        public val table: String,
    ) : Retention() {
        init {
            require(!after.isNegative) { "retention period must not be negative" }
            require(table.isNotBlank()) { "archive table must not be blank" }
        }

        override fun toString(): String = "Retention.archive(after=$after, table=$table)"
    }

    /**
     * One rule for each finished status: [succeeded] for SUCCEEDED rows, [failed] for FAILED rows,
     * [cancelled] for CANCELLED rows, each [keep], [delete] or [archive]. See ADR 0045 and ADR 0053.
     */
    public class ByStatus(
        public val succeeded: Retention,
        public val failed: Retention,
        public val cancelled: Retention,
    ) : Retention() {
        init {
            require(succeeded !is ByStatus && failed !is ByStatus && cancelled !is ByStatus) {
                "a ByStatus retention cannot hold another"
            }
        }

        override fun toString(): String =
            "Retention.byStatus(succeeded=$succeeded, failed=$failed, cancelled=$cancelled)"
    }

    public companion object {
        @JvmStatic
        public fun keep(): Retention = Keep

        @JvmStatic
        public fun delete(after: Duration): Retention = Delete(after)

        @JvmStatic
        public fun archive(
            after: Duration,
            table: String,
        ): Retention = Archive(after, table)

        /**
         * [succeeded] for SUCCEEDED rows, [failed] for FAILED rows, [cancelled] for CANCELLED rows
         * (ADR 0045, ADR 0053).
         */
        @JvmStatic
        public fun byStatus(
            succeeded: Retention,
            failed: Retention,
            cancelled: Retention,
        ): Retention = ByStatus(succeeded, failed, cancelled)
    }
}
