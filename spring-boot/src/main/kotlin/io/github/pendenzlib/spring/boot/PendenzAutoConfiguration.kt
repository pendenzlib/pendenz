package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.WorkerWakeUpStrategy
import io.github.pendenzlib.claim.ClaimStrategy
import io.github.pendenzlib.claim.FairClaimStrategy
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.javaapi.PendenzJava
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.spring.SpringConnectionProvider
import org.springframework.beans.factory.ListableBeanFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.SpringBootVersion
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/**
 * Builds the queue from the application's data source, transaction
 * manager and beans, and runs a worker in the context's lifecycle. See
 * ADR 0023 and `docs/spring.md`.
 */
@AutoConfiguration(
    afterName = [
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        "org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration",
    ],
)
@ConditionalOnSingleCandidate(DataSource::class)
@EnableConfigurationProperties(PendenzProperties::class)
@Import(
    PendenzAutoConfiguration.BigintQueueConfiguration::class,
    PendenzAutoConfiguration.UuidQueueConfiguration::class,
    PendenzAutoConfiguration.WorkerConfiguration::class,
    PendenzMetricsConfiguration::class,
    PendenzHealthConfiguration::class,
    PendenzNotifyConfiguration::class,
)
public class PendenzAutoConfiguration {
    init {
        requireBoot4(SpringBootVersion.getVersion())
    }

    /**
     * The provider that lets the queue join the transactions of Spring; a [ConnectionProvider] bean of the application
     * replaces it.
     *
     * @param dataSource the data source of the queue's tables.
     * @param properties names the transaction manager when the context has several.
     * @param beanFactory has the transaction managers.
     */
    @Bean
    @ConditionalOnMissingBean(ConnectionProvider::class)
    public fun pendenzConnectionProvider(
        dataSource: DataSource,
        properties: PendenzProperties,
        beanFactory: ListableBeanFactory,
    ): SpringConnectionProvider =
        SpringConnectionProvider(dataSource, findTransactionManager(beanFactory, properties.transactionManager))

    /**
     * Checks the schema of the queue at startup, unless `pendenz.schema-check` is false.
     *
     * @param dataSource the data source whose catalog is read.
     * @param pendenz the queue; without one, and with several of which none is primary, nothing is checked.
     */
    @Bean
    @ConditionalOnBooleanProperty(name = ["pendenz.schema-check"], matchIfMissing = true)
    public fun pendenzSchemaCheck(
        dataSource: DataSource,
        pendenz: ObjectProvider<Pendenz<*>>,
    ): SmartInitializingSingleton = SchemaCheck(dataSource, pendenz)

    /**
     * Checks at startup that every handler named by its bean type has exactly one bean.
     *
     * @param beanFactory has the registrations, and the handler beans they name.
     */
    @Bean
    public fun pendenzHandlerBeanCheck(beanFactory: ListableBeanFactory): SmartInitializingSingleton =
        HandlerBeanCheck(beanFactory)

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = ["pendenz.id-type"], havingValue = "bigint", matchIfMissing = true)
    internal class BigintQueueConfiguration {
        @Bean
        @ConditionalOnMissingBean(TaskTable::class)
        fun pendenzTaskTable(properties: PendenzProperties): TaskTable<Long> =
            TaskTable(IdType.BIGINT, properties.taskTable)

        @Bean
        @ConditionalOnMissingBean(Pendenz::class)
        fun pendenz(
            taskTable: TaskTable<*>,
            connections: ConnectionProvider,
            beanFactory: ListableBeanFactory,
            properties: PendenzProperties,
        ): Pendenz<Long> =
            PendenzQueueFactory(
                beanFactory,
                IdType.BIGINT,
                Long::class.javaObjectType,
                PendenzProperties.IdType.BIGINT,
                properties.schedules,
            ).build(taskTable, connections)

        @Bean
        @ConditionalOnMissingBean(PendenzJava::class)
        fun pendenzJava(pendenz: Pendenz<Long>): PendenzJava<Long> = PendenzJava.wrap(pendenz)
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = ["pendenz.id-type"], havingValue = "uuid")
    internal class UuidQueueConfiguration {
        @Bean
        @ConditionalOnMissingBean(TaskTable::class)
        fun pendenzTaskTable(properties: PendenzProperties): TaskTable<UUID> =
            TaskTable(IdType.UUID, properties.taskTable)

        @Bean
        @ConditionalOnMissingBean(Pendenz::class)
        fun pendenz(
            taskTable: TaskTable<*>,
            connections: ConnectionProvider,
            beanFactory: ListableBeanFactory,
            properties: PendenzProperties,
        ): Pendenz<UUID> =
            PendenzQueueFactory(
                beanFactory,
                IdType.UUID,
                UUID::class.java,
                PendenzProperties.IdType.UUID,
                properties.schedules,
            ).build(taskTable, connections)

        @Bean
        @ConditionalOnMissingBean(PendenzJava::class)
        fun pendenzJava(pendenz: Pendenz<UUID>): PendenzJava<UUID> = PendenzJava.wrap(pendenz)
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBooleanProperty(name = ["pendenz.worker.enabled"], matchIfMissing = true)
    internal class WorkerConfiguration {
        // No back-off: the worker is switched off with pendenz.worker.enabled=false, not replaced
        @Bean
        fun pendenzWorkerLifecycle(
            pendenz: Pendenz<*>,
            properties: PendenzProperties,
            wakeUp: ObjectProvider<WorkerWakeUpStrategy>,
            claimStrategy: ObjectProvider<ClaimStrategy>,
            backgroundJobs: ObjectProvider<WorkerBackgroundJob>,
            environment: Environment,
        ): PendenzWorkerLifecycle {
            val shutdownTimeout = properties.worker.shutdownTimeout
            val phase =
                Binder
                    .get(environment)
                    .bind(SHUTDOWN_PHASE_PROPERTY, Duration::class.java)
                    .orElse(DEFAULT_SHUTDOWN_PHASE)
            check(shutdownTimeout < phase) {
                "pendenz.worker.shutdown-timeout ($shutdownTimeout) must be below $SHUTDOWN_PHASE_PROPERTY ($phase), " +
                    "or Spring stops waiting before the worker has released the tasks it cancelled"
            }
            val options =
                properties.worker.toOptions(
                    wakeUp.getIfAvailable { WorkerWakeUpStrategy.POLLING },
                    claimStrategy.getIfAvailable { FairClaimStrategy() },
                )
            return PendenzWorkerLifecycle(pendenz, options, backgroundJobs.orderedStream().toList())
        }

        private companion object {
            const val SHUTDOWN_PHASE_PROPERTY = "spring.lifecycle.timeout-per-shutdown-phase"
            val DEFAULT_SHUTDOWN_PHASE: Duration = Duration.ofSeconds(30)
        }
    }

    public companion object {
        /**
         * The lifecycle phase the worker stops in: before the web server's
         * graceful shutdown (`DEFAULT_PHASE - 1024`), long before the data
         * source. A bean of the application that must stop after the worker
         * takes a lower phase.
         */
        public const val WORKER_PHASE: Int = SmartLifecycle.DEFAULT_PHASE - 512

        /** The transaction manager named by `pendenz.transaction-manager`, or the application's only one. */
        internal fun findTransactionManager(
            beanFactory: ListableBeanFactory,
            name: String?,
        ): PlatformTransactionManager =
            if (name != null) {
                beanFactory.getBean(name, PlatformTransactionManager::class.java)
            } else {
                checkNotNull(beanFactory.getBeanProvider(PlatformTransactionManager::class.java).getIfUnique()) {
                    val found = beanFactory.getBeanNamesForType(PlatformTransactionManager::class.java).toList()
                    "Pendenz needs one PlatformTransactionManager to join, found $found; " +
                        "name one with pendenz.transaction-manager"
                }
            }

        /** Fails on Spring Boot 3, whose Kotlin and kotlinx versions lie below Pendenz' floor (ADR 0024). */
        internal fun requireBoot4(version: String?) {
            val major = version?.substringBefore('.')?.toIntOrNull() ?: return
            check(major >= BOOT_MAJOR) {
                "pendenz-spring-boot-starter needs Spring Boot 4, found $version; Spring Boot 3 pins Kotlin " +
                    "and kotlinx versions below the ones Pendenz is built against (ADR 0024)"
            }
        }

        private const val BOOT_MAJOR = 4
    }
}
