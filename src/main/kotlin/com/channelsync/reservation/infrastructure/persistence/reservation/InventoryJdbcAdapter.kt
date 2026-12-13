package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.reservation.port.out.InventoryPort
import com.channelsync.reservation.domain.reservation.model.InventoryChange
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.time.LocalDate

/**
 * The per-date inventory ledger.
 *
 * Every update returns the remainder and version it produced, and only those values go to the outbox
 * (rule 4). Nothing here reads a row before updating it.
 */
@Repository
class InventoryJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : InventoryPort {
    override fun deductIfAvailable(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange? =
        jdbcClient
            .sql(
                """
                UPDATE room_inventory
                   SET sold = sold + 1, version = version + 1
                 WHERE room_type_id = :roomTypeId AND stay_date = :stayDate AND sold < total
                RETURNING total - sold AS available, version
                """.trimIndent(),
            ).param("roomTypeId", roomTypeId)
            .param("stayDate", stayDate)
            .query { rs, _ -> InventoryChange(stayDate, rs.getInt("available"), rs.getLong("version")) }
            .optional()
            .orElse(null)

    override fun deduct(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange? =
        jdbcClient
            .sql(
                """
                UPDATE room_inventory
                   SET sold = sold + 1, version = version + 1
                 WHERE room_type_id = :roomTypeId AND stay_date = :stayDate
                RETURNING total - sold AS available, version
                """.trimIndent(),
            ).param("roomTypeId", roomTypeId)
            .param("stayDate", stayDate)
            .query { rs, _ -> InventoryChange(stayDate, rs.getInt("available"), rs.getLong("version")) }
            .optional()
            .orElse(null)

    override fun isOpen(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): Boolean =
        jdbcClient
            .sql(
                """
                SELECT EXISTS (
                  SELECT 1 FROM room_inventory WHERE room_type_id = :roomTypeId AND stay_date = :stayDate
                )
                """.trimIndent(),
            ).param("roomTypeId", roomTypeId)
            .param("stayDate", stayDate)
            .query(Boolean::class.java)
            .single()

    override fun restore(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange =
        jdbcClient
            .sql(
                """
                UPDATE room_inventory
                   SET sold = sold - 1, version = version + 1
                 WHERE room_type_id = :roomTypeId AND stay_date = :stayDate
                RETURNING total - sold AS available, version
                """.trimIndent(),
            ).param("roomTypeId", roomTypeId)
            .param("stayDate", stayDate)
            .query { rs, _ -> InventoryChange(stayDate, rs.getInt("available"), rs.getLong("version")) }
            .optional()
            .orElseThrow {
                IllegalStateException("Deducted inventory of room type $roomTypeId on $stayDate is missing")
            }
}
