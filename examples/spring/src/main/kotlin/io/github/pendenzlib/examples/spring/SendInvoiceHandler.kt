package io.github.pendenzlib.examples.spring

import io.github.pendenzlib.TaskContext
import io.github.pendenzlib.TaskHandler
import io.github.pendenzlib.examples.spring.Billing.SendInvoice
import org.springframework.stereotype.Component

/**
 * The handler, a bean like any other. It uses [InvoiceService], which itself
 * injects the queue; the registration names the handler's type, so the
 * queue is built without it and the handler is looked up when it first
 * runs (ADR 0025).
 */
@Component
class SendInvoiceHandler(
    private val invoices: InvoiceService,
) : TaskHandler<Long, SendInvoice> {
    override suspend fun handle(
        context: TaskContext<Long>,
        payload: SendInvoice,
    ) {
        invoices.send(payload.invoiceId)
    }
}
