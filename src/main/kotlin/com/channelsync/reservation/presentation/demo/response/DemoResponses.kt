package com.channelsync.reservation.presentation.demo.response

import com.channelsync.reservation.application.demo.result.ChannelFault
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
) {
    companion object {
        fun of(run: ScenarioRun) =
            ScenarioRunResponse(
                scenario = run.scenario.slug,
                executed = run.executed,
                stayDate = run.stayDate,
                message = run.message,
                requests = run.requests.map(SentRequestResponse::of),
            )
    }
}

/** One request the console sent, with the HTTP status and body the reservation API answered. */
data class SentRequestResponse(
    val action: String,
    val channelCode: String,
    val channelReservationId: String,
    val httpStatus: Int,
    val response: Map<String, Any?>,
) {
    companion object {
        fun of(request: SentRequest) =
            SentRequestResponse(
                action = request.action.name,
                channelCode = request.channelCode,
                channelReservationId = request.channelReservationId,
                httpStatus = request.reply.httpStatus,
                response = request.reply.body,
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
