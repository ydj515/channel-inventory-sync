package com.channelsync.reservation.presentation.reservation.response

import com.channelsync.reservation.application.reservation.result.CreateReservationResult
import com.channelsync.reservation.application.reservation.result.ReservationView
import com.fasterxml.jackson.annotation.JsonInclude
import java.time.LocalDate

/**
 * Answer to a create request. Fields without a value are left out, and nothing varies per call, so a
 * replay of the same key gets the same body.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class CreateReservationResponse(
    val channelCode: String,
    val channelReservationId: String,
    val result: String,
    val reason: String? = null,
    val failedStayDate: LocalDate? = null,
    val status: String? = null,
    val roomTypeCode: String? = null,
    val checkIn: LocalDate? = null,
    val checkOut: LocalDate? = null,
) {
    companion object {
        fun confirmed(reservation: ReservationView) = of(reservation, "CONFIRMED", reason = null)

        fun alreadyCancelled(reservation: ReservationView) = of(reservation, "REJECTED", reason = "ALREADY_CANCELLED")

        /** Refused on inventory: nothing is stored, so there is no status or room info. */
        fun rejected(result: CreateReservationResult.Rejected): CreateReservationResponse =
            CreateReservationResponse(
                channelCode = result.key.channelCode,
                channelReservationId = result.key.channelReservationId.value,
                result = "REJECTED",
                reason = result.reason.name,
                failedStayDate = result.failedStayDate,
            )

        private fun of(
            reservation: ReservationView,
            result: String,
            reason: String?,
        ): CreateReservationResponse =
            CreateReservationResponse(
                channelCode = reservation.key.channelCode,
                channelReservationId = reservation.key.channelReservationId.value,
                result = result,
                reason = reason,
                status = reservation.status.external.name,
                roomTypeCode = reservation.roomStay?.roomTypeCode,
                checkIn = reservation.roomStay?.checkIn,
                checkOut = reservation.roomStay?.checkOut,
            )
    }
}

/** Answer to a cancel request: the same body for every cancel of the key. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class CancelReservationResponse(
    val channelCode: String,
    val channelReservationId: String,
    val status: String,
    val roomTypeCode: String? = null,
    val checkIn: LocalDate? = null,
    val checkOut: LocalDate? = null,
) {
    companion object {
        fun of(reservation: ReservationView): CancelReservationResponse =
            CancelReservationResponse(
                channelCode = reservation.key.channelCode,
                channelReservationId = reservation.key.channelReservationId.value,
                status = reservation.status.external.name,
                roomTypeCode = reservation.roomStay?.roomTypeCode,
                checkIn = reservation.roomStay?.checkIn,
                checkOut = reservation.roomStay?.checkOut,
            )
    }
}
