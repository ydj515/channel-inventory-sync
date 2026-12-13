package com.channelsync.reservation.application.reservation.result

import com.channelsync.reservation.domain.reservation.exception.InventoryRejection
import com.channelsync.reservation.domain.reservation.model.ReservationKey
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import com.channelsync.reservation.domain.reservation.model.RoomStay
import java.time.LocalDate

/** A reservation as stored. [roomStay] is `null` for a key that was cancelled before its create. */
data class ReservationView(
    val key: ReservationKey,
    val status: ReservationStatus,
    val roomStay: RoomStay?,
)

/**
 * Outcome of a create request. Outcomes of a stored key are built from the stored row, so replays get
 * the same answer.
 */
sealed interface CreateReservationResult {
    /** Confirmed now, or confirmed earlier under the same key with the same payload. */
    data class Confirmed(
        val reservation: ReservationView,
    ) : CreateReservationResult

    /** The key is cancelled; the payload is not compared (rule 2). */
    data class AlreadyCancelled(
        val reservation: ReservationView,
    ) : CreateReservationResult

    /** The key is confirmed with another payload. Nothing was changed. */
    data class PayloadMismatch(
        val reservation: ReservationView,
    ) : CreateReservationResult

    /**
     * Refused on inventory at [failedStayDate], the first night that failed. Nothing is stored, so the
     * same key is evaluated anew when it comes back.
     */
    data class Rejected(
        val key: ReservationKey,
        val reason: InventoryRejection,
        val failedStayDate: LocalDate,
    ) : CreateReservationResult
}
