package com.channelsync.reservation.domain.reservation.model

/**
 * Internal state of a reservation key.
 *
 * Only [CONFIRMED] and [CANCELLED] are exposed by the API (rule 11); [CANCELLED_BEFORE_CREATE] is
 * reported as [CANCELLED].
 */
enum class ReservationStatus {
    CONFIRMED,
    CANCELLED,

    /** A cancel arrived for a key that had no reservation yet. The key is kept so a late create is refused. */
    CANCELLED_BEFORE_CREATE,
    ;

    val isCancelled: Boolean
        get() = this != CONFIRMED

    /** The status the API shows for this state. */
    val external: ReservationStatus
        get() = if (isCancelled) CANCELLED else CONFIRMED
}
