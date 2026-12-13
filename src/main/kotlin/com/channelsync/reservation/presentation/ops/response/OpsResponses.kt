package com.channelsync.reservation.presentation.ops.response

import com.channelsync.reservation.application.ops.result.DelayStats
import com.channelsync.reservation.application.ops.result.InventoryDay
import com.channelsync.reservation.application.ops.result.InventoryView
import com.channelsync.reservation.application.ops.result.OpsMetrics
import com.fasterxml.jackson.annotation.JsonInclude
import java.time.LocalDate

/** Answer of `GET /api/v1/inventory` (docs/api-contract.md, "재고 조회"). */
data class InventoryResponse(
    val from: LocalDate,
    val to: LocalDate,
    val items: List<InventoryItemResponse>,
) {
    companion object {
        fun of(view: InventoryView): InventoryResponse {
            val items = view.items.map(InventoryItemResponse::of)
            return InventoryResponse(view.from, view.to, items)
        }
    }
}

data class InventoryItemResponse(
    val roomTypeCode: String,
    val roomTypeName: String,
    val grade: Int,
    val stayDate: LocalDate,
    val total: Int,
    val sold: Int,
    val available: Int,
    val oversoldBy: Int,
    val version: Long,
) {
    companion object {
        fun of(day: InventoryDay): InventoryItemResponse =
            InventoryItemResponse(
                roomTypeCode = day.roomTypeCode,
                roomTypeName = day.roomTypeName,
                grade = day.grade,
                stayDate = day.stayDate,
                total = day.total,
                sold = day.sold,
                available = day.available,
                oversoldBy = day.oversoldBy,
                version = day.version,
            )
    }
}

/** Answer of `GET /api/v1/ops/metrics` (docs/api-contract.md, "지표 조회"). */
data class MetricsResponse(
    val detectionDelay: DelayResponse,
    val blockingDelay: DelayResponse,
) {
    companion object {
        fun of(metrics: OpsMetrics): MetricsResponse =
            MetricsResponse(DelayResponse.of(metrics.detection), DelayResponse.of(metrics.blocking))
    }
}

/** Percentiles are left out while no sample has finished, as the contract leaves out empty fields. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class DelayResponse(
    val samples: Int,
    val pending: Int,
    val p50Ms: Double?,
    val p95Ms: Double?,
    val maxMs: Double?,
) {
    companion object {
        fun of(stats: DelayStats): DelayResponse {
            val (samples, pending, p50Ms, p95Ms, maxMs) = stats
            return DelayResponse(samples, pending, p50Ms, p95Ms, maxMs)
        }
    }
}
