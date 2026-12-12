package com.channelsync.reservation.presentation.reservation

import com.channelsync.reservation.application.reservation.command.CancelReservationCommand
import com.channelsync.reservation.application.reservation.result.CreateReservationResult
import com.channelsync.reservation.application.reservation.service.ReservationService
import com.channelsync.reservation.presentation.reservation.request.CreateReservationRequest
import com.channelsync.reservation.presentation.reservation.response.CancelReservationResponse
import com.channelsync.reservation.presentation.reservation.response.CreateReservationResponse
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock

/**
 * Reservation API of docs/api-contract.md.
 *
 * The receipt time is taken here, once per request and before the service waits for a database
 * connection, so that time spent waiting for a connection counts as part of the detection delay.
 */
@RestController
@RequestMapping("/api/v1/channels/{channelCode}/reservations")
class ReservationController(
    private val reservationService: ReservationService,
    private val clock: Clock,
) {
    @PostMapping
    fun create(
        @PathVariable channelCode: String,
        @RequestBody request: CreateReservationRequest,
    ): CreateReservationResponse {
        val receivedAt = clock.instant()
        return when (val result = reservationService.create(request.toCommand(channelCode, receivedAt))) {
            is CreateReservationResult.Confirmed -> {
                CreateReservationResponse.confirmed(result.reservation)
            }

            is CreateReservationResult.AlreadyCancelled -> {
                CreateReservationResponse.alreadyCancelled(result.reservation)
            }

            is CreateReservationResult.PayloadMismatch -> {
                throw PayloadMismatchException(result.reservation.key)
            }
        }
    }

    @PostMapping("/{channelReservationId}/cancel")
    fun cancel(
        @PathVariable channelCode: String,
        @PathVariable channelReservationId: String,
    ): CancelReservationResponse {
        val receivedAt = clock.instant()
        return CancelReservationResponse.of(
            reservationService.cancel(CancelReservationCommand(channelCode, channelReservationId, receivedAt)),
        )
    }
}
