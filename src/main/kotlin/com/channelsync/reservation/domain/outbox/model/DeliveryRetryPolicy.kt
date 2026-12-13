package com.channelsync.reservation.domain.outbox.model

import java.time.Duration

// 2^30 times any backoff of a second or more is far past any max backoff; a larger shift would overflow.
private const val MAX_DOUBLING = 30

/**
 * When a failed delivery is tried again (rule 9).
 *
 * The wait starts at [backoff] and doubles with each failure up to [maxBackoff]. After [maxAttempts]
 * failures the row is not given up: it is retried every [exhaustedInterval], until it is delivered or a
 * higher version supersedes it.
 */
data class DeliveryRetryPolicy(
    val backoff: Duration,
    val maxBackoff: Duration,
    val maxAttempts: Int,
    val exhaustedInterval: Duration,
) {
    init {
        // The retry time is stored to the millisecond: a shorter wait would be none at all.
        require(backoff >= Duration.ofMillis(1)) { "backoff must be at least 1ms, got $backoff" }
        require(maxBackoff >= backoff) { "maxBackoff $maxBackoff is below backoff $backoff" }
        require(maxAttempts >= 1) { "maxAttempts must be at least 1, got $maxAttempts" }
        require(exhaustedInterval >= maxBackoff) { "exhaustedInterval $exhaustedInterval is below $maxBackoff" }
    }

    /**
     * Whether the [failures]th failure is the one that reaches [maxAttempts]: the alert threshold, from
     * which the row is retried only every [exhaustedInterval] and is handed over to reconciliation or
     * manual reprocessing.
     */
    fun reachesLimit(failures: Int): Boolean = failures == maxAttempts

    /** The wait after the [failures]th failure of a row, counted from the time it failed. */
    fun retryDelay(failures: Int): Duration {
        require(failures >= 1) { "A retry follows a failure, got $failures failures" }
        if (failures >= maxAttempts) return exhaustedInterval
        val doubled = backoff.multipliedBy(1L shl (failures - 1).coerceAtMost(MAX_DOUBLING))
        return minOf(doubled, maxBackoff)
    }
}
