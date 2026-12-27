package io.github.pendenzlib.examples.demo

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.TaskStatus
import io.github.pendenzlib.examples.demo.Billing.SEND_INVOICE_TYPE
import io.github.pendenzlib.examples.demo.Billing.SendInvoice
import io.github.pendenzlib.testing.MutableClock
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

/** The billing handler without a database: the in-memory store, a clock the test moves, and no worker. */
class BillingTest {
    private val clock = MutableClock()
    private val sent = mutableListOf<SendInvoice>()
    private var isMailServerDown = false
    private val pendenz =
        Pendenz.create(Billing.TABLE) {
            inMemory()
            clock(clock)
            Billing.registerHandlers(this) { invoice, _ ->
                check(!isMailServerDown) { "the mail server is down" }
                sent += invoice
            }
        }

    @Test
    fun `send invoice - mail server answers - sends the invoice and the task is SUCCEEDED`() =
        runBlocking<Unit> {
            // Arrange
            val id = pendenz.enqueue(SEND_INVOICE_TYPE, SendInvoice(1001, "Globex"))

            // Act
            pendenz.runPending()

            // Assert
            assertThat(sent).containsExactly(SendInvoice(1001, "Globex"))
            assertThat(pendenz.find(id)?.status).isEqualTo(TaskStatus.SUCCEEDED)
        }

    @Test
    fun `send invoice - mail server back before the retry - sends the invoice on the second attempt`() =
        runBlocking<Unit> {
            // Arrange
            val id = pendenz.enqueue(SEND_INVOICE_TYPE, SendInvoice(1002, "ACME"))
            isMailServerDown = true
            pendenz.runPending()
            isMailServerDown = false

            // Act
            clock.advance(Duration.ofMinutes(1))
            pendenz.runPending()

            // Assert
            assertThat(sent).containsExactly(SendInvoice(1002, "ACME"))
            assertThat(pendenz.find(id)?.attempts).isEqualTo(2)
        }

    @Test
    fun `send invoice - mail server stays down - the task is FAILED after three attempts`() =
        runBlocking<Unit> {
            // Arrange
            val id = pendenz.enqueue(SEND_INVOICE_TYPE, SendInvoice(1002, "ACME"))
            isMailServerDown = true

            // Act
            repeat(4) {
                pendenz.runPending()
                clock.advance(Duration.ofMinutes(1))
            }

            // Assert
            assertThat(sent).isEmpty()
            assertThat(pendenz.find(id)?.status).isEqualTo(TaskStatus.FAILED)
            assertThat(pendenz.find(id)?.attempts).isEqualTo(3)
        }
}
