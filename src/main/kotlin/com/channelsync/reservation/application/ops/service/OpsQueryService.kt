package com.channelsync.reservation.application.ops.service

import com.channelsync.reservation.application.ops.exception.InvalidOpsQueryException
import com.channelsync.reservation.application.ops.exception.OpsQueryViolation
import com.channelsync.reservation.application.ops.port.out.OpsQueryPort
import com.channelsync.reservation.application.ops.result.AlertView
import com.channelsync.reservation.application.ops.result.InventoryView
import com.channelsync.reservation.application.ops.result.OpsMetrics
import com.channelsync.reservation.application.reservation.port.out.ReassignmentCandidatePort
import com.channelsync.reservation.application.reservation.port.out.ReferenceDataPort
import org.springframework.stereotype.Service
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Read-only queries of the ops screen and the query APIs (task 06). Calls no write path and opens no
 * write transaction (docs/design.md, "운영 화면"): each query reads committed rows on its own, so the parts of one screen
 * may come from moments a few milliseconds apart.
 */
@Service
class OpsQueryService(
    private val opsQueryPort: OpsQueryPort,
    private val referenceData: ReferenceDataPort,
    private val candidates: ReassignmentCandidatePort,
) {
    /**
     * Opened ledger rows from [from] to [to], both included, of [roomTypeCode] or of every room type when
     * it is `null`, ordered by grade, room type code and date.
     */
    fun inventory(
        roomTypeCode: String?,
        from: LocalDate,
        to: LocalDate,
    ): InventoryView {
        if (from.isAfter(to) || ChronoUnit.DAYS.between(from, to) >= MAX_RANGE_DAYS) {
            throw InvalidOpsQueryException(
                OpsQueryViolation.INVALID_DATE_RANGE,
                "from must not be after to, and the range is at most $MAX_RANGE_DAYS days",
            )
        }
        if (roomTypeCode != null && referenceData.roomTypeId(roomTypeCode) == null) {
            throw InvalidOpsQueryException(OpsQueryViolation.UNKNOWN_ROOM_TYPE, "Unknown room type: $roomTypeCode")
        }
        return InventoryView(from, to, opsQueryPort.inventory(roomTypeCode, from, to))
    }

    /**
     * The [limit] most recent overbooked reservations, latest detection first.
     *
     * The candidates are looked up now, from the ledger of this moment, and hold no room: the operator
     * checks again before assigning (rule 9).
     */
    fun alerts(
        limit: Int = DEFAULT_ALERT_LIMIT,
        reservationPrefix: String? = null,
    ): List<AlertView> {
        val records = opsQueryPort.latestAlerts(limit, reservationPrefix)
        val dates = opsQueryPort.alertDates(records.map { it.reservationId })
        return records.map { record ->
            AlertView(
                channelCode = record.channelCode,
                channelType = record.channelType,
                channelReservationId = record.channelReservationId,
                status = record.status,
                roomTypeCode = record.roomTypeCode,
                checkIn = record.checkIn,
                checkOut = record.checkOut,
                detectedAt = record.detectedAt,
                dates = dates[record.reservationId].orEmpty(),
                candidates = candidates.candidates(record.roomTypeCode, record.checkIn, record.checkOut),
                alertDelivery = record.alertDelivery,
            )
        }
    }

    fun roomTypeNames(alerts: List<AlertView>): Map<String, String> {
        val codes =
            buildSet {
                alerts.forEach { alert ->
                    add(alert.roomTypeCode)
                    alert.candidates.forEach { add(it.roomTypeCode) }
                }
            }
        return opsQueryPort.roomTypeNames(codes)
    }

    fun metrics(): OpsMetrics = opsQueryPort.metrics()

    companion object {
        const val DEFAULT_ALERT_LIMIT = 50

        /** Longest range of one inventory query, both ends included: a month for the screen's grid. */
        const val MAX_RANGE_DAYS = 31L
    }
}
