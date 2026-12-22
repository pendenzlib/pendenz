package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.notify.PostgresNotifyWorkerWakeUpStrategy
import io.github.pendenzlib.schema.TaskTable
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import javax.sql.DataSource

/**
 * Wakes the worker through LISTEN/NOTIFY when `pendenz-postgres-notify` is
 * on the classpath and `pendenz.worker.wake-up-strategy` is `notify` (ADR 0014). The
 * listener holds one connection of the data source for as long as the
 * context runs, and is closed with it; without a worker
 * (`pendenz.worker.enabled=false`) there is nobody to wake, and no
 * connection is taken.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = ["io.github.pendenzlib.notify.PostgresNotifyWorkerWakeUpStrategy"])
@ConditionalOnProperty(name = ["pendenz.worker.wake-up-strategy"], havingValue = "notify")
internal class PendenzNotifyConfiguration {
    @Bean
    @ConditionalOnMissingBean(PostgresNotifyWorkerWakeUpStrategy::class)
    @ConditionalOnBooleanProperty(name = ["pendenz.worker.enabled"], matchIfMissing = true)
    fun pendenzNotify(
        dataSource: DataSource,
        taskTable: TaskTable<*>,
    ): PostgresNotifyWorkerWakeUpStrategy = PostgresNotifyWorkerWakeUpStrategy.start(dataSource, taskTable)
}
