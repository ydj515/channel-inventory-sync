package com.channelsync.reservation.presentation.reservation

import com.channelsync.reservation.domain.reservation.exception.InvalidReservationRequestException
import com.channelsync.reservation.domain.reservation.exception.UnknownChannelException
import com.channelsync.reservation.domain.reservation.model.ReservationKey
import com.channelsync.reservation.presentation.reservation.request.MissingFieldException
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/** The key is confirmed with another payload (409). */
class PayloadMismatchException(
    key: ReservationKey,
) : RuntimeException(
        "Reservation ${key.channelReservationId.value} of channel ${key.channelCode} is confirmed with another payload",
    )

/**
 * Turns refusals of the reservation API into RFC 9457 problem details with a `code` property.
 *
 * Every case here is refused before or without changing anything, so the answer can be given after the
 * transaction has ended.
 */
@RestControllerAdvice(assignableTypes = [ReservationController::class])
class ReservationExceptionHandler {
    @ExceptionHandler
    fun invalidRequest(exception: InvalidReservationRequestException): ProblemDetail =
        problem(HttpStatus.BAD_REQUEST, exception.violation.name, exception.message)

    @ExceptionHandler
    fun missingField(exception: MissingFieldException): ProblemDetail =
        problem(HttpStatus.BAD_REQUEST, VALIDATION_FAILED, exception.message)

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadableBody(): ProblemDetail = problem(HttpStatus.BAD_REQUEST, VALIDATION_FAILED, UNREADABLE_BODY)

    @ExceptionHandler
    fun unknownChannel(exception: UnknownChannelException): ProblemDetail =
        problem(HttpStatus.NOT_FOUND, "UNKNOWN_CHANNEL", exception.message)

    @ExceptionHandler
    fun payloadMismatch(exception: PayloadMismatchException): ProblemDetail =
        problem(HttpStatus.CONFLICT, "PAYLOAD_MISMATCH", exception.message)

    private fun problem(
        status: HttpStatus,
        code: String,
        detail: String?,
    ): ProblemDetail = ProblemDetail.forStatusAndDetail(status, detail).apply { setProperty("code", code) }

    private companion object {
        const val VALIDATION_FAILED = "VALIDATION_FAILED"
        const val UNREADABLE_BODY = "Request body is missing or malformed"
    }
}
