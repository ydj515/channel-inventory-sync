package com.channelsync.reservation.infrastructure.demo

import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.port.out.DemoDataPort
import com.channelsync.reservation.application.demo.result.DemoInventory
import com.channelsync.reservation.application.demo.result.DemoReservation
import com.channelsync.reservation.application.demo.result.ReservationFacts
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

/**
 * Seed and lookups of the scenario console. The seed holds the same reference data and totals as
 * demo/reset.sql, but only inserts what is missing (`ON CONFLICT DO NOTHING`): it never updates or
 * deletes a row (rule 6), so it can run on every start and next to reservations.
 */
@Repository
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class DemoDataJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : DemoDataPort {
    /** One transaction, so that no request sees channels without inventory (a notice would land on "not open"). */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    override fun seed(
        from: LocalDate,
        to: LocalDate,
    ) {
        jdbcClient.sql("INSERT INTO property (code, name) VALUES ('GN', 'Gangnam') ON CONFLICT DO NOTHING").update()
        jdbcClient
            .sql(
                """
                INSERT INTO room_type (property_id, code, name, grade)
                SELECT p.id, rt.code, rt.name, rt.grade
                  FROM property p
                 CROSS JOIN (VALUES ('GN-STD-DBL', 'Standard Double', 1),
                                    ('GN-DLX-DBL', 'Deluxe Double', 2),
                                    ('GN-JNR-STE', 'Junior Suite', 3),
                                    ('GN-PRS-STE', 'Presidential Suite', 4)) AS rt (code, name, grade)
                 WHERE p.code = 'GN'
                ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).update()
        jdbcClient
            .sql(
                """
                INSERT INTO channel (code, name, channel_type)
                VALUES ('DIRECT', 'Direct booking', 'PRE_RESERVE'),
                       ('PARTNER', 'Partner direct connect', 'PRE_RESERVE'),
                       ('OTA_A', 'OTA A', 'NOTIFY'),
                       ('OTA_B', 'OTA B', 'NOTIFY')
                ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).update()
        jdbcClient
            .sql(
                """
                INSERT INTO room_inventory (room_type_id, stay_date, total)
                SELECT rt.id, d::date, t.total
                  FROM room_type rt
                  JOIN (VALUES ('GN-STD-DBL', 10), ('GN-DLX-DBL', 2), ('GN-JNR-STE', 3), ('GN-PRS-STE', 0))
                       AS t (code, total) ON t.code = rt.code
                 CROSS JOIN generate_series(CAST(:from AS date), CAST(:to AS date), INTERVAL '1 day') AS d
                ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).param("from", from)
            .param("to", to)
            .update()
    }

    override fun unusedDate(
        roomTypeCode: String,
        from: LocalDate,
        to: LocalDate,
    ): LocalDate? =
        jdbcClient
            .sql(
                """
                SELECT i.stay_date
                  FROM room_inventory i
                  JOIN room_type rt ON rt.id = i.room_type_id
                 WHERE rt.code = :roomTypeCode AND i.stay_date BETWEEN :from AND :to AND i.version = 0
                 ORDER BY i.stay_date
                 LIMIT 1
                """.trimIndent(),
            ).param("roomTypeCode", roomTypeCode)
            .param("from", from)
            .param("to", to)
            .query { rs, _ -> rs.getObject("stay_date", LocalDate::class.java) }
            .optional()
            .orElse(null)

    override fun latestOversoldDate(roomTypeCode: String): LocalDate? =
        jdbcClient
            .sql(
                """
                SELECT sd.stay_date
                  FROM reservation r
                  JOIN room_type rt ON rt.id = r.room_type_id
                  JOIN reservation_stay_date sd ON sd.reservation_id = r.id
                  JOIN room_inventory i ON i.room_type_id = r.room_type_id AND i.stay_date = sd.stay_date
                 WHERE r.overbooked AND rt.code = :roomTypeCode AND i.sold > i.total
                 ORDER BY r.detected_at DESC, r.id DESC, sd.stay_date
                 LIMIT 1
                """.trimIndent(),
            ).param("roomTypeCode", roomTypeCode)
            .query { rs, _ -> rs.getObject("stay_date", LocalDate::class.java) }
            .optional()
            .orElse(null)

    override fun latestOverbookedReservation(roomTypeCode: String): DemoReservation? =
        jdbcClient
            .sql(
                """
                SELECT r.channel, r.channel_reservation_id, r.check_in
                  FROM reservation r
                  JOIN room_type rt ON rt.id = r.room_type_id
                 WHERE rt.code = :roomTypeCode AND r.overbooked AND r.status = 'CONFIRMED'
                 ORDER BY r.detected_at DESC, r.id DESC
                 LIMIT 1
                """.trimIndent(),
            ).param("roomTypeCode", roomTypeCode)
            .query { rs, _ ->
                DemoReservation(
                    channelCode = rs.getString("channel"),
                    channelReservationId = rs.getString("channel_reservation_id"),
                    checkIn = rs.getObject("check_in", LocalDate::class.java),
                )
            }.optional()
            .orElse(null)

    override fun inventory(
        roomTypeCode: String,
        stayDate: LocalDate,
    ): DemoInventory? =
        jdbcClient
            .sql(
                """
                SELECT i.total, i.sold, i.version
                  FROM room_inventory i
                  JOIN room_type rt ON rt.id = i.room_type_id
                 WHERE rt.code = :roomTypeCode AND i.stay_date = :stayDate
                """.trimIndent(),
            ).param("roomTypeCode", roomTypeCode)
            .param("stayDate", stayDate)
            .query { rs, _ -> DemoInventory(rs.getInt("total"), rs.getInt("sold"), rs.getLong("version")) }
            .optional()
            .orElse(null)

    override fun reservationFacts(
        stayDate: LocalDate,
        channelReservationIds: Collection<String>,
    ): List<ReservationFacts> {
        if (channelReservationIds.isEmpty()) return emptyList()
        return jdbcClient
            .sql(
                """
                SELECT r.channel, r.channel_reservation_id, r.status, r.overbooked, sd.inventory_version
                  FROM reservation r
                  LEFT JOIN reservation_stay_date sd ON sd.reservation_id = r.id AND sd.stay_date = :stayDate
                 WHERE r.channel_reservation_id IN (:ids)
                """.trimIndent(),
            ).param("stayDate", stayDate)
            .param("ids", channelReservationIds.distinct())
            .query { rs, _ ->
                ReservationFacts(
                    channelCode = rs.getString("channel"),
                    channelReservationId = rs.getString("channel_reservation_id"),
                    status = rs.getString("status"),
                    overbooked = rs.getBoolean("overbooked"),
                    inventoryVersion = rs.getObject("inventory_version", java.lang.Long::class.java)?.toLong(),
                )
            }.list()
    }
}
