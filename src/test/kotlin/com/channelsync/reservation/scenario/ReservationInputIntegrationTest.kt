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
        val longestId = "D".padEnd(MAX_RESERVATION_ID_LENGTH, '9')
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
        assertNothingStored()

        val longestStay = night.copy(channelReservationId = "D-0002", checkOut = FIRST_NIGHT.plusDays(MAX_NIGHTS))
        assertOk(confirmedBody(DIRECT, longestStay), api.create(DIRECT, longestStay))
        val longestKey = night.copy(channelReservationId = longestId)
        assertOk(confirmedBody(DIRECT, longestKey), api.create(DIRECT, longestKey))
        assertOk(cancelledBody(DIRECT, longestId, stored = longestKey), api.cancel(DIRECT, longestId))
    }

    /**
     * The other refusals of docs/api-contract.md that come before the entry pattern: an unknown
     * channel (404), an unknown room type and a body that is incomplete or malformed (400).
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

    private fun assertNothingStored() {
        assertEquals(0, fixture.reservationCount())
        OPEN_NIGHTS.forEach {
            assertEquals(InventoryRow(TOTAL, sold = 0, version = 0), fixture.inventory(DELUXE_DOUBLE, it))
        }
        assertEquals(0, fixture.outboxRowCount())
    }
}
