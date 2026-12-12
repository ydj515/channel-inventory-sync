package com.channelsync.reservation.domain.reservation.model

import com.channelsync.reservation.domain.reservation.exception.InvalidReservationRequestException
import com.channelsync.reservation.domain.reservation.exception.RequestViolation

/** Length of `reservation.channel_reservation_id`, which the API contract adopts as its limit. */
const val MAX_CHANNEL_RESERVATION_ID_LENGTH = 100

/**
 * ASCII letters, digits, `-` and `_` only (docs/api-contract.md). Every allowed value can travel as the
 * path variable of a cancel without encoding: `/` would split the path, an encoded one is refused by
 * the server, and `.` segments are normalized away. A reservation accepted with such a number could be
 * confirmed and never cancelled. All allowed characters are one byte, so the length is the same in
 * UTF-16 units and in the code points the column counts.
 */
private val ALLOWED = Regex("[A-Za-z0-9_-]{1,$MAX_CHANNEL_RESERVATION_ID_LENGTH}")

/** Reservation number a channel assigns. Unique only together with the channel code. */
@JvmInline
value class ChannelReservationId private constructor(
    val value: String,
) {
    companion object {
        /**
         * @throws InvalidReservationRequestException when [value] is empty, longer than the limit or has a
         *   character outside the allowed set
         */
        fun of(value: String): ChannelReservationId {
            if (!ALLOWED.matches(value)) {
                throw InvalidReservationRequestException(
                    RequestViolation.VALIDATION_FAILED,
                    "channelReservationId must be 1 to $MAX_CHANNEL_RESERVATION_ID_LENGTH characters of " +
                        "A-Z, a-z, 0-9, '-' and '_'",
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
