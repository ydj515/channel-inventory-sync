package com.channelsync.reservation.domain.reservation.model

import java.time.LocalDate

/**
 * Result of one inventory row update, taken from the `RETURNING` of that same UPDATE (rule 4).
 *
 * @property available ledger remainder `total - sold`, negative when a notify channel oversold
 * @property version row version after the update
 */
data class InventoryChange(
    val stayDate: LocalDate,
    val available: Int,
    val version: Long,
) {
    /** Remainder sent to channels, which never goes below 0 (rule 4). */
    val channelAvailable: Int
        get() = available.coerceAtLeast(0)
}
