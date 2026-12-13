package com.channelsync.reservation.presentation.ops

import com.channelsync.reservation.application.ops.exception.InvalidOpsQueryException
import com.channelsync.reservation.application.ops.exception.OpsQueryViolation
import com.channelsync.reservation.application.ops.service.OpsQueryService
import com.channelsync.reservation.presentation.ops.response.InventoryResponse
import com.channelsync.reservation.presentation.ops.response.MetricsResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

private val ISO_DATE = Regex("""\d{4}-\d{2}-\d{2}""")

/**
 * Query APIs of docs/api-contract.md, "조회 API". Read-only: they call the query service and nothing
 * else (docs/design.md, "운영 화면").
 */
@RestController
class OpsQueryController(
    private val opsQueryService: OpsQueryService,
) {
    /**
     * Dates are taken as text and parsed here, so that a missing or malformed date gets the contract's
     * `VALIDATION_FAILED` instead of the framework's own answer.
     */
    @GetMapping("/api/v1/inventory")
    fun inventory(
        @RequestParam(required = false) roomTypeCode: String?,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
    ): InventoryResponse {
        // An empty value, as in `?roomTypeCode=&from=...`, asks for every room type, like no value.
        val roomType = roomTypeCode?.takeUnless { it.isEmpty() }
        val view = opsQueryService.inventory(roomType, isoDate("from", from), isoDate("to", to))
        return InventoryResponse.of(view)
    }

    @GetMapping("/api/v1/ops/metrics")
    fun metrics(): MetricsResponse = MetricsResponse.of(opsQueryService.metrics())

    private fun isoDate(
        name: String,
        value: String?,
    ): LocalDate {
        val date =
            value
                ?.takeIf { ISO_DATE.matches(it) }
                ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        return date
            ?: throw InvalidOpsQueryException(OpsQueryViolation.VALIDATION_FAILED, "$name must be a date YYYY-MM-DD")
    }
}
