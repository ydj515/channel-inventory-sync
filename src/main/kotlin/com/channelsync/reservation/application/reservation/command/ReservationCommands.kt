package com.channelsync.reservation.application.reservation.command

import java.time.Instant
import java.time.LocalDate

/**
 * A channel's create request.
 *
 * @property receivedAt when the request entered the application, captured once before it waits for a
 *   database connection; stored as the receipt time of the reservation
 */
data class CreateReservationCommand(
    val channelCode: String,
    val channelReservationId: String,
    val roomTypeCode: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
    val receivedAt: Instant,
)

/** A channel's cancel request. [receivedAt] as in [CreateReservationCommand]. */
data class CancelReservationCommand(
    val channelCode: String,
    val channelReservationId: String,
    val receivedAt: Instant,
)
