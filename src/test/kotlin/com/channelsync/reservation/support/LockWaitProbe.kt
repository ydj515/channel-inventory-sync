package com.channelsync.reservation.support

import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

private val DEFAULT_PROBE_TIMEOUT: Duration = Duration.ofSeconds(10)

/**
 * Observes which database sessions are waiting for a lock.
 *
 * Scenarios whose outcome depends on arrival order must not order requests with `Thread.sleep`. They
 * hold a lock, start a request, and use this probe to confirm that the request has reached the lock
 * before they release it.
 */
class LockWaitProbe(
    private val jdbcClient: JdbcClient,
) {
    /** Number of sessions of the test database that are blocked on a row, key or transaction lock. */
    fun waitingBackends(): Int =
        jdbcClient
            .sql(
                """
                SELECT count(*)
                  FROM pg_stat_activity
                 WHERE datname = current_database() AND wait_event_type = 'Lock'
                """.trimIndent(),
            ).query(Int::class.java)
            .single()

    /**
     * Returns once exactly [expected] sessions wait for a lock.
     *
     * @throws IllegalStateException when the count is not reached within [timeout]
     */
    fun awaitWaitingBackends(
        expected: Int,
        timeout: Duration = DEFAULT_PROBE_TIMEOUT,
    ) {
        awaitUntil(timeout, { "${waitingBackends()} sessions wait for a lock, expected $expected" }) {
            waitingBackends() == expected
        }
    }
}
