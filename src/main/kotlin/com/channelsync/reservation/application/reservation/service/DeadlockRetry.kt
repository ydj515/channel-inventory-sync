package com.channelsync.reservation.application.reservation.service

import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicLong

private const val DEADLOCK_DETECTED = "40P01"

/**
 * Runs a whole write transaction again when the database chose it as a deadlock victim (rule 3).
 *
 * Every write path locks rows in the same order, so deadlocks should not happen; this is the safety net.
 * It must wrap the transaction from outside: after 40P01 the transaction is aborted and only a new one
 * can succeed. Callers pass the same command to every attempt, so the receipt time taken before the
 * first attempt is kept.
 *
 * [retries] counts the attempts after a deadlock, across all requests, so that a test or a load run can
 * check that the lock order kept it at zero.
 */
class DeadlockRetry(
    private val maxAttempts: Int,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1, got $maxAttempts" }
    }

    private val retryCount = AtomicLong()

    /** Attempts made again after a deadlock since the application started. */
    val retries: Long
        get() = retryCount.get()

    /**
     * Runs [transaction] up to `maxAttempts` times while it fails with a deadlock.
     *
     * Any other failure, and the deadlock of the last attempt, is rethrown as it is.
     */
    fun <T> run(transaction: () -> T): T = attempt(1, transaction)

    private tailrec fun <T> attempt(
        number: Int,
        transaction: () -> T,
    ): T {
        val outcome = runCatching(transaction)
        val failure = outcome.exceptionOrNull()
        if (failure == null || !failure.isDeadlock() || number >= maxAttempts) return outcome.getOrThrow()
        retryCount.incrementAndGet()
        log.warn("Deadlock in attempt {} of {}, running the transaction again", number, maxAttempts)
        return attempt(number + 1, transaction)
    }

    private fun Throwable.isDeadlock(): Boolean =
        generateSequence(this) { it.cause }.any { it is SQLException && it.sqlState == DEADLOCK_DETECTED }

    private companion object {
        private val log = LoggerFactory.getLogger(DeadlockRetry::class.java)
    }
}
