package com.channelsync.reservation.support

import com.channelsync.reservation.domain.outbox.model.InventorySnapshot
import java.sql.Connection
import java.sql.SQLException
import java.time.LocalDate
import javax.sql.DataSource

/**
 * A test transaction that holds the lock of one row.
 *
 * Requests that reach the row wait until [release], which lets a scenario confirm with [LockWaitProbe]
 * that the requests really overlap before any of them commits. Closing releases the lock as well, so
 * a failed assertion never leaves requests waiting until the statement timeout.
 */
class RowLock private constructor(
    private val connection: Connection,
    /** Backend pid of the holding transaction, as [LockWait.blockedBy] reports it. */
    val pid: Int,
) : AutoCloseable {
    /** Ends the holding transaction without changes. Calling it again does nothing. */
    fun release() {
        connection.rollback()
    }

    /** Ends the holding transaction and keeps what it changed. */
    fun commit() {
        connection.commit()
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
         * Locks the inventory row of [roomTypeId] on [stayDate] in a new transaction.
         *
         * @throws IllegalStateException when the date is not open
         */
        fun onInventory(
            dataSource: DataSource,
            roomTypeId: Long,
            stayDate: LocalDate,
        ): RowLock =
            acquire(
                dataSource,
                "SELECT 1 FROM room_inventory WHERE room_type_id = ? AND stay_date = ? FOR UPDATE",
                listOf(roomTypeId, stayDate),
            ) { "Inventory of room type $roomTypeId on $stayDate is not open" }

        /**
         * Locks the inventory rows of [roomTypeId] on every one of [stayDates] in one new transaction,
         * in ascending date order. [release] lets every request that waits on any of them go at once.
         *
         * @throws IllegalStateException when one of the dates is not open
         */
        fun onInventoryDates(
            dataSource: DataSource,
            roomTypeId: Long,
            stayDates: List<LocalDate>,
        ): RowLock =
            acquire(
                dataSource,
                stayDates.sorted().map { stayDate ->
                    "SELECT 1 FROM room_inventory WHERE room_type_id = ? AND stay_date = ? FOR UPDATE" to
                        listOf(roomTypeId, stayDate)
                },
            ) { "Inventory of room type $roomTypeId is not open on every one of $stayDates" }

        /**
         * Takes one room of [stayDate] in a new transaction and holds the row until [commit] or [release].
         *
         * Stands for another reservation whose deduction has not committed yet: a request that reaches
         * the row waits, and after [commit] sees the room as taken.
         *
         * @throws IllegalStateException when the date is not open
         */
        fun deductingInventory(
            dataSource: DataSource,
            roomTypeId: Long,
            stayDate: LocalDate,
        ): RowLock =
            acquire(
                dataSource,
                """
                UPDATE room_inventory SET sold = sold + 1, version = version + 1
                 WHERE room_type_id = ? AND stay_date = ?
                RETURNING 1
                """.trimIndent(),
                listOf(roomTypeId, stayDate),
            ) { "Inventory of room type $roomTypeId on $stayDate is not open" }

        /**
         * Writes a snapshot delivery row in a new transaction and keeps it uncommitted until [commit].
         *
         * Stands for a transaction that took its outbox id early and commits late: other transactions
         * can take higher ids and commit first, and the row is invisible to the publisher until then.
         */
        fun insertingSnapshotDelivery(
            dataSource: DataSource,
            roomTypeId: Long,
            snapshot: InventorySnapshot,
        ): RowLock =
            acquire(
                dataSource,
                """
                INSERT INTO outbox_delivery (event_type, target_channel, room_type_id, stay_date, available, version)
                VALUES ('INVENTORY_SNAPSHOT', ?, ?, ?, ?, ?)
                RETURNING id
                """.trimIndent(),
                with(snapshot) { listOf(channelCode, roomTypeId, stayDate, available, version) },
            ) { "Could not write a delivery of $snapshot" }

        /**
         * Locks the reservation row of the key in a new transaction. Only a row lock: the row is not
         * changed, so an insert of the same key still finds it without waiting.
         *
         * @throws IllegalStateException when the key has no row
         */
        fun onReservation(
            dataSource: DataSource,
            channel: String,
            channelReservationId: String,
        ): RowLock =
            acquire(
                dataSource,
                "SELECT 1 FROM reservation WHERE channel = ? AND channel_reservation_id = ? FOR UPDATE",
                listOf(channel, channelReservationId),
            ) { "Reservation $channelReservationId of channel $channel does not exist" }

        /**
         * Whether the inventory row of [roomTypeId] on [stayDate] can be locked right now. Tries
         * FOR UPDATE NOWAIT in a new transaction and rolls it back; a row held by another transaction
         * answers `false` instead of waiting.
         */
        fun isInventoryRowFree(
            dataSource: DataSource,
            roomTypeId: Long,
            stayDate: LocalDate,
        ): Boolean =
            dataSource.connection.use { connection ->
                connection.autoCommit = false
                try {
                    connection
                        .prepareStatement(
                            "SELECT 1 FROM room_inventory WHERE room_type_id = ? AND stay_date = ? FOR UPDATE NOWAIT",
                        ).use { statement ->
                            statement.setLong(1, roomTypeId)
                            statement.setObject(2, stayDate)
                            statement.executeQuery().use { check(it.next()) { "Inventory on $stayDate is not open" } }
                        }
                    true
                } catch (exception: SQLException) {
                    if (exception.sqlState != LOCK_NOT_AVAILABLE) throw exception
                    false
                } finally {
                    connection.rollback()
                }
            }

        private fun acquire(
            dataSource: DataSource,
            lockingSql: String,
            parameters: List<Any>,
            missingRow: () -> String,
        ): RowLock = acquire(dataSource, listOf(lockingSql to parameters), missingRow)

        /** Runs each locking statement in order in one new transaction; each one must return a row. */
        private fun acquire(
            dataSource: DataSource,
            lockingStatements: List<Pair<String, List<Any>>>,
            missingRow: () -> String,
        ): RowLock {
            val connection = dataSource.connection
            var acquired = false
            try {
                connection.autoCommit = false
                lockingStatements.forEach { (lockingSql, parameters) ->
                    val locked =
                        connection.prepareStatement(lockingSql).use { statement ->
                            parameters.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                            statement.executeQuery().use { it.next() }
                        }
                    check(locked, missingRow)
                }
                val pid = connection.queryForString("SELECT pg_backend_pid()").toInt()
                acquired = true
                return RowLock(connection, pid)
            } finally {
                if (!acquired) connection.close()
            }
        }
    }
}
