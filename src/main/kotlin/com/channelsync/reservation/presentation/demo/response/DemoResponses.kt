package com.channelsync.reservation.presentation.demo.response

import com.channelsync.reservation.application.demo.result.ChannelFault
import com.channelsync.reservation.application.demo.result.DemoInventory
import com.channelsync.reservation.application.demo.result.ScenarioRun
import com.channelsync.reservation.application.demo.result.SeedRange
import com.channelsync.reservation.application.demo.result.SentRequest
import com.fasterxml.jackson.annotation.JsonInclude
import java.time.LocalDate

/** Answer of `POST /demo/api/scenarios/{scenario}`. `stayDate` is left out when the scenario sent nothing. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ScenarioRunResponse(
    val scenario: String,
    val executed: Boolean,
    val stayDate: LocalDate?,
    val message: String,
    val requests: List<SentRequestResponse>,
    /** Whether the requests were released together. */
    val concurrent: Boolean,
    /** The ledger row of `stayDate` before and after the run, left out when nothing was sent. */
    val before: InventoryResponse?,
    val after: InventoryResponse?,
    val failingChannels: List<String>,
) {
    companion object {
        fun of(run: ScenarioRun) =
            ScenarioRunResponse(
                scenario = run.scenario.slug,
                executed = run.executed,
                stayDate = run.stayDate,
                message = run.message,
                requests = run.requests.map(SentRequestResponse::of),
                concurrent = run.concurrent,
                before = run.before?.let(InventoryResponse::of),
                after = run.after?.let(InventoryResponse::of),
                failingChannels = run.failingChannels.sorted(),
            )
    }
}

data class InventoryResponse(
    val total: Int,
    val sold: Int,
    val version: Long,
) {
    companion object {
        fun of(inventory: DemoInventory) = InventoryResponse(inventory.total, inventory.sold, inventory.version)
    }
}

/**
 * One request the console sent, with the HTTP status and body the reservation API answered, the path it
 * took and its own time. `inventoryVersion` is left out for a request that did not deduct.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SentRequestResponse(
    val action: String,
    val channelCode: String,
    val channelReservationId: String,
    val httpStatus: Int,
    val response: Map<String, Any?>,
    val path: String,
    val inventoryVersion: Long?,
    val startedMs: Double,
    val finishedMs: Double,
) {
    companion object {
        fun of(request: SentRequest) =
            SentRequestResponse(
                action = request.action.name,
                channelCode = request.channelCode,
                channelReservationId = request.channelReservationId,
                httpStatus = request.reply.httpStatus,
                response = request.reply.body,
                path = request.path.name,
                inventoryVersion = request.inventoryVersion,
                startedMs = roundTenth(request.startedMs),
                finishedMs = roundTenth(request.finishedMs),
            )
    }
}

data class ChannelFaultResponse(
    val channelCode: String,
    val failing: Boolean,
) {
    companion object {
        fun of(fault: ChannelFault) = ChannelFaultResponse(fault.channelCode, fault.failing)
    }
}

data class SeedResponse(
    val from: LocalDate,
    val to: LocalDate,
) {
    companion object {
        fun of(range: SeedRange) = SeedResponse(range.from, range.to)
    }
}

private const val TENTHS = 10.0

private fun roundTenth(value: Double): Double = Math.round(value * TENTHS) / TENTHS
