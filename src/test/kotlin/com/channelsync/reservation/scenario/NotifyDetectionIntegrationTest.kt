package com.channelsync.reservation.scenario

import com.channelsync.reservation.support.ConcurrentRequestRunner
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.InventoryRow
import com.channelsync.reservation.support.LockWaitProbe
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.OTA_B
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.RowLock
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val NIGHT: LocalDate = LocalDate.of(2027, 5, 1)
private val CHECK_OUT: LocalDate = NIGHT.plusDays(1)

private const val ROOMS = 2
private const val NOTICES = 5

/**
 * Notify channels report sales that are already final, so a notice is never refused. The ledger is
 * deducted without a condition and may go below zero; a reservation whose deduction returned a
 * negative remainder is marked as overbooked and gets one `OVERBOOKING_DETECTED` alert in the same
 * transaction (rule 4). Channel snapshots never go below zero, so every channel keeps seeing 0.
 */
@IntegrationTest
class NotifyDetectionIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val runner: ConcurrentRequestRunner,
    @Autowired private val lockWaitProbe: LockWaitProbe,
    @Autowired private val dataSource: DataSource,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    /** Notices of different keys, spread over both notify channels. */
    private val notices: List<Pair<String, CreateRequest>> =
        List(NOTICES) { index ->
            val channel = if (index % 2 == 0) OTA_A else OTA_B
            channel to CreateRequest("N-${"$index".padStart(4, '0')}", DELUXE_DOUBLE, NIGHT, CHECK_OUT)
        }

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
    }

    /**
     * The test holds the inventory row until all five notices wait in their inventory update, so they
     * meet on the row instead of running one after another. Each one then sees only what the updates
     * before it committed: an implementation that decides from a remainder read before its update sees
     * two rooms for every notice and detects nothing.
     *
     * Which notice overbooks is the order the row lock lets them through, so the test does not name
     * them. It checks that the three marked reservations are exactly those whose deduction returned the
     * versions 3 to 5, and that each alert carries the oversold count its own update returned. The
     * detection time must be read after the lock wait (`clock_timestamp()`, not the transaction start).
     */
    @Test
    fun `통보형 초과 감지와 알림`() {
        fixture.openInventory(DELUXE_DOUBLE, NIGHT, total = ROOMS)

        val (releasedAt, waits, responses) =
            RowLock.onInventory(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), NIGHT).use { lock ->
                runner.start(notices.map { (channel, request) -> { api.create(channel, request) } }).use { running ->
                    val waits =
                        lock.releaseIfFails {
                            lockWaitProbe.awaitWaitingBackends(expected = NOTICES)
                            lockWaitProbe.lockWaits()
                        }
                    val releasedAt = fixture.databaseNow()
                    lock.release()
                    Triple(releasedAt, waits, running.await().map { it.getOrThrow() })
                }
            }

        waits.forEach {
            assertTrue(it.runs("update room_inventory"), "a notice should wait in its inventory update: $it")
        }
        notices.zip(responses).forEach { (notice, response) ->
            val (channel, request) = notice
            assertOk(confirmedBody(channel, request), response)
        }
        assertEquals(InventoryRow(ROOMS, NOTICES, NOTICES.toLong()), fixture.inventory(DELUXE_DOUBLE, NIGHT))
        assertEquals(NOTICES, fixture.reservationCount())

        val versions =
            notices.associateWith { (channel, request) ->
                val stayDates = fixture.stayDates(channel, request.channelReservationId)
                assertEquals(listOf(NIGHT), stayDates.map { it.stayDate })
                assertTrue(stayDates.single().deducted, "a notice deducts an open date: $stayDates")
                assertNotNull(stayDates.single().inventoryVersion)
            }
        assertEquals((1L..NOTICES).toList(), versions.values.sorted())

        val overbooked = versions.filterValues { it > ROOMS }.keys
        assertEquals(NOTICES - ROOMS, overbooked.size)
        (notices - overbooked).forEach { (channel, request) ->
            val detection = fixture.detection(channel, request.channelReservationId)
            assertEquals(false, detection?.overbooked, "${request.channelReservationId} took a room that was left")
            assertNull(detection?.detectedAt)
        }

        val alerts = fixture.alerts()
        assertEquals(overbooked.size, alerts.size, "one alert per overbooked reservation: $alerts")
        overbooked.forEach { notice ->
            val (channel, request) = notice
            val detection = fixture.detection(channel, request.channelReservationId)
            val alert =
                alerts.singleOrNull { it.channelReservationId == request.channelReservationId }
                    ?: error("no single alert for ${request.channelReservationId}: $alerts")
            val oversoldBy = (versions.getValue(notice) - ROOMS).toInt()
            assertAlert(channel, request, listOf(oversold(NIGHT, by = oversoldBy)), detection, alert)
            val detectedAt = assertNotNull(detection?.detectedAt)
            assertTrue(detectedAt >= releasedAt, "detected at $detectedAt, before the lock was released at $releasedAt")
        }

        val channels = fixture.channelCodes()
        assertSameSnapshots(
            (1..NOTICES).flatMap {
                snapshotsOfChange(channels, DELUXE_DOUBLE, NIGHT, it.toLong(), maxOf(ROOMS - it, 0))
            },
            fixture.snapshots(),
        )
    }

    /**
     * A pre-reserve channel is still refused on a date that notify channels oversold. Its conditional
     * update finds no room, and the refusal leaves the ledger, the outbox and the reservations as they
     * were.
     */
    @Test
    fun `유형 혼합`() {
        fixture.openInventory(DELUXE_DOUBLE, NIGHT, total = 1)
        notices.take(2).forEach { (channel, request) -> confirm(channel, request) }
        val ledgerBefore = fixture.inventory(DELUXE_DOUBLE, NIGHT)
        val outboxBefore = fixture.outboxRowCount()
        assertEquals(InventoryRow(1, 2, 2), ledgerBefore, "the notices should have oversold the date")

        val asked = CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, CHECK_OUT)
        val response = api.create(DIRECT, asked)

        assertOk(rejectedBody(DIRECT, asked.channelReservationId, "SOLD_OUT", NIGHT), response)
        assertEquals(ledgerBefore, fixture.inventory(DELUXE_DOUBLE, NIGHT))
        assertEquals(outboxBefore, fixture.outboxRowCount())
        assertNull(fixture.reservation(DIRECT, asked.channelReservationId))
        assertEquals(2, fixture.reservationCount())
    }

    /**
     * Five notices on two rooms leave the date three rooms over. The last one, which was detected as
     * oversold, is cancelled: its night was deducted, so the cancel gives back exactly one room even
     * though the deduction went past the total. The date is still over, so the snapshot of the change
     * still says 0 and no alert is added or removed.
     */
    @Test
    fun `초과 상태의 취소`() {
        fixture.openInventory(DELUXE_DOUBLE, NIGHT, total = ROOMS)
        notices.forEach { (channel, request) -> confirm(channel, request) }
        assertEquals(InventoryRow(ROOMS, NOTICES, NOTICES.toLong()), fixture.inventory(DELUXE_DOUBLE, NIGHT))
        val alertsBefore = fixture.alerts()
        assertEquals(NOTICES - ROOMS, alertsBefore.size, "the date should be three rooms over: $alertsBefore")
        val snapshotsBefore = fixture.snapshots()
        val (channel, cancelled) = notices.last()
        assertTrue(
            alertsBefore.any { it.channelReservationId == cancelled.channelReservationId },
            "the cancelled notice should be one detected as oversold: $alertsBefore",
        )

        val response = api.cancel(channel, cancelled.channelReservationId)

        assertOk(cancelledBody(channel, cancelled.channelReservationId, stored = cancelled), response)
        val restoredVersion = NOTICES + 1L
        assertEquals(InventoryRow(ROOMS, NOTICES - 1, restoredVersion), fixture.inventory(DELUXE_DOUBLE, NIGHT))
        assertEquals("CANCELLED", fixture.reservation(channel, cancelled.channelReservationId)?.status)
        assertSameSnapshots(
            snapshotsBefore + snapshotsOfChange(fixture.channelCodes(), DELUXE_DOUBLE, NIGHT, restoredVersion, 0),
            fixture.snapshots(),
        )
        assertEquals(alertsBefore, fixture.alerts())
    }

    private fun confirm(
        channel: String,
        request: CreateRequest,
    ) {
        assertOk(confirmedBody(channel, request), api.create(channel, request))
    }
}
