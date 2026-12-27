package io.github.pendenzlib.examples.spring

import io.github.pendenzlib.examples.spring.Billing.SEND_INVOICE_TYPE
import io.github.pendenzlib.spring.boot.TaskRegistration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class MailConfiguration {
    @Bean
    fun mailServer(): MailServer = MailServer()

    @Bean
    fun sendInvoice(): TaskRegistration<Long> = TaskRegistration.of(SEND_INVOICE_TYPE, SendInvoiceHandler::class.java)
}
