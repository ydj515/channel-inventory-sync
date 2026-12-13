package com.channelsync.reservation.application.ops.port.out

import com.channelsync.reservation.application.ops.result.AlertDateView
import com.channelsync.reservation.application.ops.result.DeliveryState
import com.channelsync.reservation.application.ops.result.InventoryDay
import com.channelsync.reservation.application.ops.result.OpsMetrics
import com.channelsync.reservation.domain.reservation.model.ChannelType
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import java.time.Instant
import java.time.LocalDate

/** An overbooked reservation and its ops alert row, without the parts looked up per alert. */
data class AlertRecord(
    val reservationId: Long,
    val channelCode: String,
    val channelType: ChannelType,
    val channelReservationId: String,
    val status: ReservationStatus,
    val roomTypeCode: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
    val detectedAt: Instant,
    val alertDelivery: DeliveryState,
)

/**
 * Read-only queries of the ops screen and the query APIs: nothing here writes a row (docs/design.md,
 * "운영 화면"). Nothing takes a lock either, which OpsAlertQueryIntegrationTest pins in
 * "화면에서 알림 3건 확인".
 */
interface OpsQueryPort {
    /** Opened ledger rows from [from] to [to], both included, ordered by grade, room type code and date. */
    fun inventory(
        roomTypeCode: String?,
        from: LocalDate,
        to: LocalDate,
    ): List<InventoryDay>

    /** The [limit] overbooked reservations detected last, latest first. */
    fun latestAlerts(
        limit: Int,
        reservationPrefix: String?,
    ): List<AlertRecord>

    fun roomTypeNames(codes: Set<String>): Map<String, String>

    /**
     * Detected dates of each reservation in [reservationIds], in date order, as the alert recorded them,
     * with the channel sync of every oversold date. A reservation without dates is left out.
     */
    fun alertDates(reservationIds: List<Long>): Map<Long, List<AlertDateView>>

    /** Detection and blocking delay over every detection so far. */
    fun metrics(): OpsMetrics
}
