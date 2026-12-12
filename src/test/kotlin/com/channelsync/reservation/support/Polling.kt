package com.channelsync.reservation.support

import java.time.Duration

private const val POLL_INTERVAL_MILLIS = 10L

/**
 * Polls [condition] until it holds.
 *
 * For waiting on a state that is observable but not signalled, such as a session reaching a lock.
 * It does not order events by elapsed time: the caller continues only once the state is confirmed.
 *
 * @throws IllegalStateException with [describeFailure] when [condition] does not hold within [timeout]
 */
fun awaitUntil(
    timeout: Duration,
    describeFailure: () -> String,
    condition: () -> Boolean,
) {
    val deadline = System.nanoTime() + timeout.toNanos()
    while (!condition()) {
        check(System.nanoTime() < deadline, describeFailure)
        Thread.sleep(POLL_INTERVAL_MILLIS)
    }
}
