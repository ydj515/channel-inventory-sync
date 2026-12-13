package com.channelsync.reservation.scenario

import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.InventoryRow
import com.channelsync.reservation.support.ReservationApi
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import kotlin.test.assertEquals

private val FIRST_NIGHT: LocalDate = LocalDate.of(2027, 1, 4)
private val SECOND_NIGHT: LocalDate = FIRST_NIGHT.plusDays(1)

/** `reservation.max-nights` keeps its default in tests (docs/api-contract.md). */
private const val MAX_NIGHTS = 30L

/** Length of `channel_reservation_id` (VARCHAR(100)), the limit docs/api-contract.md sets for the API. */
private const val MAX_RESERVATION_ID_LENGTH = 100

/**
 * Reservation numbers with a character outside letters, digits, `-` and `_` (docs/api-contract.md).
 * `/` cannot reach a cancel at all, `.` and `~` could, and the Hangul one checks that "letter" means an
 * ASCII letter. Each is refused on create, so that no reservation is confirmed that cannot be cancelled.
 */
private val IDS_WITH_REFUSED_CHARACTERS = listOf("OTA/123", "D.0001", "D~0001", "D 0001", "예약-0001")

/** The ids above that a cancel can carry in its path; an encoded `/` is refused by the server itself. */
private val CANCEL_IDS_WITH_REFUSED_CHARACTERS = IDS_WITH_REFUSED_CHARACTERS - "OTA/123"

private const val TOTAL = 10

/** Every night a request in this class could ask for is open, so a refusal is never about inventory. */
private val OPEN_NIGHTS: List<LocalDate> = stayDatesOf(FIRST_NIGHT, FIRST_NIGHT.plusDays(MAX_NIGHTS + 1))

/**
 * Requests that are wrong in themselves. They are refused before the entry pattern runs, so they leave
 * no key row behind and do not touch the ledger.
 */
@IntegrationTest
class ReservationInputIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        OPEN_NIGHTS.forEach { fixture.openInventory(DELUXE_DOUBLE, it, total = TOTAL) }
    }

    /**
     * Each limit is checked from both sides: one past the limit is refused, the limit itself is
     * accepted. Without the accepted side, an implementation that refuses too much would pass.
     */
    @Test
    fun `입력 경계`() {
        val night = CreateRequest("D-0001", DELUXE_DOUBLE, FIRST_NIGHT, FIRST_NIGHT.plusDays(1))
        // Every allowed kind of character, at the longest allowed length.
        val longestId = "OTA_b-".padEnd(MAX_RESERVATION_ID_LENGTH, '9')
        val tooLongId = longestId + "9"

        assertProblem(400, "INVALID_STAY_RANGE", api.create(DIRECT, night.copy(checkOut = FIRST_NIGHT)))
        assertProblem(400, "INVALID_STAY_RANGE", api.create(DIRECT, night.copy(checkOut = FIRST_NIGHT.minusDays(1))))
        assertProblem(
            400,
            "STAY_TOO_LONG",
            api.create(DIRECT, night.copy(checkOut = FIRST_NIGHT.plusDays(MAX_NIGHTS + 1))),
        )
        assertProblem(400, "VALIDATION_FAILED", api.create(DIRECT, night.copy(channelReservationId = tooLongId)))
        assertProblem(400, "VALIDATION_FAILED", api.cancel(DIRECT, tooLongId))
        IDS_WITH_REFUSED_CHARACTERS.forEach {
            assertProblem(400, "VALIDATION_FAILED", api.create(DIRECT, night.copy(channelReservationId = it)))
        }
        CANCEL_IDS_WITH_REFUSED_CHARACTERS.forEach { assertProblem(400, "VALIDATION_FAILED", api.cancel(DIRECT, it)) }
        assertNothingStored()

        val longestStay = night.copy(channelReservationId = "D-0002", checkOut = FIRST_NIGHT.plusDays(MAX_NIGHTS))
        assertOk(confirmedBody(DIRECT, longestStay), api.create(DIRECT, longestStay))
        val longestKey = night.copy(channelReservationId = longestId)
        assertOk(confirmedBody(DIRECT, longestKey), api.create(DIRECT, longestKey))
        assertOk(cancelledBody(DIRECT, longestId, stored = longestKey), api.cancel(DIRECT, longestId))
    }

    /**
     * Not a scenario of docs/scenarios.md. The other refusals of docs/api-contract.md that come before
     * the entry pattern: an unknown channel (404), an unknown room type and a body that is incomplete or
     * malformed (400).
     */
    @Test
    fun `refuses unknown codes and malformed bodies without storing a key`() {
        val request = CreateRequest("D-0001", DELUXE_DOUBLE, FIRST_NIGHT, FIRST_NIGHT.plusDays(1))

        assertProblem(404, "UNKNOWN_CHANNEL", api.create("NOWHERE", request))
        assertProblem(404, "UNKNOWN_CHANNEL", api.cancel("NOWHERE", request.channelReservationId))
        assertProblem(400, "UNKNOWN_ROOM_TYPE", api.create(DIRECT, request.copy(roomTypeCode = "GN-NONE")))
        assertProblem(400, "VALIDATION_FAILED", api.create(DIRECT, request.copy(channelReservationId = "")))
        assertProblem(
            400,
            "VALIDATION_FAILED",
            api.createWithBody(
                DIRECT,
                """{"channelReservationId":"D-0001","checkIn":"$FIRST_NIGHT","checkOut":"$SECOND_NIGHT"}""",
            ),
        )
        assertProblem(
            400,
            "VALIDATION_FAILED",
            api.createWithBody(
                DIRECT,
                """{"channelReservationId":"D-0001","roomTypeCode":"$DELUXE_DOUBLE",""" +
                    """"checkIn":"2027-13-40","checkOut":"$SECOND_NIGHT"}""",
            ),
        )
        assertNothingStored()
    }

    /**
     * Not a scenario of docs/scenarios.md. The codes in the body are JSON strings. A boolean or number
     * must not be read as its text: `false` would otherwise become the key `"false"`, deduct a room and
     * take that number away from the channel. The same text sent as a string is an ordinary key.
     */
    @Test
    fun `refuses codes that are not JSON strings`() {
        val dates = """"checkIn":"$FIRST_NIGHT","checkOut":"$SECOND_NIGHT""""
        listOf(
            """{"channelReservationId":false,"roomTypeCode":"$DELUXE_DOUBLE",$dates}""",
            """{"channelReservationId":1234,"roomTypeCode":"$DELUXE_DOUBLE",$dates}""",
            """{"channelReservationId":"D-0001","roomTypeCode":true,$dates}""",
        ).forEach { assertProblem(400, "VALIDATION_FAILED", api.createWithBody(DIRECT, it)) }
        assertNothingStored()

        val textual = CreateRequest("false", DELUXE_DOUBLE, FIRST_NIGHT, SECOND_NIGHT)
        assertOk(confirmedBody(DIRECT, textual), api.create(DIRECT, textual))
    }

    /**
     * Not a scenario of docs/scenarios.md. Dates are JSON strings in `YYYY-MM-DD` (docs/api-contract.md).
     * A lenient reader would also take a number as an epoch day, an array of fields, or a date-time
     * whose time it drops, and confirm a reservation the channel did not write that way.
     */
    @Test
    fun `refuses dates that are not YYYY-MM-DD strings`() {
        val codes = """"channelReservationId":"D-0001","roomTypeCode":"$DELUXE_DOUBLE""""
        val malformed: (LocalDate) -> List<String> = { date ->
            listOf(
                "${date.toEpochDay()}",
                "[${date.year},${date.monthValue},${date.dayOfMonth}]",
                "\"${date}T15:00\"",
                "\"${date.year}-${date.monthValue}-${date.dayOfMonth}\"",
                "\"2027-02-30\"",
            )
        }
        // Each field on its own, the other one well formed, so that a lenient reader on either is caught.
        val bodies =
            malformed(FIRST_NIGHT).map { """{$codes,"checkIn":$it,"checkOut":"$SECOND_NIGHT"}""" } +
                malformed(SECOND_NIGHT).map { """{$codes,"checkIn":"$FIRST_NIGHT","checkOut":$it}""" }
        bodies.forEach { assertProblem(400, "VALIDATION_FAILED", api.createWithBody(DIRECT, it)) }
        assertNothingStored()
    }

    /**
     * Not a scenario of docs/scenarios.md. A literal `;` starts path parameters, which the framework
     * strips before binding the path variable: `D-0001;x=1` would cancel `D-0001`. The number has a
     * character outside the allowed set, so it is refused like any other such number, and neither the
     * existing reservation nor an unknown key is touched.
     */
    @Test
    fun `refuses a cancel whose reservation number segment carries path parameters`() {
        val confirmed = CreateRequest("D-0001", DELUXE_DOUBLE, FIRST_NIGHT, SECOND_NIGHT)
        assertOk(confirmedBody(DIRECT, confirmed), api.create(DIRECT, confirmed))
        val inventory = fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT)
        val outboxRows = fixture.outboxRowCount()

        assertProblem(400, "VALIDATION_FAILED", api.cancelWithRawSegment(DIRECT, "D-0001;x=1"))
        assertProblem(400, "VALIDATION_FAILED", api.cancelWithRawSegment(DIRECT, "D-0002;x=1"))

        assertEquals("CONFIRMED", fixture.reservation(DIRECT, "D-0001")?.status)
        assertEquals(null, fixture.reservation(DIRECT, "D-0002"))
        assertEquals(inventory, fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertEquals(outboxRows, fixture.outboxRowCount())
    }

    private fun assertNothingStored() {
        assertEquals(0, fixture.reservationCount())
        OPEN_NIGHTS.forEach {
            assertEquals(InventoryRow(TOTAL, sold = 0, version = 0), fixture.inventory(DELUXE_DOUBLE, it))
        }
        assertEquals(0, fixture.outboxRowCount())
    }
}
