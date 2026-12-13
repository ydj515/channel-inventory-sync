package com.channelsync.reservation.domain.outbox.model

import java.time.Duration

// Caps the exponent of the doubling factor used for the retry wait at 30.
private const val MAX_DOUBLING = 30

/**
 * When a failed delivery is tried again (rule 9).
 *
 * The wait starts at [backoff] and doubles with each failure up to [maxBackoff]. After [alertThreshold]
 * failures the row is not given up: an alert is raised once, and the row is retried every
 * [exhaustedInterval] until it is delivered or a higher version supersedes it.
 */
data class DeliveryRetryPolicy(
    val backoff: Duration,
    val maxBackoff: Duration,
    val alertThreshold: Int,
    val exhaustedInterval: Duration,
) {
    init {
        // The retry time is stored to the millisecond: a shorter wait would be none at all.
        require(backoff >= Duration.ofMillis(1)) { "backoff must be at least 1ms, got $backoff" }
        require(maxBackoff >= backoff) { "maxBackoff $maxBackoff is below backoff $backoff" }
        require(alertThreshold >= 1) { "alertThreshold must be at least 1, got $alertThreshold" }
        require(exhaustedInterval >= maxBackoff) { "exhaustedInterval $exhaustedInterval is below $maxBackoff" }
    }

    /**
     * Whether the [failures]th failure is the one that reaches [alertThreshold], true for that failure
     * only: the alert to hand the row over to reconciliation or manual reprocessing is raised once, and
     * the failures after it are retried every [exhaustedInterval] without a new alert.
     */
    fun shouldAlertOnFailure(failures: Int): Boolean = failures == alertThreshold

    /** The wait after the [failures]th failure of a row, counted from the time it failed. */
    fun retryDelay(failures: Int): Duration {
        require(failures >= 1) { "A retry follows a failure, got $failures failures" }
        if (failures >= alertThreshold) return exhaustedInterval
        val doubled = backoff.multipliedBy(1L shl (failures - 1).coerceAtMost(MAX_DOUBLING))
        return minOf(doubled, maxBackoff)
    }
}
