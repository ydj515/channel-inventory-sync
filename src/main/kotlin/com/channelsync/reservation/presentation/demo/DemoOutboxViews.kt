package com.channelsync.reservation.presentation.demo

import com.channelsync.reservation.application.demo.result.ALERT_TARGET
import com.channelsync.reservation.application.demo.result.OutboxBoard
import com.channelsync.reservation.application.demo.result.OutboxEntry
import com.channelsync.reservation.application.demo.result.OutboxStatus
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val CLOCK_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

/** Words of the outbox panel for each status. */
fun OutboxStatus.label(): String =
    when (this) {
        OutboxStatus.PENDING -> "대기"
        OutboxStatus.FAILED -> "재시도 대기"
        OutboxStatus.DELIVERED -> "전달됨"
        OutboxStatus.SUPERSEDED -> "대체됨"
    }

private fun targetLabel(target: String): String = if (target == ALERT_TARGET) "운영 알림" else target

/** One line of the counts table: a channel, or the ops alerts. */
data class OutboxTargetRow(
    val target: String,
    val label: String,
    val pending: Int,
    val failed: Int,
    val delivered: Int,
    val superseded: Int,
)

/** One outbox row of the panel, its times in the property's time zone. */
data class OutboxEntryRow(
    val id: Long,
    val kind: String,
    val target: String,
    val snapshot: String,
    val status: String,
    val statusLabel: String,
    val attemptCount: Int,
    val nextRetryAt: String,
    val deliveredAt: String,
)

/** The outbox panel: the counts of the night the console changed last, and its newest rows. */
data class OutboxView(
    val stayDate: LocalDate?,
    val targets: List<OutboxTargetRow>,
    val rows: List<OutboxEntryRow>,
)

fun outboxView(
    board: OutboxBoard,
    zone: ZoneId,
): OutboxView {
    fun time(instant: Instant?) = instant?.atZone(zone)?.format(CLOCK_TIME).orEmpty()

    fun rowOf(entry: OutboxEntry) =
        OutboxEntryRow(
            id = entry.id,
            kind = if (entry.channelCode == null) "초과 알림" else "재고 스냅샷",
            target = targetLabel(entry.target),
            snapshot = entry.version?.let { "버전 $it, 남은 방 ${entry.available}" }.orEmpty(),
            status = entry.status.name.lowercase(),
            statusLabel = entry.status.label(),
            attemptCount = entry.attemptCount,
            nextRetryAt = if (entry.status == OutboxStatus.FAILED) time(entry.nextRetryAt) else "",
            deliveredAt = time(entry.deliveredAt),
        )
    return OutboxView(
        stayDate = board.stayDate,
        targets =
            board.targets.map {
                OutboxTargetRow(
                    target = it.target,
                    label = targetLabel(it.target),
                    pending = it.of(OutboxStatus.PENDING),
                    failed = it.of(OutboxStatus.FAILED),
                    delivered = it.of(OutboxStatus.DELIVERED),
                    superseded = it.of(OutboxStatus.SUPERSEDED),
                )
            },
        rows = board.recent.map(::rowOf),
    )
}
