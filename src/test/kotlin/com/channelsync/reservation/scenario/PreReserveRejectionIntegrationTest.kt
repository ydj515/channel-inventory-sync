package com.channelsync.reservation.scenario

import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.InventoryRow
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.ReservationApi
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val SERVER_ERRORS = 500..599

private val FIRST_NIGHT: LocalDate = LocalDate.of(2027, 3, 1)
private val SECOND_NIGHT: LocalDate = FIRST_NIGHT.plusDays(1)
private val THIRD_NIGHT: LocalDate = FIRST_NIGHT.plusDays(2)

private const val TOTAL = 5

// Rooms sold before each test where a date has rooms left, so that an untouched ledger is told apart
// from one that was deducted and restored or reset.
private const val SOLD_BEFORE = 2

/**
 * Pre-reserve creates refused on inventory, one at a time.
 *
 * A refusal is a normal answer (200 `REJECTED`) and leaves nothing behind: no key row, no stay dates,
 * no ledger change, no outbox row (rule 7). Since nothing is stored, the same key is evaluated anew
 * when it comes back.
 */
@IntegrationTest
class PreReserveRejectionIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
    }

    /**
     * The first night has rooms and is deducted before the second night turns out sold out, so the
     * refusal has a deduction to undo as well as the key row.
     */
    @Test
    fun `거절 시 롤백`() {
        fixture.openInventory(DELUXE_DOUBLE, FIRST_NIGHT, total = TOTAL, sold = SOLD_BEFORE)
        fixture.openInventory(DELUXE_DOUBLE, SECOND_NIGHT, total = TOTAL, sold = TOTAL)
        val request = CreateRequest("D-0001", DELUXE_DOUBLE, FIRST_NIGHT, THIRD_NIGHT)

        val response = api.create(DIRECT, request)

        assertOk(rejectedBody(DIRECT, request.channelReservationId, "SOLD_OUT", SECOND_NIGHT), response)
        assertNothingStored(request.channelReservationId)
        assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertEquals(InventoryRow(TOTAL, TOTAL, 0), fixture.inventory(DELUXE_DOUBLE, SECOND_NIGHT))
    }

    /** Rooms free up because another reservation is cancelled; the refused key is then confirmed. */
    @Test
    fun `거절의 재평가`() {
        fixture.openInventory(DELUXE_DOUBLE, FIRST_NIGHT, total = 1)
        val holder = CreateRequest("D-HOLDER", DELUXE_DOUBLE, FIRST_NIGHT, SECOND_NIGHT)
        val late = CreateRequest("D-LATE", DELUXE_DOUBLE, FIRST_NIGHT, SECOND_NIGHT)
        assertOk(confirmedBody(DIRECT, holder), api.create(DIRECT, holder))

        assertOk(rejectedBody(DIRECT, late.channelReservationId, "SOLD_OUT", FIRST_NIGHT), api.create(DIRECT, late))
        assertNull(fixture.reservation(DIRECT, late.channelReservationId), "a refusal must not store the key")
        assertOk(
            cancelledBody(DIRECT, holder.channelReservationId, stored = holder),
            api.cancel(DIRECT, holder.channelReservationId),
        )

        assertOk(confirmedBody(DIRECT, late), api.create(DIRECT, late))
        assertEquals("CONFIRMED", fixture.reservation(DIRECT, late.channelReservationId)?.status)
        assertEquals(InventoryRow(total = 1, sold = 1, version = 3), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
    }

    @Test
    fun `연박 원자성`() {
        fixture.openInventory(DELUXE_DOUBLE, FIRST_NIGHT, total = TOTAL, sold = SOLD_BEFORE)
        fixture.openInventory(DELUXE_DOUBLE, SECOND_NIGHT, total = TOTAL, sold = TOTAL)
        fixture.openInventory(DELUXE_DOUBLE, THIRD_NIGHT, total = TOTAL, sold = SOLD_BEFORE)
        val request = CreateRequest("D-0001", DELUXE_DOUBLE, FIRST_NIGHT, THIRD_NIGHT.plusDays(1))

        val response = api.create(DIRECT, request)

        assertOk(rejectedBody(DIRECT, request.channelReservationId, "SOLD_OUT", SECOND_NIGHT), response)
        assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertEquals(InventoryRow(TOTAL, TOTAL, 0), fixture.inventory(DELUXE_DOUBLE, SECOND_NIGHT))
        assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, THIRD_NIGHT))
        assertNothingStored(request.channelReservationId)
    }

    /**
     * A date without a ledger row is not open. The refusal names it apart from a sold-out date, and the
     * first date that fails is the one reported: with the first night closed, the open second night is
     * never reached.
     */
    @Test
    fun `미개방 날짜 (사전 확보형)`() {
        fixture.openInventory(DELUXE_DOUBLE, FIRST_NIGHT, total = TOTAL, sold = SOLD_BEFORE)
        fixture.openInventory(DELUXE_DOUBLE, THIRD_NIGHT, total = TOTAL, sold = SOLD_BEFORE)
        val closedSecond = CreateRequest("D-0001", DELUXE_DOUBLE, FIRST_NIGHT, THIRD_NIGHT)
        val closedFirst = CreateRequest("D-0002", DELUXE_DOUBLE, SECOND_NIGHT, THIRD_NIGHT.plusDays(1))

        assertOk(
            rejectedBody(DIRECT, closedSecond.channelReservationId, "INVENTORY_NOT_OPEN", SECOND_NIGHT),
            api.create(DIRECT, closedSecond),
        )
        assertOk(
            rejectedBody(DIRECT, closedFirst.channelReservationId, "INVENTORY_NOT_OPEN", SECOND_NIGHT),
            api.create(DIRECT, closedFirst),
        )

        assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertNull(fixture.inventory(DELUXE_DOUBLE, SECOND_NIGHT), "a refusal must not open the date")
        assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, THIRD_NIGHT))
        assertNothingStored(closedSecond.channelReservationId)
        assertNothingStored(closedFirst.channelReservationId)
    }

    /**
     * Not a scenario of docs/scenarios.md. A notify channel has already sold the room, so it must never
     * get the 200 refusal of a pre-reserve channel: it would not send the sale again. Until notify
     * handling exists (task 04, "유형 혼합" and "미개방 날짜 (통보형)" replace this expectation), the
     * request fails with a server error that the channel retries, and nothing is stored.
     */
    @Test
    fun `refuses on inventory only for pre-reserve channels`() {
        fixture.openInventory(DELUXE_DOUBLE, FIRST_NIGHT, total = TOTAL, sold = TOTAL)
        val request = CreateRequest("OTA-0001", DELUXE_DOUBLE, FIRST_NIGHT, SECOND_NIGHT)

        val notified = api.create(OTA_A, request)
        val asked = api.create(DIRECT, request)

        assertTrue(notified.status in SERVER_ERRORS, "a notify channel must not be refused, got $notified")
        assertNull(fixture.reservation(OTA_A, request.channelReservationId))
        assertOk(rejectedBody(DIRECT, request.channelReservationId, "SOLD_OUT", FIRST_NIGHT), asked)
        assertEquals(InventoryRow(TOTAL, TOTAL, 0), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertEquals(0, fixture.reservationCount())
        assertEquals(0, fixture.outboxRowCount())
    }

    private fun assertNothingStored(channelReservationId: String) {
        assertNull(fixture.reservation(DIRECT, channelReservationId), "a refusal must not store the key")
        assertEquals(emptyList(), fixture.stayDates(DIRECT, channelReservationId))
        assertEquals(0, fixture.reservationCount())
        assertEquals(0, fixture.outboxRowCount())
    }
}
