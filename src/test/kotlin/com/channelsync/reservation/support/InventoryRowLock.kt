package com.channelsync.reservation.support

import java.sql.Connection
import java.time.LocalDate
import javax.sql.DataSource

/**
 * A test transaction that holds the lock of one inventory row.
 *
 * Requests that reach the row wait until [release], which lets a scenario confirm with [LockWaitProbe]
 * that the requests really overlap before any of them commits. Closing releases the lock as well, so
 * a failed assertion never leaves requests waiting until the statement timeout.
 */
class InventoryRowLock private constructor(
    private val connection: Connection,
    /** Backend pid of the holding transaction, as [LockWait.blockedBy] reports it. */
    val pid: Int,
) : AutoCloseable {
    /** Ends the holding transaction without changes. Calling it again does nothing. */
    fun release() {
        connection.rollback()
    }

    /**
     * Runs [block] while the lock is held and releases the lock when [block] fails.
     *
     * Requests that wait on the row would otherwise keep waiting until the statement timeout before
     * the failure reaches the test.
     */
    fun <T> releaseIfFails(block: () -> T): T {
        var succeeded = false
        try {
            return block().also { succeeded = true }
        } finally {
            if (!succeeded) release()
        }
    }

    override fun close() {
        connection.use { it.rollback() }
    }

    companion object {
        /**
         * Locks the row of [roomTypeId] on [stayDate] in a new transaction.
         *
         * @throws IllegalStateException when the date is not open
         */
        fun acquire(
            dataSource: DataSource,
            roomTypeId: Long,
            stayDate: LocalDate,
        ): InventoryRowLock {
            val connection = dataSource.connection
            var acquired = false
            try {
                connection.autoCommit = false
                val locked =
                    connection
                        .prepareStatement(
                            "SELECT 1 FROM room_inventory WHERE room_type_id = ? AND stay_date = ? FOR UPDATE",
                        ).use { statement ->
                            statement.setLong(1, roomTypeId)
                            statement.setObject(2, stayDate)
                            statement.executeQuery().use { it.next() }
                        }
                check(locked) { "Inventory of room type $roomTypeId on $stayDate is not open" }
                val pid = connection.queryForString("SELECT pg_backend_pid()").toInt()
                acquired = true
                return InventoryRowLock(connection, pid)
            } finally {
                if (!acquired) connection.close()
            }
        }
    }
}
