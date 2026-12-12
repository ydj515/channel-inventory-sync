package com.channelsync.reservation

import com.channelsync.reservation.support.IntegrationTest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@IntegrationTest
class ReservationApplicationTests(
    @Autowired private val jdbcClient: JdbcClient,
) {
    @Test
    fun `context starts against a real PostgreSQL container`() {
        val version =
            jdbcClient
                .sql("SELECT version()")
                .query(String::class.java)
                .single()

        assertTrue(version.startsWith("PostgreSQL 17"), "unexpected database: $version")
    }

    @Test
    fun `connections run at READ COMMITTED`() {
        val isolation =
            jdbcClient
                .sql("SHOW transaction_isolation")
                .query(String::class.java)
                .single()

        assertEquals("read committed", isolation)
    }
}
