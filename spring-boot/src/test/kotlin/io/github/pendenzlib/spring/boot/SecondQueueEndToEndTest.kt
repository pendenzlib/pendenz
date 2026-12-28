package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.connection.ConnectionProvider
import io.github.pendenzlib.javaapi.PendenzJava
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.spring.boot.testing.Billing.Invoice
import io.github.pendenzlib.spring.boot.testing.Billing.SEND_INVOICE_TYPE
import io.github.pendenzlib.spring.boot.testing.Billing.SEND_REMINDER_TYPE
import io.github.pendenzlib.spring.boot.testing.MailService
import io.github.pendenzlib.testing.PostgresDatabase
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import kotlin.reflect.KClass

/**
 * A Spring Boot application that runs one task type and only enqueues another, through a second queue on the
 * same table. The starter configures the first queue; how the second is declared decides whether it still does.
 */
class SecondQueueEndToEndTest {
    private lateinit var table: TaskTable<Long>

    @BeforeEach
    fun createTable() {
        table = db.createTable("second_queue")
    }

    @Test
    fun `second queue - bean of another type - the worker runs its own type and leaves the other PENDING`() {
        start(HolderConfiguration::class).use { context ->
            // Arrange
            val enqueueOnly = context.getBean(EnqueueOnlyQueue::class.java).queue

            // Act
            val reminder = enqueueOnly.enqueue(SEND_REMINDER_TYPE, Invoice("2026-0301"))
            context.getFacade().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0302"))

            // Assert
            awaitSent(context, "2026-0302")
            assertThat(enqueueOnly.find(reminder).orElseThrow().status).isEqualTo(TaskStatus.PENDING)
        }
    }

    @Test
    fun `second queue - Spring transaction over both queues rolls back - stores neither task`() {
        start(HolderConfiguration::class).use { context ->
            // Arrange
            val transaction = TransactionTemplate(context.getBean(PlatformTransactionManager::class.java))

            // Act
            transaction.executeWithoutResult {
                context.getFacade().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0303"))
                context.getBean(EnqueueOnlyQueue::class.java).queue.enqueue(SEND_REMINDER_TYPE, Invoice("2026-0303"))
                it.setRollbackOnly()
            }

            // Assert
            assertThat(db.count("SELECT count(*) FROM ${table.name}")).isZero()
        }
    }

    @Test
    fun `second queue - bean that is no default candidate - the starter still configures its queue`() {
        start(NoDefaultCandidateConfiguration::class).use { context ->
            // Arrange
            val enqueueOnly = context.getQueue("enqueueOnly")

            // Act
            val reminder = enqueueOnly.enqueue(SEND_REMINDER_TYPE, Invoice("2026-0304"))
            context.getFacade().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0305"))

            // Assert
            awaitSent(context, "2026-0305")
            assertThat(enqueueOnly.find(reminder).orElseThrow().status).isEqualTo(TaskStatus.PENDING)
        }
    }

    @Test
    fun `second queue - PendenzJava that is no default candidate - injected by its qualifier beside the starter's`() {
        start(NoDefaultCandidateFacadeConfiguration::class).use { context ->
            // Arrange
            val enqueueOnly = context.getBean(EnqueueOnlyQueue::class.java).queue

            // Act
            val reminder = enqueueOnly.enqueue(SEND_REMINDER_TYPE, Invoice("2026-0310"))
            context.getFacade().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0311"))

            // Assert
            awaitSent(context, "2026-0311")
            assertThat(enqueueOnly.find(reminder).orElseThrow().status).isEqualTo(TaskStatus.PENDING)
        }
    }

    @Test
    fun `second queue - bean of type Pendenz - replaces the starter's queue and its tasks fail at the worker`() {
        start(PendenzBeanConfiguration::class).use { context ->
            // Arrange
            val only = context.getFacade()

            // Act
            val reminder = only.enqueue(SEND_REMINDER_TYPE, Invoice("2026-0306"))

            // Assert
            assertThat(context.getBeanNamesForType(Pendenz::class.java)).containsExactly("enqueueOnly")
            assertThatThrownBy { only.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0307")) }
                .hasMessageContaining("'send-invoice' is not registered")
            await atMost Duration.ofSeconds(10) untilAsserted {
                assertThat(only.find(reminder).orElseThrow().lastError).contains("this queue runs no worker")
            }
        }
    }

    @Test
    fun `second queue - bean of type PendenzJava - replaces the starter's facade, its worker goes on`() {
        start(PendenzJavaBeanConfiguration::class).use { context ->
            // Arrange
            val facade = context.getFacade()
            val starterQueue = context.getQueue("pendenz")

            // Act
            starterQueue.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0308"))

            // Assert
            awaitSent(context, "2026-0308")
            assertThatThrownBy { facade.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0309")) }
                .hasMessageContaining("'send-invoice' is not registered")
        }
    }

    private fun start(configuration: KClass<*>): ConfigurableApplicationContext =
        SpringApplicationBuilder(ShopApplication::class.java, configuration.java)
            .web(WebApplicationType.NONE)
            .properties(
                "spring.datasource.url=${db.jdbcUrl}",
                "spring.datasource.username=${db.username}",
                "spring.datasource.password=${db.password}",
                "pendenz.task-table=${table.name}",
                "pendenz.worker.poll-interval=50ms",
            ).run()

    /** The facade an application injects, whichever queue is behind it. */
    @Suppress("UNCHECKED_CAST") // every queue here has bigint ids
    private fun ConfigurableApplicationContext.getFacade(): PendenzJava<Long> =
        getBean(PendenzJava::class.java) as PendenzJava<Long>

    /** The queue of the bean with this name, blocking. */
    @Suppress("UNCHECKED_CAST") // every queue here has bigint ids
    private fun ConfigurableApplicationContext.getQueue(name: String): PendenzJava<Long> =
        PendenzJava.wrap(getBean(name, Pendenz::class.java) as Pendenz<Long>)

    private fun awaitSent(
        context: ConfigurableApplicationContext,
        number: String,
    ) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            assertThat(context.getBean(MailService::class.java).sent).containsExactly(number)
        }
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    class ShopApplication {
        @Bean
        fun mail() = MailService()

        @Bean
        fun sendInvoice(mail: MailService): TaskRegistration<Long> =
            TaskRegistration.of(SEND_INVOICE_TYPE, TaskHandler { _, invoice -> mail.send(invoice) })
    }

    class EnqueueOnlyQueue(
        val queue: PendenzJava<Long>,
    )

    @Configuration(proxyBeanMethods = false)
    class HolderConfiguration {
        @Bean
        fun enqueueOnly(
            table: TaskTable<Long>,
            connections: ConnectionProvider,
        ) = EnqueueOnlyQueue(PendenzJava.wrap(createEnqueueOnly(table, connections)))
    }

    @Configuration(proxyBeanMethods = false)
    class NoDefaultCandidateConfiguration {
        @Bean(defaultCandidate = false)
        @Qualifier("enqueueOnly")
        fun enqueueOnly(
            table: TaskTable<Long>,
            connections: ConnectionProvider,
        ): Pendenz<Long> = createEnqueueOnly(table, connections)
    }

    @Configuration(proxyBeanMethods = false)
    class NoDefaultCandidateFacadeConfiguration {
        @Bean(defaultCandidate = false)
        @Qualifier("enqueueOnly")
        fun enqueueOnly(
            table: TaskTable<Long>,
            connections: ConnectionProvider,
        ): PendenzJava<Long> = PendenzJava.wrap(createEnqueueOnly(table, connections))

        @Bean
        fun holder(
            @Qualifier("enqueueOnly") queue: PendenzJava<Long>,
        ) = EnqueueOnlyQueue(queue)
    }

    @Configuration(proxyBeanMethods = false)
    class PendenzBeanConfiguration {
        @Bean
        fun enqueueOnly(
            table: TaskTable<Long>,
            connections: ConnectionProvider,
        ): Pendenz<Long> = createEnqueueOnly(table, connections)
    }

    @Configuration(proxyBeanMethods = false)
    class PendenzJavaBeanConfiguration {
        @Bean
        fun enqueueOnly(
            table: TaskTable<Long>,
            connections: ConnectionProvider,
        ): PendenzJava<Long> = PendenzJava.wrap(createEnqueueOnly(table, connections))
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        private fun createEnqueueOnly(
            table: TaskTable<Long>,
            connections: ConnectionProvider,
        ): Pendenz<Long> =
            Pendenz.create(table) {
                connectionProvider(connections)
                register(SEND_REMINDER_TYPE) { _, _ -> error("this queue runs no worker") }
            }
    }
}
