package io.github.pendenzlib.examples.demo

import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.Retention
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.TaskTable
import java.time.Duration

/** The task types of the demo's billing domain and the table they live in. */
object Billing {
    val TABLE = TaskTable(name = "billing_task")
    const val ARCHIVE = "billing_task_archive"

    /** Stored as two columns, `invoice_id` and `customer`, so SQL can read, write and join them. */
    data class SendInvoice(
        val invoiceId: Long,
        val customer: String,
    )

    // Retried and archived quickly for the demo; a real service would wait minutes and days.
    private const val RETRY_DELAY_MILLIS = 300L
    private const val ARCHIVE_AFTER_SECONDS = 2L
    private const val MAX_ATTEMPTS = 3

    val SEND_INVOICE_TYPE =
        TaskType.withColumnPayload<SendInvoice>(
            "send-invoice",
            columns = listOf(PayloadColumn("invoice_id", SqlType.BIGINT), PayloadColumn("customer", SqlType.TEXT)),
            toColumnValues = { mapOf("invoice_id" to it.invoiceId, "customer" to it.customer) },
            toPayload = { SendInvoice(it.getLong("invoice_id"), it.getString("customer")) },
            retryPolicy =
                ExponentialBackoffRetryPolicy(
                    maxAttempts = MAX_ATTEMPTS,
                    initialDelay = Duration.ofMillis(RETRY_DELAY_MILLIS),
                    jitter = 0.0,
                ),
            // Sent and cancelled invoices go to the archive; a failed one stays until an operator has seen it
            retention =
                Retention.byStatus(
                    succeeded =
                        Retention.archive(
                            retentionPeriod = Duration.ofSeconds(ARCHIVE_AFTER_SECONDS),
                            archiveTable = ARCHIVE,
                        ),
                    failed = Retention.keep(),
                    cancelled =
                        Retention.archive(
                            retentionPeriod = Duration.ofSeconds(ARCHIVE_AFTER_SECONDS),
                            archiveTable = ARCHIVE,
                        ),
                ),
        )

    /** Registers the handler on [builder]: of the queue on the database, and of the one in memory in a test. */
    fun registerHandlers(
        builder: Pendenz.Builder<Long>,
        mailServer: MailServer,
    ) {
        builder.register(SEND_INVOICE_TYPE) { ctx, invoice -> mailServer.send(invoice, attempt = ctx.attempt) }
    }
}
