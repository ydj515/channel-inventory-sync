package com.channelsync.reservation.support

import com.zaxxer.hikari.HikariDataSource
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

private val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(30)

/**
 * How long a finished run waits for its worker threads to end.
 *
 * A worker blocked inside a JDBC call does not react to an interrupt; it ends when the database cancels
 * the statement at [TEST_STATEMENT_TIMEOUT_SECONDS]. The grace period therefore has to be longer.
 */
private val TERMINATION_GRACE: Duration = Duration.ofSeconds(TEST_STATEMENT_TIMEOUT_SECONDS + 5L)

/**
 * Runs requests on separate threads that all leave a shared start gate at the same moment.
 *
 * A concurrency test proves nothing when the requests do not actually overlap, so the runner refuses
 * to start in the two cases that hide contention:
 * - more requests than the pool can serve at once, which would queue at the pool;
 * - a pool that is still filling, which would hand out connections one after another.
 *
 * [threadFactory] exists so that a test can hold one worker back and observe the start gate.
 */
class ConcurrentRequestRunner(
    private val dataSource: HikariDataSource,
    private val threadFactory: ThreadFactory = Executors.defaultThreadFactory(),
) {
    /** Requests that can each hold a connection while [RESERVED_CONNECTIONS] stay free for the test. */
    val maxConcurrency: Int
        get() = dataSource.maximumPoolSize - RESERVED_CONNECTIONS

    /**
     * Runs [tasks] concurrently and returns one outcome per task, in task order.
     *
     * A task that throws ends up as a failed [Result] instead of failing the run, so a test can count
     * expected and unexpected failures separately.
     *
     * @throws IllegalArgumentException when [tasks] is empty or larger than [maxConcurrency]
     * @throws java.util.concurrent.TimeoutException when a task does not finish within [timeout]
     * @throws IllegalStateException when a worker is still running after the run ended
     */
    fun <T> runConcurrently(
        tasks: List<() -> T>,
        timeout: Duration = DEFAULT_TIMEOUT,
    ): List<Result<T>> = start(tasks, timeout).use { it.await() }

    /** Runs [task] [count] times concurrently, passing each run its index from 0. */
    fun <T> runConcurrently(
        count: Int,
        timeout: Duration = DEFAULT_TIMEOUT,
        task: (index: Int) -> T,
    ): List<Result<T>> = runConcurrently(List(count) { index -> { task(index) } }, timeout)

    /**
     * Releases [tasks] through the start gate and returns while they are still running.
     *
     * For scenarios whose order is fixed by lock waits: start a request, confirm with [LockWaitProbe]
     * that it waits on the lock held by the test, then release the lock and [RunningRequests.await].
     * The caller must close the returned handle, normally with `use`.
     *
     * When no handle is returned (a worker thread could not be created, the workers did not reach the
     * gate in time, or the calling thread was interrupted), the workers created so far are stopped
     * before the failure is thrown. Nobody else could stop them: they wait at a gate that never opens.
     *
     * @throws IllegalArgumentException when [tasks] is empty or larger than [maxConcurrency]
     * @throws IllegalStateException when the workers do not reach the start gate within [timeout]
     */
    fun <T> start(
        tasks: List<() -> T>,
        timeout: Duration = DEFAULT_TIMEOUT,
    ): RunningRequests<T> {
        require(tasks.isNotEmpty()) { "At least one task is required" }
        require(tasks.size <= maxConcurrency) {
            "${tasks.size} concurrent tasks exceed the $maxConcurrency connections the pool can serve at once"
        }
        val deadline = System.nanoTime() + timeout.toNanos()
        awaitIdleConnections(required = tasks.size, deadline = deadline)

        val ready = CountDownLatch(tasks.size)
        val startGate = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(tasks.size, threadFactory)
        var started = false
        try {
            val futures =
                tasks.map { task ->
                    executor.submit(
                        Callable {
                            ready.countDown()
                            startGate.await()
                            runCatching(task)
                        },
                    )
                }
            check(ready.await(remainingNanos(deadline), TimeUnit.NANOSECONDS)) {
                "Worker threads did not reach the start gate in time"
            }
            startGate.countDown()
            started = true
            return RunningRequests(executor, futures, deadline)
        } finally {
            if (!started) stopAndAwaitWorkers(executor)
        }
    }

    private fun awaitIdleConnections(
        required: Int,
        deadline: Long,
    ) {
        val pool = checkNotNull(dataSource.hikariPoolMXBean) { "Connection pool has not been started" }
        awaitUntil(
            timeout = Duration.ofNanos(remainingNanos(deadline)),
            describeFailure = { "Only ${pool.idleConnections} idle connections for $required concurrent tasks" },
        ) { pool.idleConnections >= required }
    }
}

/** Requests that left the start gate. Closing the handle stops the workers and waits for them to end. */
class RunningRequests<T> internal constructor(
    private val executor: ExecutorService,
    private val futures: List<Future<Result<T>>>,
    private val deadline: Long,
) : AutoCloseable {
    /**
     * Waits for every request and returns one outcome per task, in task order.
     *
     * @throws java.util.concurrent.TimeoutException when a task does not finish before the run's deadline
     */
    fun await(): List<Result<T>> = futures.map { it.get(remainingNanos(deadline), TimeUnit.NANOSECONDS) }

    /**
     * Interrupts workers that are still running and waits until they have ended.
     *
     * Returning earlier would let a leftover worker commit into the tables of the next test, turning
     * one failure into several unrelated ones.
     *
     * @throws IllegalStateException when a worker is still running after the grace period
     */
    override fun close() {
        stopAndAwaitWorkers(executor)
    }
}

private fun stopAndAwaitWorkers(executor: ExecutorService) {
    executor.shutdownNow()
    check(executor.awaitTermination(TERMINATION_GRACE.toNanos(), TimeUnit.NANOSECONDS)) {
        "Workers are still running after the run ended; their transactions can leak into the next test"
    }
}

private fun remainingNanos(deadline: Long): Long = (deadline - System.nanoTime()).coerceAtLeast(0)
