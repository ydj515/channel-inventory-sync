package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.reservation.port.out.OutboxPort
import com.channelsync.reservation.domain.reservation.model.InventoryChange
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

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
}
