package com.channelsync.reservation.support

import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

private val DEFAULT_PROBE_TIMEOUT: Duration = Duration.ofSeconds(10)

/**
 * A session that waits for a lock: the statement it is executing and the sessions that hold or
 * precede it on that lock.
 */
data class LockWait(
    val pid: Int,
    val waitEvent: String,
    val blockedBy: List<Int>,
    val query: String,
) {
    /**
     * Whether the waiting statement contains [fragment], ignoring case and line breaks.
     *
     * Scenario tests do not know how the application formats its SQL, only which statement a request
     * should wait in, e.g. `insert into reservation` or `update room_inventory`.
     */
    fun runs(fragment: String): Boolean = query.lowercase().replace(WHITESPACE, " ").contains(fragment.lowercase())
}

private val WHITESPACE = Regex("\\s+")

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
     * Waiting sessions of the test database, ordered by pid.
     *
     * Neither the count nor [LockWait.blockedBy] tells which lock a request reached: a cancel that
     * wrongly queues on the inventory row behind a create is blocked by that create, exactly like a
     * cancel that waits on the create's key row. A scenario that expects "the create waits on the
     * inventory row, the cancel waits on the key row" therefore asserts [LockWait.query] as well:
     * the create is blocked by the lock holder inside its inventory UPDATE, the cancel is blocked by
     * the create inside its key INSERT.
     */
    fun lockWaits(): List<LockWait> =
        jdbcClient
            .sql(
                """
                SELECT pid, wait_event, query, array_to_string(pg_blocking_pids(pid), ',') AS blocked_by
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
                    query = rs.getString("query"),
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
