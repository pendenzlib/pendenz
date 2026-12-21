package io.github.pendenzlib.examples.demo.db.migration

import io.github.pendenzlib.examples.demo.Billing
import io.github.pendenzlib.schema.PostgresDdlGenerator
import org.flywaydb.core.api.migration.BaseJavaMigration
import org.flywaydb.core.api.migration.Context

/**
 * The task table as a Flyway migration. A real service would paste the
 * generated DDL into a SQL migration and add its own columns and foreign
 * keys; generating it here keeps the demo in step with the library.
 */
@Suppress("ClassName") // Flyway derives version and description from the name
class V1__billing_task : BaseJavaMigration() {
    override fun migrate(context: Context) {
        context.connection.createStatement().use { statement ->
            statement.execute(PostgresDdlGenerator.createTable(Billing.TABLE, Billing.SEND_INVOICE_TYPE))
            statement.execute(
                """CREATE TABLE "${Billing.ARCHIVE}" (LIKE "${Billing.TABLE.name}" INCLUDING ALL EXCLUDING INDEXES)""",
            )
        }
    }
}
