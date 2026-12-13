package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.ops.result.AlertDateView
import com.channelsync.reservation.application.ops.result.AlertView
import com.channelsync.reservation.application.ops.result.ChannelSync
import com.channelsync.reservation.application.ops.result.DeliveryState
import com.channelsync.reservation.application.ops.result.SyncState
import com.channelsync.reservation.application.ops.service.OpsQueryService
import com.channelsync.reservation.application.outbox.service.OutboxPublisher
import com.channelsync.reservation.domain.reservation.model.ChannelType
import com.channelsync.reservation.domain.reservation.model.DetectionKind
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.FakeChannelReceiver
import com.channelsync.reservation.support.FakeOpsAlertReceiver
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.JUNIOR_SUITE
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.OTA_B
import com.channelsync.reservation.support.PARTNER
import com.channelsync.reservation.support.PRESIDENTIAL_SUITE
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.RowLock
import com.channelsync.reservation.support.STANDARD_DOUBLE
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val NIGHT: LocalDate = LocalDate.of(2027, 12, 1)
private val CHECK_OUT: LocalDate = NIGHT.plusDays(1)

private const val ROOMS = 2

// Far below the statement timeout: a read that waited for a lock would take that long.
private val NO_WAIT: Duration = Duration.ofSeconds(5)
private const val NOTICES = 5

// How far the last notice is over: every notice after the rooms ran out takes one more.
private const val OVERSOLD = NOTICES - ROOMS
private const val JUNIOR_GRADE = 3
private const val PRESIDENTIAL_GRADE = 4
private const val JUNIOR_ROOMS = 5

// Every channel receives a snapshot of every change; the screen lists them in code order.
private val CHANNELS = listOf(DIRECT, OTA_A, OTA_B, PARTNER)

/**
 * "화면에서 알림 3건 확인" (task 06): the query service the ops screen calls returns each overbooked
 * notify reservation with everything an operator needs to decide on a reassignment (docs/design.md,
 * "수동 대조 횟수 0"): the reservation, its channel, the detected dates, the channels that already stopped
 * selling those dates, and the reassignment candidates.
 *
 * The situation is the one of "통보형 초과 감지와 알림": 2 rooms left and 5 notices, so the last 3 notices
 * are oversold by 1, 2 and 3 rooms. The notices are sent one after another, so the order of detection
 * is known.
 *
 * The constructor takes one more collaborator than detekt allows; grouping them would only hide what
 * the test uses.
 */
@Suppress("LongParameterList")
@IntegrationTest
class OpsAlertQueryIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val opsQuery: OpsQueryService,
    @Autowired private val publisher: OutboxPublisher,
    @Autowired private val channels: FakeChannelReceiver,
    @Autowired private val operators: FakeOpsAlertReceiver,
    @Autowired private val dataSource: DataSource,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    // Notify channels in turn; N-0003, N-0004 and N-0005 are oversold.
    private val notices =
        (1..NOTICES).map { n ->
            val channel = if (n % 2 == 1) OTA_A else OTA_B
            channel to CreateRequest("N-${n.toString().padStart(4, '0')}", DELUXE_DOUBLE, NIGHT, CHECK_OUT)
        }

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        channels.reset()
        operators.reset()
        fixture.openInventory(DELUXE_DOUBLE, NIGHT, total = ROOMS)
        fixture.openInventory(JUNIOR_SUITE, NIGHT, total = JUNIOR_ROOMS)
        fixture.openInventory(PRESIDENTIAL_SUITE, NIGHT, total = 0)
    }

    /**
     * Before the publisher runs, no channel has received the snapshot with no room left: every channel
     * is still pending and so is the ops alert. The candidates are the upper types with a room left.
     */
    @Test
    fun `화면에서 알림 3건 확인 (감지된 예약 3건을 예약, 채널, 감지 날짜, 재배정 후보와 함께 최신 감지 순으로 돌려줌)`() {
        sendNotices()

        val alerts = opsQuery.alerts()

        val juniorSuite = listOf(ReassignmentCandidate(JUNIOR_SUITE, JUNIOR_GRADE, minAvailable = JUNIOR_ROOMS))
        assertEquals(expectedAlerts(pendingChannels(), juniorSuite, DeliveryState.PENDING), alerts)
    }

    /**
     * After the publisher runs, every channel has the highest snapshot (no room left) and the operator
     * has the alert: each channel shows blocked at the delivery time of that snapshot. The lower versions
     * were superseded, so the higher version blocks the earlier detections too.
     *
     * The candidates follow the ledger of the moment the screen asks: the junior suites are gone by then
     * and two presidential suites opened.
     */
    @Test
    fun `화면에서 알림 3건 확인 (발행 뒤에는 채널마다 차단 시각을 보이고 재배정 후보는 조회 시점 재고로 돌려줌)`() {
        sendNotices()
        publisher.publishDue(fixture.databaseNow())
        fixture.setTotal(JUNIOR_SUITE, NIGHT, total = 0)
        fixture.setTotal(PRESIDENTIAL_SUITE, NIGHT, total = 2)

        val alerts = opsQuery.alerts()

        val lastVersion = notices.size.toLong()
        val blockedAt =
            fixture
                .deliveries()
                .filter { it.eventType == "INVENTORY_SNAPSHOT" && it.version == lastVersion }
                .associate { it.targetChannel!! to it.deliveredAt!! }
        val blocked = CHANNELS.map { ChannelSync(it, SyncState.BLOCKED, blockedAt.getValue(it)) }
        val presidential = listOf(ReassignmentCandidate(PRESIDENTIAL_SUITE, PRESIDENTIAL_GRADE, minAvailable = 2))
        assertEquals(expectedAlerts(blocked, presidential, DeliveryState.DELIVERED), alerts)
    }

    /**
     * A cancelled overbooked reservation stays on the screen, marked cancelled, so the operator sees it is
     * resolved.
     */
    @Test
    fun `화면에서 알림 3건 확인 (취소된 초과 예약은 상태를 취소로 표시)`() {
        sendNotices()
        val (channel, request) = notices[3]
        assertEquals(200, api.cancel(channel, request.channelReservationId).status)

        val alerts = opsQuery.alerts()

        assertEquals(listOf("N-0005", "N-0004", "N-0003"), alerts.map { it.channelReservationId })
        assertEquals(
            listOf(ReservationStatus.CONFIRMED, ReservationStatus.CANCELLED, ReservationStatus.CONFIRMED),
            alerts.map { it.status },
        )
    }

    /** The screen shows the most recent alerts first and at most as many as asked for. */
    @Test
    fun `화면에서 알림 3건 확인 (최신 감지부터 요청한 수만큼만 돌려줌)`() {
        sendNotices()

        assertEquals(listOf("N-0005", "N-0004"), opsQuery.alerts(limit = 2).map { it.channelReservationId })
    }

    /**
     * A date with no ledger row has nothing to sync, so it lists no channel. With one night not open, no
     * room type has a room on every night, so there is no candidate.
     */
    @Test
    fun `화면에서 알림 3건 확인 (미개방 날짜는 채널 동기화 대상 없이 표시하고 후보가 없으면 빈 목록)`() {
        val twoNights = CreateRequest("N-0101", DELUXE_DOUBLE, NIGHT, CHECK_OUT.plusDays(1))
        assertEquals(200, api.create(OTA_A, twoNights).status)

        val alert = opsQuery.alerts().single()

        assertEquals(
            listOf(
                AlertDateView(CHECK_OUT, DetectionKind.INVENTORY_NOT_OPEN, oversoldBy = null, channels = emptyList()),
            ),
            alert.dates,
        )
        assertEquals(emptyList(), alert.candidates)
    }

    /**
     * The page and the alert fragment that htmx reloads render the 3 alerts from the query service. What
     * an operator reads on them is checked by hand (task 06); this only guards the templates.
     */
    @Test
    fun `화면에서 알림 3건 확인 (화면과 5초 갱신 조각이 알림 3건을 그림)`() {
        sendNotices()
        publisher.publishDue(fixture.databaseNow())

        listOf("ops", "ops/alerts").forEach { path ->
            val response = api.get(path)
            assertEquals(200, response.status, path)
            val html = response.body.get("rawBody").stringValue()
            assertTrue("최근 오버부킹 알림" in html && "<small>3건</small>" in html, "$path: $html")
            listOf("N-0005", "N-0004", "N-0003").forEach { assertTrue(it in html, "$path lacks $it") }
            assertTrue("hx-trigger=\"every 5s\"" in html, "$path: the alert list must reload itself")
            // The 3 reservations share one stay and room type, so the operator decides once for them.
            assertTrue("<span>초과 예약</span><b>3건</b>" in html, "$path: reservations to move")
            assertEquals(1, Regex("<tbody class=\"group\">").findAll(html).count(), "$path: one group: $html")
        }
        // The grid starts today of the property; an oversold date there shows how far it is over.
        val today = LocalDate.now(ZoneId.of("Asia/Seoul"))
        fixture.openInventory(STANDARD_DOUBLE, today.plusDays(1), total = 1, sold = 3)
        val page =
            api
                .get("ops")
                .body
                .get("rawBody")
                .stringValue()
        assertTrue("+2 초과" in page, "the grid shows the date 2 rooms over: $page")
    }

    /**
     * The screen and the query APIs only read (docs/design.md, "운영 화면"), and they read without locks: this
     * test is where that is pinned, as the design document does not state it. A transaction holds
     * the ledger rows of the booked type and of the candidate type, as a deduction in progress would: the
     * screen, its alert fragment, the inventory query, the metrics and the alert query (with its candidate
     * lookup) all answer at once instead of waiting for the lock or the statement timeout.
     */
    @Test
    fun `화면에서 알림 3건 확인 (재고 행이 잠겨 있어도 화면과 조회는 기다리지 않음)`() {
        sendNotices()
        val locks =
            listOf(DELUXE_DOUBLE, JUNIOR_SUITE).map { RowLock.onInventory(dataSource, fixture.roomTypeId(it), NIGHT) }
        try {
            val started = System.nanoTime()
            listOf("ops", "ops/alerts", "api/v1/inventory?from=$NIGHT&to=$NIGHT", "api/v1/ops/metrics").forEach {
                assertEquals(200, api.get(it).status, it)
            }
            assertEquals(OVERSOLD, opsQuery.alerts().size)
            val elapsed = Duration.ofNanos(System.nanoTime() - started)
            assertTrue(elapsed < NO_WAIT, "reads took $elapsed while the rows were locked")
        } finally {
            locks.forEach { it.close() }
        }
    }

    private fun sendNotices() {
        notices.forEach { (channel, request) ->
            assertOk(confirmedBody(channel, request), api.create(channel, request))
        }
    }

    private fun pendingChannels(): List<ChannelSync> = CHANNELS.map { ChannelSync(it, SyncState.PENDING, null) }

    /**
     * The 3 oversold notices, latest detection first: N-0005 over by 3, N-0004 by 2, N-0003 by 1. They differ
     * only in the key and in how far they are over; the night, its channels and the candidates are shared.
     */
    private fun expectedAlerts(
        sync: List<ChannelSync>,
        candidates: List<ReassignmentCandidate>,
        alertDelivery: DeliveryState,
    ): List<AlertView> =
        notices.drop(ROOMS).reversed().mapIndexed { index, (channel, request) ->
            AlertView(
                channelCode = channel,
                channelType = ChannelType.NOTIFY,
                channelReservationId = request.channelReservationId,
                status = ReservationStatus.CONFIRMED,
                roomTypeCode = DELUXE_DOUBLE,
                checkIn = NIGHT,
                checkOut = CHECK_OUT,
                detectedAt = detectedAt(channel, request.channelReservationId),
                dates = listOf(AlertDateView(NIGHT, DetectionKind.OVERSOLD, oversoldBy = OVERSOLD - index, sync)),
                candidates = candidates,
                alertDelivery = alertDelivery,
            )
        }

    private fun detectedAt(
        channel: String,
        channelReservationId: String,
    ): Instant =
        checkNotNull(fixture.detection(channel, channelReservationId)?.detectedAt) {
            "$channel/$channelReservationId was not detected"
        }
}
