package com.channelsync.reservation.schema

import com.channelsync.reservation.support.ConcurrentRequestRunner
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.LockWaitProbe
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.OTA_B
import com.channelsync.reservation.support.PARTNER
import com.channelsync.reservation.support.executeUpdate
import com.channelsync.reservation.support.queryForString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.LocalDate
import javax.sql.DataSource
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val CHECK_IN: LocalDate = LocalDate.of(2026, 12, 25)
private val CHECK_OUT: LocalDate = LocalDate.of(2026, 12, 27)
private const val PAYLOAD_HASH = "9f86d081884c7d659a2feae0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"

/**
 * Verifies the constraints the write path relies on. Each rejection is matched by constraint name, so
 * a test cannot pass because some other constraint happened to reject the row.
 */
@IntegrationTest
class SchemaConstraintIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val jdbcClient: JdbcClient,
    @Autowired private val dataSource: DataSource,
    @Autowired private val runner: ConcurrentRequestRunner,
    @Autowired private val lockWaitProbe: LockWaitProbe,
) {
    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
    }

    @Test
    fun `V1 migration is applied`() {
        val applied =
            jdbcClient
                .sql("SELECT success FROM flyway_schema_history WHERE version = '1'")
                .query(Boolean::class.java)
                .list()

        assertEquals(listOf(true), applied)
    }

    @Test
    fun `reservation key is unique per channel and channel reservation id`() {
        assertEquals(
            listOf("UNIQUE (channel, channel_reservation_id)"),
            constraintDefinitions(table = "reservation", type = "u"),
        )
        insertConfirmedReservation(channel = DIRECT, channelReservationId = "R-1")

        assertViolates("uq_reservation_channel_key") {
            insertConfirmedReservation(channel = DIRECT, channelReservationId = "R-1")
        }
    }

    @Test
    fun `entry insert with ON CONFLICT DO NOTHING returns zero rows for an existing key`() {
        assertEquals(1, insertKeyRowOnConflictDoNothing(channel = DIRECT, channelReservationId = "R-1"))

        assertEquals(0, insertKeyRowOnConflictDoNothing(channel = DIRECT, channelReservationId = "R-1"))
        assertEquals(1, insertKeyRowOnConflictDoNothing(channel = PARTNER, channelReservationId = "R-1"))
        assertEquals(2, countRows("reservation"))
    }

    @Test
    fun `inventory ledger rejects a second row for the same room type and stay date`() {
        assertEquals(
            listOf("PRIMARY KEY (room_type_id, stay_date)"),
            constraintDefinitions(table = "room_inventory", type = "p"),
        )
        fixture.openInventory(DELUXE_DOUBLE, CHECK_IN, total = 10)

        assertViolates("pk_room_inventory") {
            fixture.openInventory(DELUXE_DOUBLE, CHECK_IN, total = 10)
        }
    }

    @Test
    fun `inventory ledger rejects negative sold`() {
        fixture.openInventory(DELUXE_DOUBLE, CHECK_IN, total = 10, sold = 0)

        assertViolates("ck_room_inventory_sold") {
            jdbcClient
                .sql("UPDATE room_inventory SET sold = sold - 1 WHERE stay_date = :stayDate")
                .param("stayDate", CHECK_IN)
                .update()
        }
    }

    @Test
    fun `inventory ledger has no sold not above total constraint and stores oversold rows`() {
        assertEquals(
            listOf("CHECK ((sold >= 0))", "CHECK ((total >= 0))"),
            constraintDefinitions(table = "room_inventory", type = "c"),
        )
        fixture.openInventory(DELUXE_DOUBLE, CHECK_IN, total = 2, sold = 2)

        // Rule 4-2: the unconditional deduction of a notify channel.
        val available =
            jdbcClient
                .sql(
                    """
                    UPDATE room_inventory
                       SET sold = sold + 1, version = version + 1
                     WHERE room_type_id = :roomTypeId AND stay_date = :stayDate
                    RETURNING total - sold AS available
                    """.trimIndent(),
                ).param("roomTypeId", fixture.roomTypeId(DELUXE_DOUBLE))
                .param("stayDate", CHECK_IN)
                .query(Int::class.java)
                .single()

        assertEquals(-1, available)
        assertEquals(3, fixture.inventory(DELUXE_DOUBLE, CHECK_IN)?.sold)
    }

    @Test
    fun `cancel that arrived before its create is stored without room info and payload hash`() {
        jdbcClient
            .sql(
                """
                INSERT INTO reservation (channel, channel_reservation_id, status, received_at)
                VALUES (:channel, 'R-1', 'CANCELLED_BEFORE_CREATE', clock_timestamp())
                """.trimIndent(),
            ).param("channel", DIRECT)
            .update()

        val storedWithoutRoomInfo =
            jdbcClient
                .sql(
                    """
                    SELECT payload_hash IS NULL AND room_type_id IS NULL AND check_in IS NULL AND check_out IS NULL
                      FROM reservation
                     WHERE channel_reservation_id = 'R-1'
                    """.trimIndent(),
                ).query(Boolean::class.java)
                .single()
        assertTrue(storedWithoutRoomInfo)
    }

    @Test
    fun `confirmed and cancelled reservations require room info and payload hash`() {
        listOf("CONFIRMED", "CANCELLED").forEach { status ->
            assertViolates("ck_reservation_room_info") {
                jdbcClient
                    .sql(
                        """
                        INSERT INTO reservation (channel, channel_reservation_id, status, received_at)
                        VALUES (:channel, 'R-1', :status, clock_timestamp())
                        """.trimIndent(),
                    ).param("channel", DIRECT)
                    .param("status", status)
                    .update()
            }
        }
    }

    @Test
    fun `reservation status accepts only the three internal states`() {
        // The whole value list, so that a fourth status added to the CHECK fails here.
        assertEquals(
            setOf("CONFIRMED", "CANCELLED", "CANCELLED_BEFORE_CREATE"),
            valuesAllowedBy("ck_reservation_status"),
        )
        val reservationId = insertConfirmedReservation(channel = DIRECT, channelReservationId = "R-1")

        updateReservation(reservationId, "status = 'CANCELLED'")
        assertViolates("ck_reservation_status") {
            updateReservation(reservationId, "status = 'OVERBOOKED'")
        }
    }

    @Test
    fun `reservation rejects a stay range that is not at least one night`() {
        val reservationId = insertConfirmedReservation(channel = DIRECT, channelReservationId = "R-1")

        assertViolates("ck_reservation_stay_range") {
            updateReservation(reservationId, "check_out = check_in")
        }
    }

    /**
     * received_at is the time the request entered the application. A column default would be the
     * transaction start, which is later by the time the request waited for a connection.
     * Counterexample: with DEFAULT now() the insert without received_at succeeds.
     */
    @Test
    fun `reservation stores the receipt time it is given and has no default for it`() {
        assertViolates("received_at") {
            jdbcClient
                .sql(
                    """
                    INSERT INTO reservation (channel, channel_reservation_id, status)
                    VALUES (:channel, 'R-1', 'CANCELLED_BEFORE_CREATE')
                    """.trimIndent(),
                ).param("channel", DIRECT)
                .update()
        }

        val receivedBeforeTransaction = "2026-12-24T10:00:00+09:00"
        jdbcClient
            .sql(
                """
                INSERT INTO reservation (channel, channel_reservation_id, status, received_at)
                VALUES (:channel, 'R-1', 'CANCELLED_BEFORE_CREATE', CAST(:receivedAt AS timestamptz))
                """.trimIndent(),
            ).param("channel", DIRECT)
            .param("receivedAt", receivedBeforeTransaction)
            .update()

        val storedAsGiven =
            jdbcClient
                .sql("SELECT received_at = CAST(:receivedAt AS timestamptz) FROM reservation")
                .param("receivedAt", receivedBeforeTransaction)
                .query(Boolean::class.java)
                .single()
        assertTrue(storedAsGiven, "received_at must be the given receipt time, not the transaction start")
    }

    @Test
    fun `reservation keeps the overbooking mark with its detection time`() {
        val reservationId = insertConfirmedReservation(channel = OTA_A, channelReservationId = "R-1")

        assertFalse(hasTimestamp(reservationId, "detected_at"))
        assertViolates("ck_reservation_detection") {
            updateReservation(reservationId, "overbooked = TRUE")
        }
        assertViolates("ck_reservation_detection") {
            updateReservation(reservationId, "detected_at = clock_timestamp()")
        }
        updateReservation(reservationId, "overbooked = TRUE, detected_at = clock_timestamp()")
        assertTrue(hasTimestamp(reservationId, "detected_at"))
    }

    @Test
    fun `stay date record keeps the deducted flag and the inventory version together`() {
        val reservationId = insertConfirmedReservation(channel = OTA_A, channelReservationId = "R-1")

        insertStayDate(reservationId, CHECK_IN, deducted = true, inventoryVersion = 7)
        insertStayDate(reservationId, CHECK_IN.plusDays(1), deducted = false, inventoryVersion = null)

        assertViolates("ck_reservation_stay_date_version") {
            insertStayDate(reservationId, CHECK_IN.plusDays(2), deducted = true, inventoryVersion = null)
        }
        assertViolates("ck_reservation_stay_date_version") {
            insertStayDate(reservationId, CHECK_IN.plusDays(2), deducted = false, inventoryVersion = 7)
        }
        assertEquals(2, countRows("reservation_stay_date"))
    }

    @Test
    fun `stay date record is unique per reservation and stay date`() {
        val reservationId = insertConfirmedReservation(channel = OTA_A, channelReservationId = "R-1")
        insertStayDate(reservationId, CHECK_IN, deducted = true, inventoryVersion = 7)

        assertViolates("pk_reservation_stay_date") {
            insertStayDate(reservationId, CHECK_IN, deducted = true, inventoryVersion = 8)
        }
    }

    @Test
    fun `outbox snapshot row needs target channel, inventory unit, available and version`() {
        insertSnapshot(targetChannel = OTA_A, available = 0, version = 3)

        assertViolates("ck_outbox_delivery_snapshot") {
            insertSnapshot(targetChannel = null, available = 0, version = 3)
        }
        assertViolates("ck_outbox_delivery_snapshot") {
            insertSnapshot(targetChannel = OTA_A, available = null, version = 3)
        }
        assertViolates("ck_outbox_delivery_snapshot") {
            insertSnapshot(targetChannel = OTA_A, available = 0, version = null)
        }
        // Channel snapshots never report a negative remainder (rule 4).
        assertViolates("ck_outbox_delivery_snapshot") {
            insertSnapshot(targetChannel = OTA_A, available = -1, version = 3)
        }
    }

    @Test
    fun `outbox alert row needs the detected reservation and a payload`() {
        val reservationId = insertConfirmedReservation(channel = OTA_A, channelReservationId = "R-1")

        insertAlert(reservationId = reservationId, payload = """{"dates": []}""")

        assertViolates("ck_outbox_delivery_alert") {
            insertAlert(reservationId = null, payload = """{"dates": []}""")
        }
        assertViolates("ck_outbox_delivery_alert") {
            insertAlert(reservationId = reservationId, payload = null)
        }
    }

    @Test
    fun `outbox row starts as PENDING and records the delivery time only when delivered`() {
        val deliveryId = insertSnapshot(targetChannel = OTA_A, available = 0, version = 3)

        assertEquals("PENDING", outboxStatus(deliveryId))
        assertViolates("ck_outbox_delivery_delivered_at") {
            updateOutbox(deliveryId, "status = 'DELIVERED'")
        }
        assertViolates("ck_outbox_delivery_delivered_at") {
            updateOutbox(deliveryId, "delivered_at = clock_timestamp()")
        }
        updateOutbox(deliveryId, "status = 'DELIVERED', delivered_at = clock_timestamp()")
        assertEquals("DELIVERED", outboxStatus(deliveryId))
    }

    @Test
    fun `outbox status and event type accept only the known values`() {
        val deliveryId = insertSnapshot(targetChannel = OTA_A, available = 0, version = 3)

        updateOutbox(deliveryId, "status = 'FAILED', next_retry_at = clock_timestamp()")
        updateOutbox(deliveryId, "status = 'SUPERSEDED'")
        assertViolates("ck_outbox_delivery_status") {
            updateOutbox(deliveryId, "status = 'SENT'")
        }
        assertViolates("ck_outbox_delivery_event_type") {
            updateOutbox(deliveryId, "event_type = 'RESERVATION_CONFIRMED'")
        }
    }

    /**
     * Rule 9 polls FAILED rows whose next_retry_at has passed. A FAILED row without a retry time would
     * never be polled again, so the latest snapshot of a channel could stay undelivered for good.
     */
    @Test
    fun `failed outbox row must carry the time of its next retry`() {
        val deliveryId = insertSnapshot(targetChannel = OTA_A, available = 0, version = 3)

        assertViolates("ck_outbox_delivery_failed_retry_at") {
            updateOutbox(deliveryId, "status = 'FAILED', attempt_count = attempt_count + 1")
        }
        updateOutbox(
            deliveryId,
            "status = 'FAILED', attempt_count = attempt_count + 1, next_retry_at = clock_timestamp()",
        )
        assertEquals("FAILED", outboxStatus(deliveryId))
    }

    /**
     * Every inventory change returns a new version (rule 4), so a second snapshot row with the same
     * version for one channel means the version did not come from the UPDATE that changed the row.
     */
    @Test
    fun `outbox keeps one snapshot row per target channel, inventory unit and version`() {
        insertSnapshot(targetChannel = OTA_A, available = 0, version = 3)

        assertViolates("uq_outbox_delivery_snapshot_key") {
            insertSnapshot(targetChannel = OTA_A, available = 0, version = 3)
        }
        insertSnapshot(targetChannel = OTA_B, available = 0, version = 3)
        insertSnapshot(targetChannel = OTA_A, available = 1, version = 4)
        assertEquals(3, countRows("outbox_delivery"))
    }

    /**
     * Counterexample: with DEFAULT now() the outbox row gets the transaction start time, which lies
     * before the lock release, and the detection delay computed from it is always zero.
     */
    @Test
    fun `outbox row is stamped when it is written, after the lock wait of its transaction`() {
        fixture.openInventory(DELUXE_DOUBLE, CHECK_IN, total = 1)
        val deduct =
            """
            UPDATE room_inventory SET sold = sold + 1
             WHERE room_type_id = ${fixture.roomTypeId(DELUXE_DOUBLE)} AND stay_date = DATE '$CHECK_IN'
            """.trimIndent()

        val lockReleasedAt =
            dataSource.connection.use { lockHolder ->
                lockHolder.autoCommit = false
                lockHolder.executeUpdate(deduct)

                runner.start(listOf { receiveThenDeductThenRecordAlert(deduct) }).use { running ->
                    lockWaitProbe.awaitWaitingBackends(expected = 1)
                    val releasedAt = lockHolder.queryForString("SELECT clock_timestamp()")
                    lockHolder.commit()
                    running.await().single().getOrThrow()
                    releasedAt
                }
            }

        assertTrue(
            stampedRelativeTo(lockReleasedAt, "reservation.received_at < CAST(:instant AS timestamptz)"),
            "premise of this test: the worker inserted the reservation before the lock was released",
        )
        assertTrue(
            stampedRelativeTo(lockReleasedAt, "outbox_delivery.created_at >= CAST(:instant AS timestamptz)"),
            "created_at must be the time the row was written, after the lock was released",
        )
    }

    private fun assertViolates(
        constraint: String,
        block: () -> Unit,
    ) {
        val exception = assertFailsWith<DataIntegrityViolationException> { block() }
        assertContains(exception.mostSpecificCause.message.orEmpty(), "\"$constraint\"")
    }

    /** Constraint definitions of [table] for one pg_constraint type: u, p or c. */
    private fun constraintDefinitions(
        table: String,
        type: String,
    ): List<String> =
        jdbcClient
            .sql(
                """
                SELECT pg_get_constraintdef(oid)
                  FROM pg_constraint
                 WHERE conrelid = CAST(:table AS regclass) AND contype = :type
                 ORDER BY 1
                """.trimIndent(),
            ).param("table", table)
            .param("type", type)
            .query(String::class.java)
            .list()
            .filterNotNull()

    /** String literals in the definition of an `IN (...)` CHECK constraint. */
    private fun valuesAllowedBy(constraint: String): Set<String> {
        val definition =
            jdbcClient
                .sql("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = :constraint")
                .param("constraint", constraint)
                .query(String::class.java)
                .single()
        return Regex("'([^']+)'").findAll(definition).map { it.groupValues[1] }.toSet()
    }

    private fun countRows(table: String): Int =
        jdbcClient
            .sql("SELECT count(*) FROM $table")
            .query(Int::class.java)
            .single()

    private fun insertConfirmedReservation(
        channel: String,
        channelReservationId: String,
    ): Long =
        jdbcClient
            .sql(
                """
                INSERT INTO reservation
                    (channel, channel_reservation_id, status, payload_hash, room_type_id, check_in, check_out,
                     received_at)
                VALUES (:channel, :channelReservationId, 'CONFIRMED', :payloadHash, :roomTypeId, :checkIn, :checkOut,
                        clock_timestamp())
                RETURNING id
                """.trimIndent(),
            ).param("channel", channel)
            .param("channelReservationId", channelReservationId)
            .param("payloadHash", PAYLOAD_HASH)
            .param("roomTypeId", fixture.roomTypeId(DELUXE_DOUBLE))
            .param("checkIn", CHECK_IN)
            .param("checkOut", CHECK_OUT)
            .query(Long::class.java)
            .single()

    /** The entry statement of rule 1; returns the number of inserted rows. */
    private fun insertKeyRowOnConflictDoNothing(
        channel: String,
        channelReservationId: String,
    ): Int =
        jdbcClient
            .sql(
                """
                INSERT INTO reservation
                    (channel, channel_reservation_id, status, payload_hash, room_type_id, check_in, check_out,
                     received_at)
                VALUES (:channel, :channelReservationId, 'CONFIRMED', :payloadHash, :roomTypeId, :checkIn, :checkOut,
                        clock_timestamp())
                ON CONFLICT (channel, channel_reservation_id) DO NOTHING
                """.trimIndent(),
            ).param("channel", channel)
            .param("channelReservationId", channelReservationId)
            .param("payloadHash", PAYLOAD_HASH)
            .param("roomTypeId", fixture.roomTypeId(DELUXE_DOUBLE))
            .param("checkIn", CHECK_IN)
            .param("checkOut", CHECK_OUT)
            .update()

    private fun updateReservation(
        reservationId: Long,
        assignment: String,
    ) {
        jdbcClient
            .sql("UPDATE reservation SET $assignment WHERE id = :id")
            .param("id", reservationId)
            .update()
    }

    private fun hasTimestamp(
        reservationId: Long,
        column: String,
    ): Boolean =
        jdbcClient
            .sql("SELECT $column IS NOT NULL FROM reservation WHERE id = :id")
            .param("id", reservationId)
            .query(Boolean::class.java)
            .single()

    private fun insertStayDate(
        reservationId: Long,
        stayDate: LocalDate,
        deducted: Boolean,
        inventoryVersion: Long?,
    ) {
        jdbcClient
            .sql(
                """
                INSERT INTO reservation_stay_date (reservation_id, stay_date, deducted, inventory_version)
                VALUES (:reservationId, :stayDate, :deducted, CAST(:inventoryVersion AS BIGINT))
                """.trimIndent(),
            ).param("reservationId", reservationId)
            .param("stayDate", stayDate)
            .param("deducted", deducted)
            .param("inventoryVersion", inventoryVersion)
            .update()
    }

    private fun insertSnapshot(
        targetChannel: String?,
        available: Int?,
        version: Long?,
    ): Long =
        jdbcClient
            .sql(
                """
                INSERT INTO outbox_delivery (event_type, target_channel, room_type_id, stay_date, available, version)
                VALUES ('INVENTORY_SNAPSHOT', CAST(:targetChannel AS VARCHAR), :roomTypeId, :stayDate,
                        CAST(:available AS INTEGER), CAST(:version AS BIGINT))
                RETURNING id
                """.trimIndent(),
            ).param("targetChannel", targetChannel)
            .param("roomTypeId", fixture.roomTypeId(DELUXE_DOUBLE))
            .param("stayDate", CHECK_IN)
            .param("available", available)
            .param("version", version)
            .query(Long::class.java)
            .single()

    private fun insertAlert(
        reservationId: Long?,
        payload: String?,
    ) {
        jdbcClient
            .sql(
                """
                INSERT INTO outbox_delivery (event_type, reservation_id, payload)
                VALUES ('OVERBOOKING_DETECTED', CAST(:reservationId AS BIGINT), CAST(:payload AS JSONB))
                """.trimIndent(),
            ).param("reservationId", reservationId)
            .param("payload", payload)
            .update()
    }

    /** One transaction that receives a reservation, waits for the inventory row, then records an alert. */
    private fun receiveThenDeductThenRecordAlert(deduct: String) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            val reservationId =
                connection.queryForString(
                    """
                    INSERT INTO reservation
                        (channel, channel_reservation_id, status, payload_hash, room_type_id, check_in, check_out,
                         received_at)
                    VALUES ('$OTA_A', 'R-1', 'CONFIRMED', '$PAYLOAD_HASH', ${fixture.roomTypeId(DELUXE_DOUBLE)},
                            DATE '$CHECK_IN', DATE '$CHECK_OUT', clock_timestamp())
                    RETURNING id
                    """.trimIndent(),
                )
            connection.executeUpdate(deduct)
            connection.executeUpdate(
                """
                INSERT INTO outbox_delivery (event_type, reservation_id, payload)
                VALUES ('OVERBOOKING_DETECTED', $reservationId, '{"dates": []}')
                """.trimIndent(),
            )
            connection.commit()
        }
    }

    /** Evaluates [condition] on the one alert row and its reservation, with [instant] bound as text. */
    private fun stampedRelativeTo(
        instant: String,
        condition: String,
    ): Boolean =
        jdbcClient
            .sql(
                """
                SELECT $condition
                  FROM outbox_delivery
                  JOIN reservation ON reservation.id = outbox_delivery.reservation_id
                """.trimIndent(),
            ).param("instant", instant)
            .query(Boolean::class.java)
            .single()

    private fun updateOutbox(
        deliveryId: Long,
        assignment: String,
    ) {
        jdbcClient
            .sql("UPDATE outbox_delivery SET $assignment WHERE id = :id")
            .param("id", deliveryId)
            .update()
    }

    private fun outboxStatus(deliveryId: Long): String =
        jdbcClient
            .sql("SELECT status FROM outbox_delivery WHERE id = :id")
            .param("id", deliveryId)
            .query(String::class.java)
            .single()
}
