package com.channelsync.reservation.domain.reservation.model

import java.time.LocalDate

/** Why a notify reservation needs an operator on a date. */
enum class DetectionKind {
    /** The date was deducted past its total. */
    OVERSOLD,

    /** The date has no ledger row, so it was not deducted. */
    INVENTORY_NOT_OPEN,
}

/**
 * One date of a notify reservation that an operator must look at (rule 4).
 *
 * @property oversoldBy rooms sold past the total after this reservation's own deduction (`sold - total`),
 *   only for [DetectionKind.OVERSOLD]
 */
data class DetectedDate(
    val stayDate: LocalDate,
    val kind: DetectionKind,
    val oversoldBy: Int? = null,
) {
    init {
        require((kind == DetectionKind.OVERSOLD) == (oversoldBy != null)) { "oversoldBy is only for OVERSOLD: $this" }
        require(oversoldBy == null || oversoldBy > 0) { "An oversold date is over by at least one room: $this" }
    }

    companion object {
        /** The date a deduction returned [change] for, if it went below zero. */
        fun oversold(change: InventoryChange): DetectedDate? =
            if (change.available < 0) DetectedDate(change.stayDate, DetectionKind.OVERSOLD, -change.available) else null

        fun notOpen(stayDate: LocalDate): DetectedDate = DetectedDate(stayDate, DetectionKind.INVENTORY_NOT_OPEN)
    }
}
