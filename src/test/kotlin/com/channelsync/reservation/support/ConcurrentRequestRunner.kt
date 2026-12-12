package com.channelsync.reservation.support

import com.zaxxer.hikari.HikariDataSource
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(30)
private const val POOL_POLL_INTERVAL_MILLIS = 20L

/**
 * Runs requests on separate threads that all leave a shared start gate at the same moment.
 *
 * A concurrency test proves nothing when the requests do not actually overlap, so the runner refuses
 * to start in the two cases that hide contention:
 * - more requests than the pool can serve at once, which would queue at the pool;
 * - a pool that is still filling, which would hand out connections one after another.
 */
class ConcurrentRequestRunner(
    private val dataSource: HikariDataSource,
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
     */
    fun <T> runConcurrently(
        tasks: List<() -> T>,
        timeout: Duration = DEFAULT_TIMEOUT,
    ): List<Result<T>> {
        require(tasks.isNotEmpty()) { "At least one task is required" }
        require(tasks.size <= maxConcurrency) {
            "${tasks.size} concurrent tasks exceed the $maxConcurrency connections the pool can serve at once"
        }
        val deadline = System.nanoTime() + timeout.toNanos()
        awaitIdleConnections(required = tasks.size, deadline = deadline)

        val ready = CountDownLatch(tasks.size)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(tasks.size)
        try {
            val futures =
                tasks.map { task ->
                    executor.submit(
                        Callable {
                            ready.countDown()
                            start.await()
                            runCatching(task)
                        },
                    )
                }
            check(ready.await(remainingNanos(deadline), TimeUnit.NANOSECONDS)) {
                "Worker threads did not reach the start gate in time"
            }
            start.countDown()
            return futures.map { it.get(remainingNanos(deadline), TimeUnit.NANOSECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    /** Runs [task] [count] times concurrently, passing each run its index from 0. */
    fun <T> runConcurrently(
        count: Int,
        timeout: Duration = DEFAULT_TIMEOUT,
        task: (index: Int) -> T,
    ): List<Result<T>> = runConcurrently(List(count) { index -> { task(index) } }, timeout)

    private fun awaitIdleConnections(
        required: Int,
        deadline: Long,
    ) {
        val pool = checkNotNull(dataSource.hikariPoolMXBean) { "Connection pool has not been started" }
        while (pool.idleConnections < required) {
            check(System.nanoTime() < deadline) {
                "Only ${pool.idleConnections} idle connections for $required concurrent tasks"
            }
            Thread.sleep(POOL_POLL_INTERVAL_MILLIS)
        }
    }

    private fun remainingNanos(deadline: Long): Long = (deadline - System.nanoTime()).coerceAtLeast(0)
}
