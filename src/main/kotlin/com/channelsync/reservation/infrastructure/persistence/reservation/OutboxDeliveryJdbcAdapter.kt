package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.outbox.port.out.OutboxDeliveryPort
import com.channelsync.reservation.domain.outbox.model.AlertDelivery
import com.channelsync.reservation.domain.outbox.model.InventorySnapshot
import com.channelsync.reservation.domain.outbox.model.OutboxDelivery
import com.channelsync.reservation.domain.outbox.model.SnapshotDelivery
import com.channelsync.reservation.domain.outbox.model.UnreadableDelivery
import com.channelsync.reservation.domain.reservation.model.DetectedDate
import com.channelsync.reservation.domain.reservation.model.DetectionKind
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset

private val PAYLOAD_READER: JsonMapper = JsonMapper.shared()

private const val DELIVERY_COLUMNS =
    "o.id, o.event_type, o.attempt_count, o.target_channel, rt.code AS room_type_code, " +
        "o.stay_date, o.available, o.version, o.payload::text AS payload"

/**
 * Each method is one statement in auto-commit: nothing here runs inside a transaction that would stay
 * open while the publisher calls a channel.
 */
@Repository
class OutboxDeliveryJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : OutboxDeliveryPort {
    override fun databaseNow(): Instant =
        jdbcClient
            .sql("SELECT clock_timestamp()")
            .query(OffsetDateTime::class.java)
            .single()
            .toInstant()

    override fun lastId(): Long =
        jdbcClient
            .sql("SELECT COALESCE(max(id), 0) FROM outbox_delivery")
            .query(Long::class.java)
            .single()

    /** `status IN (...)` first, so that the partial index of unpublished rows serves the scan in id order. */
    override fun due(
        now: Instant,
        upTo: Long,
        limit: Int,
    ): List<OutboxDelivery> =
        jdbcClient
            .sql(
                """
                SELECT $DELIVERY_COLUMNS
                  FROM outbox_delivery o
                  LEFT JOIN room_type rt ON rt.id = o.room_type_id
                 WHERE o.status IN ('PENDING', 'FAILED')
                   AND (o.status = 'PENDING' OR o.next_retry_at <= :now)
                   AND o.id <= :upTo
                 ORDER BY o.id
                 LIMIT :limit
                """.trimIndent(),
            ).param("now", now.atOffset(ZoneOffset.UTC))
            .param("upTo", upTo)
            .param("limit", limit)
            .query { rs, _ -> rs.toDeliveryOrUnreadable() }
            .list()

    override fun supersedeIfOutdated(id: Long): Boolean =
        jdbcClient
            .sql(
                """
                UPDATE outbox_delivery o
                   SET status = 'SUPERSEDED'
                 WHERE o.id = :id
                   AND o.event_type = 'INVENTORY_SNAPSHOT'
                   AND EXISTS (
                         SELECT 1
                           FROM outbox_delivery higher
                          WHERE higher.event_type = 'INVENTORY_SNAPSHOT'
                            AND higher.target_channel = o.target_channel
                            AND higher.room_type_id = o.room_type_id
                            AND higher.stay_date = o.stay_date
                            AND higher.version > o.version
                       )
                """.trimIndent(),
            ).param("id", id)
            .update() == 1

    /** The highest version is picked first, in any state, and only then checked for being due. */
    override fun latestIfDue(
        id: Long,
        now: Instant,
    ): OutboxDelivery? =
        jdbcClient
            .sql(
                """
                SELECT $DELIVERY_COLUMNS
                  FROM outbox_delivery o
                  LEFT JOIN room_type rt ON rt.id = o.room_type_id
                 WHERE o.id = (
                         SELECT latest.id
                           FROM outbox_delivery base
                           JOIN outbox_delivery latest
                             ON latest.event_type = 'INVENTORY_SNAPSHOT'
                            AND latest.target_channel = base.target_channel
                            AND latest.room_type_id = base.room_type_id
                            AND latest.stay_date = base.stay_date
                          WHERE base.id = :id
                          ORDER BY latest.version DESC
                          LIMIT 1
                       )
                   AND o.status IN ('PENDING', 'FAILED')
                   AND (o.status = 'PENDING' OR o.next_retry_at <= :now)
                """.trimIndent(),
            ).param("id", id)
            .param("now", now.atOffset(ZoneOffset.UTC))
            .query { rs, _ -> rs.toDeliveryOrUnreadable() }
            .optional()
            .orElse(null)

    override fun markDelivered(id: Long) {
        jdbcClient
            .sql(
                """
                UPDATE outbox_delivery
                   SET status = 'DELIVERED', delivered_at = clock_timestamp(), next_retry_at = NULL
                 WHERE id = :id
                """.trimIndent(),
            ).param("id", id)
            .update()
    }

    override fun markFailed(
        id: Long,
        attemptCount: Int,
        notBefore: Instant,
        delay: Duration,
    ) {
        jdbcClient
            .sql(
                """
                UPDATE outbox_delivery
                   SET status = 'FAILED',
                       attempt_count = :attemptCount,
                       next_retry_at = GREATEST(CAST(:notBefore AS timestamptz), clock_timestamp())
                                       + :delayMillis * INTERVAL '1 millisecond'
                 WHERE id = :id
                """.trimIndent(),
            ).param("attemptCount", attemptCount)
            .param("notBefore", notBefore.atOffset(ZoneOffset.UTC))
            .param("delayMillis", delay.toMillis())
            .param("id", id)
            .update()
    }

    private fun ResultSet.toDeliveryOrUnreadable(): OutboxDelivery {
        val id = getLong("id")
        val attemptCount = getInt("attempt_count")
        return try {
            toDelivery(id, attemptCount)
        } catch (
            // Whatever a malformed row throws while it is read (a JSON, date or enum error, a missing
            // field). A failure of the database itself is an SQLException, which is not caught here.
            @Suppress("TooGenericExceptionCaught") unreadable: RuntimeException,
        ) {
            UnreadableDelivery(id, attemptCount, unreadable.toString())
        }
    }

    private fun ResultSet.toDelivery(
        id: Long,
        attemptCount: Int,
    ): OutboxDelivery =
        when (val eventType = getString("event_type")) {
            "INVENTORY_SNAPSHOT" -> {
                SnapshotDelivery(
                    id = id,
                    attemptCount = attemptCount,
                    snapshot =
                        InventorySnapshot(
                            channelCode = getString("target_channel"),
                            roomTypeCode = getString("room_type_code"),
                            stayDate = getObject("stay_date", LocalDate::class.java),
                            available = getInt("available"),
                            version = getLong("version"),
                        ),
                )
            }

            "OVERBOOKING_DETECTED" -> {
                PAYLOAD_READER.readTree(getString("payload")).toAlert(id, attemptCount)
            }

            else -> {
                error("Outbox row $id has an unknown event type $eventType")
            }
        }

    /** The fields [OutboxJdbcAdapter.recordOverbookingAlert] wrote at detection. */
    private fun JsonNode.toAlert(
        id: Long,
        attemptCount: Int,
    ) = AlertDelivery(
        id = id,
        attemptCount = attemptCount,
        channelCode = text("channelCode"),
        channelReservationId = text("channelReservationId"),
        roomTypeCode = text("roomTypeCode"),
        checkIn = LocalDate.parse(text("checkIn")),
        checkOut = LocalDate.parse(text("checkOut")),
        dates =
            required("dates")
                .iterator()
                .asSequence()
                .map { date ->
                    DetectedDate(
                        stayDate = LocalDate.parse(date.text("stayDate")),
                        kind = DetectionKind.valueOf(date.text("kind")),
                        oversoldBy = date.get("oversoldBy")?.intValue(),
                    )
                }.toList(),
        detectedAt = OffsetDateTime.parse(text("detectedAt")).toInstant(),
    )

    private fun JsonNode.text(field: String): String = required(field).stringValue()
}
