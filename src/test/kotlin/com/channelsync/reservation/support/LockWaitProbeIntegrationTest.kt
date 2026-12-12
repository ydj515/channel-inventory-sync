package com.channelsync.reservation.support

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private const val PID_TIMEOUT_SECONDS = 10L
private val STAY_DATE: LocalDate = LocalDate.of(2026, 12, 25)
private const val UPDATE_INVENTORY = "UPDATE room_inventory SET sold = sold + 1 WHERE stay_date = DATE '2026-12-25'"
private const val INSERT_KEY =
    "INSERT INTO reservation (channel, channel_reservation_id, status, received_at) " +
        "VALUES ('DIRECT', 'R-1', 'CANCELLED_BEFORE_CREATE', clock_timestamp()) " +
        "ON CONFLICT (channel, channel_reservation_id) DO NOTHING"

/**
 * Two requests queue behind a lock held by the test: the first one inserts the reservation key and
 * then waits on the inventory row, the second one runs a single statement. The probe has to tell on
 * which lock the second request waits, because the order of locks is what rule 3 fixes.
 */
@IntegrationTest
class LockWaitProbeIntegrationTest(
    @Autowired private val runner: ConcurrentRequestRunner,
    @Autowired private val lockWaitProbe: LockWaitProbe,
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val dataSource: DataSource,
) {
    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
    }

    @Test
    fun `request waiting on the reservation key is reported with its key insert`() {
        val waits = waitsWhenSecondRequestRuns(INSERT_KEY)

        assertEquals(listOf(waits.lockHolderPid), waits.first.blockedBy)
        assertContains(waits.first.query, "UPDATE room_inventory")
        assertEquals(listOf(waits.first.pid), waits.second.blockedBy)
        assertContains(waits.second.query, "INSERT INTO reservation")
    }

    /**
     * Counterexample for a lock order check: a second request that goes to the inventory row first has
     * the same blockers as one that waits on the key row. Only the statement tells them apart, so a
     * scenario that asserts the key INSERT fails for this request.
     */
    @Test
    fun `request waiting on the inventory row has the same blockers but is reported with its update`() {
        val waits = waitsWhenSecondRequestRuns(UPDATE_INVENTORY)

        assertEquals(listOf(waits.lockHolderPid), waits.first.blockedBy)
        assertEquals(listOf(waits.first.pid), waits.second.blockedBy)
        assertContains(waits.second.query, "UPDATE room_inventory")
        assertFalse("INSERT INTO reservation" in waits.second.query)
    }

    private data class ObservedWaits(
        val lockHolderPid: Int,
        val first: LockWait,
        val second: LockWait,
    )

    private fun waitsWhenSecondRequestRuns(secondStatement: String): ObservedWaits {
        fixture.openInventory(DELUXE_DOUBLE, STAY_DATE, total = 10)
        val firstPid = CompletableFuture<Int>()
        val secondPid = CompletableFuture<Int>()

        return dataSource.connection.use { lockHolder ->
            lockHolder.autoCommit = false
            lockHolder.executeUpdate(UPDATE_INVENTORY)
            val lockHolderPid = lockHolder.queryForString("SELECT pg_backend_pid()").toInt()

            runner.start(listOf { runInTransaction(firstPid, INSERT_KEY, UPDATE_INVENTORY) }).use { first ->
                lockWaitProbe.awaitWaitingBackends(expected = 1)
                runner.start(listOf { runInTransaction(secondPid, secondStatement) }).use { second ->
                    lockWaitProbe.awaitWaitingBackends(expected = 2)
                    val waits = lockWaitProbe.lockWaits().associateBy { it.pid }

                    lockHolder.commit()
                    first.await().single().getOrThrow()
                    second.await().single().getOrThrow()
                    ObservedWaits(
                        lockHolderPid = lockHolderPid,
                        first = waits.getValue(firstPid.get(PID_TIMEOUT_SECONDS, TimeUnit.SECONDS)),
                        second = waits.getValue(secondPid.get(PID_TIMEOUT_SECONDS, TimeUnit.SECONDS)),
                    )
                }
            }
        }
    }

    /** Publishes the backend pid, then runs [statements] in one transaction. */
    private fun runInTransaction(
        pid: CompletableFuture<Int>,
        vararg statements: String,
    ) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            pid.complete(connection.queryForString("SELECT pg_backend_pid()").toInt())
            statements.forEach { connection.executeUpdate(it) }
            connection.commit()
        }
    }
}
