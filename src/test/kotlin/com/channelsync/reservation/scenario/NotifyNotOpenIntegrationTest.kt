package com.channelsync.reservation.scenario

import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.InventoryRow
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.StayDateRow
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

private val FIRST_NIGHT: LocalDate = LocalDate.of(2027, 6, 1)
private val SECOND_NIGHT: LocalDate = FIRST_NIGHT.plusDays(1)
private val THIRD_NIGHT: LocalDate = FIRST_NIGHT.plusDays(2)
private val CHECK_OUT: LocalDate = FIRST_NIGHT.plusDays(3)

private const val TOTAL = 3

/**
 * Notify notices for dates whose inventory is not open. The sale is final, so the notice is confirmed;
 * the closed date is not deducted but detected as `INVENTORY_NOT_OPEN`, and the other dates are
 * deducted as usual (rule 4). Each date records whether it was deducted, so a cancel gives back
 * exactly the deducted dates, even after a closed date has been opened since.
 *
 * However many dates of one reservation are detected, the reservation gets one alert whose `dates[]`
 * lists them (docs/api-contract.md). The single-date scenarios cannot tell this apart from one alert
 * per date; "연박 감지 알림 1건" detects two dates of one reservation.
 */
@IntegrationTest
class NotifyNotOpenIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
    }

    @Test
    fun `미개방 날짜 (통보형)`() {
        fixture.openInventory(DELUXE_DOUBLE, FIRST_NIGHT, total = TOTAL)
        val request = CreateRequest("N-0001", DELUXE_DOUBLE, FIRST_NIGHT, THIRD_NIGHT)

        val response = api.create(OTA_A, request)

        assertOk(confirmedBody(OTA_A, request), response)
        assertEquals(InventoryRow(TOTAL, 1, 1), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertNull(fixture.inventory(DELUXE_DOUBLE, SECOND_NIGHT), "a notice must not open the date")
        assertEquals(
            listOf(StayDateRow(FIRST_NIGHT, true, 1), StayDateRow(SECOND_NIGHT, false, null)),
            fixture.stayDates(OTA_A, request.channelReservationId),
        )
        val alert = fixture.alerts().singleOrNull() ?: error("expected one alert: ${fixture.alerts()}")
        assertAlert(
            OTA_A,
            request,
            listOf(notOpen(SECOND_NIGHT)),
            fixture.detection(OTA_A, request.channelReservationId),
            alert,
        )
        assertSameSnapshots(
            snapshotsOfChange(fixture.channelCodes(), DELUXE_DOUBLE, FIRST_NIGHT, 1, TOTAL - 1),
            fixture.snapshots(),
        )
    }

    /**
     * No night of the stay is open, so nothing is deducted and no snapshot is written; the notice is
     * still confirmed, records both nights as not deducted, and gets one alert listing both.
     */
    @Test
    fun `미개방 날짜 (통보형) (전 숙박일 미개방)`() {
        val request = CreateRequest("N-0001", DELUXE_DOUBLE, FIRST_NIGHT, THIRD_NIGHT)

        val response = api.create(OTA_A, request)

        assertOk(confirmedBody(OTA_A, request), response)
        assertNull(fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertNull(fixture.inventory(DELUXE_DOUBLE, SECOND_NIGHT))
        assertEquals(
            listOf(StayDateRow(FIRST_NIGHT, false, null), StayDateRow(SECOND_NIGHT, false, null)),
            fixture.stayDates(OTA_A, request.channelReservationId),
        )
        assertEquals(emptyList(), fixture.snapshots())
        val alert = fixture.alerts().singleOrNull() ?: error("expected one alert: ${fixture.alerts()}")
        assertAlert(
            OTA_A,
            request,
            listOf(notOpen(FIRST_NIGHT), notOpen(SECOND_NIGHT)),
            fixture.detection(OTA_A, request.channelReservationId),
            alert,
        )
    }

    /**
     * Three nights, each one a different case: the first has no room left, the second is not open, the
     * third has rooms. One alert lists the first two; the third is deducted and not detected.
     */
    @Test
    fun `연박 감지 알림 1건`() {
        fixture.openInventory(DELUXE_DOUBLE, FIRST_NIGHT, total = 1, sold = 1)
        fixture.openInventory(DELUXE_DOUBLE, THIRD_NIGHT, total = TOTAL)
        val request = CreateRequest("N-0001", DELUXE_DOUBLE, FIRST_NIGHT, CHECK_OUT)

        val response = api.create(OTA_A, request)

        assertOk(confirmedBody(OTA_A, request), response)
        assertEquals(InventoryRow(1, 2, 1), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertNull(fixture.inventory(DELUXE_DOUBLE, SECOND_NIGHT))
        assertEquals(InventoryRow(TOTAL, 1, 1), fixture.inventory(DELUXE_DOUBLE, THIRD_NIGHT))
        assertEquals(
            listOf(
                StayDateRow(FIRST_NIGHT, true, 1),
                StayDateRow(SECOND_NIGHT, false, null),
                StayDateRow(THIRD_NIGHT, true, 1),
            ),
            fixture.stayDates(OTA_A, request.channelReservationId),
        )
        val alerts = fixture.alerts()
        assertEquals(1, alerts.size, "one alert per reservation, however many dates: $alerts")
        assertAlert(
            OTA_A,
            request,
            listOf(oversold(FIRST_NIGHT, by = 1), notOpen(SECOND_NIGHT)),
            fixture.detection(OTA_A, request.channelReservationId),
            alerts.single(),
        )
        val channels = fixture.channelCodes()
        assertSameSnapshots(
            snapshotsOfChange(channels, DELUXE_DOUBLE, FIRST_NIGHT, 1, 0) +
                snapshotsOfChange(channels, DELUXE_DOUBLE, THIRD_NIGHT, 1, TOTAL - 1),
            fixture.snapshots(),
        )
    }

    /**
     * The second night opens after the notice was received. A cancel that restored every night of the
     * stay instead of the deducted ones would take a room from that night that the notice never took.
     */
    @Test
    fun `미개방 날짜가 섞인 연박 취소`() {
        fixture.openInventory(DELUXE_DOUBLE, FIRST_NIGHT, total = TOTAL)
        fixture.openInventory(DELUXE_DOUBLE, THIRD_NIGHT, total = TOTAL)
        val request = CreateRequest("N-0001", DELUXE_DOUBLE, FIRST_NIGHT, CHECK_OUT)

        val created = api.create(OTA_A, request)

        assertOk(confirmedBody(OTA_A, request), created)
        assertEquals(InventoryRow(TOTAL, 1, 1), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertEquals(InventoryRow(TOTAL, 1, 1), fixture.inventory(DELUXE_DOUBLE, THIRD_NIGHT))
        val alert = fixture.alerts().singleOrNull() ?: error("expected one alert: ${fixture.alerts()}")
        assertAlert(
            OTA_A,
            request,
            listOf(notOpen(SECOND_NIGHT)),
            fixture.detection(OTA_A, request.channelReservationId),
            alert,
        )

        fixture.openInventory(DELUXE_DOUBLE, SECOND_NIGHT, total = TOTAL)
        val snapshotsBefore = fixture.snapshots()
        val cancelled = api.cancel(OTA_A, request.channelReservationId)

        assertOk(cancelledBody(OTA_A, request.channelReservationId, stored = request), cancelled)
        assertEquals(InventoryRow(TOTAL, 0, 2), fixture.inventory(DELUXE_DOUBLE, FIRST_NIGHT))
        assertEquals(InventoryRow(TOTAL, 0, 0), fixture.inventory(DELUXE_DOUBLE, SECOND_NIGHT))
        assertEquals(InventoryRow(TOTAL, 0, 2), fixture.inventory(DELUXE_DOUBLE, THIRD_NIGHT))
        val channels = fixture.channelCodes()
        assertSameSnapshots(
            snapshotsBefore +
                snapshotsOfChange(channels, DELUXE_DOUBLE, FIRST_NIGHT, 2, TOTAL) +
                snapshotsOfChange(channels, DELUXE_DOUBLE, THIRD_NIGHT, 2, TOTAL),
            fixture.snapshots(),
        )
        assertEquals(listOf(alert), fixture.alerts())
    }
}
