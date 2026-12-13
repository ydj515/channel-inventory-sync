package com.channelsync.reservation.infrastructure.persistence.ops

import com.channelsync.reservation.application.ops.port.out.AlertRecord
import com.channelsync.reservation.application.ops.port.out.OpsQueryPort
import com.channelsync.reservation.application.ops.result.AlertDateView
import com.channelsync.reservation.application.ops.result.ChannelSync
import com.channelsync.reservation.application.ops.result.DelayStats
import com.channelsync.reservation.application.ops.result.DeliveryState
import com.channelsync.reservation.application.ops.result.InventoryDay
import com.channelsync.reservation.application.ops.result.OpsMetrics
import com.channelsync.reservation.application.ops.result.SyncState
import com.channelsync.reservation.domain.reservation.model.ChannelType
import com.channelsync.reservation.domain.reservation.model.DetectionKind
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * Oversold dates of the detected reservations, as their alert recorded them, with the ledger version
 * their own deduction returned. An alert payload without a `dates` array gives no row.
 */
private val OVERSOLD_DATES =
    """
    SELECT a.reservation_id, r.room_type_id, r.detected_at, s.stay_date, s.inventory_version
      FROM outbox_delivery a
      JOIN reservation r ON r.id = a.reservation_id
     CROSS JOIN LATERAL jsonb_array_elements(
               CASE WHEN jsonb_typeof(a.payload -> 'dates') = 'array' THEN a.payload -> 'dates'
                    ELSE CAST('[]' AS jsonb) END) AS d (detected)
      JOIN reservation_stay_date s
        ON s.reservation_id = a.reservation_id AND s.deducted
       AND to_char(s.stay_date, 'YYYY-MM-DD') = d.detected ->> 'stayDate'
     WHERE a.event_type = 'OVERBOOKING_DETECTED' AND d.detected ->> 'kind' = 'OVERSOLD'
    """.trimIndent()

/**
 * First time [channel alias `c`] held the oversold date [alias `o`] closed: the first delivered snapshot
 * of that date with no room left, at or above the version of the oversale. A lower version is either
 * superseded or older than the oversale, so it cannot have closed the date.
 */
private val BLOCKED_AT =
    """
    SELECT min(d.delivered_at) AS delivered_at
      FROM outbox_delivery d
     WHERE d.event_type = 'INVENTORY_SNAPSHOT' AND d.status = 'DELIVERED'
       AND d.target_channel = c.code AND d.room_type_id = o.room_type_id AND d.stay_date = o.stay_date
       AND d.version >= o.inventory_version AND d.available = 0
    """.trimIndent()

/**
 * Plain SQL reads of the ops screen and the query APIs. Nothing is written (docs/design.md, "운영 화면")
 * and no row is locked (OpsAlertQueryIntegrationTest, "화면에서 알림 3건 확인"): every statement runs on
 * its own connection in autocommit and sees the rows committed when it starts.
 *
 * The blocking delay follows the load test (load-test/verify/l2.sql), so the screen and docs/load-test.md
 * measure the same thing.
 */
@Repository
class OpsQueryJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : OpsQueryPort {
    override fun inventory(
        roomTypeCode: String?,
        from: LocalDate,
        to: LocalDate,
    ): List<InventoryDay> {
        val byType = if (roomTypeCode == null) "" else "AND rt.code = :roomTypeCode"
        var spec =
            jdbcClient
                .sql(
                    """
                    SELECT rt.code, rt.name, rt.grade, i.stay_date, i.total, i.sold, i.version
                      FROM room_inventory i
                      JOIN room_type rt ON rt.id = i.room_type_id
                     WHERE i.stay_date BETWEEN :from AND :to $byType
                     ORDER BY rt.grade, rt.code, i.stay_date
                    """.trimIndent(),
                ).param("from", from)
                .param("to", to)
        if (roomTypeCode != null) spec = spec.param("roomTypeCode", roomTypeCode)
        return spec
            .query { rs, _ ->
                val total = rs.getInt("total")
                val sold = rs.getInt("sold")
                InventoryDay(
                    roomTypeCode = rs.getString("code"),
                    roomTypeName = rs.getString("name"),
                    grade = rs.getInt("grade"),
                    stayDate = rs.getObject("stay_date", LocalDate::class.java),
                    total = total,
                    sold = sold,
                    available = maxOf(total - sold, 0),
                    oversoldBy = maxOf(sold - total, 0),
                    version = rs.getLong("version"),
                )
            }.list()
    }

    override fun roomTypeNames(codes: Set<String>): Map<String, String> {
        if (codes.isEmpty()) return emptyMap()
        return jdbcClient
            .sql("SELECT code, name FROM room_type WHERE code IN (:codes)")
            .param("codes", codes)
            .query { rs, _ -> rs.getString("code") to rs.getString("name") }
            .list()
            .toMap()
    }

    override fun latestAlerts(
        limit: Int,
        reservationPrefix: String?,
    ): List<AlertRecord> {
        val byPrefix = if (reservationPrefix == null) "" else "AND starts_with(r.channel_reservation_id, :prefix)"
        val statement =
            jdbcClient
                .sql(
                    """
                    SELECT r.id, r.channel, c.channel_type, r.channel_reservation_id, r.status,
                           rt.code AS room_type_code, r.check_in, r.check_out, r.detected_at, a.status AS alert_status
                      FROM reservation r
                      JOIN channel c ON c.code = r.channel
                      JOIN room_type rt ON rt.id = r.room_type_id
                      JOIN outbox_delivery a ON a.reservation_id = r.id AND a.event_type = 'OVERBOOKING_DETECTED'
                     WHERE r.overbooked $byPrefix
                     ORDER BY r.detected_at DESC, r.id DESC
                     LIMIT :limit
                    """.trimIndent(),
                ).param("limit", limit)
        if (reservationPrefix != null) statement.param("prefix", reservationPrefix)
        return statement
            .query { rs, _ ->
                AlertRecord(
                    reservationId = rs.getLong("id"),
                    channelCode = rs.getString("channel"),
                    channelType = ChannelType.valueOf(rs.getString("channel_type")),
                    channelReservationId = rs.getString("channel_reservation_id"),
                    status = ReservationStatus.valueOf(rs.getString("status")).external,
                    roomTypeCode = rs.getString("room_type_code"),
                    checkIn = rs.getObject("check_in", LocalDate::class.java),
                    checkOut = rs.getObject("check_out", LocalDate::class.java),
                    detectedAt = checkNotNull(rs.instant("detected_at")) { "overbooked without detected_at" },
                    alertDelivery = DeliveryState.valueOf(rs.getString("alert_status")),
                )
            }.list()
    }

    /**
     * One row per detected date and channel; a date that is not oversold has no ledger row to sync and
     * comes as one row without a channel.
     */
    override fun alertDates(reservationIds: List<Long>): Map<Long, List<AlertDateView>> {
        if (reservationIds.isEmpty()) return emptyMap()
        val rows =
            jdbcClient
                .sql(
                    """
                    WITH detected AS (
                        SELECT a.reservation_id, r.room_type_id, d.detected ->> 'stayDate' AS stay_date,
                               d.detected ->> 'kind' AS kind, d.detected ->> 'oversoldBy' AS oversold_by
                          FROM outbox_delivery a
                          JOIN reservation r ON r.id = a.reservation_id
                         CROSS JOIN LATERAL jsonb_array_elements(
                                   CASE WHEN jsonb_typeof(a.payload -> 'dates') = 'array' THEN a.payload -> 'dates'
                                        ELSE CAST('[]' AS jsonb) END) AS d (detected)
                         WHERE a.event_type = 'OVERBOOKING_DETECTED' AND a.reservation_id IN (:ids)
                           AND d.detected ->> 'kind' IN ('OVERSOLD', 'INVENTORY_NOT_OPEN')
                           AND d.detected ->> 'stayDate' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}$'
                    ), oversold AS ($OVERSOLD_DATES AND a.reservation_id IN (:ids))
                    SELECT t.reservation_id, t.stay_date, t.kind, t.oversold_by, c.code AS channel, z.delivered_at
                      FROM detected t
                      LEFT JOIN oversold o
                        ON t.kind = 'OVERSOLD' AND o.reservation_id = t.reservation_id
                       AND to_char(o.stay_date, 'YYYY-MM-DD') = t.stay_date
                      LEFT JOIN channel c ON o.reservation_id IS NOT NULL
                      LEFT JOIN LATERAL ($BLOCKED_AT) AS z ON TRUE
                     ORDER BY t.reservation_id, t.stay_date, c.code
                    """.trimIndent(),
                ).param("ids", reservationIds)
                .query { rs, _ -> rs.toDateRow() }
                .list()
        return rows
            .groupBy { it.reservationId }
            .mapValues { (_, ofReservation) ->
                ofReservation
                    .groupBy { Triple(it.stayDate, it.kind, it.oversoldBy) }
                    .map { (date, ofDate) ->
                        AlertDateView(
                            stayDate = date.first,
                            kind = date.second,
                            oversoldBy = date.third,
                            channels = ofDate.mapNotNull { it.channelSync() },
                        )
                    }
            }
    }

    /**
     * Both statistics come from one statement, so from one snapshot: a detection and its alert row
     * commit together, and two statements could show one without the other.
     */
    override fun metrics(): OpsMetrics =
        jdbcClient
            .sql(
                """
                WITH o AS ($OVERSOLD_DATES),
                detection_sample AS (
                    SELECT extract(EPOCH FROM detected_at - received_at) * 1000 AS ms
                      FROM reservation WHERE overbooked
                ),
                blocking_sample AS (
                    SELECT CASE WHEN count(z.delivered_at) = count(*)
                                THEN extract(EPOCH FROM max(z.delivered_at) - o.detected_at) * 1000 END AS ms
                      FROM o
                     CROSS JOIN channel c
                      LEFT JOIN LATERAL ($BLOCKED_AT) AS z ON TRUE
                     GROUP BY o.reservation_id, o.stay_date, o.detected_at
                ),
                detection AS (SELECT count(*) AS samples, 0 AS pending, $PERCENTILES FROM detection_sample),
                blocking AS (SELECT count(*) AS samples, count(*) - count(ms) AS pending, $PERCENTILES FROM blocking_sample)
                SELECT d.samples AS d_samples, d.pending AS d_pending, d.p50 AS d_p50, d.p95 AS d_p95, d.max AS d_max,
                       b.samples AS b_samples, b.pending AS b_pending, b.p50 AS b_p50, b.p95 AS b_p95, b.max AS b_max
                  FROM detection d CROSS JOIN blocking b
                """.trimIndent(),
            ).query { rs, _ -> OpsMetrics(rs.toDelayStats("d_"), rs.toDelayStats("b_")) }
            .single()

    private data class DateRow(
        val reservationId: Long,
        val stayDate: LocalDate,
        val kind: DetectionKind,
        val oversoldBy: Int?,
        val channel: String?,
        val deliveredAt: Instant?,
    ) {
        fun channelSync(): ChannelSync? =
            channel?.let {
                ChannelSync(it, if (deliveredAt == null) SyncState.PENDING else SyncState.BLOCKED, deliveredAt)
            }
    }

    private fun ResultSet.toDateRow(): DateRow =
        DateRow(
            reservationId = getLong("reservation_id"),
            stayDate = LocalDate.parse(getString("stay_date")),
            kind = DetectionKind.valueOf(getString("kind")),
            oversoldBy = getString("oversold_by")?.toInt(),
            channel = getString("channel"),
            deliveredAt = instant("delivered_at"),
        )

    private fun ResultSet.toDelayStats(prefix: String): DelayStats =
        DelayStats(
            samples = getInt("${prefix}samples"),
            pending = getInt("${prefix}pending"),
            p50Ms = getObject("${prefix}p50", BigDecimal::class.java)?.toDouble(),
            p95Ms = getObject("${prefix}p95", BigDecimal::class.java)?.toDouble(),
            maxMs = getObject("${prefix}max", BigDecimal::class.java)?.toDouble(),
        )

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

    private companion object {
        /** Over the column `ms` of finished samples; `NULL` when there is none. */
        val PERCENTILES =
            """
            round(CAST(percentile_cont(0.50) WITHIN GROUP (ORDER BY CAST(ms AS float8)) AS numeric), 1) AS p50,
            round(CAST(percentile_cont(0.95) WITHIN GROUP (ORDER BY CAST(ms AS float8)) AS numeric), 1) AS p95,
            round(CAST(max(ms) AS numeric), 1) AS max
            """.trimIndent()
    }
}
