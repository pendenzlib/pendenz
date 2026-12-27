package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator
import org.springframework.boot.health.contributor.HealthIndicator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The component `pendenz` of the health endpoint, when `spring-boot-health` is on the classpath and this node runs a
 * worker (ADR 0079). `management.health.pendenz.enabled=false` leaves it out.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(
    name = [
        "org.springframework.boot.health.contributor.HealthIndicator",
        "org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator",
    ],
)
@ConditionalOnBooleanProperty(name = ["pendenz.worker.enabled"], matchIfMissing = true)
internal class PendenzHealthConfiguration {
    /** Nested, because Spring creates every condition of a class at once, and this one is in `spring-boot-health`. */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnEnabledHealthIndicator("pendenz")
    class HealthIndicatorConfiguration {
        @Bean
        @ConditionalOnMissingBean(name = ["pendenzHealthIndicator"])
        fun pendenzHealthIndicator(
            pendenz: ObjectProvider<Pendenz<*>>,
            lifecycle: ObjectProvider<PendenzWorkerLifecycle>,
            properties: PendenzProperties,
        ): HealthIndicator {
            val tolerance = properties.health.pollTolerance
            require(tolerance.toMillis() >= 1) { "pendenz.health.poll-tolerance must be at least 1 ms, was $tolerance" }
            return WorkerHealthIndicator(pendenz, lifecycle, tolerance)
        }
    }
}
