package com.channelsync.reservation.infrastructure.demo

import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.port.out.DemoOutboxPort
import com.channelsync.reservation.application.demo.result.OutboxEntry
import com.channelsync.reservation.application.demo.result.OutboxRows
import com.channelsync.reservation.application.demo.result.OutboxStatus
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * Outbox rows for the console's panel. A plain SELECT without locks, so it never waits for a transaction
 * that holds a reservation or inventory row, and it sees only what was committed (rule 10's READ COMMITTED).
 */
@Repository
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class DemoOutboxJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : DemoOutboxPort {
    override fun rowsOfLatestNight(roomTypeCode: String): OutboxRows {
        val rows =
            jdbcClient
                .sql(
                    """
                    WITH night AS (
                        SELECT o.room_type_id, o.stay_date
                          FROM outbox_delivery o
                          JOIN room_type rt ON rt.id = o.room_type_id
                         WHERE o.event_type = 'INVENTORY_SNAPSHOT' AND rt.code = :roomTypeCode
                         ORDER BY o.id DESC
                         LIMIT 1
                    )
                    SELECT n.stay_date AS night, o.id, o.event_type, o.target_channel, o.version, o.available,
                           o.status, o.attempt_count, o.next_retry_at, o.created_at, o.delivered_at
                      FROM night n
                      JOIN outbox_delivery o
                        ON (o.event_type = 'INVENTORY_SNAPSHOT'
                            AND o.room_type_id = n.room_type_id AND o.stay_date = n.stay_date)
                        OR (o.event_type = 'OVERBOOKING_DETECTED'
                            AND EXISTS (SELECT 1
                                          FROM reservation r
                                          JOIN reservation_stay_date sd ON sd.reservation_id = r.id
                                         WHERE r.id = o.reservation_id
                                           AND r.room_type_id = n.room_type_id
                                           AND sd.stay_date = n.stay_date))
                     ORDER BY o.id DESC
                    """.trimIndent(),
                ).param("roomTypeCode", roomTypeCode)
                .query { rs, _ -> rs.getObject("night", LocalDate::class.java) to entryOf(rs) }
                .list()
        return OutboxRows(rows.firstOrNull()?.first, rows.map { it.second })
    }

    private fun entryOf(rs: ResultSet) =
        OutboxEntry(
            id = rs.getLong("id"),
            eventType = rs.getString("event_type"),
            channelCode = rs.getString("target_channel"),
            version = rs.getObject("version", java.lang.Long::class.java)?.toLong(),
            available = rs.getObject("available", Integer::class.java)?.toInt(),
            status = OutboxStatus.valueOf(rs.getString("status")),
            attemptCount = rs.getInt("attempt_count"),
            nextRetryAt = rs.instant("next_retry_at"),
            createdAt = requireNotNull(rs.instant("created_at")),
            deliveredAt = rs.instant("delivered_at"),
        )

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()
}
