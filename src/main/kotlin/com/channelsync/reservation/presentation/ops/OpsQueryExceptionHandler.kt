package com.channelsync.reservation.presentation.ops

import com.channelsync.reservation.application.ops.exception.InvalidOpsQueryException
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/** Turns refused queries into RFC 9457 problem details with a `code` property, as the reservation API does. */
@RestControllerAdvice(assignableTypes = [OpsQueryController::class])
class OpsQueryExceptionHandler {
    @ExceptionHandler
    fun invalidQuery(exception: InvalidOpsQueryException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, exception.message).apply {
            setProperty("code", exception.violation.name)
        }
}
