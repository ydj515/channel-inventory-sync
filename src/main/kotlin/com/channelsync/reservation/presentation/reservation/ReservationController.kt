package com.channelsync.reservation.presentation.reservation

import com.channelsync.reservation.application.reservation.command.CancelReservationCommand
import com.channelsync.reservation.application.reservation.result.CreateReservationResult
import com.channelsync.reservation.application.reservation.service.ReservationService
import com.channelsync.reservation.domain.reservation.exception.InvalidReservationRequestException
import com.channelsync.reservation.domain.reservation.exception.RequestViolation
import com.channelsync.reservation.presentation.reservation.request.CreateReservationRequest
import com.channelsync.reservation.presentation.reservation.response.CancelReservationResponse
import com.channelsync.reservation.presentation.reservation.response.CreateReservationResponse
import jakarta.servlet.http.HttpServletRequest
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
 *
 * A literal `;` in the path starts path parameters, which are stripped before the path variables are
 * bound: `/reservations/D-0001;x=1/cancel` would bind `D-0001`. Such a request is refused instead,
 * since `;` is not allowed in a channel code or reservation number.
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
        servletRequest: HttpServletRequest,
    ): CreateReservationResponse {
        val receivedAt = clock.instant()
        requireNoPathParameters(servletRequest)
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

            is CreateReservationResult.Rejected -> {
                CreateReservationResponse.rejected(result)
            }
        }
    }

    @PostMapping("/{channelReservationId}/cancel")
    fun cancel(
        @PathVariable channelCode: String,
        @PathVariable channelReservationId: String,
        servletRequest: HttpServletRequest,
    ): CancelReservationResponse {
        val receivedAt = clock.instant()
        requireNoPathParameters(servletRequest)
        return CancelReservationResponse.of(
            reservationService.cancel(CancelReservationCommand(channelCode, channelReservationId, receivedAt)),
        )
    }

    private fun requireNoPathParameters(request: HttpServletRequest) {
        if (';' in request.requestURI) {
            throw InvalidReservationRequestException(
                RequestViolation.VALIDATION_FAILED,
                "Path parameters are not allowed in a channel code or reservation number",
            )
        }
    }
}
