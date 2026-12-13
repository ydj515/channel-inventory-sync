package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.reservation.port.out.LockedReservation
import com.channelsync.reservation.application.reservation.port.out.ReservationPort
import com.channelsync.reservation.domain.reservation.model.InventoryChange
import com.channelsync.reservation.domain.reservation.model.ReservationKey
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import com.channelsync.reservation.domain.reservation.model.RoomStay
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Reservation key rows.
 *
 * The key is inserted with ON CONFLICT DO NOTHING, never with a plain INSERT whose unique violation is
 * caught: in PostgreSQL that violation aborts the transaction (rule 1).
 */
@Repository
class ReservationJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : ReservationPort {
    override fun insertConfirmed(
        key: ReservationKey,
        roomStay: RoomStay,
        roomTypeId: Long,
        receivedAt: Instant,
    ): Long? =
        jdbcClient
            .sql(
                """
                INSERT INTO reservation (channel, channel_reservation_id, status, payload_hash,
                                         room_type_id, check_in, check_out, received_at)
                VALUES (:channel, :channelReservationId, 'CONFIRMED', :payloadHash,
                        :roomTypeId, :checkIn, :checkOut, :receivedAt)
                ON CONFLICT (channel, channel_reservation_id) DO NOTHING
                RETURNING id
                """.trimIndent(),
            ).param("channel", key.channelCode)
            .param("channelReservationId", key.channelReservationId.value)
            .param("payloadHash", roomStay.payloadHash())
            .param("roomTypeId", roomTypeId)
            .param("checkIn", roomStay.checkIn)
            .param("checkOut", roomStay.checkOut)
            .param("receivedAt", receivedAt.toOffsetDateTime())
            .query(Long::class.java)
            .optional()
            .orElse(null)

    override fun insertCancelledBeforeCreate(
        key: ReservationKey,
        receivedAt: Instant,
    ): Long? =
        jdbcClient
            .sql(
                """
                INSERT INTO reservation (channel, channel_reservation_id, status, received_at)
                VALUES (:channel, :channelReservationId, 'CANCELLED_BEFORE_CREATE', :receivedAt)
                ON CONFLICT (channel, channel_reservation_id) DO NOTHING
                RETURNING id
                """.trimIndent(),
            ).param("channel", key.channelCode)
            .param("channelReservationId", key.channelReservationId.value)
            .param("receivedAt", receivedAt.toOffsetDateTime())
            .query(Long::class.java)
            .optional()
            .orElse(null)

    override fun lock(key: ReservationKey): LockedReservation =
        jdbcClient
            .sql(
                """
                SELECT r.id, r.status, r.payload_hash, r.room_type_id, rt.code AS room_type_code,
                       r.check_in, r.check_out
                  FROM reservation r
                  LEFT JOIN room_type rt ON rt.id = r.room_type_id
                 WHERE r.channel = :channel AND r.channel_reservation_id = :channelReservationId
                   FOR UPDATE OF r
                """.trimIndent(),
            ).param("channel", key.channelCode)
            .param("channelReservationId", key.channelReservationId.value)
            .query { rs, _ -> rs.toLockedReservation() }
            .optional()
            .orElseThrow { IllegalStateException("Reservation key $key exists for the insert but not for the lock") }

    override fun markCancelled(reservationId: Long) {
        jdbcClient
            .sql("UPDATE reservation SET status = 'CANCELLED' WHERE id = :id")
            .param("id", reservationId)
            .update()
    }

    override fun recordDeductions(
        reservationId: Long,
        deductions: List<InventoryChange>,
    ) {
        deductions.forEach { deduction ->
            jdbcClient
                .sql(
                    """
                    INSERT INTO reservation_stay_date (reservation_id, stay_date, deducted, inventory_version)
                    VALUES (:reservationId, :stayDate, TRUE, :inventoryVersion)
                    """.trimIndent(),
                ).param("reservationId", reservationId)
                .param("stayDate", deduction.stayDate)
                .param("inventoryVersion", deduction.version)
                .update()
        }
    }

    override fun recordNotDeducted(
        reservationId: Long,
        stayDates: List<LocalDate>,
    ) {
        stayDates.forEach { stayDate ->
            jdbcClient
                .sql(
                    """
                    INSERT INTO reservation_stay_date (reservation_id, stay_date, deducted, inventory_version)
                    VALUES (:reservationId, :stayDate, FALSE, NULL)
                    """.trimIndent(),
                ).param("reservationId", reservationId)
                .param("stayDate", stayDate)
                .update()
        }
    }

    override fun markOverbooked(reservationId: Long) {
        jdbcClient
            .sql("UPDATE reservation SET overbooked = TRUE, detected_at = clock_timestamp() WHERE id = :id")
            .param("id", reservationId)
            .update()
    }

    override fun deductedDates(reservationId: Long): List<LocalDate> =
        jdbcClient
            .sql(
                """
                SELECT stay_date
                  FROM reservation_stay_date
                 WHERE reservation_id = :reservationId AND deducted
                 ORDER BY stay_date
                """.trimIndent(),
            ).param("reservationId", reservationId)
            .query { rs, _ -> rs.getObject("stay_date", LocalDate::class.java) }
            .list()

    private fun ResultSet.toLockedReservation(): LockedReservation {
        val roomTypeCode: String? = getString("room_type_code")
        return LockedReservation(
            id = getLong("id"),
            status = ReservationStatus.valueOf(getString("status")),
            payloadHash = getString("payload_hash"),
            roomTypeId = getObject("room_type_id", Long::class.javaObjectType),
            roomStay =
                roomTypeCode?.let {
                    RoomStay(
                        it,
                        getObject("check_in", LocalDate::class.java),
                        getObject("check_out", LocalDate::class.java),
                    )
                },
        )
    }

    // The JDBC driver binds OffsetDateTime to TIMESTAMPTZ; Instant has no standard JDBC mapping.
    private fun Instant.toOffsetDateTime(): OffsetDateTime = atOffset(ZoneOffset.UTC)
}
