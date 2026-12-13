package com.channelsync.reservation.application.ops.service

import com.channelsync.reservation.application.ops.result.AlertView
import com.channelsync.reservation.application.ops.result.InventoryView
import com.channelsync.reservation.application.ops.result.OpsMetrics
import org.springframework.stereotype.Service
import java.time.LocalDate

/**
 * Read-only queries of the ops screen and the query APIs (task 06). Calls no write path (rule 11).
 *
 * Not implemented yet: the tests of task 06 are written first and fail on this.
 */
@Service
class OpsQueryService {
    /**
     * Opened ledger rows from [from] to [to], both included, of [roomTypeCode] or of every room type when
     * it is `null`, ordered by grade, room type code and date.
     */
    fun inventory(
        roomTypeCode: String?,
        from: LocalDate,
        to: LocalDate,
    ): InventoryView = throw UnsupportedOperationException("task 06: inventory of $roomTypeCode from $from to $to")

    /** The [limit] most recent overbooked reservations, latest detection first. */
    fun alerts(limit: Int = DEFAULT_ALERT_LIMIT): List<AlertView> =
        throw UnsupportedOperationException("task 06: the $limit latest alerts of the ops screen")

    fun metrics(): OpsMetrics = throw UnsupportedOperationException("task 06: metrics")

    companion object {
        const val DEFAULT_ALERT_LIMIT = 50
    }
}
