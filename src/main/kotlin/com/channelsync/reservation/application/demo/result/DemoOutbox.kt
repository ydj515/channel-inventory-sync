package com.channelsync.reservation.application.demo.result

import java.time.Instant
import java.time.LocalDate

/** Target of the ops alert rows on the outbox panel, next to the four channels. */
const val ALERT_TARGET = "ALERT"

/** Status of an outbox row, as the publisher leaves it. */
enum class OutboxStatus { PENDING, FAILED, DELIVERED, SUPERSEDED }

/**
 * One row of `outbox_delivery`. [channelCode], [version] and [available] are those of an inventory snapshot;
 * an ops alert has none of them.
 */
data class OutboxEntry(
    val id: Long,
    val eventType: String,
    val channelCode: String?,
    val version: Long?,
    val available: Int?,
    val status: OutboxStatus,
    val attemptCount: Int,
    val nextRetryAt: Instant?,
    val createdAt: Instant,
    val deliveredAt: Instant?,
) {
    /** The channel the row goes to, or [ALERT_TARGET] for an ops alert. */
    val target: String get() = channelCode ?: ALERT_TARGET
}

/** The rows of one night read in one statement, newest first; [stayDate] is `null` when no snapshot was written. */
data class OutboxRows(
    val stayDate: LocalDate?,
    val entries: List<OutboxEntry>,
)

/** Rows of one target by status. */
data class OutboxTargetCount(
    val target: String,
    val counts: Map<OutboxStatus, Int>,
) {
    fun of(status: OutboxStatus): Int = counts[status] ?: 0
}

/** What the outbox panel shows: the counts of every target and the newest rows of the night. */
data class OutboxBoard(
    val stayDate: LocalDate?,
    val targets: List<OutboxTargetCount>,
    val recent: List<OutboxEntry>,
)
