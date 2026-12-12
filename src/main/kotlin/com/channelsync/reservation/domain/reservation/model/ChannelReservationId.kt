package com.channelsync.reservation.domain.reservation.model

import com.channelsync.reservation.domain.reservation.exception.InvalidReservationRequestException
import com.channelsync.reservation.domain.reservation.exception.RequestViolation

/** Length of `reservation.channel_reservation_id`, which the API contract adopts as its limit. */
const val MAX_CHANNEL_RESERVATION_ID_LENGTH = 100

/** Reservation number a channel assigns. Unique only together with the channel code. */
@JvmInline
value class ChannelReservationId private constructor(
    val value: String,
) {
    companion object {
        /** @throws InvalidReservationRequestException when [value] is empty or longer than the limit */
        fun of(value: String): ChannelReservationId {
            if (value.isEmpty() || value.length > MAX_CHANNEL_RESERVATION_ID_LENGTH) {
                throw InvalidReservationRequestException(
                    RequestViolation.VALIDATION_FAILED,
                    "channelReservationId must have 1 to $MAX_CHANNEL_RESERVATION_ID_LENGTH characters",
                )
            }
            return ChannelReservationId(value)
        }
    }
}

/** Idempotency key of the reservation API (rule 1): the same number on two channels is two keys. */
data class ReservationKey(
    val channelCode: String,
    val channelReservationId: ChannelReservationId,
)
