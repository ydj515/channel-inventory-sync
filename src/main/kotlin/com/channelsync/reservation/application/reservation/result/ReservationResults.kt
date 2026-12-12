package com.channelsync.reservation.application.reservation.result

import com.channelsync.reservation.domain.reservation.model.ReservationKey
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import com.channelsync.reservation.domain.reservation.model.RoomStay

/** A reservation as stored. [roomStay] is `null` for a key that was cancelled before its create. */
data class ReservationView(
    val key: ReservationKey,
    val status: ReservationStatus,
    val roomStay: RoomStay?,
)

/** Outcome of a create request. Every outcome is built from the stored row, so replays get the same answer. */
sealed interface CreateReservationResult {
    val reservation: ReservationView

    /** Confirmed now, or confirmed earlier under the same key with the same payload. */
    data class Confirmed(
        override val reservation: ReservationView,
    ) : CreateReservationResult

    /** The key is cancelled; the payload is not compared (rule 2). */
    data class AlreadyCancelled(
        override val reservation: ReservationView,
    ) : CreateReservationResult

    /** The key is confirmed with another payload. Nothing was changed. */
    data class PayloadMismatch(
        override val reservation: ReservationView,
    ) : CreateReservationResult
}
