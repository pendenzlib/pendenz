package io.github.pendenzlib.spring.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.pendenzlib.javaapi.PendenzJava;
import io.github.pendenzlib.javaapi.PendenzSqlException;
import io.github.pendenzlib.schema.TaskTable;
import io.github.pendenzlib.spring.SpringConnectionProvider;
import io.github.pendenzlib.spring.boot.testing.Billing;
import io.github.pendenzlib.spring.boot.testing.LosingConnectionProvider;
import io.github.pendenzlib.testing.PostgresDatabase;
import javax.sql.DataSource;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * A @Transactional service written in Java whose call of the blocking facade fails with a failure of the
 * database (ADR 0066). The queue's connection provider is a bean of the application here, so that the failure
 * comes before a statement reaches the database: the transaction of the service could still commit, and the
 * invoice row shows whether Spring committed it or rolled it back.
 */
@SpringBootTest(
        classes = TransactionalServiceFromJavaTest.BillingApplication.class,
        properties = "pendenz.worker.enabled=false")
class TransactionalServiceFromJavaTest {

    @RegisterExtension
    static final PostgresDatabase db = new PostgresDatabase();

    static TaskTable<Long> table;

    static String invoiceTable;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        table = db.createTable("boot_transactional");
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
    LosingConnectionProvider connections;

    @Test
    void enqueue_queueLosesItsConnectionInATransactionalService_throwsUncheckedAndTheInvoiceIsRolledBack() {
        // Arrange
        connections.lose();

        // Act
        Throwable thrown = catchThrowable(() -> invoices.bill("2026-0301"));

        // Assert
        assertThat(thrown).isInstanceOf(PendenzSqlException.class);
        assertThat(db.count("SELECT count(*) FROM " + invoiceTable + " WHERE number = '2026-0301'")).isZero();
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class BillingApplication {

        @Bean
        LosingConnectionProvider connections(DataSource dataSource, PlatformTransactionManager transactions) {
            return new LosingConnectionProvider(new SpringConnectionProvider(dataSource, transactions));
        }

        @Bean
        TaskRegistration<Long> sendInvoice() {
            return TaskRegistration.ofBlocking(Billing.SEND_INVOICE_TYPE, (ctx, invoice) -> {});
        }

        @Bean
        InvoiceService invoiceService(JdbcTemplate jdbc, PendenzJava<Long> pendenz) {
            return new InvoiceService(jdbc, pendenz);
        }
    }

    /** Stores an invoice and enqueues its mail in one transaction. */
    static class InvoiceService {
        private final JdbcTemplate jdbc;
        private final PendenzJava<Long> pendenz;

        InvoiceService(JdbcTemplate jdbc, PendenzJava<Long> pendenz) {
            this.jdbc = jdbc;
            this.pendenz = pendenz;
        }

        @Transactional
        public void bill(String number) {
            jdbc.update("INSERT INTO " + invoiceTable + " (number) VALUES (?)", number);
            pendenz.enqueue(Billing.SEND_INVOICE_TYPE, new Billing.Invoice(number));
        }
    }
}
