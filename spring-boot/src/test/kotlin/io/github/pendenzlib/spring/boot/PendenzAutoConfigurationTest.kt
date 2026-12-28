package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.EnqueueOptions
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.ResultProducingTaskHandler
import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.WorkerWakeUpStrategy
import io.github.pendenzlib.claim.ClaimContext
import io.github.pendenzlib.claim.ClaimRequest
import io.github.pendenzlib.claim.ClaimStrategy
import io.github.pendenzlib.claim.FairClaimStrategy
import io.github.pendenzlib.javaapi.BlockingTaskInterceptor
import io.github.pendenzlib.javaapi.PendenzJava
import io.github.pendenzlib.listener.CallerContextProvider
import io.github.pendenzlib.listener.LastErrorFormatter
import io.github.pendenzlib.listener.TaskInterceptor
import io.github.pendenzlib.micrometer.PendenzMetrics
import io.github.pendenzlib.notify.PostgresNotifyWorkerWakeUpStrategy
import io.github.pendenzlib.schedule.Schedule
import io.github.pendenzlib.schema.CycleTable
import io.github.pendenzlib.schema.IdType
import io.github.pendenzlib.schema.PostgresDdlGenerator
import io.github.pendenzlib.schema.ResourceBlockTable
import io.github.pendenzlib.schema.ResourceLimitTable
import io.github.pendenzlib.schema.ResourceRateTable
import io.github.pendenzlib.schema.ResourceStartTable
import io.github.pendenzlib.schema.TaskTable
import io.github.pendenzlib.spring.boot.testing.Billing.Invoice
import io.github.pendenzlib.spring.boot.testing.Billing.RECEIPT
import io.github.pendenzlib.spring.boot.testing.Billing.Receipt
import io.github.pendenzlib.spring.boot.testing.Billing.SEND_INVOICE_TYPE
import io.github.pendenzlib.spring.boot.testing.Billing.SEND_WITH_RECEIPT_TYPE
import io.github.pendenzlib.spring.boot.testing.MailService
import io.github.pendenzlib.spring.boot.testing.application
import io.github.pendenzlib.store.ClaimedTask
import io.github.pendenzlib.testing.PostgresDatabase
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.delay
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.assertj.core.api.ThrowableAssert.ThrowingCallable
import org.awaitility.kotlin.atMost
import org.awaitility.kotlin.await
import org.awaitility.kotlin.untilAsserted
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.context.assertj.AssertableApplicationContext
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.NestedExceptionUtils
import org.springframework.core.ResolvableType
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

class PendenzAutoConfigurationTest {
    private lateinit var table: TaskTable<Long>
    private lateinit var app: ApplicationContextRunner

    @BeforeEach
    fun createTable() {
        table = db.createTable("boot")
        app = application(db, table.name)
    }

    private fun tasksIn(
        id: Long,
        status: TaskStatus,
    ): Long = db.count("SELECT count(*) FROM ${table.name} WHERE id = $id AND status = '${status.name}'")

    @Nested
    inner class QueueBeans {
        @Test
        fun `queue beans - defaults - a Pendenz and a PendenzJava for bigint ids over the same queue`() {
            // Act
            app.run { context ->
                // Assert
                val bigint = ResolvableType.forClassWithGenerics(Pendenz::class.java, Long::class.javaObjectType)
                assertThat(context).hasNotFailed()
                assertThat(context.getBeanNamesForType(bigint)).hasSize(1)
                assertThat(context.queue<Long>().asKotlin()).isSameAs(context.getBean(Pendenz::class.java))
            }
        }

        @Test
        fun `queue beans - id type uuid on a uuid table - the queue hands out UUID ids`() {
            // Arrange
            val uuidTable = db.createTable(IdType.UUID, "boot_uuid")

            // Act
            application(db, uuidTable.name)
                .withPropertyValues("pendenz.id-type=uuid")
                .withUserConfiguration(UuidHandler::class.java)
                .run { context ->
                    // Assert
                    val id = context.queue<UUID>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0101"))
                    assertThat(id).isInstanceOf(UUID::class.java)
                }
        }

        @Test
        fun `task table bean - id type other than the id type property - startup fails naming the property`() {
            // Act
            app.withUserConfiguration(UuidTable::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("pendenz.id-type")
            }
        }
    }

    @Nested
    inner class Handlers {
        @Test
        fun `registration bean - handler with an injected dependency - the worker runs the task`() {
            app.withUserConfiguration(MailHandler::class.java).run { context ->
                // Act
                context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0102"))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(context.getBean(MailService::class.java).sent).containsExactly("2026-0102")
                }
            }
        }

        @Test
        fun `registration bean - declared for uuid ids on a bigint queue - startup fails naming the bean`() {
            // Act
            app.withUserConfiguration(UuidHandler::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("uuidInvoice")
            }
        }

        @Test
        fun `customizer bean - registers a type on the builder - the queue accepts that type`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.enabled=false")

            // Act
            app.withUserConfiguration(ReminderCustomizer::class.java).run { context ->
                // Assert
                val id = context.queue<Long>().enqueue(REMINDER_TYPE, "2026-0103")
                assertThat(tasksIn(id, TaskStatus.PENDING)).isOne()
            }
        }
    }

    @Nested
    inner class Interceptors {
        @Test
        fun `interceptor beans - ordered by @Order - run in that order around the handler, lowest outermost`() {
            app.withUserConfiguration(OrderedInterceptors::class.java).run { context ->
                // Act
                context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0120"))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(context.getBean(Calls::class.java).list).containsExactly(
                        "tracing before",
                        "logging before",
                        "handler 2026-0120",
                        "logging after",
                        "tracing after",
                    )
                }
            }
        }

        @Test
        fun `blocking interceptor bean - sets a thread-local - the blocking handler reads it on its thread`() {
            app.withUserConfiguration(TenantInterceptor::class.java).run { context ->
                // Act
                context
                    .queue<Long>()
                    .enqueue(SEND_INVOICE_TYPE, Invoice("2026-0121"), EnqueueOptions(createdBy = "acme"))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(context.getBean(Calls::class.java).list).containsExactly("2026-0121 for acme")
                }
            }
        }

        @Test
        fun `caller context provider bean - enqueue without a creator - the task carries the bean's actor`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.enabled=false")

            app.withUserConfiguration(SignedInUserBean::class.java, MailHandler::class.java).run { context ->
                // Act
                val id = context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0122"))

                // Assert
                assertThat(
                    context
                        .queue<Long>()
                        .find(id)
                        .orElseThrow()
                        .createdBy,
                ).isEqualTo("ada@example.com")
            }
        }

        @Test
        fun `caller context provider beans - two of them - startup fails naming both`() {
            // Act
            app.withUserConfiguration(SignedInUserBean::class.java, SystemUserBean::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("signedInUser", "systemUser")
            }
        }

        @Test
        fun `last error formatter bean - handler throws - last_error holds the bean's text`() {
            app.withUserConfiguration(ClassNameOnlyErrors::class.java, RefusingMailServer::class.java).run { context ->
                // Act
                val id = context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0123"))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        context
                            .queue<Long>()
                            .find(id)
                            .orElseThrow()
                            .lastError,
                    ).isEqualTo("java.lang.IllegalStateException")
                }
            }
        }

        @Test
        fun `last error formatter beans - two of them - startup fails naming both`() {
            // Act
            app.withUserConfiguration(ClassNameOnlyErrors::class.java, MessageOnlyErrors::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("classNameOnly", "messageOnly")
            }
        }
    }

    @Nested
    inner class ResultHandlers {
        @Test
        fun `registration bean - result handler as a lambda - the worker stores its result`() {
            app.withUserConfiguration(ReceiptByLambda::class.java).run { context ->
                // Act
                val id = context.queue<Long>().enqueue(SEND_WITH_RECEIPT_TYPE, Invoice("2026-0109"))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        context
                            .queue<Long>()
                            .find(id)
                            .orElseThrow()
                            .result,
                    ).contains("2026-0109")
                }
            }
        }

        @Test
        fun `registration bean - result handler named by type - the bean runs and its result is stored`() {
            app.withUserConfiguration(ReceiptByType::class.java).run { context ->
                // Act
                val id = context.queue<Long>().enqueue(SEND_WITH_RECEIPT_TYPE, Invoice("2026-0110"))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(
                        context
                            .queue<Long>()
                            .find(id)
                            .orElseThrow()
                            .result,
                    ).contains("2026-0110")
                }
            }
        }
    }

    @Nested
    inner class HandlerBeans {
        @Test
        fun `handler named by type - depends on a bean that injects the queue - the worker runs the task`() {
            app.withUserConfiguration(BookingByType::class.java).run { context ->
                // Act
                context.getBean(Ledger::class.java).pendenz.enqueue(SEND_INVOICE_TYPE, Invoice("2026-0109"))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(context.getBean(Ledger::class.java).booked).containsExactly("2026-0109")
                }
            }
        }

        @Test
        fun `handler named by type - no bean of that type - startup fails naming the type`() {
            // Act
            app.withUserConfiguration(BookingWithoutHandler::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains(BookingHandler::class.java.name, "0 beans")
            }
        }

        @Test
        fun `registration bean - depends on a bean that injects the queue - startup fails explaining the circle`() {
            // Act
            app.withUserConfiguration(BookingByLambda::class.java).run { context ->
                // Assert
                val cycle =
                    generateSequence(
                        context.startupFailure,
                    ) { it.cause }.filterIsInstance<CircularQueueDependencyException>()
                assertThat(cycle.firstOrNull()?.message).contains("'booking'", "TaskRegistration.of(type, MyHandler")
            }
        }

        @Test
        fun `caller context provider bean - depends on a bean injecting the queue - startup fails explaining it`() {
            // Act
            app.withUserConfiguration(DefaultsByLedger::class.java).run { context ->
                // Assert
                val cycle =
                    generateSequence(
                        context.startupFailure,
                    ) { it.cause }.filterIsInstance<CircularQueueDependencyException>()
                assertThat(cycle.firstOrNull()?.message)
                    .contains("CallerContextProvider bean 'ledgerDefaults'", "@Lazy")
            }
        }

        @Test
        fun `failure analysis - circle through the queue - names the registration and the ways out`() {
            app.withUserConfiguration(BookingByLambda::class.java).run { context ->
                // Act
                val analysis = CircularQueueDependencyFailureAnalyzer().analyze(context.startupFailure!!)

                // Assert
                assertThat(analysis?.description).contains("'booking'")
                assertThat(analysis?.action).contains("ObjectProvider", "@Lazy")
            }
        }
    }

    @Nested
    inner class Schedules {
        private val app get() = this@PendenzAutoConfigurationTest.app.withPropertyValues("pendenz.worker.enabled=false")

        @Test
        fun `schedule bean - type registered by a TaskRegistration bean - the queue keeps its next run`() {
            app.withUserConfiguration(MailHandler::class.java, DailyStatementBean::class.java).run { context ->
                // Act
                context.queue<Long>().runPending()

                // Assert
                val state = context.queue<Long>().readSchedules().single()
                assertThat(state.name).isEqualTo("daily-statement")
                assertThat(state.nextRunTime?.atZone(ZoneOffset.UTC)?.toLocalTime()).isEqualTo(LocalTime.of(12, 30))
            }
        }

        @Test
        fun `schedule bean - its type is not registered - startup fails naming the bean`() {
            // Act
            app.withUserConfiguration(DailyStatementBean::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("dailyStatement", "send-invoice")
            }
        }

        @Test
        fun `schedule bean - its name refused by the core - startup fails naming the bean`() {
            // Act
            app.withUserConfiguration(MailHandler::class.java, NameWithSpaceBean::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("statementWithSpace", "'daily statement'")
            }
        }

        @Test
        fun `schedule property - enabled false - the schedule is left off the queue`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.schedules.daily-statement.enabled=false")

            // Act
            app.withUserConfiguration(MailHandler::class.java, DailyStatementBean::class.java).run { context ->
                // Assert
                assertThat(context).hasNotFailed()
                assertThat(context.queue<Long>().readSchedules()).isEmpty()
            }
        }

        @Test
        fun `schedule property - cron with zone - replaces the bean's schedule`() {
            // Arrange
            val app =
                app.withPropertyValues(
                    "pendenz.schedules.daily-statement.cron=15 3 * * *",
                    "pendenz.schedules.daily-statement.zone=UTC",
                )

            app.withUserConfiguration(MailHandler::class.java, DailyStatementBean::class.java).run { context ->
                // Act
                context.queue<Long>().runPending()

                // Assert
                val next =
                    context
                        .queue<Long>()
                        .readSchedules()
                        .single()
                        .nextRunTime
                assertThat(next?.atZone(ZoneOffset.UTC)?.toLocalTime()).isEqualTo(LocalTime.of(3, 15))
            }
        }

        @Test
        fun `schedule property - cron without zone - startup fails naming both properties`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.schedules.daily-statement.cron=15 3 * * *")

            // Act
            app.withUserConfiguration(MailHandler::class.java, DailyStatementBean::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain())
                    .contains("pendenz.schedules.daily-statement.cron", "pendenz.schedules.daily-statement.zone")
            }
        }

        @Test
        fun `schedule property - cron the parser refuses - startup fails naming the property`() {
            // Arrange
            val app =
                app.withPropertyValues(
                    "pendenz.schedules.daily-statement.cron=61 3 * * *",
                    "pendenz.schedules.daily-statement.zone=UTC",
                )

            // Act
            app.withUserConfiguration(MailHandler::class.java, DailyStatementBean::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("pendenz.schedules.daily-statement.cron", "'61 3 * * *'")
            }
        }

        @Test
        fun `schedule property - name without a schedule bean - startup fails naming the property`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.schedules.daily-statment.enabled=false")

            // Act
            app.withUserConfiguration(MailHandler::class.java, DailyStatementBean::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("pendenz.schedules.daily-statment", "daily-statement")
            }
        }

        @Test
        fun `customizer bean - schedules under the name of a schedule bean - startup fails, the bean came first`() {
            // Act
            app
                .withUserConfiguration(
                    MailHandler::class.java,
                    DailyStatementBean::class.java,
                    SameNameCustomizer::class.java,
                ).run { context ->
                    // Assert: the customizer's call is refused, so the schedule bean was already registered
                    assertThat(context).hasFailed()
                    assertThat(context.failure()).isEqualTo("schedule 'daily-statement' is registered twice")
                }
        }
    }

    @Nested
    inner class Transactions {
        @Test
        fun `transaction manager - two and none named - startup fails asking for the property`() {
            // Act
            app.withUserConfiguration(TwoTransactionManagers::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("pendenz.transaction-manager")
            }
        }

        @Test
        fun `transaction manager - two, the one over the queue's data source named - starts`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.transaction-manager=billingTransactions")

            // Act
            app.withUserConfiguration(TwoTransactionManagers::class.java).run { context ->
                // Assert
                assertThat(context).hasNotFailed()
            }
        }

        @Test
        fun `transaction manager - two, the one over another data source named - startup fails, it would not join`() {
            // Arrange: the property decides; the other manager would have started
            val app = app.withPropertyValues("pendenz.transaction-manager=reportingTransactions")

            // Act
            app.withUserConfiguration(TwoTransactionManagers::class.java).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("would not join")
            }
        }
    }

    @Nested
    inner class Worker {
        @Test
        fun `worker - switched off by property - no lifecycle bean, runPending runs the task`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.enabled=false")

            app.withUserConfiguration(MailHandler::class.java).run { context ->
                context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0105"))

                // Act
                val ran = context.queue<Long>().runPending()

                // Assert
                assertThat(context).doesNotHaveBean(PendenzWorkerLifecycle::class.java)
                assertThat(ran).isOne()
            }
        }

        @Test
        fun `worker - started context - stops in WORKER_PHASE, before the web server's graceful shutdown`() {
            app.run { context ->
                // Act
                val phase = context.getBean(PendenzWorkerLifecycle::class.java).phase

                // Assert: a higher phase stops earlier
                assertThat(phase).isEqualTo(PendenzAutoConfiguration.WORKER_PHASE)
                assertThat(phase).isGreaterThan(SmartLifecycle.DEFAULT_PHASE - 1024)
            }
        }

        @Test
        fun `worker - ClaimStrategy bean - the worker claims with it`() {
            app.withUserConfiguration(MailHandler::class.java, CountedClaims::class.java).run { context ->
                // Act
                context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0111"))

                // Assert
                await atMost Duration.ofSeconds(10) untilAsserted {
                    assertThat(context.getBean(CountingClaim::class.java).claimed.get()).isOne()
                }
            }
        }

        @Test
        fun `worker - shutdown timeout not below Spring's shutdown phase - startup fails naming both`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.shutdown-timeout=30s")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains(
                    "pendenz.worker.shutdown-timeout",
                    "spring.lifecycle.timeout-per-shutdown-phase",
                )
            }
        }

        @Test
        fun `worker - refused write retry above half the lock timeout - startup fails naming the bound value`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.refused-write-retry-period=31s")

            // Act
            app.run { context ->
                // Assert: the lock timeout is left at its 60 seconds
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("refusedWriteRetryPeriod", "PT31S")
            }
        }

        @Test
        fun `worker - transaction timeout above half the lock timeout - startup fails naming the bound value`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.transaction-timeout=31s")

            // Act
            app.run { context ->
                // Assert: the lock timeout is left at its 60 seconds
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("transactionTimeout", "PT31S")
            }
        }

        @Test
        fun `worker - clock tolerance below zero - startup fails naming the option`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.clock-tolerance=-1s")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("clockTolerance")
            }
        }

        @Test
        fun `worker - cycle interval below zero - startup fails naming the option`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.cycle-interval=-1s")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("cycleInterval")
            }
        }

        @Test
        fun `worker - failure log interval above a day - startup fails naming the option`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.failure-log-interval=25h")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("failureLogInterval")
            }
        }

        @Test
        fun `worker - promotion batch size of zero - startup fails naming the bound value`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.promotion-batch-size=0")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("promotionBatchSize", "was 0")
            }
        }

        @Test
        fun `worker - context closes while a handler runs - the handler finishes and the task succeeds`() {
            // Arrange
            var id = 0L

            app.withUserConfiguration(SlowHandler::class.java).run { context ->
                id = context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0106"))
                assertThat(context.getBean(CountDownLatch::class.java).await(10, TimeUnit.SECONDS)).isTrue()

                // Act
                context.close()
            }

            // Assert
            assertThat(tasksIn(id, TaskStatus.SUCCEEDED)).isOne()
        }
    }

    @Nested
    inner class SchemaCheck {
        @Test
        fun `schema check - table missing - startup fails naming the table`() {
            // Act
            application(db, "invoice_task_missing").run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("invoice_task_missing")
            }
        }

        @Test
        fun `schema check - table under the key of an earlier version - startup fails naming the default table`() {
            // Arrange
            val app = application(db, table.name, tableKey = "pendenz.table")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("pendenz_task")
            }
        }

        @Test
        fun `schema check - column missing - startup fails naming the column`() {
            // Arrange
            db.sql("ALTER TABLE ${table.name} DROP COLUMN preview")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains("preview")
            }
        }

        @Test
        fun `schema check - table named in mixed case, as the core quotes it - finds it and starts`() {
            // Arrange
            val mixed = TaskTable(name = "Invoice_Task_${db.uniqueSuffix()}")
            db.sql(PostgresDdlGenerator.createTable(mixed))

            // Act
            application(db, mixed.name).withPropertyValues("pendenz.worker.enabled=false").run { context ->
                // Assert
                assertThat(context).hasNotFailed()
            }
        }

        @ParameterizedTest
        @CsvSource("cycle, createCycleTable", "limit, createResourceLimitTable", "block, createResourceBlockTable")
        fun `schema check - optional table turned on but missing - startup fails naming it and its DDL`(
            kind: String,
            ddl: String,
        ) {
            // Arrange
            val missing = db.uniqueName("${kind}_missing")

            // Act
            optionalTables(kind to missing).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains(missing, "PostgresDdlGenerator.$ddl")
            }
        }

        @Test
        fun `schema check - every optional table created - starts`() {
            // Arrange
            val cycles = CycleTable(IdType.BIGINT, db.uniqueName("cycle"))
            val limits = ResourceLimitTable(db.uniqueName("limit"))
            val blocks = ResourceBlockTable(db.uniqueName("block"))
            val rates = ResourceRateTable(db.uniqueName("rate"))
            val starts = ResourceStartTable(db.uniqueName("start"))
            db.sql(PostgresDdlGenerator.createCycleTable(cycles))
            db.sql(PostgresDdlGenerator.createResourceLimitTable(limits))
            db.sql(PostgresDdlGenerator.createResourceBlockTable(blocks))
            db.sql(PostgresDdlGenerator.createResourceRateTable(rates))
            db.sql(PostgresDdlGenerator.createResourceStartTable(starts))
            val app =
                optionalTables(
                    "cycle" to cycles.name,
                    "limit" to limits.name,
                    "block" to blocks.name,
                    "rate" to rates.name,
                    "start" to starts.name,
                )

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasNotFailed()
            }
        }

        @ParameterizedTest
        @CsvSource("rate, createResourceRateTable", "start, createResourceStartTable")
        fun `schema check - rates turned on, one of their tables missing - startup fails naming it and its DDL`(
            missingKind: String,
            ddl: String,
        ) {
            // Arrange
            val limits = ResourceLimitTable(db.uniqueName("limit"))
            val rates = ResourceRateTable(db.uniqueName("rate"))
            val starts = ResourceStartTable(db.uniqueName("start"))
            db.sql(PostgresDdlGenerator.createResourceLimitTable(limits))
            if (missingKind != "rate") db.sql(PostgresDdlGenerator.createResourceRateTable(rates))
            if (missingKind != "start") db.sql(PostgresDdlGenerator.createResourceStartTable(starts))
            val missing = if (missingKind == "rate") rates.name else starts.name

            // Act
            optionalTables("limit" to limits.name, "rate" to rates.name, "start" to starts.name).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains(missing, "PostgresDdlGenerator.$ddl")
            }
        }

        @Test
        fun `schema check - block table without a mapped column - startup fails naming the column`() {
            // Arrange
            val blocks = ResourceBlockTable(db.uniqueName("block"))
            db.sql(PostgresDdlGenerator.createResourceBlockTable(blocks))
            db.sql("ALTER TABLE ${blocks.name} DROP COLUMN blocked_at")

            // Act
            optionalTables("block" to blocks.name).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains(blocks.name, "blocked_at")
            }
        }

        @Test
        fun `schema check - switched off, block table missing - starts`() {
            // Arrange
            val app = optionalTables("block" to db.uniqueName("block_missing"))

            // Act
            app.withPropertyValues("pendenz.schema-check=false").run { context ->
                // Assert
                assertThat(context).hasNotFailed()
            }
        }

        @Test
        fun `schema check - status too narrow for SCHEDULED - startup fails naming the column`() {
            // Arrange
            db.sql("ALTER TABLE ${table.name} ALTER COLUMN status TYPE varchar(8)")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains(table.name, "status", "SCHEDULED")
            }
        }

        @Test
        fun `schema check - switched off, status too narrow - starts`() {
            // Arrange
            db.sql("ALTER TABLE ${table.name} ALTER COLUMN status TYPE varchar(8)")
            val app = app.withPropertyValues("pendenz.schema-check=false", "pendenz.worker.enabled=false")

            // Act
            app.run { context ->
                // Assert
                assertThat(context).hasNotFailed()
            }
        }

        @Test
        fun `schema check - last_error takes the class name of an expired lock and not its text - starts`() {
            // Arrange: a warning of the check, which is no reason to refuse the start
            db.sql("ALTER TABLE ${table.name} ALTER COLUMN last_error TYPE varchar(60)")

            // Act
            app.withPropertyValues("pendenz.worker.enabled=false").run { context ->
                // Assert
                assertThat(context).hasNotFailed()
            }
        }

        @Test
        fun `schema check - two optional tables missing - startup fails naming both in one message`() {
            // Arrange
            val cycles = db.uniqueName("cycle_missing")
            val blocks = db.uniqueName("block_missing")

            // Act
            optionalTables("cycle" to cycles, "block" to blocks).run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failure()).contains(cycles, blocks)
            }
        }

        /** The application with a customizer that turns on the given optional tables. */
        private fun optionalTables(vararg tables: Pair<String, String>): ApplicationContextRunner =
            app
                .withUserConfiguration(OptionalTablesCustomizer::class.java)
                .withPropertyValues("pendenz.worker.enabled=false")
                .withPropertyValues(*tables.map { (kind, name) -> "test.$kind-table=$name" }.toTypedArray())

        @Test
        fun `schema check - switched off - starts without the table`() {
            // Arrange
            val app = application(db, "invoice_task_missing").withPropertyValues("pendenz.schema-check=false")

            // Act
            app.withPropertyValues("pendenz.worker.enabled=false").run { context ->
                // Assert
                assertThat(context).hasNotFailed()
            }
        }
    }

    @Nested
    inner class Metrics {
        @Test
        fun `metrics - meter registry present - counts enqueued tasks`() {
            app.withUserConfiguration(Registry::class.java, MailHandler::class.java).run { context ->
                // Act
                context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0107"))

                // Assert
                assertThat(enqueued(context)).isEqualTo(1.0)
            }
        }

        @Test
        fun `metrics - application defines its own PendenzMetrics - each enqueue counted once`() {
            app.withUserConfiguration(OwnMetrics::class.java, MailHandler::class.java).run { context ->
                // Act
                context.queue<Long>().enqueue(SEND_INVOICE_TYPE, Invoice("2026-0108"))

                // Assert
                assertThat(context).getBeans(PendenzMetrics::class.java).hasSize(1)
                assertThat(enqueued(context)).isEqualTo(1.0)
            }
        }

        @Test
        fun `metrics - backlog interval of zero - startup fails naming the property`() {
            app
                .withUserConfiguration(Registry::class.java, MailHandler::class.java)
                .withPropertyValues("pendenz.metrics.backlog-interval=0s")
                .run { context ->
                    // Assert
                    assertThat(context).hasFailed()
                    assertThat(context.failure()).contains("pendenz.metrics.backlog-interval")
                }
        }

        private fun enqueued(context: AssertableApplicationContext): Double =
            context
                .getBean(MeterRegistry::class.java)
                .find(PendenzMetrics.ENQUEUED)
                .counter()!!
                .count()
    }

    @Nested
    inner class WakeUpStrategy {
        @Test
        fun `wake-up strategy - notify but the worker off - no listener takes a connection`() {
            // Arrange
            val app = app.withPropertyValues("pendenz.worker.enabled=false")

            // Act
            app.withPropertyValues("pendenz.worker.wake-up-strategy=notify").run { context ->
                // Assert
                assertThat(context).doesNotHaveBean(PostgresNotifyWorkerWakeUpStrategy::class.java)
            }
        }

        @Test
        fun `wake-up strategy - notify with the module present - one notify strategy bean`() {
            // Act
            app.withPropertyValues("pendenz.worker.wake-up-strategy=notify").run { context ->
                // Assert
                assertThat(context).hasSingleBean(PostgresNotifyWorkerWakeUpStrategy::class.java)
            }
        }

        @ParameterizedTest
        @ValueSource(strings = ["pendenz.worker.wake-up-strategy=poll", "pendenz.worker.notify=true"])
        fun `wake-up strategy - poll, or only the key of an earlier version - starts without a listener`(
            property: String,
        ) {
            // Act
            app.withPropertyValues(property).run { context ->
                // Assert
                assertThat(context).hasNotFailed().doesNotHaveBean(PostgresNotifyWorkerWakeUpStrategy::class.java)
            }
        }

        @Test
        fun `wake-up strategy - poll and a bean of the application - the worker waits through the bean`() {
            // Arrange
            val app = app.withUserConfiguration(ApplicationStrategy::class.java)

            // Act
            app.withPropertyValues("pendenz.worker.wake-up-strategy=poll").run { context ->
                // Assert
                val waits = context.getBean(AtomicInteger::class.java)
                await atMost Duration.ofSeconds(10) untilAsserted { assertThat(waits.get()).isPositive() }
            }
        }

        @Test
        fun `wake-up strategy - notify and a bean of the application - startup fails naming both beans`() {
            // Arrange
            val app = app.withUserConfiguration(ApplicationStrategy::class.java)

            // Act
            app.withPropertyValues("pendenz.worker.wake-up-strategy=notify").run { context ->
                // Assert
                assertThat(context).hasFailed()
                assertThat(context.failureChain()).contains("countingStrategy", "pendenzNotify")
            }
        }
    }

    @Test
    fun `boot version - Spring Boot 3 - fails naming the version floor`() {
        // Act
        val check = ThrowingCallable { PendenzAutoConfiguration.requireBoot4("3.5.16") }

        // Assert
        assertThatThrownBy(check).isInstanceOf(IllegalStateException::class.java).hasMessageContaining("ADR 0024")
    }

    @Configuration(proxyBeanMethods = false)
    class ApplicationStrategy {
        @Bean
        fun waits(): AtomicInteger = AtomicInteger()

        @Bean
        fun countingStrategy(waits: AtomicInteger): WorkerWakeUpStrategy =
            WorkerWakeUpStrategy { types, atMost ->
                waits.incrementAndGet()
                WorkerWakeUpStrategy.POLLING.await(types, atMost)
            }
    }

    @Configuration(proxyBeanMethods = false)
    class ReceiptByLambda {
        @Bean
        fun sendWithReceipt(): TaskRegistration<Long> =
            TaskRegistration.of(SEND_WITH_RECEIPT_TYPE, RECEIPT) { _, invoice -> Receipt(invoice.number) }
    }

    class ReceiptHandler : ResultProducingTaskHandler<Long, Invoice, Receipt> {
        override suspend fun handle(
            context: TaskContext<Long>,
            payload: Invoice,
        ): Receipt = Receipt(payload.number)
    }

    @Configuration(proxyBeanMethods = false)
    class ReceiptByType {
        @Bean
        fun receiptHandler(): ReceiptHandler = ReceiptHandler()

        @Bean
        fun sendWithReceipt(): TaskRegistration<Long> =
            TaskRegistration.of(SEND_WITH_RECEIPT_TYPE, RECEIPT, ReceiptHandler::class.java)
    }

    /** FairClaimStrategy, counting the tasks it claims, to show the worker uses the bean. */
    class CountingClaim : ClaimStrategy {
        val claimed = AtomicInteger()
        private val fair = FairClaimStrategy()

        override fun <ID : Any> claim(
            claimContext: ClaimContext<ID>,
            request: ClaimRequest,
        ): List<ClaimedTask<ID>> = fair.claim(claimContext, request).also { claimed.addAndGet(it.size) }
    }

    @Configuration(proxyBeanMethods = false)
    class CountedClaims {
        @Bean
        fun claimStrategy(): CountingClaim = CountingClaim()
    }

    @Configuration(proxyBeanMethods = false)
    class MailHandler {
        @Bean
        fun mailService(): MailService = MailService()

        @Bean
        fun sendInvoice(mail: MailService): TaskRegistration<Long> =
            TaskRegistration.of(SEND_INVOICE_TYPE) { _, invoice -> mail.send(invoice) }
    }

    /** Enqueues, and its handler books what it enqueued: the shape that closes the circle. */
    class Ledger(
        val pendenz: PendenzJava<Long>,
    ) {
        val booked: MutableList<String> = CopyOnWriteArrayList()
    }

    class BookingHandler(
        private val ledger: Ledger,
    ) : TaskHandler<Long, Invoice> {
        override suspend fun handle(
            context: TaskContext<Long>,
            payload: Invoice,
        ) {
            ledger.booked += payload.number
        }
    }

    @Configuration(proxyBeanMethods = false)
    class BookingByType {
        @Bean
        fun ledger(pendenz: PendenzJava<Long>): Ledger = Ledger(pendenz)

        @Bean
        fun bookingHandler(ledger: Ledger): BookingHandler = BookingHandler(ledger)

        @Bean
        fun booking(): TaskRegistration<Long> = TaskRegistration.of(SEND_INVOICE_TYPE, BookingHandler::class.java)
    }

    @Configuration(proxyBeanMethods = false)
    class BookingWithoutHandler {
        @Bean
        fun booking(): TaskRegistration<Long> = TaskRegistration.of(SEND_INVOICE_TYPE, BookingHandler::class.java)
    }

    @Configuration(proxyBeanMethods = false)
    class BookingByLambda {
        @Bean
        fun ledger(pendenz: PendenzJava<Long>): Ledger = Ledger(pendenz)

        @Bean
        fun booking(ledger: Ledger): TaskRegistration<Long> =
            TaskRegistration.of(SEND_INVOICE_TYPE) { _, invoice -> ledger.booked += invoice.number }
    }

    @Configuration(proxyBeanMethods = false)
    class UuidHandler {
        @Bean
        fun uuidInvoice(): TaskRegistration<UUID> = TaskRegistration.of(SEND_INVOICE_TYPE) { _, _ -> }
    }

    @Configuration(proxyBeanMethods = false)
    class UuidTable {
        @Bean
        fun billingTable(): TaskTable<UUID> = TaskTable(IdType.UUID, "billing_task")
    }

    @Configuration(proxyBeanMethods = false)
    class DailyStatementBean {
        @Bean
        fun dailyStatement(): ScheduleRegistration =
            ScheduleRegistration.of(
                "daily-statement",
                SEND_INVOICE_TYPE,
                Invoice("statement"),
                Schedule.daily(LocalTime.of(12, 30), ZoneOffset.UTC),
            )
    }

    @Configuration(proxyBeanMethods = false)
    class NameWithSpaceBean {
        @Bean
        fun statementWithSpace(): ScheduleRegistration =
            ScheduleRegistration.of(
                "daily statement",
                SEND_INVOICE_TYPE,
                Invoice("statement"),
                Schedule.every(Duration.ofDays(1)),
            )
    }

    @Configuration(proxyBeanMethods = false)
    class SameNameCustomizer {
        @Bean
        fun statementCustomizer(): PendenzCustomizer<Long> =
            PendenzCustomizer {
                it.schedule(
                    "daily-statement",
                    SEND_INVOICE_TYPE,
                    Invoice("statement"),
                    Schedule.every(Duration.ofDays(1)),
                )
            }
    }

    /** Turns on each optional table named by a `test.<kind>-table` property, as an application would. */
    @Configuration(proxyBeanMethods = false)
    class OptionalTablesCustomizer {
        @Bean
        fun optionalTables(environment: Environment): PendenzCustomizer<Long> =
            PendenzCustomizer { builder ->
                environment.getProperty("test.cycle-table")?.let { builder.enableCycles(CycleTable(IdType.BIGINT, it)) }
                environment
                    .getProperty(
                        "test.limit-table",
                    )?.let { builder.enableResourceLimits(ResourceLimitTable(it)) }
                environment
                    .getProperty(
                        "test.block-table",
                    )?.let { builder.enableResourceBlocks(ResourceBlockTable(it)) }
                environment.getProperty("test.rate-table")?.let { rates ->
                    val starts = ResourceStartTable(environment.getRequiredProperty("test.start-table"))
                    builder.enableResourceRates(ResourceRateTable(rates), starts)
                }
            }
    }

    @Configuration(proxyBeanMethods = false)
    class ReminderCustomizer {
        @Bean
        fun reminders(): PendenzCustomizer<Long> = PendenzCustomizer { it.register(REMINDER_TYPE) { _, _ -> } }
    }

    /** What interceptors and handlers did, in order. */
    class Calls {
        val list: MutableList<String> = CopyOnWriteArrayList()
    }

    @Configuration(proxyBeanMethods = false)
    class OrderedInterceptors {
        @Bean
        fun calls(): Calls = Calls()

        @Bean
        @Order(2)
        fun logging(calls: Calls): TaskInterceptor<Long> = recording("logging", calls)

        @Bean
        @Order(1)
        fun tracing(calls: Calls): TaskInterceptor<Long> = recording("tracing", calls)

        @Bean
        fun sendInvoice(calls: Calls): TaskRegistration<Long> =
            TaskRegistration.of(SEND_INVOICE_TYPE) { _, invoice -> calls.list += "handler ${invoice.number}" }

        private fun recording(
            name: String,
            calls: Calls,
        ) = TaskInterceptor<Long> { _, proceed ->
            calls.list += "$name before"
            proceed()
            calls.list += "$name after"
        }
    }

    @Configuration(proxyBeanMethods = false)
    class TenantInterceptor {
        @Bean
        fun calls(): Calls = Calls()

        @Bean
        fun tenant(): BlockingTaskInterceptor<Long> =
            BlockingTaskInterceptor { context, proceed ->
                TENANT.set(context.createdBy)
                try {
                    proceed.proceed()
                } finally {
                    TENANT.remove()
                }
            }

        @Bean
        fun sendInvoice(calls: Calls): TaskRegistration<Long> =
            TaskRegistration.ofBlocking(SEND_INVOICE_TYPE) { _, invoice ->
                calls.list +=
                    "${invoice.number} for ${TENANT.get()}"
            }
    }

    @Configuration(proxyBeanMethods = false)
    class SignedInUserBean {
        @Bean
        fun signedInUser(): CallerContextProvider =
            object : CallerContextProvider {
                override fun resolveActor() = "ada@example.com"
            }
    }

    @Configuration(proxyBeanMethods = false)
    class SystemUserBean {
        @Bean
        fun systemUser(): CallerContextProvider =
            object : CallerContextProvider {
                override fun resolveActor() = "system"
            }
    }

    @Configuration(proxyBeanMethods = false)
    class ClassNameOnlyErrors {
        @Bean
        fun classNameOnly(): LastErrorFormatter = LastErrorFormatter { _, error -> error.javaClass.name }
    }

    @Configuration(proxyBeanMethods = false)
    class MessageOnlyErrors {
        @Bean
        fun messageOnly(): LastErrorFormatter = LastErrorFormatter { _, error -> error.message.orEmpty() }
    }

    @Configuration(proxyBeanMethods = false)
    class RefusingMailServer {
        @Bean
        fun refusedInvoice(): TaskRegistration<Long> =
            TaskRegistration.of(SEND_INVOICE_TYPE) { _, invoice ->
                throw IllegalStateException("mail server refused invoice ${invoice.number} for billing@example.com")
            }
    }

    /** One manager over the application's data source, one over a data source of a reporting database. */
    @Configuration(proxyBeanMethods = false)
    class TwoTransactionManagers {
        @Bean
        fun billingTransactions(dataSource: DataSource): PlatformTransactionManager =
            DataSourceTransactionManager(dataSource)

        @Bean
        fun reportingTransactions(): PlatformTransactionManager =
            DataSourceTransactionManager(DriverManagerDataSource(db.jdbcUrl, db.username, db.password))
    }

    @Configuration(proxyBeanMethods = false)
    class DefaultsByLedger {
        @Bean
        fun ledger(pendenz: PendenzJava<Long>): Ledger = Ledger(pendenz)

        @Bean
        fun ledgerDefaults(ledger: Ledger): CallerContextProvider =
            object : CallerContextProvider {
                override fun resolveActor(): String = "ledger-${ledger.booked.size}"
            }
    }

    @Configuration(proxyBeanMethods = false)
    class SlowHandler {
        @Bean
        fun started(): CountDownLatch = CountDownLatch(1)

        @Bean
        fun slowInvoice(started: CountDownLatch): TaskRegistration<Long> =
            TaskRegistration.of(SEND_INVOICE_TYPE) { _, _ ->
                started.countDown()
                delay(HANDLER_WORK_MILLIS) // the handler's work, still running when the context closes
            }
    }

    @Configuration(proxyBeanMethods = false)
    class Registry {
        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()
    }

    @Configuration(proxyBeanMethods = false)
    class OwnMetrics {
        @Bean
        fun meterRegistry(): MeterRegistry = SimpleMeterRegistry()

        @Bean
        fun billingMetrics(registry: MeterRegistry): PendenzMetrics<Long> = PendenzMetrics(registry)
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()

        val REMINDER_TYPE: TaskType<String> = TaskType.withJsonPayload<String>("send-reminder")

        /** Stands for a framework's thread-local, such as a security context. */
        val TENANT = ThreadLocal<String?>()

        private const val HANDLER_WORK_MILLIS = 500L

        /** The message of the exception that stopped the startup, beneath Spring's wrappers. */
        private fun AssertableApplicationContext.failure(): String? =
            startupFailure?.let { NestedExceptionUtils.getMostSpecificCause(it).message }

        /** Every message from Spring's wrappers down to the cause, for failures that wrap one of their own. */
        private fun AssertableApplicationContext.failureChain(): String =
            generateSequence(startupFailure) { it.cause }.joinToString(" <- ") { it.message.orEmpty() }

        @Suppress("UNCHECKED_CAST") // the tests know which id type they configured
        private fun <ID : Any> AssertableApplicationContext.queue(): PendenzJava<ID> =
            getBean(PendenzJava::class.java) as PendenzJava<ID>
    }
}
