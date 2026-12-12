package com.channelsync.reservation.domain.reservation.exception

/** Ways a request can be wrong in itself, before any reservation state is looked at. */
enum class RequestViolation {
    VALIDATION_FAILED,
    INVALID_STAY_RANGE,
    STAY_TOO_LONG,
    UNKNOWN_ROOM_TYPE,
}

/** A request refused before the entry pattern runs: it leaves no key row and changes no inventory. */
class InvalidReservationRequestException(
    val violation: RequestViolation,
    message: String,
) : RuntimeException(message)
