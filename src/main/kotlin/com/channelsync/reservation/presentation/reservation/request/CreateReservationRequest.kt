package com.channelsync.reservation.presentation.reservation.request

import com.channelsync.reservation.application.reservation.command.CreateReservationCommand
import java.time.Instant
import java.time.LocalDate

/** Body of `POST /api/v1/channels/{channelCode}/reservations`. Fields are nullable so a missing one is a 400. */
data class CreateReservationRequest(
    val channelReservationId: String?,
    val roomTypeCode: String?,
    val checkIn: LocalDate?,
    val checkOut: LocalDate?,
) {
    /** @throws MissingFieldException when a required field is absent */
    fun toCommand(
        channelCode: String,
        receivedAt: Instant,
    ): CreateReservationCommand =
        CreateReservationCommand(
            channelCode = channelCode,
            channelReservationId = required(channelReservationId, "channelReservationId"),
            roomTypeCode = required(roomTypeCode, "roomTypeCode"),
            checkIn = required(checkIn, "checkIn"),
            checkOut = required(checkOut, "checkOut"),
            receivedAt = receivedAt,
        )

    private fun <T : Any> required(
        value: T?,
        field: String,
    ): T = value ?: throw MissingFieldException(field)
}

class MissingFieldException(
    field: String,
) : RuntimeException("$field is required")
