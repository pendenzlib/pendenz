package io.github.pendenzlib.examples.spring

import io.github.pendenzlib.ExponentialBackoffRetryPolicy
import io.github.pendenzlib.TaskType
import io.github.pendenzlib.payload.PayloadColumn
import io.github.pendenzlib.payload.SqlType
import io.github.pendenzlib.schema.TaskTable
import java.time.Duration

/** The shop's one task: mail an invoice once it is stored. */
object Billing {
    /** The task table; `pendenz.task-table` in `application.properties` names the same. */
    val TABLE = TaskTable(name = "billing_task")

    data class SendInvoice(
        val invoiceId: Long,
    )

    // Retried quickly for the example; a real service would back off for minutes.
    private const val MAX_ATTEMPTS = 3
    private val RETRY_DELAY = Duration.ofSeconds(1)

    /** Stored as the column `invoice_id`, so SQL joins the tasks to their invoices. */
    val SEND_INVOICE_TYPE =
        TaskType.withColumnPayload<SendInvoice>(
            "send-invoice",
            columns = listOf(PayloadColumn("invoice_id", SqlType.BIGINT)),
            toColumnValues = { mapOf("invoice_id" to it.invoiceId) },
            toPayload = { SendInvoice(it.getLong("invoice_id")) },
            retryPolicy =
                ExponentialBackoffRetryPolicy(
                    maxAttempts = MAX_ATTEMPTS,
                    initialDelay = RETRY_DELAY,
                    jitter = 0.0,
                ),
        )
}
