package io.github.pendenzlib.examples.demo.db.migration

import io.github.pendenzlib.examples.demo.Billing
import io.github.pendenzlib.schema.PostgresOperatorDdlGenerator
import org.flywaydb.core.api.migration.BaseJavaMigration
import org.flywaydb.core.api.migration.Context

/** The functions operators restart, complete, hold, resume and cancel tasks with, generated from the mapping. */
@Suppress("ClassName") // Flyway derives version and description from the name
class V2__operator_functions : BaseJavaMigration() {
    override fun migrate(context: Context) {
        context.connection.createStatement().use {
            it.execute(
                PostgresOperatorDdlGenerator.createFunctions(Billing.TABLE),
            )
        }
    }
}
