package com.channelsync.reservation.application.ops.result

import com.channelsync.reservation.domain.reservation.model.ChannelType
import com.channelsync.reservation.domain.reservation.model.DetectionKind
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import java.time.Instant
import java.time.LocalDate

/** The ledger rows of [from] to [to], both included (docs/api-contract.md, "재고 조회"). */
data class InventoryView(
    val from: LocalDate,
    val to: LocalDate,
    val items: List<InventoryDay>,
)

/**
 * One opened date of one room type. [available] is `max(total - sold, 0)` and [oversoldBy]
 * `max(sold - total, 0)`, so an oversold date shows 0 left and how far it is over.
 */
data class InventoryDay(
    val roomTypeCode: String,
    val roomTypeName: String,
    val grade: Int,
    val stayDate: LocalDate,
    val total: Int,
    val sold: Int,
    val available: Int,
    val oversoldBy: Int,
    val version: Long,
)

/**
 * One overbooked notify reservation as the ops screen shows it: everything an operator needs to decide
 * on a reassignment without opening another screen (docs/design.md, "수동 대조 횟수 0").
 *
 * [candidates] are looked up when the screen asks, not when the alert was published, and hold no room.
 */
data class AlertView(
    val channelCode: String,
    val channelType: ChannelType,
    val channelReservationId: String,
    val status: ReservationStatus,
    val roomTypeCode: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
    val detectedAt: Instant,
    val dates: List<AlertDateView>,
    val candidates: List<ReassignmentCandidate>,
    val alertDelivery: DeliveryState,
)

/**
 * One detected date of an alert. For an [DetectionKind.OVERSOLD] date, [channels] tells for every
 * channel whether a snapshot with no room left, at or above the version of the detection, was delivered.
 * An [DetectionKind.INVENTORY_NOT_OPEN] date has no ledger row to sync, so [channels] is empty.
 */
data class AlertDateView(
    val stayDate: LocalDate,
    val kind: DetectionKind,
    val oversoldBy: Int?,
    val channels: List<ChannelSync>,
)

/** Whether [channelCode] already stopped selling the date. [blockedAt] is the delivery time, when blocked. */
data class ChannelSync(
    val channelCode: String,
    val state: SyncState,
    val blockedAt: Instant?,
)

enum class SyncState {
    /** A snapshot with no room left, at or above the version of the detection, was delivered. */
    BLOCKED,

    /** No such snapshot was delivered yet. */
    PENDING,
}

/** Delivery state of the ops alert row of a reservation. */
enum class DeliveryState {
    PENDING,
    FAILED,
    DELIVERED,
}

/** Detection and blocking delay (docs/design.md, "운영 지표"; docs/api-contract.md, "지표 조회"). */
data class OpsMetrics(
    val detection: DelayStats,
    val blocking: DelayStats,
)

/**
 * Delay statistics in milliseconds over the finished samples, rounded to one decimal. Percentiles are
 * PostgreSQL `percentile_cont` (linear interpolation). With no finished sample they are `null`.
 * [pending] counts samples that have not finished yet (always 0 for the detection delay).
 */
data class DelayStats(
    val samples: Int,
    val pending: Int,
    val p50Ms: Double?,
    val p95Ms: Double?,
    val maxMs: Double?,
)
