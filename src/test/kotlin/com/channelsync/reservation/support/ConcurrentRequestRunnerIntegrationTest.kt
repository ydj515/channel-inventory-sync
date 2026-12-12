package com.channelsync.reservation.support

import com.channelsync.reservation.POSTGRES_MAX_CONNECTIONS
import com.zaxxer.hikari.HikariConfig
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
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val BARRIER_TIMEOUT_SECONDS = 20L
private const val RUN_TIMEOUT_SECONDS = 20L
private val THREAD_STATE_TIMEOUT: Duration = Duration.ofSeconds(10)
private const val THREAD_JOIN_MILLIS = 5_000L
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
        val gatedRunner = runnerHoldingLastWorker(taskCount, workers, lastWorkerMayProceed)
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

    /**
     * Counterexample: when start() cleans up only on a timeout, the interrupt leaves it without a
     * handle while the first workers stay parked at a gate that never opens, and this test fails.
     */
    @Test
    fun `interrupted start stops the workers that already wait at the start gate`() {
        val taskCount = 5
        val lastWorkerMayProceed = CountDownLatch(1)
        val workers = CopyOnWriteArrayList<Thread>()
        val gatedRunner = runnerHoldingLastWorker(taskCount, workers, lastWorkerMayProceed)
        val requestsStarted = AtomicInteger()
        val outcome = CompletableFuture<Result<Unit>>()
        val caller =
            Thread {
                outcome.complete(
                    runCatching {
                        gatedRunner.start(List(taskCount) { { requestsStarted.incrementAndGet() } }).use { }
                    },
                )
            }

        caller.start()
        try {
            awaitUntil(THREAD_STATE_TIMEOUT, { "workers did not park: ${workers.map { it.state }}" }) {
                workers.size == taskCount && workers.all { it.state == Thread.State.WAITING }
            }
            caller.interrupt()
            // The last worker is still held by this test, so only the cleanup of start() can end the others.
            awaitUntil(THREAD_STATE_TIMEOUT, { "workers at the gate survived: ${workers.map { it.state }}" }) {
                workers.dropLast(1).all { it.state == Thread.State.TERMINATED }
            }
        } finally {
            lastWorkerMayProceed.countDown()
        }

        assertIs<InterruptedException>(outcome.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS).exceptionOrNull())
        awaitUntil(THREAD_STATE_TIMEOUT, { "a worker survived: ${workers.map { it.state }}" }) {
            workers.all { it.state == Thread.State.TERMINATED }
        }
        assertEquals(0, requestsStarted.get(), "a request ran although the start was interrupted")
    }

    /**
     * Counterexample: without the cleanup, the two workers created before the failure stay parked at
     * the start gate, and this test fails.
     */
    @Test
    fun `start that fails while creating workers stops the workers it already created`() {
        val workers = CopyOnWriteArrayList<Thread>()
        val failingOnThirdWorker =
            ThreadFactory { work ->
                check(workers.size < 2) { "no thread for the third worker" }
                Thread(work).also {
                    it.isDaemon = true
                    workers += it
                }
            }
        val pool = dataSource.unwrap(HikariDataSource::class.java)
        val failingRunner = ConcurrentRequestRunner(pool, failingOnThirdWorker)

        val failure = assertFailsWith<IllegalStateException> { failingRunner.start(List(3) { { } }).use { } }

        assertEquals("no thread for the third worker", failure.message)
        assertEquals(2, workers.size)
        awaitUntil(THREAD_STATE_TIMEOUT, { "a worker survived: ${workers.map { it.state }}" }) {
            workers.all { it.state == Thread.State.TERMINATED }
        }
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
     *
     * The lock wait is confirmed before the timeout is asserted. Otherwise a worker that was scheduled
     * late would time out without ever reaching the database, and the test would pass for any close().
     */
    @Test
    fun `timed-out run returns only after its blocked worker has ended`() {
        fixture.openInventory(DELUXE_DOUBLE, STAY_DATE, total = 10)
        val workers = CopyOnWriteArrayList<Thread>()
        val trackingRunner = runnerTrackingWorkers(workers)

        dataSource.connection.use { lockHolder ->
            lockHolder.autoCommit = false
            lockHolder.executeUpdate(DEDUCT_ONE)
            val lockHolderPid = lockHolder.queryForString("SELECT pg_backend_pid()").toInt()
            try {
                trackingRunner.start(listOf(::deductWithShortStatementTimeout), Duration.ofSeconds(1)).use { running ->
                    lockWaitProbe.awaitWaitingBackends(expected = 1)
                    assertEquals(listOf(listOf(lockHolderPid)), lockWaitProbe.lockWaits().map { it.blockedBy })
                    assertFailsWith<TimeoutException> { running.await() }
                }

                // close() has returned while the lock is still held: the worker ended by cancellation.
                assertEquals(0, lockWaitProbe.waitingBackends(), "a worker still waits for the lock")
                workers.single().join(THREAD_JOIN_MILLIS)
                assertFalse(workers.single().isAlive, "the worker thread outlived the run")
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

    /**
     * Counterexample: when each start() only checks its own task count, the second run is accepted
     * although both runs together need more connections than the pool can serve, and this test fails.
     */
    @Test
    fun `refuses an overlapping run when both runs together exceed what the pool can serve`() {
        val firstRunSize = 60
        val firstRunMayEnd = CountDownLatch(1)

        runner.start(List(firstRunSize) { { firstRunMayEnd.await() } }).use { firstRun ->
            try {
                assertFailsWith<IllegalArgumentException> {
                    runner.start(List(MAX_CONCURRENT_REQUESTS - firstRunSize + 1) { { } }).use { }
                }
                val fittingRun = runner.start(List(MAX_CONCURRENT_REQUESTS - firstRunSize) { { } })
                fittingRun.use { assertTrue(it.await().all { outcome -> outcome.isSuccess }) }
            } finally {
                firstRunMayEnd.countDown()
            }
            assertTrue(firstRun.await().all { it.isSuccess })
        }

        // Closing a run gives its capacity back.
        assertEquals(MAX_CONCURRENT_REQUESTS, runner.runConcurrently(MAX_CONCURRENT_REQUESTS) { it }.size)
    }

    /**
     * The first run has left the start gate but has not taken a connection yet when the second run
     * starts. Both runs then go to the database together and none of their requests may queue at the pool.
     */
    @Test
    fun `overlapping runs that fit together each hold their own connection at the same moment`() {
        val firstRunSize = 60
        val firstRunMayConnect = CountDownLatch(1)
        val allConnected = CyclicBarrier(MAX_CONCURRENT_REQUESTS)
        val connectAndMeet: () -> String = {
            dataSource.connection.use { connection ->
                val backendPid = connection.queryForString("SELECT pg_backend_pid()")
                allConnected.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                backendPid
            }
        }
        val connectWhenReleased: () -> String = {
            firstRunMayConnect.await()
            connectAndMeet()
        }

        val results =
            runner.start(List(firstRunSize) { connectWhenReleased }).use { firstRun ->
                runner.start(List(MAX_CONCURRENT_REQUESTS - firstRunSize) { connectAndMeet }).use { secondRun ->
                    firstRunMayConnect.countDown()
                    firstRun.await() + secondRun.await()
                }
            }

        val failures = results.mapNotNull { it.exceptionOrNull() }
        assertTrue(failures.isEmpty(), "requests failed: $failures")
        assertEquals(MAX_CONCURRENT_REQUESTS, results.map { it.getOrThrow() }.toSet().size)
    }

    /**
     * Counterexample: when start() only asks for as many idle connections as it has tasks, a pool that
     * holds one connection satisfies a one-task run, and this test fails.
     */
    @Test
    fun `refuses to start while the pool is not filled to its configured size`() {
        val shared = sharedPool()
        val config =
            HikariConfig().apply {
                jdbcUrl = shared.jdbcUrl
                username = shared.username
                password = shared.password
                maximumPoolSize = RESERVED_CONNECTIONS + 2
                minimumIdle = 1
            }

        HikariDataSource(config).use { partlyFilledPool ->
            val smallRunner = ConcurrentRequestRunner(partlyFilledPool, poolFillTimeout = Duration.ofMillis(500))
            val doNothing: () -> Unit = {}

            val failure = assertFailsWith<IllegalStateException> { smallRunner.start(listOf(doNothing)).use { } }

            // The message tells this refusal apart from the other IllegalStateExceptions of start().
            assertContains(failure.message.orEmpty(), "of ${config.maximumPoolSize} connections")
        }
    }

    /**
     * Counterexample: when the capacity is given back by close() after it has waited for the workers,
     * an interrupt during that wait loses the capacity for good, and the last run of this test is refused.
     */
    @Test
    fun `capacity returns when the workers end even if closing the run was interrupted`() {
        val workers = CopyOnWriteArrayList<Thread>()
        val isolatedRunner = runnerTrackingWorkers(workers)
        val workerMayEnd = CountDownLatch(1)
        // Like a worker blocked in a JDBC call, this task does not end when it is interrupted.
        val ignoringInterrupts = {
            var released = false
            while (!released) released = runCatching { workerMayEnd.await() }.isSuccess
        }
        val running = isolatedRunner.start(listOf(ignoringInterrupts))
        val closeOutcome = CompletableFuture<Result<Unit>>()
        val closer = Thread { closeOutcome.complete(runCatching { running.close() }) }

        try {
            closer.start()
            awaitUntil(THREAD_STATE_TIMEOUT, { "close() did not wait for the worker: ${closer.state}" }) {
                closer.state == Thread.State.TIMED_WAITING
            }
            closer.interrupt()
            assertIs<InterruptedException>(closeOutcome.get(RUN_TIMEOUT_SECONDS, TimeUnit.SECONDS).exceptionOrNull())
            assertFailsWith<IllegalArgumentException>("the running worker still counts against the pool") {
                isolatedRunner.start(List(MAX_CONCURRENT_REQUESTS) { { } }).use { }
            }
        } finally {
            workerMayEnd.countDown()
        }

        workers.single().join(THREAD_JOIN_MILLIS)
        assertFalse(workers.single().isAlive)
        val results = isolatedRunner.runConcurrently(MAX_CONCURRENT_REQUESTS) { it }
        assertEquals(MAX_CONCURRENT_REQUESTS, results.size)
    }

    @Test
    fun `refuses an empty task list`() {
        assertFailsWith<IllegalArgumentException> {
            runner.runConcurrently(emptyList<() -> Unit>())
        }
    }

    private fun sharedPool(): HikariDataSource = dataSource.unwrap(HikariDataSource::class.java)

    /** A runner with its own capacity count that records its worker threads in [workers]. */
    private fun runnerTrackingWorkers(workers: MutableList<Thread>): ConcurrentRequestRunner =
        ConcurrentRequestRunner(sharedPool(), ThreadFactory { work -> Thread(work).also { workers += it } })

    /** One transaction that waits for the inventory row and is cancelled by the database after 3 seconds. */
    private fun deductWithShortStatementTimeout() {
        dataSource.connection.use { blocked ->
            blocked.autoCommit = false
            // Shorter than the pool-wide timeout so that the test does not wait 20 seconds,
            // longer than the run timeout so that the run times out while the worker is still blocked.
            blocked.executeUpdate("SET LOCAL statement_timeout = '3s'")
            blocked.executeUpdate(DEDUCT_ONE)
            blocked.commit()
        }
    }

    /** A runner whose last worker thread stays parked until [lastWorkerMayProceed] opens. */
    private fun runnerHoldingLastWorker(
        taskCount: Int,
        workers: MutableList<Thread>,
        lastWorkerMayProceed: CountDownLatch,
    ): ConcurrentRequestRunner {
        val holdingLastWorker =
            ThreadFactory { work ->
                val isLastWorker = workers.size == taskCount - 1
                Thread {
                    if (isLastWorker) lastWorkerMayProceed.await()
                    work.run()
                }.also {
                    it.isDaemon = true
                    workers += it
                }
            }
        return ConcurrentRequestRunner(dataSource.unwrap(HikariDataSource::class.java), holdingLastWorker)
    }
}
