package com.channelsync.reservation.support

import org.springframework.jdbc.core.simple.JdbcClient
import java.time.LocalDate

const val PROPERTY_CODE = "GN"

// Room types of the one seeded property, lowest tier first.
const val STANDARD_DOUBLE = "GN-STD-DBL"
const val DELUXE_DOUBLE = "GN-DLX-DBL"
const val JUNIOR_SUITE = "GN-JNR-STE"
const val PRESIDENTIAL_SUITE = "GN-PRS-STE"

// Two channels per type: "채널 간 같은 예약번호" needs two pre-reserve channels.
const val DIRECT = "DIRECT"
const val PARTNER = "PARTNER"
const val OTA_A = "OTA_A"
const val OTA_B = "OTA_B"

const val PRE_RESERVE = "PRE_RESERVE"
const val NOTIFY = "NOTIFY"

/** One row of the per-date inventory ledger. */
data class InventoryRow(
    val total: Int,
    val sold: Int,
    val version: Long,
) {
    /**
     * Ledger remainder, negative when a notify channel oversold the date.
     *
     * Not the `available` of a channel snapshot, which never goes below 0; read that from the outbox.
     */
    val remaining: Int
        get() = total - sold
}

/**
 * Seeds the reference data every scenario starts from and opens inventory per test.
 *
 * Inventory rows are not part of the seed: a date without a row is "not open", which is itself a case
 * under test, so each test opens exactly the dates it needs.
 */
class DatabaseFixture(
    private val jdbcClient: JdbcClient,
) {
    /**
     * Empties every table and inserts the property, room types and channels again.
     *
     * TRUNCATE is a test-only shortcut. Application code never deletes reservation rows (rule 6).
     */
    fun reset() {
        jdbcClient
            .sql(
                """
                TRUNCATE TABLE outbox_delivery, reservation_stay_date, reservation, room_inventory,
                               channel, room_type, property
                RESTART IDENTITY
                """.trimIndent(),
            ).update()

        jdbcClient
            .sql("INSERT INTO property (code, name) VALUES (:code, 'Gangnam')")
            .param("code", PROPERTY_CODE)
            .update()
        insertRoomType(code = STANDARD_DOUBLE, name = "Standard Double", grade = 1)
        insertRoomType(code = DELUXE_DOUBLE, name = "Deluxe Double", grade = 2)
        insertRoomType(code = JUNIOR_SUITE, name = "Junior Suite", grade = 3)
        insertRoomType(code = PRESIDENTIAL_SUITE, name = "Presidential Suite", grade = 4)
        insertChannel(code = DIRECT, name = "Direct booking", type = PRE_RESERVE)
        insertChannel(code = PARTNER, name = "Partner direct connect", type = PRE_RESERVE)
        insertChannel(code = OTA_A, name = "OTA A", type = NOTIFY)
        insertChannel(code = OTA_B, name = "OTA B", type = NOTIFY)
    }

    /** Opens [stayDate] for [roomTypeCode] with [total] rooms, [sold] of them already taken. */
    fun openInventory(
        roomTypeCode: String,
        stayDate: LocalDate,
        total: Int,
        sold: Int = 0,
    ) {
        jdbcClient
            .sql(
                """
                INSERT INTO room_inventory (room_type_id, stay_date, total, sold)
                VALUES (:roomTypeId, :stayDate, :total, :sold)
                """.trimIndent(),
            ).param("roomTypeId", roomTypeId(roomTypeCode))
            .param("stayDate", stayDate)
            .param("total", total)
            .param("sold", sold)
            .update()
    }

    /** Returns the ledger row, or `null` when the date is not open. */
    fun inventory(
        roomTypeCode: String,
        stayDate: LocalDate,
    ): InventoryRow? =
        jdbcClient
            .sql(
                """
                SELECT total, sold, version
                  FROM room_inventory
                 WHERE room_type_id = :roomTypeId AND stay_date = :stayDate
                """.trimIndent(),
            ).param("roomTypeId", roomTypeId(roomTypeCode))
            .param("stayDate", stayDate)
            .query { rs, _ -> InventoryRow(rs.getInt("total"), rs.getInt("sold"), rs.getLong("version")) }
            .optional()
            .orElse(null)

    fun roomTypeId(code: String): Long =
        jdbcClient
            .sql("SELECT id FROM room_type WHERE code = :code")
            .param("code", code)
            .query(Long::class.java)
            .single()

    private fun insertRoomType(
        code: String,
        name: String,
        grade: Int,
    ) {
        jdbcClient
            .sql(
                """
                INSERT INTO room_type (property_id, code, name, grade)
                SELECT id, :code, :name, :grade FROM property WHERE code = :propertyCode
                """.trimIndent(),
            ).param("code", code)
            .param("name", name)
            .param("grade", grade)
            .param("propertyCode", PROPERTY_CODE)
            .update()
    }

    private fun insertChannel(
        code: String,
        name: String,
        type: String,
    ) {
        jdbcClient
            .sql("INSERT INTO channel (code, name, channel_type) VALUES (:code, :name, :type)")
            .param("code", code)
            .param("name", name)
            .param("type", type)
            .update()
    }
}
