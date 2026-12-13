package com.channelsync.reservation.domain.outbox.model

import com.channelsync.reservation.domain.reservation.model.DetectedDate
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import java.time.Instant
import java.time.LocalDate

/**
 * The ops alert of one overbooked notify reservation (docs/api-contract.md, "오버부킹 알림").
 *
 * Every field but [candidates] was fixed when the overbooking was detected. [candidates] is looked up
 * when the alert is published, so it shows the ledger of that moment and is only a suggestion: the
 * operator checks again before assigning a room (rule 9).
 */
data class OverbookingAlert(
    val channelCode: String,
    val channelReservationId: String,
    val roomTypeCode: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
    val dates: List<DetectedDate>,
    val detectedAt: Instant,
    val candidates: List<ReassignmentCandidate>,
)
