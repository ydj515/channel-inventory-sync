package com.channelsync.reservation.scenario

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
     * Detection delays 10, 30 and 60 ms. Every channel gets the snapshot of version 5 (no room left) and
     * the lower versions are superseded, so version 5 ends all 3 samples, at the latest channel: 1500 ms
     * after T0. Blocking delays are 1490, 1370 and 1240 ms.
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
                detection = stats(samples = 3, pending = 0, p50 = 30.0, p95 = 57.0, max = 60.0),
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
                detection = stats(samples = 3, pending = 0, p50 = 30.0, p95 = 57.0, max = 60.0),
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

    private fun detectThree() {
        (1..NOTICES).forEach {
            val request = CreateRequest("N-${it.toString().padStart(4, '0')}", DELUXE_DOUBLE, NIGHT, CHECK_OUT)
            assertOk(confirmedBody(OTA_A, request), api.create(OTA_A, request))
        }
        fixture.setDetectionTimes(OTA_A, "N-0003", receivedAt = T0, detectedAt = T0.plusMillis(10))
        fixture.setDetectionTimes(OTA_A, "N-0004", receivedAt = T0.plusMillis(100), detectedAt = T0.plusMillis(130))
        fixture.setDetectionTimes(OTA_A, "N-0005", receivedAt = T0.plusMillis(200), detectedAt = T0.plusMillis(260))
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
