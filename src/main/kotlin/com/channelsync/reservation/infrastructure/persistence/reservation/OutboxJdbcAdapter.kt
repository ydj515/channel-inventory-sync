package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.reservation.port.out.OutboxPort
import com.channelsync.reservation.domain.reservation.model.DetectedDate
import com.channelsync.reservation.domain.reservation.model.InventoryChange
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.json.JsonMapper

private val JSON: JsonMapper = JsonMapper.shared()

@Repository
class OutboxJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : OutboxPort {
    /** Every registered channel sells from the same inventory, so every channel receives the snapshot. */
    override fun recordSnapshots(
        roomTypeId: Long,
        changes: List<InventoryChange>,
    ) {
        changes.forEach { change ->
            jdbcClient
                .sql(
                    """
                    INSERT INTO outbox_delivery (event_type, target_channel, room_type_id, stay_date, available, version)
                    SELECT 'INVENTORY_SNAPSHOT', code, :roomTypeId, :stayDate, :available, :version
                      FROM channel
                    """.trimIndent(),
                ).param("roomTypeId", roomTypeId)
                .param("stayDate", change.stayDate)
                .param("available", change.channelAvailable)
                .param("version", change.version)
                .update()
        }
    }

    /**
     * The detection fields come from the reservation row in the same statement, so `detectedAt` is the
     * time [ReservationJdbcAdapter.markOverbooked] stamped. `candidates` is left out until the publisher
     * looks them up (rule 9).
     */
    override fun recordOverbookingAlert(
        reservationId: Long,
        dates: List<DetectedDate>,
    ) {
        val written =
            jdbcClient
                .sql(
                    """
                    INSERT INTO outbox_delivery (event_type, room_type_id, reservation_id, payload)
                    SELECT 'OVERBOOKING_DETECTED', r.room_type_id, r.id,
                           jsonb_build_object(
                             'channelCode', r.channel,
                             'channelReservationId', r.channel_reservation_id,
                             'roomTypeCode', rt.code,
                             'checkIn', r.check_in,
                             'checkOut', r.check_out,
                             'dates', CAST(:dates AS jsonb),
                             'detectedAt', r.detected_at
                           )
                      FROM reservation r
                      JOIN room_type rt ON rt.id = r.room_type_id
                     WHERE r.id = :reservationId AND r.overbooked
                    """.trimIndent(),
                ).param("dates", JSON.writeValueAsString(dates.sortedBy { it.stayDate }.map { it.toPayload() }))
                .param("reservationId", reservationId)
                .update()
        check(written == 1) { "Reservation $reservationId is not marked as overbooked" }
    }

    private fun DetectedDate.toPayload(): Map<String, Any> =
        buildMap {
            put("stayDate", stayDate.toString())
            put("kind", kind.name)
            oversoldBy?.let { put("oversoldBy", it) }
        }
}
