package com.channelsync.reservation.presentation.ops

import com.channelsync.reservation.application.ops.result.AlertDateView
import com.channelsync.reservation.application.ops.result.AlertView
import com.channelsync.reservation.application.ops.result.ChannelSync
import com.channelsync.reservation.application.ops.result.DeliveryState
import com.channelsync.reservation.application.ops.result.SyncState
import com.channelsync.reservation.domain.reservation.model.ChannelType
import com.channelsync.reservation.domain.reservation.model.DetectionKind
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val NIGHT: LocalDate = LocalDate.of(2026, 12, 13)
private val LATER_NIGHT: LocalDate = NIGHT.plusDays(3)
private val DETECTED: Instant = Instant.parse("2026-12-13T11:00:00Z")
private val SUITE = ReassignmentCandidate("GN-JNR-STE", 3, 2)

/** How the ops screen groups the alerts it reads, without the database: what the operator decides on. */
class AlertGroupTest {
    @Test
    fun `화면에서 알림 3건 확인 (같은 숙박의 초과 예약은 한 묶음으로 후보 객실 수와 비교)`() {
        val alerts =
            listOf(
                alert("N-0003", seconds = 1, status = ReservationStatus.CANCELLED),
                alert("N-0004", seconds = 2, channels = listOf(sync("OTA_A", SyncState.BLOCKED))),
                alert("N-0005", seconds = 3, channels = listOf(sync("OTA_B", SyncState.PENDING))),
                alert("N-0006", seconds = 4),
            )

        val group = alertGroups(alerts).single()

        assertEquals(listOf("N-0004", "N-0005", "N-0006"), group.open.map { it.channelReservationId })
        assertEquals(listOf("N-0003"), group.cancelled.map { it.channelReservationId })
        assertEquals(3, group.needed)
        assertEquals(listOf("OTA_B"), group.pendingChannels, "only channels that still sell the night")
        assertEquals(1L, group.nights)
        assertEquals(AlertSummary(3, 1, 1, listOf("OTA_B")), alertSummary(listOf(group)), "no room to move them to")
    }

    @Test
    fun `화면에서 알림 3건 확인 (후보가 모자라거나 미개방 날짜인 묶음과 모두 취소된 묶음)`() {
        val short = alert("N-0001", seconds = 1, candidates = listOf(SUITE))
        val alerts =
            listOf(
                short,
                short.copy(channelReservationId = "N-0002"),
                short.copy(channelReservationId = "N-0007"),
                alert("N-0008", seconds = 9, checkIn = LATER_NIGHT, status = ReservationStatus.CANCELLED),
                alert("N-0009", seconds = 5, roomTypeCode = "GN-STD-DBL", kind = DetectionKind.INVENTORY_NOT_OPEN),
            )

        val groups = alertGroups(alerts)

        assertEquals(listOf("GN-STD-DBL", "GN-DLX-DBL", "GN-DLX-DBL"), groups.map { it.roomTypeCode })
        assertEquals(LATER_NIGHT, groups.last().checkIn, "a group with nothing to move comes last")
        assertEquals(0, groups.last().needed)
        val dlx = groups[1]
        assertEquals(3, dlx.needed)
        assertEquals(2, dlx.capacity)
        assertFalse(dlx.covered, "2 rooms for 3 reservations")
        val notOpen = groups.first()
        assertTrue(notOpen.notOpen)
        assertTrue(notOpen.pendingChannels.isEmpty(), "a date with no ledger row has nothing to stop selling")
        assertFalse(notOpen.covered, "no candidate for the reservation")
        assertEquals(AlertSummary(4, 2, 2, emptyList()), alertSummary(groups))
    }

    private fun sync(
        channel: String,
        state: SyncState,
    ) = ChannelSync(channel, state, null)

    @Suppress("LongParameterList")
    private fun alert(
        id: String,
        seconds: Long,
        status: ReservationStatus = ReservationStatus.CONFIRMED,
        roomTypeCode: String = "GN-DLX-DBL",
        checkIn: LocalDate = NIGHT,
        kind: DetectionKind = DetectionKind.OVERSOLD,
        channels: List<ChannelSync> = emptyList(),
        candidates: List<ReassignmentCandidate> = emptyList(),
    ) = AlertView(
        channelCode = "OTA_B",
        channelType = ChannelType.NOTIFY,
        channelReservationId = id,
        status = status,
        roomTypeCode = roomTypeCode,
        checkIn = checkIn,
        checkOut = checkIn.plusDays(1),
        detectedAt = DETECTED.plusSeconds(seconds),
        dates = listOf(AlertDateView(checkIn, kind, if (kind == DetectionKind.OVERSOLD) 1 else null, channels)),
        candidates = candidates,
        alertDelivery = DeliveryState.DELIVERED,
    )
}
