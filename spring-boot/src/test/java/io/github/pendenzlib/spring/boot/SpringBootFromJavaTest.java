package io.github.pendenzlib.spring.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.pendenzlib.schedule.Schedule;
import io.github.pendenzlib.schedule.ScheduleState;
import io.github.pendenzlib.TaskContext;
import io.github.pendenzlib.javaapi.JavaTaskHandler;
import io.github.pendenzlib.javaapi.PendenzJava;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.spring.boot.testing.Billing;
import io.github.pendenzlib.spring.boot.testing.MailService;
import io.github.pendenzlib.testing.PostgresDatabase;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

/**
 * A Spring Boot application written in Java: a handler bean registered with
 * TaskRegistration.ofBlocking, a schedule declared as a ScheduleRegistration bean, a @Transactional service that stores an invoice
 * and enqueues its mail, and the worker switched off as docs/spring.md suggests
 * for tests, with runPending() instead.
 *
 * <p>Spring caches the context for all tests of the class, so the tables are created once for the class,
 * not per test as elsewhere. Each test therefore uses invoice numbers of its own and asserts only on them.
 */
@SpringBootTest(classes = SpringBootFromJavaTest.BillingApplication.class, properties = "pendenz.worker.enabled=false")
class SpringBootFromJavaTest {

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    static TaskTable<Long> table;

    static String invoiceTable;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        table = db.createTable("boot_java");
        invoiceTable = table.getName() + "_invoice";
        db.sql("CREATE TABLE " + invoiceTable + " (number text PRIMARY KEY)");
        registry.add("spring.datasource.url", db::getJdbcUrl);
        registry.add("spring.datasource.username", db::getUsername);
        registry.add("spring.datasource.password", db::getPassword);
        registry.add("pendenz.task-table", table::getName);
    }

    @Autowired
    InvoiceService invoices;

    @Autowired
    PendenzJava<Long> pendenz;

    @Autowired
    MailService mail;

    @Test
    void enqueue_transactionalServiceFails_leavesNeitherInvoiceNorTask() {
        // Act
        Throwable thrown = catchThrowable(() -> invoices.bill("2026-0201", true));

        // Assert
        assertThat(thrown).isInstanceOf(IllegalStateException.class);
        assertThat(db.count("SELECT count(*) FROM " + invoiceTable + " WHERE number = '2026-0201'")).isZero();
        assertThat(db.count("SELECT count(*) FROM " + table.getName() + " WHERE payload ->> 'number' = '2026-0201'"))
                .isZero();
    }

    @Test
    void runPending_invoiceBilled_handlerBeanSendsTheMail() {
        // Arrange
        invoices.bill("2026-0202", false);

        // Act
        pendenz.runPending();

        // Assert
        assertThat(mail.getSent()).filteredOn(sent -> sent.contains("2026-0202")).containsExactly("2026-0202");
    }

    @Test
    void runPending_reminderHandlerNamedByType_handlerUsesTheServiceThatEnqueues() {
        // Arrange
        invoices.bill("2026-0203", false);
        invoices.remind("2026-0203");

        // Act
        pendenz.runPending();

        // Assert
        assertThat(mail.getSent())
                .filteredOn(sent -> sent.contains("2026-0203"))
                .containsExactlyInAnyOrder("2026-0203", "reminder for 2026-0203");
    }

    @Test
    void runPending_resultHandlerWrittenInJava_storesItsResult() {
        // Arrange
        long id = pendenz.enqueue(Billing.SEND_WITH_RECEIPT_TYPE, new Billing.Invoice("2026-0204"));

        // Act
        pendenz.runPending();

        // Assert
        assertThat(pendenz.find(id).orElseThrow().getResult()).contains("2026-0204");
    }

    @Test
    void readSchedules_scheduleRegistrationBean_queueKeepsItsNextRunAtTheDeclaredTime() {
        // Act
        pendenz.runPending();

        // Assert
        ScheduleState<Long> statement = pendenz.readSchedules().get(0);
        assertThat(statement.getName()).isEqualTo("monthly-statement");
        assertThat(statement.getNextRunTime().atZone(ZoneOffset.UTC).getDayOfMonth()).isEqualTo(1);
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class BillingApplication {

        // No id type: a schedule does not depend on it (ADR 0034).
        @Bean
        ScheduleRegistration monthlyStatement() {
            return ScheduleRegistration.of("monthly-statement", Billing.SEND_INVOICE_TYPE, new Billing.Invoice("statement"),
                    Schedule.cron("0 6 1 * *", ZoneOffset.UTC));
        }

        @Bean
        MailService mailService() {
            return new MailService();
        }

        @Bean
        TaskRegistration<Long> sendInvoice(MailService mail) {
            return TaskRegistration.ofBlocking(Billing.SEND_INVOICE_TYPE, (ctx, invoice) -> mail.send(invoice));
        }

        @Bean
        TaskRegistration<Long> sendWithReceipt() {
            return TaskRegistration.ofBlocking(
                    Billing.SEND_WITH_RECEIPT_TYPE, Billing.RECEIPT, (ctx, invoice) -> new Billing.Receipt(invoice.getNumber()));
        }

        @Bean
        InvoiceService invoiceService(JdbcTemplate jdbc, PendenzJava<Long> pendenz, MailService mail) {
            return new InvoiceService(jdbc, pendenz, mail);
        }

        // The handler needs the service that enqueues; named by type, it is looked up on its first run.
        @Bean
        TaskRegistration<Long> sendReminder() {
            return TaskRegistration.ofBlocking(Billing.SEND_REMINDER_TYPE, ReminderHandler.class);
        }

        @Bean
        ReminderHandler reminderHandler(InvoiceService invoices) {
            return new ReminderHandler(invoices);
        }
    }

    static class ReminderHandler implements JavaTaskHandler<Long, Billing.Invoice> {
        private final InvoiceService invoices;

        ReminderHandler(InvoiceService invoices) {
            this.invoices = invoices;
        }

        @Override
        public void handle(TaskContext<Long> context, Billing.Invoice invoice) {
            invoices.sendReminder(invoice.getNumber());
        }
    }

    /** Stores an invoice and enqueues its mail in one transaction. */
    static class InvoiceService {
        private final JdbcTemplate jdbc;
        private final PendenzJava<Long> pendenz;
        private final MailService mail;

        InvoiceService(JdbcTemplate jdbc, PendenzJava<Long> pendenz, MailService mail) {
            this.jdbc = jdbc;
            this.pendenz = pendenz;
            this.mail = mail;
        }

        void remind(String number) {
            pendenz.enqueue(Billing.SEND_REMINDER_TYPE, new Billing.Invoice(number));
        }

        void sendReminder(String number) {
            mail.send(new Billing.Invoice("reminder for " + number));
        }

        @Transactional
        public void bill(String number, boolean failAfterwards) {
            jdbc.update("INSERT INTO " + invoiceTable + " (number) VALUES (?)", number);
            pendenz.enqueue(Billing.SEND_INVOICE_TYPE, new Billing.Invoice(number));
            if (failAfterwards) {
                throw new IllegalStateException("the payment provider refused invoice " + number);
            }
        }
    }
}
