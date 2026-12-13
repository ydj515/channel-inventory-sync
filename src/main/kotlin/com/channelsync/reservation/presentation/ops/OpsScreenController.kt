package com.channelsync.reservation.presentation.ops

import com.channelsync.reservation.application.ops.result.InventoryDay
import com.channelsync.reservation.application.ops.service.OpsQueryService
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

/** Days the inventory grid of the screen shows, from today of the property. */
private const val GRID_DAYS = 14L

/** One room type of the inventory grid: a cell per date of the grid, `null` where the date is not open. */
data class GridRow(
    val roomTypeCode: String,
    val roomTypeName: String,
    val grade: Int,
    val cells: List<InventoryDay?>,
)

/**
 * The read-only ops screen (docs/design.md, "운영 화면"). It calls the query service only (rule 11) and
 * has no form: nothing on it changes the ledger.
 *
 * The page shows the inventory grid, the overbooking alerts and the delay metrics; htmx reloads only the
 * alert list, every few seconds, from [alerts].
 */
@Controller
class OpsScreenController(
    private val opsQueryService: OpsQueryService,
    private val clock: Clock,
    @Value("\${reservation.ops.time-zone:Asia/Seoul}") timeZone: String,
) {
    private val zone: ZoneId = ZoneId.of(timeZone)

    @GetMapping("/", "/ops")
    fun screen(model: Model): String {
        val from = LocalDate.now(clock.withZone(zone))
        val to = from.plusDays(GRID_DAYS - 1)
        val dates = (0 until GRID_DAYS).map { from.plusDays(it) }
        model.addAttribute("dates", dates)
        model.addAttribute("grid", grid(opsQueryService.inventory(null, from, to).items, dates))
        model.addAttribute("metrics", opsQueryService.metrics())
        model.addAttribute("alerts", opsQueryService.alerts())
        model.addAttribute("zone", zone)
        return "ops/index"
    }

    @GetMapping("/ops/alerts")
    fun alerts(model: Model): String {
        model.addAttribute("alerts", opsQueryService.alerts())
        model.addAttribute("zone", zone)
        return "ops/index :: alerts"
    }

    private fun grid(
        items: List<InventoryDay>,
        dates: List<LocalDate>,
    ): List<GridRow> =
        items
            .groupBy { it.roomTypeCode }
            .values
            .map { days ->
                val byDate = days.associateBy { it.stayDate }
                val first = days.first()
                GridRow(first.roomTypeCode, first.roomTypeName, first.grade, dates.map { byDate[it] })
            }
}
