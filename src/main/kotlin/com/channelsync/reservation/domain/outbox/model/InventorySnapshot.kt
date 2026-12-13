package com.channelsync.reservation.domain.outbox.model

import java.time.LocalDate

/**
 * The remainder of one room type on one night as one channel is told it (docs/api-contract.md,
 * "채널 재고 스냅샷").
 *
 * @property available remainder clamped at zero, from the same `RETURNING` as [version]
 * @property version ledger row version; a receiver ignores a snapshot below the version it holds
 */
data class InventorySnapshot(
    val channelCode: String,
    val roomTypeCode: String,
    val stayDate: LocalDate,
    val available: Int,
    val version: Long,
)
