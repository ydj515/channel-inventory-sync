package com.channelsync.reservation.application.ops.exception

/** Ways a query of the query APIs can be wrong (docs/api-contract.md, "재고 조회"). */
enum class OpsQueryViolation {
    VALIDATION_FAILED,
    INVALID_DATE_RANGE,
    UNKNOWN_ROOM_TYPE,
}

/** A query refused before anything is read. */
class InvalidOpsQueryException(
    val violation: OpsQueryViolation,
    message: String,
) : RuntimeException(message)
