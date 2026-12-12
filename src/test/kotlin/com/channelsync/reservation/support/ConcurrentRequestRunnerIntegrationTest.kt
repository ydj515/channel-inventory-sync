package com.channelsync.reservation.support

import com.channelsync.reservation.POSTGRES_MAX_CONNECTIONS
import com.zaxxer.hikari.HikariDataSource
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val BARRIER_TIMEOUT_SECONDS = 20L
private const val RUN_TIMEOUT_SECONDS = 20L
private val THREAD_STATE_TIMEOUT: Duration = Duration.ofSeconds(10)
private val STAY_DATE: LocalDate = LocalDate.of(2026, 12, 25)
private const val DEDUCT_ONE = "UPDATE room_inventory SET sold = sold + 1 WHERE stay_date = DATE '2026-12-25'"

@IntegrationTest
class ConcurrentRequestRunnerIntegrationTest(
    @Autowired private val runner: ConcurrentRequestRunner,
    @Autowired private val lockWaitProbe: LockWaitProbe,
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val dataSource: DataSource,
    @Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
    }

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
    fun `test connections cancel a statement that runs longer than the statement timeout`() {
        val statementTimeout =
            jdbcClient
                .sql("SHOW statement_timeout")
                .query(String::class.java)
                .single()

        assertEquals("${TEST_STATEMENT_TIMEOUT_SECONDS}s", statementTimeout)
    }

    /**
     * Counterexample: without the start gate, the first workers run their task while the last worker
     * is still held back, and this test fails.
     */
    @Test
    fun `no request starts before every worker has reached the start gate`() {
        val taskCount = 5
        val lastWorkerMayProceed = CountDownLatch(1)
        val workers = CopyOnWriteArrayList<Thread>()
        val holdingLastWorker =
            ThreadFactory { work ->
                val isLastWorker = workers.size == taskCount - 1
                Thread {
                    if (isLastWorker) lastWorkerMayProceed.await()
                    work.run()
                }.also { workers += it }
            }
        val gatedRunner = ConcurrentRequestRunner(dataSource.unwrap(HikariDataSource::class.java), holdingLastWorker)
        val requestStarted = CountDownLatch(1)

        val run =
            CompletableFuture.supplyAsync {
                gatedRunner.runConcurrently(taskCount) { index ->
                    requestStarted.countDown()
                    index
                }
            }
        try {
            // Every worker is parked: the last one by this test, the others at the start gate or,
            // without a gate, back in the pool after they already ran their task.
            awaitUntil(THREAD_STATE_TIMEOUT, { "workers did not park: ${workers.map { it.state }}" }) {
                workers.size == taskCount && workers.all { it.state == Thread.State.WAITING }
            }
            assertEquals(1L, requestStarted.count, "a request started while the last worker was held back")
        } finally {
            lastWorkerMayProceed.countDown()
        }

        val results = run.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertEquals(List(taskCount) { it }, results.map { it.getOrThrow() })
    }

    @Test
    fun `every concurrent request holds its own database connection at the same moment`() {
        // The barrier opens only when all requests wait on it together, each inside an open connection.
        // This proves the pool capacity, not the start gate; the start gate has its own test above.
        val allConnected = CyclicBarrier(MAX_CONCURRENT_REQUESTS)

        val results =
            runner.runConcurrently(MAX_CONCURRENT_REQUESTS) {
                dataSource.connection.use { connection ->
                    val backendPid = connection.queryForString("SELECT pg_backend_pid()")
                    allConnected.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    backendPid
                }
            }

        val failures = results.mapNotNull { it.exceptionOrNull() }
        assertTrue(failures.isEmpty(), "requests failed: $failures")
        assertEquals(MAX_CONCURRENT_REQUESTS, results.map { it.getOrThrow() }.toSet().size)
    }

    @Test
    fun `started request is observed waiting for a row lock before the lock is released`() {
        fixture.openInventory(DELUXE_DOUBLE, STAY_DATE, total = 10)

        dataSource.connection.use { lockHolder ->
            lockHolder.autoCommit = false
            lockHolder.executeUpdate(DEDUCT_ONE)
            val lockHolderPid = lockHolder.queryForString("SELECT pg_backend_pid()").toInt()

            runner.start(listOf { jdbcClient.sql(DEDUCT_ONE).update() }).use { running ->
                lockWaitProbe.awaitWaitingBackends(expected = 1)
                assertEquals(listOf(listOf(lockHolderPid)), lockWaitProbe.lockWaits().map { it.blockedBy })
                assertEquals(0, fixture.inventory(DELUXE_DOUBLE, STAY_DATE)?.sold, "neither update is committed yet")

                lockHolder.commit()
                assertEquals(listOf(1), running.await().map { it.getOrThrow() })
            }
        }

        assertEquals(2, fixture.inventory(DELUXE_DOUBLE, STAY_DATE)?.sold)
        assertEquals(0, lockWaitProbe.waitingBackends())
    }

    /**
     * Counterexample: when closing a run only interrupts its workers and returns, the blocked worker
     * is still waiting for the lock after the run returned, and this test fails.
     */
    @Test
    fun `timed-out run returns only after its blocked worker has ended`() {
        fixture.openInventory(DELUXE_DOUBLE, STAY_DATE, total = 10)

        dataSource.connection.use { lockHolder ->
            lockHolder.autoCommit = false
            lockHolder.executeUpdate(DEDUCT_ONE)
            try {
                assertFailsWith<TimeoutException> {
                    runner.runConcurrently(count = 1, timeout = Duration.ofMillis(300)) {
                        dataSource.connection.use { blocked ->
                            blocked.autoCommit = false
                            // Shorter than the pool-wide timeout so that the test does not wait 20 seconds.
                            blocked.executeUpdate("SET LOCAL statement_timeout = '2s'")
                            blocked.executeUpdate(DEDUCT_ONE)
                            blocked.commit()
                        }
                    }
                }

                assertEquals(0, lockWaitProbe.waitingBackends(), "a worker still waits for the lock")
            } finally {
                lockHolder.rollback()
            }
        }

        // Nothing was written after the run returned: the holder rolled back and the worker was cancelled.
        assertEquals(0, fixture.inventory(DELUXE_DOUBLE, STAY_DATE)?.sold)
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
