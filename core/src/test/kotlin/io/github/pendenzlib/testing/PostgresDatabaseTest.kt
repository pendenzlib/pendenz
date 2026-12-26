package io.github.pendenzlib.testing

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.RegisterExtension

class PostgresDatabaseTest {
    @Test
    fun `server - Testcontainers or embedded - runs the major asked for, 17 by default`() {
        val major = db.long("SELECT current_setting('server_version_num')::int / 10000")

        assertThat(major).isEqualTo(System.getProperty("pendenz.testPostgres", "17").toLong())
    }

    companion object {
        @JvmField
        @RegisterExtension
        val db = PostgresDatabase()
    }
}
