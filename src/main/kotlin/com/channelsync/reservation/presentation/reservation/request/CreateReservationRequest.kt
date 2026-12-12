package com.channelsync.reservation.presentation.reservation.request

import com.channelsync.reservation.application.reservation.command.CreateReservationCommand
import tools.jackson.databind.annotation.JsonDeserialize
import java.time.Instant
import java.time.LocalDate

/** Body of `POST /api/v1/channels/{channelCode}/reservations`. Fields are nullable so a missing one is a 400. */
data class CreateReservationRequest(
    @field:JsonDeserialize(using = JsonStringOnlyDeserializer::class)
    val channelReservationId: String?,
    @field:JsonDeserialize(using = JsonStringOnlyDeserializer::class)
    val roomTypeCode: String?,
    @field:JsonDeserialize(using = IsoDateOnlyDeserializer::class)
    val checkIn: LocalDate?,
    @field:JsonDeserialize(using = IsoDateOnlyDeserializer::class)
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
