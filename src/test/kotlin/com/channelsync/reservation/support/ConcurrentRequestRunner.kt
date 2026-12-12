package com.channelsync.reservation.support

import com.zaxxer.hikari.HikariDataSource
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(30)

/** A pool of 110 connections needs several seconds after startup before all of them are open. */
private val DEFAULT_POOL_FILL_TIMEOUT: Duration = Duration.ofSeconds(30)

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
 * - more requests than the pool can serve at once, which would queue at the pool. Runs that are
 *   still open count as well, so overlapping [start] calls cannot exceed the pool together;
 * - a pool that is not filled to its configured size, which would open connections one after another
 *   while the requests wait.
 *
 * The count of open runs belongs to one runner instance. Runs that overlap must be started through
 * the same instance; a second runner on the same pool does not see them.
 *
 * [threadFactory] exists so that a test can hold one worker back and observe the start gate.
 * [poolFillTimeout] is separate from the timeout of a run, so that a short run timeout does not fail
 * because the first run of a JVM has to wait for the pool.
 */
class ConcurrentRequestRunner(
    private val dataSource: HikariDataSource,
    private val threadFactory: ThreadFactory = Executors.defaultThreadFactory(),
    private val poolFillTimeout: Duration = DEFAULT_POOL_FILL_TIMEOUT,
) {
    /** Tasks of runs whose worker threads have not all ended yet. */
    private val openTasks = AtomicInteger()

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
     * When no handle is returned (the pool is not ready, a worker thread could not be created, the
     * workers did not reach the gate in time, or the calling thread was interrupted), the workers
     * created so far are stopped before the failure is thrown. Nobody else could stop them: they wait
     * at a gate that never opens.
     *
     * @throws IllegalArgumentException when [tasks] is empty, or when [tasks] together with the tasks of
     *   runs that are still open are more than [maxConcurrency]
     * @throws IllegalStateException when the pool is not filled within the pool fill timeout or the
     *   workers do not reach the start gate within [timeout]
     */
    fun <T> start(
        tasks: List<() -> T>,
        timeout: Duration = DEFAULT_TIMEOUT,
    ): RunningRequests<T> {
        require(tasks.isNotEmpty()) { "At least one task is required" }
        reserveCapacity(tasks.size)
        val executor = executorReturningCapacity(tasks.size)
        val ready = CountDownLatch(tasks.size)
        val startGate = CountDownLatch(1)
        var started = false
        try {
            awaitFilledPool(required = tasks.size)
            // The run's timeout starts only now: waiting for the pool is not part of the run.
            val deadline = System.nanoTime() + timeout.toNanos()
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

    /**
     * Counts [taskCount] against [maxConcurrency] together with the runs that are still open.
     *
     * The idle connection check alone does not see them: a run that has just left the start gate has
     * not taken its connections yet, so a second run would still find the whole pool idle.
     */
    private fun reserveCapacity(taskCount: Int) {
        val open = openTasks.addAndGet(taskCount)
        if (open > maxConcurrency) {
            openTasks.addAndGet(-taskCount)
            throw IllegalArgumentException(
                "$taskCount concurrent tasks, with ${open - taskCount} tasks of runs that are still open, " +
                    "exceed the $maxConcurrency connections the pool can serve at once",
            )
        }
    }

    /**
     * A fixed pool of [taskCount] workers that gives the capacity back when its last worker has ended.
     *
     * The capacity is tied to the executor and not to closing the run: closing can be interrupted while
     * it waits for the workers, and then nothing else would ever give the capacity back.
     */
    private fun executorReturningCapacity(taskCount: Int): ExecutorService =
        object : ThreadPoolExecutor(
            taskCount,
            taskCount,
            0L,
            TimeUnit.MILLISECONDS,
            LinkedBlockingQueue(),
            threadFactory,
        ) {
            override fun terminated() {
                openTasks.addAndGet(-taskCount)
            }
        }

    /**
     * Waits until the pool holds all of its connections and [required] of them are idle.
     *
     * Idle connections alone are not enough when runs overlap: a run that has just left the start gate
     * has not taken its connections yet, so the same idle connections would be counted for both runs.
     * In a full pool the capacity check already guarantees a connection for every open task.
     */
    private fun awaitFilledPool(required: Int) {
        val pool = checkNotNull(dataSource.hikariPoolMXBean) { "Connection pool has not been started" }
        val poolSize = dataSource.maximumPoolSize
        awaitUntil(
            timeout = poolFillTimeout,
            describeFailure = {
                "Pool holds ${pool.totalConnections} of $poolSize connections, ${pool.idleConnections} idle, " +
                    "for $required concurrent tasks"
            },
        ) { pool.totalConnections >= poolSize && pool.idleConnections >= required }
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
     * one failure into several unrelated ones. The capacity of the run is given back when its last
     * worker ends; workers that outlive the grace period keep counting against the pool.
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
