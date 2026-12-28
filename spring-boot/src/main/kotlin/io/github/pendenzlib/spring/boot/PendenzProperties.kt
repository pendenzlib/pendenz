package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.WorkerWakeUpStrategy
import io.github.pendenzlib.claim.ClaimStrategy
import io.github.pendenzlib.schema.TaskTable
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/** The `pendenz.*` properties of the starter. See ADR 0023. */
@ConfigurationProperties("pendenz")
public class PendenzProperties {
    /** The task table, used when the application defines no `TaskTable` bean. */
    public var taskTable: String = TaskTable.DEFAULT_NAME

    /** The type of the table's id column; fixes the type argument of the `Pendenz` and `PendenzJava` beans. */
    public var idType: IdType = IdType.BIGINT

    /** The transaction manager bean to join, when the application has more than one. */
    public var transactionManager: String? = null

    /** Whether startup checks that the task table exists with every column the mapping names. */
    public var schemaCheck: Boolean = true

    public val worker: WorkerProperties = WorkerProperties()

    public val metrics: MetricsProperties = MetricsProperties()

    public val health: HealthProperties = HealthProperties()

    /**
     * `pendenz.schedules.<name>.*`: per schedule declared by a
     * `ScheduleRegistration` bean, whether it runs and when. A name that
     * matches no such bean fails startup. See ADR 0034.
     */
    public val schedules: MutableMap<String, ScheduleProperties> = LinkedHashMap()

    public enum class IdType {
        BIGINT,
        UUID,
    }

    /** The values of `pendenz.worker.wake-up-strategy`. */
    public enum class WakeUpStrategyType {
        /** Nothing but the poll interval. */
        POLL,

        /** LISTEN/NOTIFY; needs `pendenz-postgres-notify` and the trigger. */
        NOTIFY,
    }

    /** `pendenz.worker.*`: whether this node runs a worker, and how; see [WorkerOptions]. */
    public class WorkerProperties {
        /** Off for nodes that only enqueue, and in the application's tests, which call `runPending()` instead. */
        public var enabled: Boolean = true
        public var parallelism: Int = WorkerOptions.DEFAULT_PARALLELISM
        public var pollInterval: Duration = WorkerOptions.DEFAULT_POLL_INTERVAL
        public var heartbeatInterval: Duration = WorkerOptions.DEFAULT_HEARTBEAT_INTERVAL
        public var lockTimeout: Duration = WorkerOptions.DEFAULT_LOCK_TIMEOUT
        public var executionTimeout: Duration = WorkerOptions.DEFAULT_EXECUTION_TIMEOUT

        /** Below Spring Boot's `spring.lifecycle.timeout-per-shutdown-phase`, which startup checks. */
        public var shutdownTimeout: Duration = DEFAULT_SHUTDOWN_TIMEOUT
        public var maintenanceInterval: Duration = WorkerOptions.DEFAULT_MAINTENANCE_INTERVAL
        public var retentionBatchSize: Int = WorkerOptions.DEFAULT_RETENTION_BATCH_SIZE

        /** Unset, the default, is the maintenance interval; zero means no pass for cycles. See ADR 0057. */
        public var cycleInterval: Duration? = null

        /** How far the clock may differ from the database's time; unset, a tenth of the lock timeout. See ADR 0058. */
        public var clockTolerance: Duration? = null

        /** How often a step that keeps failing writes its log entry; zero logs every failure. See ADR 0065. */
        public var failureLogInterval: Duration = WorkerOptions.DEFAULT_FAILURE_LOG_INTERVAL

        /**
         * How long the worker waits in its own transactions for a statement, a lock or an answer; unset, a third of
         * the lock timeout; zero, no limit. See ADR 0084.
         */
        public var transactionTimeout: Duration? = null

        /** Unset, the default, is 300 ms or half the lock timeout where that is shorter. See ADR 0048. */
        public var refusedWriteRetryPeriod: Duration? = null

        /** How many due tasks one poll moves to `PENDING` at most. See ADR 0050. */
        public var promotionBatchSize: Int = WorkerOptions.DEFAULT_PROMOTION_BATCH_SIZE

        /**
         * What wakes the worker before its poll interval has passed. A `WorkerWakeUpStrategy` bean of the
         * application is used beside [WakeUpStrategyType.POLL]. See ADR 0014.
         */
        public var wakeUpStrategy: WakeUpStrategyType = WakeUpStrategyType.POLL

        internal fun toOptions(
            startedStrategy: WorkerWakeUpStrategy,
            claimStrategy: ClaimStrategy,
        ): WorkerOptions =
            WorkerOptions(
                parallelism = parallelism,
                pollInterval = pollInterval,
                heartbeatInterval = heartbeatInterval,
                lockTimeout = lockTimeout,
                executionTimeout = executionTimeout,
                shutdownTimeout = shutdownTimeout,
                maintenanceInterval = maintenanceInterval,
                retentionBatchSize = retentionBatchSize,
                wakeUpStrategy = startedStrategy,
                claimStrategy = claimStrategy,
                refusedWriteRetryPeriod = refusedWriteRetryPeriod,
                promotionBatchSize = promotionBatchSize,
                cycleInterval = cycleInterval,
                clockTolerance = clockTolerance,
                failureLogInterval = failureLogInterval,
                transactionTimeout = transactionTimeout,
            )

        private companion object {
            /** Shorter than the core's 30 seconds, so that Spring Boot's 30-second phase does not give up first. */
            val DEFAULT_SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(20)
        }
    }

    /** The settings of one schedule; see [schedules]. */
    public class ScheduleProperties {
        /** False leaves the schedule off the queue; its open occurrence stays and runs once more (ADR 0033). */
        public var enabled: Boolean = true

        /** A five-field cron expression that replaces the bean's schedule; needs [zone]. */
        public var cron: String? = null

        /** The time zone of [cron], such as `Europe/Berlin`; required with it, so that every instance agrees. */
        public var zone: String? = null
    }

    /** `pendenz.metrics.*`, used when `pendenz-micrometer` is on the classpath. */
    public class MetricsProperties {
        /**
         * How often the backlog and schedule gauges are refreshed; null, the default, leaves them off. See
         * ADR 0022 and ADR 0034.
         */
        public var backlogInterval: Duration? = null
    }

    /** `pendenz.health.*`, used when `spring-boot-health`, a part of the actuator, is on the classpath. */
    public class HealthProperties {
        /**
         * For how long, beyond one poll interval, the polls of a worker may fail or not return before the health
         * endpoint reports it as `DOWN`. See ADR 0079.
         */
        public var pollTolerance: Duration = DEFAULT_POLL_TOLERANCE

        private companion object {
            val DEFAULT_POLL_TOLERANCE: Duration = Duration.ofMinutes(1)
        }
    }
}
