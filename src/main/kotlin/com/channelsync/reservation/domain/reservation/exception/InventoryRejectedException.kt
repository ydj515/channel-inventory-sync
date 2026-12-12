package com.channelsync.reservation.domain.reservation.exception

import com.channelsync.reservation.domain.reservation.model.ReservationKey
import java.time.LocalDate

/** Why a pre-reserve create was refused on inventory. */
enum class InventoryRejection {
    /** The date is open but has no room left. */
    SOLD_OUT,

    /** The date has no ledger row: it is not on sale yet. */
    INVENTORY_NOT_OPEN,
}

/**
 * The conditional deduction of [stayDate] changed no row, so the pre-reserve create of [key] is refused.
 *
 * Thrown inside the write transaction so that the key row and every earlier deduction roll back
 * (rule 7). It must not be caught inside that transaction: only outside the boundary is it turned into
 * a refusal answer.
 */
class InventoryRejectedException(
    val key: ReservationKey,
    val reason: InventoryRejection,
    val stayDate: LocalDate,
) : RuntimeException(
        "Reservation ${key.channelReservationId.value} of channel ${key.channelCode} refused: $reason on $stayDate",
    )
