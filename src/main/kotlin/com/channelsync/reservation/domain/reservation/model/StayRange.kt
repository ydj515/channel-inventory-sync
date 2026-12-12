package com.channelsync.reservation.domain.reservation.model

import com.channelsync.reservation.domain.reservation.exception.InvalidReservationRequestException
import com.channelsync.reservation.domain.reservation.exception.RequestViolation
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Upper bound of nights per reservation, `reservation.max-nights` in the configuration. */
data class StayLimits(
    val maxNights: Int,
) {
    init {
        require(maxNights > 0) { "maxNights must be positive, was $maxNights" }
    }
}

/** Nights from [checkIn] up to, but not including, [checkOut]. At least one night. */
class StayRange private constructor(
    val checkIn: LocalDate,
    val checkOut: LocalDate,
) {
    /** Stay dates in ascending order, the order in which inventory rows are locked (rule 3). */
    fun dates(): List<LocalDate> = checkIn.datesUntil(checkOut).toList()

    companion object {
        /**
         * @throws InvalidReservationRequestException when the range has no night or more nights than
         *   [limits] allow
         */
        fun of(
            checkIn: LocalDate,
            checkOut: LocalDate,
            limits: StayLimits,
        ): StayRange {
            if (!checkIn.isBefore(checkOut)) {
                throw InvalidReservationRequestException(
                    RequestViolation.INVALID_STAY_RANGE,
                    "checkOut must be after checkIn",
                )
            }
            val nights = ChronoUnit.DAYS.between(checkIn, checkOut)
            if (nights > limits.maxNights) {
                throw InvalidReservationRequestException(
                    RequestViolation.STAY_TOO_LONG,
                    "A stay of $nights nights exceeds the limit of ${limits.maxNights}",
                )
            }
            return StayRange(checkIn, checkOut)
        }
    }
}
