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

/**
 * Where a request ended inside the application, read from its answer and from the rows it left. The
 * console's flow animation draws each request along its path.
 */
enum class RequestPath(
    /** Whether the request took the inventory row lock of its night and changed the ledger. */
    val changedLedger: Boolean,
) {
    /** Took the row lock and deducted a room that was left. */
    DEDUCTED(true),

    /** A notify request that took the row lock and deducted with no room left: detected as overbooked. */
    OVERSOLD(true),

    /** Took the row lock, found no room left and rolled back with its key row (`SOLD_OUT`, `INVENTORY_NOT_OPEN`). */
    REJECTED(false),

    /** A create of a key that was confirmed before: answered from the key row, the ledger untouched. */
    REPLAYED(false),

    /** A create of a cancelled key: refused at the key row with `ALREADY_CANCELLED`. */
    ALREADY_CANCELLED(false),

    /** A cancel that arrived before its create: recorded at the key row, the ledger untouched. */
    CANCEL_RECORDED(false),

    /** A cancel of a confirmed reservation: took the row lock and gave the room back. */
    RESTORED(true),

    /** Refused before the key row, e.g. 400 or 404. */
    REFUSED(false),
}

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
    /** When the request left and its answer came back, in ms after the run released its requests. */
    val startedMs: Double,
    val finishedMs: Double,
    /** Where the request ended; set once the run read the rows it left. */
    val path: RequestPath = RequestPath.REFUSED,
    /**
     * Ledger version this request's change produced on the night of the run: the order in which the
     * requests held the row lock. `null` for a request that did not change the ledger.
     */
    val inventoryVersion: Long? = null,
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
    /** Whether the requests were released together, as opposed to sent one after the other. */
    val concurrent: Boolean = false,
    /** The ledger row of the night before and after the run; `null` when nothing was sent. */
    val before: DemoInventory? = null,
    val after: DemoInventory? = null,
    /** Channels whose snapshot deliveries were failing when the run ended. */
    val failingChannels: Set<String> = emptySet(),
    /** Shared reservation-number prefix of this run, for its read-only ops link. */
    val demoRun: String? = null,
)

/** One ledger row of the console's room type. */
data class DemoInventory(
    val total: Int,
    val sold: Int,
    val version: Long,
)

/** What a request left in the reservation tables, for its path. */
data class ReservationFacts(
    val channelCode: String,
    val channelReservationId: String,
    /** Internal status, e.g. `CANCELLED_BEFORE_CREATE`; the console shows only the path derived from it. */
    val status: String,
    val overbooked: Boolean,
    /** Version of the deduction of the run's night, `null` when that night was not deducted. */
    val inventoryVersion: Long?,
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
