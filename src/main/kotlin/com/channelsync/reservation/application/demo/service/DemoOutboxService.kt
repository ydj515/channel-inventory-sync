package com.channelsync.reservation.application.demo.service

import com.channelsync.reservation.application.demo.DEMO_CHANNELS
import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.DEMO_ROOM_TYPE
import com.channelsync.reservation.application.demo.port.out.DemoOutboxPort
import com.channelsync.reservation.application.demo.result.ALERT_TARGET
import com.channelsync.reservation.application.demo.result.OutboxBoard
import com.channelsync.reservation.application.demo.result.OutboxStatus
import com.channelsync.reservation.application.demo.result.OutboxTargetCount
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service

/** Rows the outbox panel lists; the counts cover every row of the night. */
const val OUTBOX_ROWS_SHOWN = 20

/**
 * The outbox panel of the console: what the transactions of a run wrote to `outbox_delivery` and what the
 * publisher did with it. A channel whose fault is on keeps its row FAILED with a retry time until the fault
 * is off, which the ledger and the ops screen do not show.
 */
@Service
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class DemoOutboxService(
    private val outbox: DemoOutboxPort,
) {
    fun board(): OutboxBoard {
        val rows = outbox.rowsOfLatestNight(DEMO_ROOM_TYPE)
        val byTarget = rows.entries.groupBy { it.target }
        val targets =
            (DEMO_CHANNELS + ALERT_TARGET).map { target ->
                val entries = byTarget[target].orEmpty()
                val counts = OutboxStatus.entries.associateWith { status -> entries.count { it.status == status } }
                OutboxTargetCount(target, counts)
            }
        return OutboxBoard(rows.stayDate, targets, rows.entries.take(OUTBOX_ROWS_SHOWN))
    }
}
