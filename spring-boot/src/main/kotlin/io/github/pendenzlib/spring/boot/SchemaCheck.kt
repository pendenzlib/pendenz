package io.github.pendenzlib.spring.boot

import io.github.pendenzlib.Pendenz
import io.github.pendenzlib.schema.PostgresSchemaCheck
import io.github.pendenzlib.schema.SchemaFinding
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import javax.sql.DataSource

/**
 * Checks at startup, after every singleton and so after Flyway or
 * Liquibase, the schema of the queue against what the queue will write:
 * every table it uses exists with every column its mapping names, and no
 * column is too narrow for a value the queue knows (ADR 0023, ADR 0037,
 * ADR 0051). The check is the core's `PostgresSchemaCheck`, which reads
 * the catalog only; the schema stays the application's (principle 2).
 *
 * Findings of severity error fail the startup, all of them in one message; warnings are logged. A queue without tables,
 * in memory or on a store of the application, is not checked, and neither is any queue when the context has more than
 * one and none is primary.
 *
 * @param dataSource the data source whose catalog is read.
 * @param pendenz the queue; without one, and with several of which none is primary, nothing is checked.
 */
internal class SchemaCheck(
    private val dataSource: DataSource,
    private val pendenz: ObjectProvider<Pendenz<*>>,
) : SmartInitializingSingleton {
    private val log = LoggerFactory.getLogger(SchemaCheck::class.java)

    override fun afterSingletonsInstantiated() {
        val queue = pendenz.getIfUnique() ?: return
        val (errors, warnings) =
            PostgresSchemaCheck.check(dataSource, queue).partition { it.severity == SchemaFinding.Severity.ERROR }
        warnings.forEach { log.warn("pendenz schema check: {}", it.message) }
        check(errors.isEmpty()) {
            errors.joinToString("; ") { it.message } +
                "; correct the schema with a migration, or set pendenz.schema-check=false"
        }
    }
}
