package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.spring.boot.testing.Billing.Invoice
import io.github.pendenzlib.spring.boot.testing.Billing.SEND_INVOICE_TYPE
import io.github.pendenzlib.spring.boot.testing.application
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.SilencingProxy
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Duration
import java.time.Instant

/** The refresh of the backlog gauges beside the worker, on a connection that goes silent (ADR 0084). */
class BacklogMetricsEndToEndTest {
    @Configuration(proxyBeanMethods = false)
    class Registry {
        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()

        @Bean
        fun sendInvoice(): TaskRegistration<Long> = TaskRegistration.of(SEND_INVOICE_TYPE) { _, _ -> }
    }

    private lateinit var table: TaskTable<Long>
    private lateinit var proxy: SilencingProxy
    private lateinit var proxiedUrl: String

    @BeforeEach
    fun startProxy() {
        table = db.createTable("backlog")
        val address = checkNotNull(Regex("//([^:/]+):(\\d+)/").find(db.jdbcUrl)).groupValues
        proxy = SilencingProxy(address[1], address[2].toInt())
        proxiedUrl = db.jdbcUrl.replace("//${address[1]}:${address[2]}/", "//localhost:${proxy.localPort}/")
    }

    @AfterEach
    fun closeProxy() = proxy.close()

    @Test
    fun `backlog refresh - its connection goes silent - the gauge counts a task enqueued afterwards`() {
        // Arrange: one connection, which only the refresh uses after the worker's first poll
        val application =
            Pendenz.create(table) {
                dataSource(db.dataSource)
                register(SEND_INVOICE_TYPE) { _, _ -> }
            }
        enqueueForTomorrow(application)
        application(db, table.name)
            .withUserConfiguration(Registry::class.java)
            .withPropertyValues(
                "spring.datasource.url=$proxiedUrl",
                "spring.datasource.hikari.maximum-pool-size=1",
                "pendenz.metrics.backlog-interval=50ms",
                "pendenz.worker.poll-interval=1h",
                "pendenz.worker.transaction-timeout=300ms",
            ).run { context ->
                val registry = context.getBean(MeterRegistry::class.java)
                // The worker's own transactions have a limit and would free the connection for the refresh
                awaitFirstPoll(context)
                enqueueForTomorrow(application)
                awaitBacklog(registry, 2.0)

                // Act
                proxy.silenceConnections()
                enqueueForTomorrow(application)

                awaitBacklog(registry, 3.0)
            }
    }

    private fun enqueueForTomorrow(application: Pendenz<Long>) =
        runBlocking<Unit> {
            application.enqueue(
                SEND_INVOICE_TYPE,
                Invoice("2026-0109"),
            ) { runAt(Instant.now().plus(Duration.ofDays(1))) }
        }

    private fun awaitFirstPoll(context: ApplicationContext) =
        await atMost Duration.ofSeconds(10) untilAsserted {
            val states = context.getBean(Pendenz::class.java).getWorkerStates()
            assertThat(states.single().lastPollSucceededAt).isNotNull()
        }

    private fun awaitBacklog(
        registry: MeterRegistry,
        count: Double,
    ) = await atMost Duration.ofSeconds(10) untilAsserted {
        assertThat(registry.find("pendenz.tasks.backlog").gauge()?.value()).isEqualTo(count)
    }

    private companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
