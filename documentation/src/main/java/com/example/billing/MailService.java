package com.example.billing;

/** The service that the application of {@code docs/spring.md} brings along. */
interface MailService {
    void send(long invoiceId);
}
