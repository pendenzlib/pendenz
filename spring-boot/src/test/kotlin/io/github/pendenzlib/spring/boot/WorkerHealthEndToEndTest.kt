package io.github.pendenzlib.spring.boot

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.pendenzlib.NoRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerOptions
import io.github.pendenzlib.WorkerWakeUpStrategy
import io.github.pendenzlib.claim.ClaimContext
import io.github.pendenzlib.claim.ClaimRequest
import io.github.pendenzlib.claim.ClaimStrategy
import io.github.pendenzlib.claim.FairClaimStrategy
import io.github.pendenzlib.cycle.CycleRecurrence
import io.github.pendenzlib.cycle.CycleTaskDefinition
import io.github.pendenzlib.listener.TaskListener
import io.github.pendenzlib.resource.TaskResourceAssignment
import io.github.pendenzlib.schema.CycleRecurrenceTable
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.spring.boot.testing.Billing.Invoice
import io.github.pendenzlib.spring.boot.testing.application
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.testing.PostgresDatabase
import io.github.pendenzlib.testing.awaitStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint
import org.springframework.boot.health.actuate.endpoint.IndicatedHealthDescriptor
import org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration
import org.springframework.boot.health.autoconfigure.contributor.HealthContributorAutoConfiguration
import org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration
import org.springframework.boot.health.contributor.Health
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.boot.health.contributor.Status
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.time.Duration
import java.time.Instant

/** The component `pendenz` of Boot's health endpoint (ADR 0079), and the log of a worker that ended by itself. */
class WorkerHealthEndToEndTest {
    private lateinit var table: TaskTable<Long>
    private lateinit var limits: String
    private lateinit var app: ApplicationContextRunner
    private val logger = LoggerFactory.getLogger(PendenzWorkerLifecycle::class.java) as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun createTables() {
        table = db.createTable("health")
        limits = db.uniqueName("health_limit")
        db.sql(PostgresDdlGenerator.createResourceLimitTable(ResourceLimitTable(limits)))
        app =
            application(db, table.name)
                .withConfiguration(
                    AutoConfigurations.of(
                        HealthContributorAutoConfiguration::class.java,
                        HealthContributorRegistryAutoConfiguration::class.java,
                        HealthEndpointAutoConfiguration::class.java,
                    ),
                ).withUserConfiguration(MailQueue::class.java)
                .withPropertyValues("test.limits=$limits", "pendenz.health.poll-tolerance=200ms")
        appender.start()
        logger.addAppender(appender)
    }

    @AfterEach
    fun leaveTheLog() {
        logger.detachAppender(appender)
    }

    private fun ApplicationContext.health(): IndicatedHealthDescriptor =
        getBean(HealthEndpoint::class.java).healthForPath("pendenz") as IndicatedHealthDescriptor

    private fun awaitHealth(
        context: ApplicationContext,
        status: Status,
        reason: String? = null,
    ) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            val health = context.health()
            assertThat(health.status).isEqualTo(status)
            assertThat(health.details["reason"]).isEqualTo(reason)
        }
    }

    /** The first poll has succeeded and none is open. */
    private fun awaitSuccessfulPoll(context: ApplicationContext) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            assertThat(context.health().status).isEqualTo(Status.UP)
            assertThat(context.health().details).containsKey("lastPollSucceededAt")
        }
    }

    private fun awaitOpenPoll(
        context: ApplicationContext,
        atLeast: Duration,
    ) {
        await atMost Duration.ofSeconds(10) untilAsserted {
            val states = context.getBean(Pendenz::class.java).getWorkerStates()
            assertThat(states.single().openPollDuration).isGreaterThan(atLeast)
        }
    }

    private fun renameLimits(
        from: String,
        to: String,
    ) = db.sql("ALTER TABLE $from RENAME TO $to")

    private fun refuseInserts() {
        db.sql(
            "CREATE FUNCTION ${limits}_refuse() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION ''limits are closed''; END'",
        )
        db.sql(
            "CREATE TRIGGER refuse BEFORE INSERT ON $limits FOR EACH ROW EXECUTE FUNCTION ${limits}_refuse()",
        )
    }

    private fun allowInserts() = db.sql("DROP TRIGGER refuse ON $limits")

    @Nested
    inner class RunningWorker {
        @Test
        fun `health - worker polls - UP with its id and its last poll`() {
            // Act
            app.withPropertyValues("test.worker-id=billing-1").run { context ->
                // Assert
                awaitSuccessfulPoll(context)
                assertThat(context.health().details).containsEntry("worker", "billing-1").doesNotContainKey("reason")
                assertThat(context.getBean(HealthEndpoint::class.java).health().status).isEqualTo(Status.UP)
            }
        }

        @Test
        fun `health - a task FAILED and another waits for its run time - UP`() {
            app.run { context ->
                // Arrange
                val pendenz = context.queue()

                // Act
                val failed = runBlocking { pendenz.enqueue(MAIL_TYPE, Invoice("unknown-address")) }
                runBlocking { pendenz.enqueue(MAIL_TYPE, Invoice("2026-0101")) { runAt = TOMORROW } }

                // Assert
                awaitStatus(pendenz, failed, TaskStatus.FAILED)
                awaitSuccessfulPoll(context)
            }
        }
    }

    @Nested
    inner class FailingPolls {
        @Test
        fun `health - the limit table is renamed and renamed back - DOWN without the message, then UP`() {
            app.run { context ->
                // Arrange
                awaitSuccessfulPoll(context)

                // Act
                renameLimits(limits, "${limits}_away")

                // Assert
                awaitHealth(context, Status.DOWN, "no successful poll")
                assertThat(context.health().details.toString()).doesNotContain(limits)
                assertThat(context.getBean(HealthEndpoint::class.java).health().status).isEqualTo(Status.DOWN)
                renameLimits("${limits}_away", limits)
                awaitSuccessfulPoll(context)
            }
        }

        @Test
        fun `health - another session locks the limit table - DOWN while it holds the lock`() {
            app.run { context ->
                // Arrange
                awaitSuccessfulPoll(context)

                db.dataSource.connection.use { session ->
                    session.autoCommit = false

                    // Act
                    session.createStatement().use { it.execute("LOCK TABLE $limits IN ACCESS EXCLUSIVE MODE") }

                    // Assert
                    awaitHealth(context, Status.DOWN, "no successful poll")
                    session.rollback()
                }
                awaitSuccessfulPoll(context)
            }
        }

        @Test
        fun `health - polls fail for less than the tolerance - UP`() {
            app.withPropertyValues("pendenz.health.poll-tolerance=1h").run { context ->
                // Arrange
                awaitSuccessfulPoll(context)

                // Act
                renameLimits(limits, "${limits}_away")

                // Assert
                awaitOpenPoll(context, atLeast = Duration.ofMillis(500))
                assertThat(context.health().status).isEqualTo(Status.UP)
            }
        }

        @Test
        fun `health - one poll failed and the interval is longer than the tolerance - UP`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.poll-interval=1h")

            // Act
            app.withUserConfiguration(FailingPoll::class.java).run { context ->
                // Assert
                awaitOpenPoll(context, atLeast = Duration.ofMillis(500))
                assertThat(context.health().status).isEqualTo(Status.UP)
            }
        }

        @Test
        fun `health - the polls of a second worker of the queue fail - DOWN with the details of that one`() {
            app.run { context ->
                // Arrange
                awaitSuccessfulPoll(context)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

                // Act
                context.queue().startWorker(scope, WorkerOptions(claimStrategy = FailingClaimStrategy()))

                // Assert
                awaitHealth(context, Status.DOWN, "no successful poll")
                assertThat(context.health().details).doesNotContainKey("lastPollSucceededAt")
                scope.cancel()
            }
        }
    }

    @Nested
    inner class FailingStart {
        @Test
        fun `health - the insert of a declared limit is refused, then allowed - DOWN, then UP without a restart`() {
            // Arrange
            refuseInserts()

            // Act
            app.run { context ->
                // Assert
                awaitHealth(context, Status.DOWN, "no successful poll")
                assertThat(context.health().details.toString()).doesNotContain("limits are closed")
                allowInserts()
                awaitSuccessfulPoll(context)
                assertThat(appender.list).isEmpty()
            }
        }

        @Test
        fun `health - only the insert of a declared recurrence is refused - UP beyond the tolerance`() {
            // Arrange
            val cycles = db.uniqueName("health_cycle")
            val recurrences = db.uniqueName("health_recurrence")
            db.sql(PostgresDdlGenerator.createCycleTable(CycleTable(cycles)))
            db.sql(PostgresDdlGenerator.createCycleRecurrenceTable(CycleRecurrenceTable(recurrences)))
            db.sql("ALTER TABLE $recurrences ADD CONSTRAINT closed CHECK (task_type = 'none')")

            // Act
            app
                .withUserConfiguration(MailRecurrence::class.java)
                .withPropertyValues("test.cycles=$cycles", "test.recurrences=$recurrences")
                .run { context ->
                    // Assert
                    awaitSuccessfulPoll(context)
                    // A fixed wait, since it shows that the health does not turn after the tolerance of 200 ms
                    Thread.sleep(1_000)
                    assertThat(context.health().status).isEqualTo(Status.UP)
                    assertThat(db.count("SELECT count(*) FROM $recurrences")).isZero()
                }
        }
    }

    @Nested
    inner class EndedWorker {
        @Test
        fun `health - a poll throws an error - DOWN, and one entry at ERROR`() {
            app.withUserConfiguration(ErrorInPoll::class.java).run { context ->
                awaitHealth(context, Status.DOWN, "worker ended")
                val logged = appender.list.toList().single()
                assertThat(logged.level).isEqualTo(Level.ERROR)
                assertThat(logged.throwableProxy.message).contains("com/example/Weights")
            }
        }

        @Test
        fun `health - context started again after the worker had ended - UP`() {
            app.withUserConfiguration(ErrorInPoll::class.java).run { context ->
                // Arrange
                awaitHealth(context, Status.DOWN, "worker ended")
                context.getBean(ClaimStrategyWithoutItsLibrary::class.java).isLost = false

                // Act
                context.stop()
                context.start()

                // Assert
                awaitSuccessfulPoll(context)
            }
        }
    }

    @Nested
    inner class CoroutinesInsideTheWorker {
        @Test
        fun `log - a coroutine of the wake-up strategy fails - its exception at ERROR, and the health stays UP`() {
            app.withUserConfiguration(FailingCoroutine::class.java).run { context ->
                await atMost Duration.ofSeconds(10) untilAsserted {
                    val logged = appender.list.toList()
                    assertThat(logged).isNotEmpty().allMatch { it.level == Level.ERROR }
                    assertThat(logged.first().throwableProxy.message).isEqualTo("the broker is gone")
                }
                assertThat(context.health().status).isEqualTo(Status.UP)
            }
        }
    }

    @Nested
    inner class ContextLifecycle {
        @Test
        fun `health - read before the worker's phase - UNKNOWN`() {
            app.withUserConfiguration(EarlyHealthReader::class.java).run { context ->
                val early = context.getBean(EarlyReader::class.java).health

                assertThat(early!!.status).isEqualTo(Status.UNKNOWN)
                assertThat(early.details).containsEntry("reason", "not started")
            }
        }

        @Test
        fun `health - context stopped - UNKNOWN and nothing logged`() {
            app.run { context ->
                // Arrange
                awaitSuccessfulPoll(context)

                // Act
                context.stop()

                // Assert
                awaitHealth(context, Status.UNKNOWN, "stopped")
                assertThat(appender.list).isEmpty()
            }
        }
    }

    @Nested
    inner class Presence {
        @Test
        fun `health bean - worker disabled - none`() {
            app.withPropertyValues("pendenz.worker.enabled=false").run { context ->
                assertThat(context).hasNotFailed().doesNotHaveBean("pendenzHealthIndicator")
            }
        }

        @Test
        fun `health bean - switched off with the key of Boot - none`() {
            app.withPropertyValues("management.health.pendenz.enabled=false").run { context ->
                assertThat(context).hasNotFailed().doesNotHaveBean("pendenzHealthIndicator")
            }
        }

        @Test
        fun `health bean - spring-boot-health not on the classpath - none, and the worker runs`() {
            // Arrange
            val app =
                application(db, table.name)
                    .withUserConfiguration(MailQueue::class.java)
                    .withPropertyValues("test.limits=$limits")
                    .withClassLoader(FilteredClassLoader("org.springframework.boot.health"))

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasNotFailed().doesNotHaveBean("pendenzHealthIndicator")
                val id = runBlocking { context.queue().enqueue(MAIL_TYPE, Invoice("2026-0101")) }
                awaitStatus(context.queue(), id, TaskStatus.SUCCEEDED)
            }
        }

        @Test
        fun `health bean - a listener of the queue needs the health endpoint - the context starts, UP`() {
            app.withUserConfiguration(HealthReportingListener::class.java).run { context ->
                assertThat(context).hasNotFailed()
                awaitSuccessfulPoll(context)
            }
        }

        @Test
        fun `health group - names the component, worker disabled and Boot's check of the group off - context starts`() {
            // Arrange
            val app =
                app.withPropertyValues(
                    "pendenz.worker.enabled=false",
                    "management.endpoint.health.group.worker.include=pendenz",
                )

            // Act
            app.withPropertyValues("management.endpoint.health.validate-group-membership=false").run { context ->
                // Assert
                assertThat(context).hasNotFailed()
            }
        }

        @Test
        fun `health bean - the application defines one of that name - it is used`() {
            app.withUserConfiguration(OwnIndicator::class.java).run { context ->
                assertThat(context.health().status).isEqualTo(Status.OUT_OF_SERVICE)
            }
        }

        @Test
        fun `poll tolerance - zero - startup fails naming the property`() {
            app.withPropertyValues("pendenz.health.poll-tolerance=0s").run { context ->
                assertThat(context).hasFailed()
                assertThat(context.startupFailure).rootCause().hasMessageContaining("pendenz.health.poll-tolerance")
            }
        }
    }

    @Suppress("UNCHECKED_CAST") // the type argument of the bean is that of the default id type
    private fun ApplicationContext.queue(): Pendenz<Long> = getBean(Pendenz::class.java) as Pendenz<Long>

    /** A queue whose mails share a limit declared in code, and whose handler refuses an unknown address. */
    @Configuration(proxyBeanMethods = false)
    class MailQueue {
        @Bean
        fun limits(environment: Environment): PendenzCustomizer<Long> =
            PendenzCustomizer { builder ->
                builder.enableResourceLimits(ResourceLimitTable(environment.getRequiredProperty("test.limits")))
                environment.getProperty("test.worker-id")?.let { builder.workerId(it) }
            }

        @Bean
        fun mails(): TaskRegistration<Long> =
            TaskRegistration.of(
                MAIL_TYPE,
                TaskHandler { _, invoice -> check(invoice.number != "unknown-address") { "no such address" } },
            )
    }

    /** The mails also go out every night, declared on the builder. */
    @Configuration(proxyBeanMethods = false)
    class MailRecurrence {
        @Bean
        fun recurrence(environment: Environment): PendenzCustomizer<Long> =
            PendenzCustomizer { builder ->
                builder.enableCycles(CycleTable(environment.getRequiredProperty("test.cycles")))
                builder.enableRecurringCycles(
                    CycleRecurrenceTable(environment.getRequiredProperty("test.recurrences")),
                )
                builder.cycleSource(MAIL_TYPE) { CycleTaskDefinition.of(listOf(Invoice("2026-0101"))) }
                builder.cycleRecurrence(MAIL_TYPE, CycleRecurrence.cron("0 3 * * *"))
            }
    }

    /** Its claims fail, as those against a table without a privilege would. */
    private class FailingClaimStrategy : ClaimStrategy {
        override fun <ID : Any> claim(
            claimContext: ClaimContext<ID>,
            request: ClaimRequest,
        ): List<ClaimedTask<ID>> = error("permission denied")
    }

    @Configuration(proxyBeanMethods = false)
    class FailingPoll {
        @Bean
        fun claimStrategy(): ClaimStrategy = FailingClaimStrategy()
    }

    /** Ends the worker, which outlives every exception and no error, while it [isLost]. */
    class ClaimStrategyWithoutItsLibrary : ClaimStrategy {
        @Volatile
        var isLost = true

        override fun <ID : Any> claim(
            claimContext: ClaimContext<ID>,
            request: ClaimRequest,
        ): List<ClaimedTask<ID>> {
            if (isLost) throw NoClassDefFoundError("com/example/Weights")
            return FairClaimStrategy().claim(claimContext, request)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class ErrorInPoll {
        @Bean
        fun claimStrategy(): ClaimStrategyWithoutItsLibrary = ClaimStrategyWithoutItsLibrary()
    }

    /** Starts a coroutine beside the wait, supervised, and that coroutine throws. */
    private class WakeUpStrategyWithAFailingCoroutine : WorkerWakeUpStrategy {
        override suspend fun await(
            taskTypes: Set<String>,
            atMost: Duration,
        ) {
            supervisorScope { launch { error("the broker is gone") } }
            WorkerWakeUpStrategy.POLLING.await(taskTypes, atMost)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class FailingCoroutine {
        @Bean
        fun wakeUpStrategy(): WorkerWakeUpStrategy = WakeUpStrategyWithAFailingCoroutine()
    }

    /** Would report the health of the application with every failed task. */
    class HealthReporter(
        @Suppress("unused") private val endpoint: HealthEndpoint, // the dependency is what the test needs
    ) : TaskListener<Long>

    @Configuration(proxyBeanMethods = false)
    class HealthReportingListener {
        @Bean
        fun healthReporter(endpoint: HealthEndpoint): TaskListener<Long> = HealthReporter(endpoint)
    }

    @Configuration(proxyBeanMethods = false)
    class OwnIndicator {
        @Bean
        fun pendenzHealthIndicator(): HealthIndicator = HealthIndicator { Health.outOfService().build() }
    }

    /** Reads the health where the web server starts: before the worker. */
    class EarlyReader(
        private val context: ApplicationContext,
    ) : SmartLifecycle {
        var health: IndicatedHealthDescriptor? = null

        override fun start() {
            health = context.getBean(HealthEndpoint::class.java).healthForPath("pendenz") as IndicatedHealthDescriptor
        }

        override fun stop() = Unit

        override fun isRunning(): Boolean = health != null

        override fun getPhase(): Int = PendenzAutoConfiguration.WORKER_PHASE - 1
    }

    @Configuration(proxyBeanMethods = false)
    class EarlyHealthReader {
        @Bean
        fun earlyReader(context: ApplicationContext): EarlyReader = EarlyReader(context)
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        val MAIL_TYPE: TaskType<Invoice> =
            TaskType.withJsonPayload<Invoice>(
                "send-mail",
                retryPolicy = NoRetryPolicy,
                resource = TaskResourceAssignment.fixed("mail-server", maxRunning = 2),
            )
        val TOMORROW: Instant = Instant.now().plus(Duration.ofDays(1))
    }
}
