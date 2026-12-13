package com.channelsync.reservation.scenario

import com.channelsync.reservation.support.AlertRow
import com.channelsync.reservation.support.ApiResponse
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.Detection
import com.channelsync.reservation.support.SnapshotRow
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.time.LocalDate
import java.time.OffsetDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val JSON: JsonMapper = JsonMapper.shared()

/*
 * Whole response bodies as docs/api-contract.md defines them. Comparing the whole body also checks
 * that fields without a value are left out instead of being sent as null.
 */

/** Create answered with a confirmation, first time or replayed. */
fun confirmedBody(
    channelCode: String,
    request: CreateRequest,
): JsonNode =
    body(
        "channelCode" to channelCode,
        "channelReservationId" to request.channelReservationId,
        "result" to "CONFIRMED",
        "status" to "CONFIRMED",
        *roomInfo(request),
    )

/** Cancel answer. [stored] is the room info of the reservation, `null` when the cancel arrived first. */
fun cancelledBody(
    channelCode: String,
    channelReservationId: String,
    stored: CreateRequest?,
): JsonNode =
    body(
        "channelCode" to channelCode,
        "channelReservationId" to channelReservationId,
        "status" to "CANCELLED",
        *roomInfo(stored),
    )

/** Create refused because the key is already cancelled; carries the stored room info, if any. */
fun alreadyCancelledBody(
    channelCode: String,
    channelReservationId: String,
    stored: CreateRequest?,
): JsonNode =
    body(
        "channelCode" to channelCode,
        "channelReservationId" to channelReservationId,
        "result" to "REJECTED",
        "reason" to "ALREADY_CANCELLED",
        "status" to "CANCELLED",
        *roomInfo(stored),
    )

/** Create refused on inventory (`SOLD_OUT`, `INVENTORY_NOT_OPEN`): nothing is stored, so no status or room info. */
fun rejectedBody(
    channelCode: String,
    channelReservationId: String,
    reason: String,
    failedStayDate: LocalDate,
): JsonNode =
    body(
        "channelCode" to channelCode,
        "channelReservationId" to channelReservationId,
        "result" to "REJECTED",
        "reason" to reason,
        "failedStayDate" to failedStayDate.toString(),
    )

private fun roomInfo(request: CreateRequest?): Array<Pair<String, String>> =
    if (request == null) {
        emptyArray()
    } else {
        arrayOf(
            "roomTypeCode" to request.roomTypeCode,
            "checkIn" to request.checkIn.toString(),
            "checkOut" to request.checkOut.toString(),
        )
    }

private fun body(vararg fields: Pair<String, String>): JsonNode = JSON.valueToTree(linkedMapOf(*fields))

/** Asserts a 200 response with exactly [expected] as its body. */
fun assertOk(
    expected: JsonNode,
    response: ApiResponse,
) {
    assertEquals(200, response.status, "unexpected status, body: ${response.body}")
    assertEquals(expected, response.body)
}

/** Asserts an error response: the HTTP status, and the same status and [code] in the problem detail. */
fun assertProblem(
    status: Int,
    code: String,
    response: ApiResponse,
) {
    assertEquals(status, response.status, "unexpected status, body: ${response.body}")
    assertEquals(code, response.code, "unexpected problem code, body: ${response.body}")
    assertEquals(status, response.body.get("status")?.asInt(), "problem detail without its status: ${response.body}")
}

/** Snapshot rows that one inventory change writes: one per channel, with the values its UPDATE returned. */
fun snapshotsOfChange(
    channels: Set<String>,
    roomTypeCode: String,
    stayDate: LocalDate,
    version: Long,
    available: Int,
): List<SnapshotRow> = channels.map { SnapshotRow(it, roomTypeCode, stayDate, available, version, "PENDING") }

/** Order-independent comparison of snapshot rows; the order of rows within one transaction is not specified. */
fun assertSameSnapshots(
    expected: List<SnapshotRow>,
    actual: List<SnapshotRow>,
) {
    val order = compareBy<SnapshotRow>({ it.stayDate }, { it.roomTypeCode }, { it.version }, { it.targetChannel })
    assertEquals(expected.sortedWith(order), actual.sortedWith(order))
}

/** One date of an ops alert: `OVERSOLD` with the rooms sold past the total, or `INVENTORY_NOT_OPEN`. */
data class DetectedDate(
    val stayDate: LocalDate,
    val kind: String,
    val oversoldBy: Int? = null,
)

fun oversold(
    stayDate: LocalDate,
    by: Int,
): DetectedDate = DetectedDate(stayDate, "OVERSOLD", by)

fun notOpen(stayDate: LocalDate): DetectedDate = DetectedDate(stayDate, "INVENTORY_NOT_OPEN")

/**
 * Asserts one `OVERBOOKING_DETECTED` row as docs/api-contract.md defines what is written at detection.
 *
 * The whole payload is compared, so a field without a value must be left out: `oversoldBy` on a date
 * that is not open, and `candidates`, which the publisher fills when it publishes (task 05). The
 * `detectedAt` of the payload must be the detection time stamped on the reservation.
 */
fun assertAlert(
    channelCode: String,
    request: CreateRequest,
    dates: List<DetectedDate>,
    detection: Detection?,
    alert: AlertRow,
) {
    assertEquals(channelCode to request.channelReservationId, alert.channel to alert.channelReservationId)
    assertNull(alert.targetChannel, "an ops alert has no target channel")
    assertEquals("PENDING", alert.status)
    val payload = alert.payload.deepCopy() as ObjectNode
    val detectedAt = assertNotNull(payload.remove("detectedAt"), "alert without detectedAt: ${alert.payload}")
    val expected =
        JSON.valueToTree<JsonNode>(
            linkedMapOf(
                "channelCode" to channelCode,
                "channelReservationId" to request.channelReservationId,
                "roomTypeCode" to request.roomTypeCode,
                "checkIn" to request.checkIn.toString(),
                "checkOut" to request.checkOut.toString(),
                "dates" to
                    dates.map { date ->
                        listOfNotNull(
                            "stayDate" to date.stayDate.toString(),
                            "kind" to date.kind,
                            date.oversoldBy?.let { "oversoldBy" to it },
                        ).toMap(linkedMapOf())
                    },
            ),
        )
    assertEquals(expected, payload)
    val marked = assertNotNull(detection, "the alerted reservation has no row")
    assertTrue(marked.overbooked, "the alerted reservation must be marked as overbooked")
    assertEquals(marked.detectedAt, OffsetDateTime.parse(detectedAt.stringValue()).toInstant())
}

/** Days from [checkIn] up to, but not including, [checkOut]. */
fun stayDatesOf(
    checkIn: LocalDate,
    checkOut: LocalDate,
): List<LocalDate> = checkIn.datesUntil(checkOut).toList()
