package com.channelsync.reservation.application.demo.result

import java.time.LocalDate

/** Scenarios of the console, by the path segment their button posts to. */
enum class DemoScenario(
    val slug: String,
) {
    PRE_RESERVE_BURST("pre-reserve-burst"),
    NOTIFY_OVERSELL("notify-oversell"),
    MIXED_TYPES("mixed-types"),
    CANCEL_OVERBOOKED("cancel-overbooked"),
    DUPLICATE_AND_EARLY_CANCEL("duplicate-and-early-cancel"),
    ;

    companion object {
        fun ofSlug(slug: String): DemoScenario? = entries.firstOrNull { it.slug == slug }
    }
}

enum class RequestAction { CREATE, CANCEL }

/** HTTP status and parsed body of one answer of the reservation API. */
data class ApiReply(
    val httpStatus: Int,
    val body: Map<String, Any?>,
)

/** One request the console sent as a channel, with the answer it got. */
data class SentRequest(
    val action: RequestAction,
    val channelCode: String,
    val channelReservationId: String,
    val reply: ApiReply,
) {
    /** `result` of a create or `status` of a cancel, with the `reason` of a refusal, e.g. `REJECTED/SOLD_OUT`. */
    val outcome: String
        get() =
            listOfNotNull(reply.body["result"] ?: reply.body["status"], reply.body["reason"])
                .joinToString("/")
                .ifEmpty { reply.body["code"]?.toString() ?: "-" }
}

/**
 * What one press of a scenario button did. A scenario that could not run, e.g. without an unused date,
 * sent nothing: [executed] is false and [message] says why.
 */
data class ScenarioRun(
    val scenario: DemoScenario,
    val executed: Boolean,
    val stayDate: LocalDate?,
    val message: String,
    val requests: List<SentRequest>,
)

/** Key and first night of a stored reservation. */
data class DemoReservation(
    val channelCode: String,
    val channelReservationId: String,
    val checkIn: LocalDate,
)

/** Whether snapshot deliveries to [channelCode] fail. */
data class ChannelFault(
    val channelCode: String,
    val failing: Boolean,
)

/** Days the seed opened, both included. */
data class SeedRange(
    val from: LocalDate,
    val to: LocalDate,
)
