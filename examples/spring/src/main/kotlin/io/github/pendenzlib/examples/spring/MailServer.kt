package io.github.pendenzlib.examples.spring

import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A stand-in for the mail server. One customer's server rejects the first
 * attempt of every invoice, so the example shows a retry.
 */
class MailServer(
    private val flakyFor: String = FLAKY_CUSTOMER,
) {
    private val log = LoggerFactory.getLogger(MailServer::class.java)
    private val refused = ConcurrentHashMap.newKeySet<Long>()

    /** Every invoice mailed, once per mail that went out. */
    val mailed: MutableList<Long> = CopyOnWriteArrayList()

    fun send(
        invoiceId: Long,
        customer: String,
    ) {
        if (customer == flakyFor && refused.add(invoiceId)) {
            error("the mail server of $customer is not answering")
        }
        mailed += invoiceId
        log.info("invoice {} mailed to {}", invoiceId, customer)
    }

    companion object {
        const val FLAKY_CUSTOMER = "ACME"
    }
}
