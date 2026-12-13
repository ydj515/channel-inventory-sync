package com.channelsync.reservation.domain.outbox.model

import com.channelsync.reservation.domain.reservation.model.DetectedDate
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import java.time.Instant
import java.time.LocalDate

/**
 * One outbox row that is due for delivery.
 *
 * @property attemptCount failed deliveries so far
 */
sealed interface OutboxDelivery {
    val id: Long
    val attemptCount: Int
}

/**
 * A row that does not read as a message, such as an alert whose payload lacks a field. It is recorded
 * as failed like a delivery the port refused, so that it does not hold up the rows after it.
 */
data class UnreadableDelivery(
    override val id: Long,
    override val attemptCount: Int,
    val reason: String,
) : OutboxDelivery

/** A snapshot for one channel. */
data class SnapshotDelivery(
    override val id: Long,
    override val attemptCount: Int,
    val snapshot: InventorySnapshot,
) : OutboxDelivery

/**
 * An ops alert, holding the fields fixed when the overbooking was detected. The candidates are not
 * part of the row: they are looked up when it is delivered (rule 9).
 */
data class AlertDelivery(
    override val id: Long,
    override val attemptCount: Int,
    val channelCode: String,
    val channelReservationId: String,
    val roomTypeCode: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
    val dates: List<DetectedDate>,
    val detectedAt: Instant,
) : OutboxDelivery {
    init {
        require(dates.isNotEmpty()) { "An overbooking alert without detected dates: $channelReservationId" }
    }

    fun toAlert(candidates: List<ReassignmentCandidate>): OverbookingAlert =
        OverbookingAlert(
            channelCode = channelCode,
            channelReservationId = channelReservationId,
            roomTypeCode = roomTypeCode,
            checkIn = checkIn,
            checkOut = checkOut,
            dates = dates,
            detectedAt = detectedAt,
            candidates = candidates,
        )
}
