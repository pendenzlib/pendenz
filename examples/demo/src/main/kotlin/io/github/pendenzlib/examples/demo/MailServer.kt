package io.github.pendenzlib.examples.demo

import io.github.pendenzlib.examples.demo.Billing.SendInvoice

/** Sends invoices by mail. An interface, so that a test registers the handler with a mail server of its own. */
fun interface MailServer {
    /** Sends [invoice], or throws when the server does not take it; [attempt] is the attempt of the task. */
    fun send(
        invoice: SendInvoice,
        attempt: Int,
    )
}
