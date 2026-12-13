package com.channelsync.reservation.support

import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

const val PROPERTY_CODE = "GN"

private val JSON: JsonMapper = JsonMapper.shared()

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

/** A reservation row as stored. Room info and hash are `null` on a cancel that arrived first. */
data class StoredReservation(
    val status: String,
    val roomTypeCode: String?,
    val checkIn: LocalDate?,
    val checkOut: LocalDate?,
    val payloadHash: String?,
)

/** One stay date of a reservation and whether the inventory of that date was deducted. */
data class StayDateRow(
    val stayDate: LocalDate,
    val deducted: Boolean,
    val inventoryVersion: Long?,
)

/** Whether a reservation was marked as overbooked, and when the mark was written. Internal only (rule 11). */
data class Detection(
    val overbooked: Boolean,
    val detectedAt: Instant?,
)

/** One `OVERBOOKING_DETECTED` row of the outbox, with the key of the reservation it points at. */
data class AlertRow(
    val channel: String,
    val channelReservationId: String,
    val targetChannel: String?,
    val status: String,
    val payload: JsonNode,
)

/** One stay date of any reservation of a room type, with what the date did to the ledger. */
data class LedgerEntry(
    val channel: String,
    val channelReservationId: String,
    val status: String,
    val overbooked: Boolean,
    val stayDate: LocalDate,
    val deducted: Boolean,
    val inventoryVersion: Long?,
)

/** One channel snapshot delivery row of the outbox. */
data class SnapshotRow(
    val targetChannel: String,
    val roomTypeCode: String,
    val stayDate: LocalDate,
    val available: Int,
    val version: Long,
    val status: String,
)

/**
 * One outbox row as the publisher left it. The snapshot fields are `null` for an ops alert, and
 * [targetChannel] too.
 */
data class DeliveryRow(
    val id: Long,
    val eventType: String,
    val targetChannel: String?,
    val roomTypeCode: String?,
    val stayDate: LocalDate?,
    val available: Int?,
    val version: Long?,
    val status: String,
    val attemptCount: Int,
    val nextRetryAt: Instant?,
    val deliveredAt: Instant?,
)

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
        empty()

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

    /** Empties every table, reference data included, as a database that was never seeded. */
    fun empty() {
        jdbcClient
            .sql(
                """
                TRUNCATE TABLE outbox_delivery, reservation_stay_date, reservation, room_inventory,
                               channel, room_type, property
                RESTART IDENTITY
                """.trimIndent(),
            ).update()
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

    /** Sets the number of rooms of an open date, e.g. to free rooms after a refusal. */
    fun setTotal(
        roomTypeCode: String,
        stayDate: LocalDate,
        total: Int,
    ) {
        val updated =
            jdbcClient
                .sql(
                    """
                    UPDATE room_inventory SET total = :total
                     WHERE room_type_id = :roomTypeId AND stay_date = :stayDate
                    """.trimIndent(),
                ).param("total", total)
                .param("roomTypeId", roomTypeId(roomTypeCode))
                .param("stayDate", stayDate)
                .update()
        check(updated == 1) { "Inventory of $roomTypeCode on $stayDate is not open" }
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

    /** Returns the reservation stored under the key, or `null` when there is none. */
    fun reservation(
        channel: String,
        channelReservationId: String,
    ): StoredReservation? =
        jdbcClient
            .sql(
                """
                SELECT r.status, rt.code AS room_type_code, r.check_in, r.check_out, r.payload_hash
                  FROM reservation r
                  LEFT JOIN room_type rt ON rt.id = r.room_type_id
                 WHERE r.channel = :channel AND r.channel_reservation_id = :channelReservationId
                """.trimIndent(),
            ).param("channel", channel)
            .param("channelReservationId", channelReservationId)
            .query { rs, _ ->
                StoredReservation(
                    status = rs.getString("status"),
                    roomTypeCode = rs.getString("room_type_code"),
                    checkIn = rs.getObject("check_in", LocalDate::class.java),
                    checkOut = rs.getObject("check_out", LocalDate::class.java),
                    payloadHash = rs.getString("payload_hash"),
                )
            }.optional()
            .orElse(null)

    /** When the application received the request that stored the key, or `null` when there is no row. */
    fun receivedAt(
        channel: String,
        channelReservationId: String,
    ): Instant? =
        jdbcClient
            .sql(
                """
                SELECT received_at FROM reservation
                 WHERE channel = :channel AND channel_reservation_id = :channelReservationId
                """.trimIndent(),
            ).param("channel", channel)
            .param("channelReservationId", channelReservationId)
            .query { rs, _ -> rs.getObject("received_at", OffsetDateTime::class.java).toInstant() }
            .optional()
            .orElse(null)

    fun reservationCount(): Int =
        jdbcClient
            .sql("SELECT count(*) FROM reservation")
            .query(Int::class.java)
            .single()

    /** Stay dates of the reservation stored under the key, in date order. */
    fun stayDates(
        channel: String,
        channelReservationId: String,
    ): List<StayDateRow> =
        jdbcClient
            .sql(
                """
                SELECT d.stay_date, d.deducted, d.inventory_version
                  FROM reservation_stay_date d
                  JOIN reservation r ON r.id = d.reservation_id
                 WHERE r.channel = :channel AND r.channel_reservation_id = :channelReservationId
                 ORDER BY d.stay_date
                """.trimIndent(),
            ).param("channel", channel)
            .param("channelReservationId", channelReservationId)
            .query { rs, _ ->
                StayDateRow(
                    stayDate = rs.getObject("stay_date", LocalDate::class.java),
                    deducted = rs.getBoolean("deducted"),
                    inventoryVersion = rs.getObject("inventory_version", Long::class.javaObjectType),
                )
            }.list()

    /** Channel snapshot rows of the outbox, in the order they were written. */
    fun snapshots(): List<SnapshotRow> =
        jdbcClient
            .sql(
                """
                SELECT o.target_channel, rt.code AS room_type_code, o.stay_date, o.available, o.version, o.status
                  FROM outbox_delivery o
                  JOIN room_type rt ON rt.id = o.room_type_id
                 WHERE o.event_type = 'INVENTORY_SNAPSHOT'
                 ORDER BY o.id
                """.trimIndent(),
            ).query { rs, _ ->
                SnapshotRow(
                    targetChannel = rs.getString("target_channel"),
                    roomTypeCode = rs.getString("room_type_code"),
                    stayDate = rs.getObject("stay_date", LocalDate::class.java),
                    available = rs.getInt("available"),
                    version = rs.getLong("version"),
                    status = rs.getString("status"),
                )
            }.list()

    /** Overbooking mark of the reservation stored under the key, or `null` when there is no row. */
    fun detection(
        channel: String,
        channelReservationId: String,
    ): Detection? =
        jdbcClient
            .sql(
                """
                SELECT overbooked, detected_at FROM reservation
                 WHERE channel = :channel AND channel_reservation_id = :channelReservationId
                """.trimIndent(),
            ).param("channel", channel)
            .param("channelReservationId", channelReservationId)
            .query { rs, _ ->
                Detection(
                    overbooked = rs.getBoolean("overbooked"),
                    detectedAt = rs.getObject("detected_at", OffsetDateTime::class.java)?.toInstant(),
                )
            }.optional()
            .orElse(null)

    /** `OVERBOOKING_DETECTED` rows of the outbox, in the order they were written. */
    fun alerts(): List<AlertRow> =
        jdbcClient
            .sql(
                """
                SELECT r.channel, r.channel_reservation_id, o.target_channel, o.status, o.payload::text AS payload
                  FROM outbox_delivery o
                  JOIN reservation r ON r.id = o.reservation_id
                 WHERE o.event_type = 'OVERBOOKING_DETECTED'
                 ORDER BY o.id
                """.trimIndent(),
            ).query { rs, _ ->
                AlertRow(
                    channel = rs.getString("channel"),
                    channelReservationId = rs.getString("channel_reservation_id"),
                    targetChannel = rs.getString("target_channel"),
                    status = rs.getString("status"),
                    payload = JSON.readTree(rs.getString("payload")),
                )
            }.list()

    /** Every stay date of every reservation of [roomTypeCode], by reservation key and date. */
    fun ledgerEntries(roomTypeCode: String): List<LedgerEntry> =
        jdbcClient
            .sql(
                """
                SELECT r.channel, r.channel_reservation_id, r.status, r.overbooked,
                       d.stay_date, d.deducted, d.inventory_version
                  FROM reservation_stay_date d
                  JOIN reservation r ON r.id = d.reservation_id
                 WHERE r.room_type_id = :roomTypeId
                 ORDER BY r.channel, r.channel_reservation_id, d.stay_date
                """.trimIndent(),
            ).param("roomTypeId", roomTypeId(roomTypeCode))
            .query { rs, _ ->
                LedgerEntry(
                    channel = rs.getString("channel"),
                    channelReservationId = rs.getString("channel_reservation_id"),
                    status = rs.getString("status"),
                    overbooked = rs.getBoolean("overbooked"),
                    stayDate = rs.getObject("stay_date", LocalDate::class.java),
                    deducted = rs.getBoolean("deducted"),
                    inventoryVersion = rs.getObject("inventory_version", Long::class.javaObjectType),
                )
            }.list()

    /**
     * The database clock (`clock_timestamp()`), the one the application stamps detections with. Read it
     * to compare a stamp with a moment of the test without depending on the JVM clock.
     */
    fun databaseNow(): Instant =
        jdbcClient
            .sql("SELECT clock_timestamp()")
            .query { rs, _ -> rs.getObject(1, OffsetDateTime::class.java).toInstant() }
            .single()

    /** Adds another property, e.g. to check that a lookup stays within the property of a room type. */
    fun addProperty(code: String) {
        jdbcClient
            .sql("INSERT INTO property (code, name) VALUES (:code, :code)")
            .param("code", code)
            .update()
    }

    /** Adds a room type to a property; a higher [grade] is a higher tier. */
    fun addRoomType(
        propertyCode: String,
        code: String,
        grade: Int,
    ) {
        insertRoomType(code = code, name = code, grade = grade, propertyCode = propertyCode)
    }

    /** Overwrites the payload of every alert row, to make one that does not read as an alert. */
    fun replaceAlertPayloads(json: String) {
        jdbcClient
            .sql("UPDATE outbox_delivery SET payload = CAST(:json AS jsonb) WHERE event_type = 'OVERBOOKING_DETECTED'")
            .param("json", json)
            .update()
    }

    /** Empties the detected dates of every alert row, keeping its other fields. */
    fun clearAlertDates() {
        jdbcClient
            .sql(
                "UPDATE outbox_delivery SET payload = jsonb_set(payload, '{dates}', CAST('[]' AS jsonb)) " +
                    "WHERE event_type = 'OVERBOOKING_DETECTED'",
            ).update()
    }

    /** Every outbox row with its delivery state, in id order. */
    fun deliveries(): List<DeliveryRow> =
        jdbcClient
            .sql(
                """
                SELECT o.id, o.event_type, o.target_channel, rt.code AS room_type_code, o.stay_date, o.available,
                       o.version, o.status, o.attempt_count, o.next_retry_at, o.delivered_at
                  FROM outbox_delivery o
                  LEFT JOIN room_type rt ON rt.id = o.room_type_id
                 ORDER BY o.id
                """.trimIndent(),
            ).query { rs, _ ->
                DeliveryRow(
                    id = rs.getLong("id"),
                    eventType = rs.getString("event_type"),
                    targetChannel = rs.getString("target_channel"),
                    roomTypeCode = rs.getString("room_type_code"),
                    stayDate = rs.getObject("stay_date", LocalDate::class.java),
                    available = rs.getObject("available", Integer::class.java)?.toInt(),
                    version = rs.getObject("version", java.lang.Long::class.java)?.toLong(),
                    status = rs.getString("status"),
                    attemptCount = rs.getInt("attempt_count"),
                    nextRetryAt = rs.getObject("next_retry_at", OffsetDateTime::class.java)?.toInstant(),
                    deliveredAt = rs.getObject("delivered_at", OffsetDateTime::class.java)?.toInstant(),
                )
            }.list()

    /**
     * Writes a snapshot delivery row for one channel by hand, without an inventory change behind it,
     * e.g. to queue versions in an order the application never writes them in.
     *
     * @return the id of the row
     */
    fun insertSnapshotDelivery(
        targetChannel: String,
        roomTypeCode: String,
        stayDate: LocalDate,
        available: Int,
        version: Long,
    ): Long =
        jdbcClient
            .sql(
                """
                INSERT INTO outbox_delivery (event_type, target_channel, room_type_id, stay_date, available, version)
                VALUES ('INVENTORY_SNAPSHOT', :targetChannel, :roomTypeId, :stayDate, :available, :version)
                RETURNING id
                """.trimIndent(),
            ).param("targetChannel", targetChannel)
            .param("roomTypeId", roomTypeId(roomTypeCode))
            .param("stayDate", stayDate)
            .param("available", available)
            .param("version", version)
            .query(Long::class.java)
            .single()

    /**
     * Overwrites when the reservation under the key was received and detected, so that a test knows its
     * detection delay exactly.
     */
    fun setDetectionTimes(
        channel: String,
        channelReservationId: String,
        receivedAt: Instant,
        detectedAt: Instant,
    ) {
        val updated =
            jdbcClient
                .sql(
                    """
                    UPDATE reservation SET received_at = :receivedAt, detected_at = :detectedAt
                     WHERE channel = :channel AND channel_reservation_id = :channelReservationId AND overbooked
                    """.trimIndent(),
                ).param("receivedAt", OffsetDateTime.ofInstant(receivedAt, ZoneOffset.UTC))
                .param("detectedAt", OffsetDateTime.ofInstant(detectedAt, ZoneOffset.UTC))
                .param("channel", channel)
                .param("channelReservationId", channelReservationId)
                .update()
        check(updated == 1) { "No overbooked reservation $channel/$channelReservationId" }
    }

    /** Overwrites the delivery time of a delivered snapshot row, so that a test knows its blocking delay. */
    fun setSnapshotDeliveredAt(
        targetChannel: String,
        roomTypeCode: String,
        stayDate: LocalDate,
        version: Long,
        deliveredAt: Instant,
    ) {
        val updated =
            jdbcClient
                .sql(
                    """
                    UPDATE outbox_delivery SET delivered_at = :deliveredAt
                     WHERE event_type = 'INVENTORY_SNAPSHOT' AND status = 'DELIVERED'
                       AND target_channel = :targetChannel AND room_type_id = :roomTypeId
                       AND stay_date = :stayDate AND version = :version
                    """.trimIndent(),
                ).param("deliveredAt", OffsetDateTime.ofInstant(deliveredAt, ZoneOffset.UTC))
                .param("targetChannel", targetChannel)
                .param("roomTypeId", roomTypeId(roomTypeCode))
                .param("stayDate", stayDate)
                .param("version", version)
                .update()
        check(updated == 1) { "No delivered snapshot $targetChannel/$roomTypeCode/$stayDate/v$version" }
    }

    /**
     * A digest of every row of the tables a request can change: reservations, their stay dates, the
     * ledger and the outbox. Equal digests before and after a call mean the call changed nothing.
     */
    fun contentDigest(): String =
        listOf("reservation", "reservation_stay_date", "room_inventory", "outbox_delivery").joinToString(" ") { table ->
            jdbcClient
                .sql("SELECT coalesce(md5(string_agg(t::text, '|' ORDER BY t::text)), '-') FROM $table t")
                .query(String::class.java)
                .single()
        }

    /** All outbox rows, snapshots and ops alerts alike. */
    fun outboxRowCount(): Int =
        jdbcClient
            .sql("SELECT count(*) FROM outbox_delivery")
            .query(Int::class.java)
            .single()

    /** Codes of every registered channel: each one receives a snapshot of every inventory change. */
    fun channelCodes(): Set<String> =
        jdbcClient
            .sql("SELECT code FROM channel")
            .query { rs, _ -> rs.getString("code") }
            .list()
            .toSet()

    /** Codes of every registered room type. */
    fun roomTypeCodes(): Set<String> =
        jdbcClient
            .sql("SELECT code FROM room_type")
            .query { rs, _ -> rs.getString("code") }
            .list()
            .toSet()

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
        propertyCode: String = PROPERTY_CODE,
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
            .param("propertyCode", propertyCode)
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
