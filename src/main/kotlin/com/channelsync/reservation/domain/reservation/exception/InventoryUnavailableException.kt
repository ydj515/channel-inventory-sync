package com.channelsync.reservation.domain.reservation.exception

import java.time.LocalDate

/**
 * The conditional deduction of [stayDate] changed no row: the date is sold out or not open.
 *
 * Thrown inside the write transaction so that the key row and every earlier deduction roll back
 * (rule 7). It must not be caught inside that transaction.
 */
class InventoryUnavailableException(
    val stayDate: LocalDate,
) : RuntimeException("No room could be deducted on $stayDate")
