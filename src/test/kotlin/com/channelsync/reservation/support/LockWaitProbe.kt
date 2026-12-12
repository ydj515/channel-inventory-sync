package com.channelsync.reservation.support

import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

private val DEFAULT_PROBE_TIMEOUT: Duration = Duration.ofSeconds(10)

/** A session that waits for a lock, and the sessions that hold or precede it on that lock. */
data class LockWait(
    val pid: Int,
    val waitEvent: String,
    val blockedBy: List<Int>,
)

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
     * Waiting sessions of the test database with the sessions blocking each of them, ordered by pid.
     *
     * The count alone cannot tell which lock a request reached. A scenario that expects "the create
     * waits on the inventory row, the cancel waits on the key row" asserts it through [LockWait.blockedBy]:
     * the create is blocked by the lock holder, the cancel by the create.
     */
    fun lockWaits(): List<LockWait> =
        jdbcClient
            .sql(
                """
                SELECT pid, wait_event, array_to_string(pg_blocking_pids(pid), ',') AS blocked_by
                  FROM pg_stat_activity
                 WHERE datname = current_database() AND wait_event_type = 'Lock'
                 ORDER BY pid
                """.trimIndent(),
            ).query { rs, _ ->
                LockWait(
                    pid = rs.getInt("pid"),
                    waitEvent = rs.getString("wait_event"),
                    blockedBy =
                        rs
                            .getString("blocked_by")
                            .split(',')
                            .filter { it.isNotEmpty() }
                            .map { it.toInt() },
                )
            }.list()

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
