package com.channelsync.reservation

import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import kotlin.test.assertTrue

@SpringBootTest
@Import(TestcontainersConfiguration::class)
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
}
