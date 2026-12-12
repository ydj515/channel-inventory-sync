package com.channelsync.reservation.support

import com.channelsync.reservation.POSTGRES_MAX_CONNECTIONS
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val BARRIER_TIMEOUT_SECONDS = 20L

@IntegrationTest
class ConcurrentRequestRunnerIntegrationTest(
    @Autowired private val runner: ConcurrentRequestRunner,
    @Autowired private val dataSource: DataSource,
    @Autowired private val jdbcClient: JdbcClient,
) {
    @Test
    fun `pool and database are sized for the largest concurrent scenario`() {
        val pool = dataSource.unwrap(HikariDataSource::class.java)
        val maxConnections =
            jdbcClient
                .sql("SHOW max_connections")
                .query(String::class.java)
                .single()
                .toInt()

        assertEquals(TEST_POOL_SIZE, pool.maximumPoolSize)
        assertEquals(MAX_CONCURRENT_REQUESTS, runner.maxConcurrency)
        assertEquals(POSTGRES_MAX_CONNECTIONS, maxConnections)
        assertTrue(maxConnections >= TEST_POOL_SIZE, "database accepts fewer connections than the pool opens")
    }

    @Test
    fun `every concurrent request holds its own database connection at the same moment`() {
        // The barrier opens only when all requests wait on it together, each inside an open connection.
        val allConnected = CyclicBarrier(MAX_CONCURRENT_REQUESTS)

        val results =
            runner.runConcurrently(MAX_CONCURRENT_REQUESTS) {
                dataSource.connection.use { connection ->
                    val backendPid =
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT pg_backend_pid()").use { resultSet ->
                                resultSet.next()
                                resultSet.getInt(1)
                            }
                        }
                    allConnected.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    backendPid
                }
            }

        val failures = results.mapNotNull { it.exceptionOrNull() }
        assertTrue(failures.isEmpty(), "requests failed: $failures")
        assertEquals(MAX_CONCURRENT_REQUESTS, results.map { it.getOrThrow() }.toSet().size)
    }

    @Test
    fun `outcomes keep the task order and a failing task does not fail the others`() {
        val results =
            runner.runConcurrently(count = 5) { index ->
                check(index != 2) { "task $index failed" }
                index
            }

        assertEquals(listOf(0, 1, null, 3, 4), results.map { it.getOrNull() })
        val failure = assertIs<IllegalStateException>(results[2].exceptionOrNull())
        assertEquals("task 2 failed", failure.message)
    }

    @Test
    fun `refuses more requests than the pool can serve at once`() {
        assertFailsWith<IllegalArgumentException> {
            runner.runConcurrently(count = MAX_CONCURRENT_REQUESTS + 1) { it }
        }
    }

    @Test
    fun `refuses an empty task list`() {
        assertFailsWith<IllegalArgumentException> {
            runner.runConcurrently(emptyList<() -> Unit>())
        }
    }
}
