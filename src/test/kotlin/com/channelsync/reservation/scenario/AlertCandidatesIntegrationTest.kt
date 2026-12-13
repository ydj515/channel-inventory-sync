package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.outbox.service.OutboxPublisher
import com.channelsync.reservation.domain.outbox.model.OverbookingAlert
import com.channelsync.reservation.domain.reservation.model.DetectedDate
import com.channelsync.reservation.domain.reservation.model.DetectionKind
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.FakeChannelReceiver
import com.channelsync.reservation.support.FakeOpsAlertReceiver
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.JUNIOR_SUITE
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.PRESIDENTIAL_SUITE
import com.channelsync.reservation.support.PROPERTY_CODE
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.STANDARD_DOUBLE
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val NIGHT: LocalDate = LocalDate.of(2027, 11, 1)
private val CHECK_OUT: LocalDate = NIGHT.plusDays(1)

private const val JUNIOR_GRADE = 3
private const val PRESIDENTIAL_GRADE = 4

// Added by a test, so that grade order differs from both id order and code order.
private const val LATE_JUNIOR_SUITE = "GN-ZZZ-STE"

/**
 * "알림의 재배정 후보": the alert written at detection carries no candidates, and the publisher looks
 * them up when it sends the alert (rule 9). The upper room types change between detection and
 * publishing, so an alert that carried the candidates of detection time would show the wrong ones.
 *
 * One room of Deluxe Double, two notices for it: the second one is oversold by one room.
 */
@IntegrationTest
class AlertCandidatesIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val publisher: OutboxPublisher,
    @Autowired private val channels: FakeChannelReceiver,
    @Autowired private val operators: FakeOpsAlertReceiver,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)
    private val first = CreateRequest("N-0001", DELUXE_DOUBLE, NIGHT, CHECK_OUT)
    private val oversold = CreateRequest("N-0002", DELUXE_DOUBLE, NIGHT, CHECK_OUT)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        channels.reset()
        operators.reset()
        fixture.openInventory(DELUXE_DOUBLE, NIGHT, total = 1)
        fixture.openInventory(STANDARD_DOUBLE, NIGHT, total = 5)
    }

    /**
     * At detection the upper types are full. Before the publisher runs, both get rooms: the alert lists
     * both, lowest grade first, with the remainder of publishing time. The lower type with rooms left is
     * never a candidate.
     */
    @Test
    fun `알림의 재배정 후보 (감지 뒤 생긴 상위 타입의 잔여를 발행 시점 기준 등급 순으로 담음)`() {
        fixture.addRoomType(PROPERTY_CODE, LATE_JUNIOR_SUITE, JUNIOR_GRADE)
        listOf(JUNIOR_SUITE, PRESIDENTIAL_SUITE, LATE_JUNIOR_SUITE).forEach {
            fixture.openInventory(it, NIGHT, total = 0)
        }
        detectOverbooking()
        fixture.setTotal(JUNIOR_SUITE, NIGHT, total = 3)
        fixture.setTotal(PRESIDENTIAL_SUITE, NIGHT, total = 1)
        fixture.setTotal(LATE_JUNIOR_SUITE, NIGHT, total = 2)

        publisher.publishDue(fixture.databaseNow())

        assertPublishedAlert(
            listOf(
                ReassignmentCandidate(JUNIOR_SUITE, JUNIOR_GRADE, minAvailable = 3),
                ReassignmentCandidate(LATE_JUNIOR_SUITE, JUNIOR_GRADE, minAvailable = 2),
                ReassignmentCandidate(PRESIDENTIAL_SUITE, PRESIDENTIAL_GRADE, minAvailable = 1),
            ),
        )
    }

    /**
     * Not a case of the candidates: no-loss with an alert row that does not read as an alert, as a
     * hand-made row or a changed payload format could leave. It fails alone and is retried like a refused
     * delivery; the rows before and after it are published in the same poll.
     */
    @Test
    fun `동기화 무유실 (1) 발행 어댑터가 처음 N회 예외 (필드가 빠진 알림 행은 그 행만 실패하고 뒤의 행은 발행)`() {
        detectOverbooking()
        fixture.replaceAlertPayloads("{}")

        assertUnreadableAlertFailsAlone()
    }

    /** As above, with an alert that reads but names no detected date: it is not sent as an alert. */
    @Test
    fun `동기화 무유실 (1) 발행 어댑터가 처음 N회 예외 (감지 날짜가 빈 알림 행은 그 행만 실패하고 뒤의 행은 발행)`() {
        detectOverbooking()
        fixture.clearAlertDates()

        assertUnreadableAlertFailsAlone()
    }

    /** At detection the upper types have rooms; by publishing time none is left, so the list is empty. */
    @Test
    fun `알림의 재배정 후보 (발행 시점에 후보가 없으면 빈 배열)`() {
        fixture.openInventory(JUNIOR_SUITE, NIGHT, total = 2)
        fixture.openInventory(PRESIDENTIAL_SUITE, NIGHT, total = 1)
        detectOverbooking()
        fixture.setTotal(JUNIOR_SUITE, NIGHT, total = 0)
        fixture.setTotal(PRESIDENTIAL_SUITE, NIGHT, total = 0)

        publisher.publishDue(fixture.databaseNow())

        assertPublishedAlert(emptyList())
    }

    private fun detectOverbooking() {
        listOf(first, oversold).forEach { assertOk(confirmedBody(OTA_A, it), api.create(OTA_A, it)) }
        val alert = fixture.alerts().single()
        assertEquals(oversold.channelReservationId, alert.channelReservationId)
        assertTrue(!alert.payload.has("candidates"), "candidates are not written at detection: ${alert.payload}")
    }

    private fun assertUnreadableAlertFailsAlone() {
        val later = fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, CHECK_OUT, available = 1, version = 1)
        val pollAt = fixture.databaseNow()

        publisher.publishDue(pollAt)

        val rows = fixture.deliveries()
        val alertRow = rows.single { it.eventType == "OVERBOOKING_DETECTED" }
        assertEquals("FAILED", alertRow.status, "$alertRow")
        assertEquals(1, alertRow.attemptCount, "$alertRow")
        assertTrue(alertRow.nextRetryAt?.isAfter(pollAt) == true, "$alertRow")
        assertTrue(operators.taken.isEmpty(), "${operators.taken}")
        assertTrue(alertRow.id < later, "the later row comes after the alert")
        assertEquals("DELIVERED", rows.single { it.id == later }.status, "the row after the alert is published")
        val snapshots = rows.filter { it.eventType != "OVERBOOKING_DETECTED" && it.id != later }
        snapshots.forEach { assertTrue(it.status in setOf("DELIVERED", "SUPERSEDED"), "published: $it") }
        fixture.channelCodes().forEach { channel ->
            val latest = snapshots.filter { it.targetChannel == channel }.maxOf { it.version ?: 0L }
            assertEquals(latest, channels.holds(channel, DELUXE_DOUBLE, NIGHT)?.version, channel)
        }
    }

    /** One alert taken by the operators, its detection fields as written and its candidates as given. */
    private fun assertPublishedAlert(candidates: List<ReassignmentCandidate>) {
        val detectedAt = assertNotNull(fixture.detection(OTA_A, oversold.channelReservationId)?.detectedAt)
        val expected =
            OverbookingAlert(
                channelCode = OTA_A,
                channelReservationId = oversold.channelReservationId,
                roomTypeCode = DELUXE_DOUBLE,
                checkIn = NIGHT,
                checkOut = CHECK_OUT,
                dates = listOf(DetectedDate(NIGHT, DetectionKind.OVERSOLD, oversoldBy = 1)),
                detectedAt = detectedAt,
                candidates = candidates,
            )
        assertEquals(listOf(expected), operators.taken)
        val alertRow = fixture.deliveries().single { it.eventType == "OVERBOOKING_DETECTED" }
        assertEquals("DELIVERED", alertRow.status, "$alertRow")
        assertNotNull(alertRow.deliveredAt, "$alertRow")
    }
}
