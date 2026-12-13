package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.ops.result.ChannelSync
import com.channelsync.reservation.application.ops.result.SyncState
import com.channelsync.reservation.application.ops.service.OpsQueryService
import com.channelsync.reservation.application.outbox.service.OutboxPublisher
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.FakeChannelReceiver
import com.channelsync.reservation.support.FakeOpsAlertReceiver
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.OTA_B
import com.channelsync.reservation.support.PARTNER
import com.channelsync.reservation.support.ReservationApi
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals

private val JSON: JsonMapper = JsonMapper.shared()

private val NIGHT: LocalDate = LocalDate.of(2028, 2, 1)
private val CHECK_OUT: LocalDate = NIGHT.plusDays(1)
private const val ROOMS = 2
private const val NOTICES = 5

private val T0: Instant = Instant.parse("2028-01-31T00:00:00Z")

// 260.26 ms after T0, in microseconds as PostgreSQL keeps them.
private const val N0005_DETECTED_NANOS = 260_260_000L

// Every channel, in code order as the alert lists them.
private val CHANNEL_CODES = listOf(DIRECT, OTA_A, OTA_B, PARTNER)

/** The version every channel ends at: one per notice, the last one with no room left. */
private const val LAST_VERSION = NOTICES.toLong()

/**
 * "지표 조회 API" (task 06): `GET /api/v1/ops/metrics` returns the detection and blocking delay of
 * docs/design.md "운영 지표", with the definitions the load test uses (docs/load-test.md):
 *
 * - Detection delay: one sample per overbooked reservation, from receipt to detection.
 * - Blocking delay: one sample per detected reservation and oversold date. For each channel, the first
 *   delivered snapshot of that date with no room left, at or above the version of the oversale; the
 *   sample ends at the latest of those and stays pending while any channel has none.
 *
 * Percentiles are PostgreSQL `percentile_cont`. The test overwrites the receipt, detection and delivery
 * times with known ones, so it knows every delay to the millisecond.
 *
 * 2 rooms and 5 notices: N-0003, N-0004 and N-0005 are oversold at versions 3, 4 and 5.
 */
@IntegrationTest
class OpsMetricsApiIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val publisher: OutboxPublisher,
    @Autowired private val channels: FakeChannelReceiver,
    @Autowired private val operators: FakeOpsAlertReceiver,
    @Autowired private val opsQuery: OpsQueryService,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        channels.reset()
        operators.reset()
        fixture.openInventory(DELUXE_DOUBLE, NIGHT, total = ROOMS)
    }

    @Test
    fun `지표 조회 API (감지가 없으면 표본 0건이고 백분위는 뺌)`() {
        assertOk(metrics(detection = stats(0, 0), blocking = stats(0, 0)), api.get(METRICS))
    }

    /**
     * Detection delays 10, 30 and 60.26 ms: p95 is 30 + 0.9 x 30.26 = 57.234 and shows as 57.2, the
     * maximum as 60.3, so a value that is not rounded to one decimal, or rounded to an integer, fails.
     * Every channel gets the snapshot of version 5 (no room left) and the lower versions are superseded,
     * so version 5 ends all 3 samples, at the latest channel: 1500 ms after T0. Blocking delays are 1490,
     * 1370 and 1239.74 ms.
     */
    @Test
    fun `지표 조회 API (감지 지연과 차단 지연의 표본 수, p50, p95, 최대값을 돌려줌)`() {
        detectThree()
        publisher.publishDue(fixture.databaseNow())
        mapOf(DIRECT to 1000L, OTA_A to 1100L, OTA_B to 1200L, PARTNER to 1500L).forEach { (channel, ms) ->
            fixture.setSnapshotDeliveredAt(channel, DELUXE_DOUBLE, NIGHT, LAST_VERSION, T0.plusMillis(ms))
        }

        assertOk(
            metrics(
                detection = stats(samples = 3, pending = 0, p50 = 30.0, p95 = 57.2, max = 60.3),
                blocking = stats(samples = 3, pending = 0, p50 = 1370.0, p95 = 1478.0, max = 1490.0),
            ),
            api.get(METRICS),
        )
    }

    /** Before the publisher runs no channel has blocked the date: every blocking sample is pending. */
    @Test
    fun `지표 조회 API (차단되지 않은 표본은 대기 수로 세고 지연 계산에서 뺌)`() {
        detectThree()

        assertOk(
            metrics(
                detection = stats(samples = 3, pending = 0, p50 = 30.0, p95 = 57.2, max = 60.3),
                blocking = stats(samples = 3, pending = 3),
            ),
            api.get(METRICS),
        )
    }

    /** One channel refuses every snapshot: no sample ends, however early the other channels blocked. */
    @Test
    fun `지표 조회 API (한 채널이라도 차단되지 않으면 그 표본은 대기)`() {
        detectThree()
        channels.failChannel(PARTNER)

        publisher.publishDue(fixture.databaseNow())

        assertEquals(
            stats(samples = 3, pending = 3),
            api.get(METRICS).body.get("blockingDelay"),
        )
    }

    /**
     * The last room is sold at version 2 and every channel receives that snapshot (no room left) before
     * N-0003 oversells the night at version 3. Version 2 is older than the oversale, so it does not end
     * the sample: until version 3 is delivered the sample is pending and every channel shows pending.
     *
     * N-0004 then oversells at version 4 and every channel receives it too. N-0003 stays blocked at the
     * first delivery that closed the night (version 3), not at the later one. Delays: N-0003 is detected
     * at 100 ms and blocked at 530 ms (430), N-0004 at 700 and 930 ms (230).
     */
    @Test
    fun `지표 조회 API (초과 전 버전의 잔여 0 전달은 차단으로 세지 않고 처음 차단한 전달에서 끝남)`() {
        val requests = (1..4).map { CreateRequest(key(it), DELUXE_DOUBLE, NIGHT, CHECK_OUT) }
        requests.take(ROOMS).forEach { send(it) }
        publisher.publishDue(fixture.databaseNow())
        setDeliveredAt(version = 2, CHANNEL_CODES.associateWith { 0L })
        send(requests[2])
        fixture.setDetectionTimes(OTA_A, "N-0003", receivedAt = T0.plusMillis(50), detectedAt = T0.plusMillis(100))

        assertEquals(stats(samples = 1, pending = 1), api.get(METRICS).body.get("blockingDelay"))
        assertEquals(pendingChannels(), syncOf("N-0003"))

        publisher.publishDue(fixture.databaseNow())
        val v3 = CHANNEL_CODES.zip(listOf(500L, 510L, 520L, 530L)).toMap()
        setDeliveredAt(version = 3, v3)
        send(requests[3])
        fixture.setDetectionTimes(OTA_A, "N-0004", receivedAt = T0.plusMillis(650), detectedAt = T0.plusMillis(700))
        publisher.publishDue(fixture.databaseNow())
        val v4 = CHANNEL_CODES.zip(listOf(900L, 910L, 920L, 930L)).toMap()
        setDeliveredAt(version = 4, v4)

        assertEquals(blockedChannels(v3), syncOf("N-0003"))
        assertEquals(blockedChannels(v4), syncOf("N-0004"))
        assertOk(
            metrics(
                detection = stats(samples = 2, pending = 0, p50 = 50.0, p95 = 50.0, max = 50.0),
                blocking = stats(samples = 2, pending = 0, p50 = 330.0, p95 = 420.0, max = 430.0),
            ),
            api.get(METRICS),
        )
    }

    /**
     * N-0003 oversells the night at version 3; then N-0001 and N-0002 are cancelled (version 4 with no
     * room left, version 5 with one room). The publisher supersedes versions 3 and 4, so every channel
     * only receives version 5, which has a room: no snapshot closed the night, and the sample stays
     * pending (docs/api-contract.md, "지표 조회": the oversale was resolved by the cancels, which the
     * metric does not tell apart).
     */
    @Test
    fun `지표 조회 API (초과 뒤 잔여가 생긴 버전만 전달되면 그 표본은 대기로 남음)`() {
        (1..3).forEach { send(CreateRequest(key(it), DELUXE_DOUBLE, NIGHT, CHECK_OUT)) }
        listOf("N-0001", "N-0002").forEach { assertEquals(200, api.cancel(OTA_A, it).status) }

        publisher.publishDue(fixture.databaseNow())

        val delivered = fixture.deliveries().filter { it.eventType == "INVENTORY_SNAPSHOT" && it.status == "DELIVERED" }
        assertEquals(setOf(LAST_VERSION to 1), delivered.map { it.version to it.available }.toSet(), "$delivered")
        assertEquals(stats(samples = 1, pending = 1), api.get(METRICS).body.get("blockingDelay"))
        assertEquals(pendingChannels(), syncOf("N-0003"))
    }

    /**
     * A two-night notice: the first night has no room and is oversold, the second is not open. The
     * reservation is one detection sample; only the oversold night is a blocking sample, since the
     * night that is not open has no ledger row to close.
     */
    @Test
    fun `지표 조회 API (미개방 날짜는 차단 지연 표본이 아님)`() {
        val first = NIGHT.plusDays(10)
        fixture.openInventory(DELUXE_DOUBLE, first, total = 0)
        send(CreateRequest("N-0101", DELUXE_DOUBLE, first, first.plusDays(2)))
        fixture.setDetectionTimes(OTA_A, "N-0101", receivedAt = T0, detectedAt = T0.plusMillis(20))
        publisher.publishDue(fixture.databaseNow())
        CHANNEL_CODES.zip(listOf(100L, 200L, 300L, 400L)).forEach { (channel, ms) ->
            fixture.setSnapshotDeliveredAt(channel, DELUXE_DOUBLE, first, 1, T0.plusMillis(ms))
        }

        assertOk(
            metrics(
                detection = stats(samples = 1, pending = 0, p50 = 20.0, p95 = 20.0, max = 20.0),
                blocking = stats(samples = 1, pending = 0, p50 = 380.0, p95 = 380.0, max = 380.0),
            ),
            api.get(METRICS),
        )
    }

    /** Reading the metrics changes no reservation, stay date, ledger or outbox row (docs/design.md, "운영 화면"). */
    @Test
    fun `지표 조회 API (조회는 예약, 재고, Outbox를 바꾸지 않음)`() {
        detectThree()
        publisher.publishDue(fixture.databaseNow())
        val before = fixture.contentDigest()

        assertEquals(200, api.get(METRICS).status)

        assertEquals(before, fixture.contentDigest())
    }

    private fun key(n: Int): String = "N-${n.toString().padStart(4, '0')}"

    private fun send(request: CreateRequest) {
        assertOk(confirmedBody(OTA_A, request), api.create(OTA_A, request))
    }

    private fun setDeliveredAt(
        version: Long,
        msAfterT0: Map<String, Long>,
    ) {
        msAfterT0.forEach { (channel, ms) ->
            fixture.setSnapshotDeliveredAt(channel, DELUXE_DOUBLE, NIGHT, version, T0.plusMillis(ms))
        }
    }

    private fun syncOf(channelReservationId: String): List<ChannelSync> =
        opsQuery
            .alerts()
            .single { it.channelReservationId == channelReservationId }
            .dates
            .single()
            .channels

    private fun pendingChannels(): List<ChannelSync> = CHANNEL_CODES.map { ChannelSync(it, SyncState.PENDING, null) }

    private fun blockedChannels(msAfterT0: Map<String, Long>): List<ChannelSync> =
        CHANNEL_CODES.map { ChannelSync(it, SyncState.BLOCKED, T0.plusMillis(msAfterT0.getValue(it))) }

    private fun detectThree() {
        (1..NOTICES).forEach { send(CreateRequest(key(it), DELUXE_DOUBLE, NIGHT, CHECK_OUT)) }
        fixture.setDetectionTimes(OTA_A, "N-0003", receivedAt = T0, detectedAt = T0.plusMillis(10))
        fixture.setDetectionTimes(OTA_A, "N-0004", receivedAt = T0.plusMillis(100), detectedAt = T0.plusMillis(130))
        val n0005Detected = T0.plusNanos(N0005_DETECTED_NANOS)
        fixture.setDetectionTimes(OTA_A, "N-0005", receivedAt = T0.plusMillis(200), detectedAt = n0005Detected)
    }

    private fun metrics(
        detection: JsonNode,
        blocking: JsonNode,
    ): JsonNode =
        JSON.createObjectNode().apply {
            set("detectionDelay", detection)
            set("blockingDelay", blocking)
        }

    /** A delay object; percentiles that are `null` are left out, as the contract leaves out empty fields. */
    private fun stats(
        samples: Int,
        pending: Int,
        p50: Double? = null,
        p95: Double? = null,
        max: Double? = null,
    ): JsonNode {
        val node = JSON.createObjectNode().put("samples", samples).put("pending", pending)
        p50?.let { node.put("p50Ms", it) }
        p95?.let { node.put("p95Ms", it) }
        max?.let { node.put("maxMs", it) }
        return node
    }

    private companion object {
        const val METRICS = "api/v1/ops/metrics"
    }
}
