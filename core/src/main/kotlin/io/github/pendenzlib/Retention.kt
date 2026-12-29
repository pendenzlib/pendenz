package io.github.pendenzlib

import java.time.Duration

/**
 * What happens to a task type's rows once they are finished: SUCCEEDED,
 * FAILED or CANCELLED. Rows that wait for an operator are never touched.
 * See ADR 0011 and ADR 0053.
 */
public sealed class Retention {
    /** Rows stay forever. The default. */
    public object Keep : Retention() {
        override fun toString(): String = "Retention.keep()"
    }

    /**
     * Finished rows are deleted once [retentionPeriod] has passed since they finished.
     *
     * @property retentionPeriod how long a finished row stays; not negative.
     */
    public class Delete(
        public val retentionPeriod: Duration,
    ) : Retention() {
        init {
            require(!retentionPeriod.isNegative) { "retention period must not be negative" }
        }

        override fun toString(): String = "Retention.delete(retentionPeriod=$retentionPeriod)"
    }

    /**
     * Finished rows are moved to [archiveTable] once [retentionPeriod] has passed since they finished.
     * The archive table has the same columns in the same order as the task table.
     *
     * @property retentionPeriod how long a finished row stays in the task table; not negative.
     * @property archiveTable the table the rows are moved to.
     */
    public class Archive(
        public val retentionPeriod: Duration,
        public val archiveTable: String,
    ) : Retention() {
        init {
            require(!retentionPeriod.isNegative) { "retention period must not be negative" }
            require(archiveTable.isNotBlank()) { "archive table must not be blank" }
        }

        override fun toString(): String =
            "Retention.archive(retentionPeriod=$retentionPeriod, archiveTable=$archiveTable)"
    }

    /**
     * One rule for each finished status: [succeeded] for SUCCEEDED rows, [failed] for FAILED rows,
     * [cancelled] for CANCELLED rows, each [keep], [delete] or [archive]. See ADR 0045 and ADR 0053.
     *
     * @property succeeded the rule for rows that are `SUCCEEDED`.
     * @property failed the rule for rows that are `FAILED`.
     * @property cancelled the rule for rows that are `CANCELLED`.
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

        /**
         * Deletes finished rows after a period.
         *
         * @param retentionPeriod how long a finished row stays; not negative.
         */
        @JvmStatic
        public fun delete(retentionPeriod: Duration): Retention = Delete(retentionPeriod)

        /**
         * Moves finished rows to another table after a period.
         *
         * @param retentionPeriod how long a finished row stays in the task table; not negative.
         * @param archiveTable the table the rows are moved to, with the same columns in the same order.
         */
        @JvmStatic
        public fun archive(
            retentionPeriod: Duration,
            archiveTable: String,
        ): Retention = Archive(retentionPeriod, archiveTable)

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
