package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.ops.service.OpsQueryService
import com.channelsync.reservation.application.outbox.service.OutboxPublisher
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import com.channelsync.reservation.support.ApiResponse
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.DemoIntegrationTest
import com.channelsync.reservation.support.JUNIOR_SUITE
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.OTA_B
import com.channelsync.reservation.support.PARTNER
import com.channelsync.reservation.support.PRESIDENTIAL_SUITE
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.STANDARD_DOUBLE
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Days the seed opens, from today of the property: the days the ops screen's grid shows. */
private const val SEEDED_DAYS = 14L

/** Rooms per room type in the seed, as in demo/reset.sql. */
private val SEEDED_TOTALS =
    mapOf(STANDARD_DOUBLE to 10, DELUXE_DOUBLE to 2, JUNIOR_SUITE to 3, PRESIDENTIAL_SUITE to 0)

private val PRE_RESERVE_CHANNELS = setOf(DIRECT, PARTNER)
private val NOTIFY_CHANNELS = setOf(OTA_A, OTA_B)
private val ALL_CHANNELS = PRE_RESERVE_CHANNELS + NOTIFY_CHANNELS

/**
 * One request the console sent, with the response the reservation API gave it, the path the console
 * read from the database afterwards and the request's own time from the release of the run.
 */
private data class SentRequest(
    val action: String,
    val channelCode: String,
    val channelReservationId: String,
    val httpStatus: Int,
    val response: JsonNode,
    val path: String,
    val inventoryVersion: Long?,
    val startedMs: Double,
    val finishedMs: Double,
) {
    val result: String? get() = response.get("result")?.stringValue()
    val reason: String? get() = response.get("reason")?.stringValue()
    val status: String? get() = response.get("status")?.stringValue()

    /** Reservation key: channel and channel reservation number. */
    val key: Pair<String, String> get() = channelCode to channelReservationId
}

/** What one press of a scenario button did, as `POST /demo/api/scenarios/{scenario}` reports it. */
private data class ScenarioRun(
    val executed: Boolean,
    val stayDate: LocalDate?,
    val message: String,
    val requests: List<SentRequest>,
    val concurrent: Boolean,
    /** Sold rooms and version of the ledger row of [stayDate] before and after the run. */
    val before: Pair<Int, Long>?,
    val after: Pair<Int, Long>?,
) {
    fun paths(path: String) = requests.filter { it.path == path }
}

/**
 * The scenario console of task 08 (docs/scenarios.md, "시나리오 콘솔"): buttons that act as the channels
 * and send real requests to the reservation API, so that the ops screen shows what the scenarios prove.
 *
 * Each test starts from the reference data and the 14 seeded days, with no reservation: the fixture
 * empties the tables (a test-only shortcut, rule 6) and the console's seed opens the days again.
 *
 * A scenario that needs a fresh situation takes "an unused date": the earliest seeded date whose deluxe
 * double row (2 rooms) still has version 0. Tests compute that date themselves from the ledger and check
 * the console took it.
 */
@DemoIntegrationTest
class DemoConsoleIntegrationTest(
    @Autowired private val jdbcClient: JdbcClient,
    @Autowired private val publisher: OutboxPublisher,
    @Autowired private val opsQuery: OpsQueryService,
    @Value("\${local.server.port}") port: Int,
    @Value("\${reservation.ops.time-zone:Asia/Seoul}") timeZone: String,
) {
    private val api = ReservationApi(port)
    private val fixture = DatabaseFixture(jdbcClient)
    private val today = LocalDate.now(ZoneId.of(timeZone))
    private val seededDates = (0 until SEEDED_DAYS).map { today.plusDays(it) }

    @BeforeEach
    fun startFromSeed() {
        fixture.reset()
        assertEquals(200, api.post("demo/api/seed").status, "seed")
    }

    @Test
    fun `시연 시드`() {
        assertEquals(1, count("SELECT count(*) FROM property"), "properties")
        assertEquals(SEEDED_TOTALS.keys, fixture.roomTypeCodes(), "room types")
        assertEquals(ALL_CHANNELS, fixture.channelCodes(), "channels")
        SEEDED_TOTALS.forEach { (roomType, total) ->
            seededDates.forEach { date ->
                val row = assertNotNull(fixture.inventory(roomType, date), "$roomType on $date")
                assertEquals(total, row.total, "$roomType on $date")
            }
        }

        // The seed again, after a scenario changed the ledger: it adds nothing and changes nothing.
        assertTrue(run("notify-oversell").executed)
        val before = fixture.contentDigest()
        val inventoryRows = count("SELECT count(*) FROM room_inventory")

        assertEquals(200, api.post("demo/api/seed").status, "seed again")

        assertEquals(before, fixture.contentDigest(), "reservations, ledger and outbox after the second seed")
        assertEquals(inventoryRows, count("SELECT count(*) FROM room_inventory"), "inventory rows")
        assertEquals(1, count("SELECT count(*) FROM property"), "properties")
        assertEquals(ALL_CHANNELS, fixture.channelCodes(), "channels")
    }

    @Test
    fun `시연 콘솔 화면`() {
        val page = api.get("demo")
        assertEquals(200, page.status, "console page")
        val html = page.rawBody()
        listOf(
            "pre-reserve-burst",
            "notify-oversell",
            "mixed-types",
            "cancel-overbooked",
            "duplicate-and-early-cancel",
        ).forEach { scenario -> assertTrue("demo/scenarios/$scenario" in html, "button of $scenario") }
        assertTrue("demo/channels/OTA_B/fault" in html, "fault switch of OTA_B")
        assertTrue("src=\"/ops\"" in html, "ops screen next to the console")

        val date = unusedDate()
        val fragment = api.post("demo/scenarios/notify-oversell")
        assertEquals(200, fragment.status, "button")
        val result = fragment.rawBody()
        assertTrue(date.toString() in result, "stay date in the result")
        assertTrue("CONFIRMED" in result, "results in the result")
        val sent = fixture.ledgerEntries(DELUXE_DOUBLE).filter { it.stayDate == date }
        assertEquals(5, sent.size, "notices sent")
        sent.forEach { assertTrue(it.channelReservationId in result, "row of ${it.channelReservationId}") }
        assertTrue("id=\"flow-data\"" in result, "data the flow animation replays")
        assertTrue("OVERSOLD" in result, "paths in the flow data")
    }

    @Test
    fun `시연 사전 확보형 폭주`() {
        val date = unusedDate()
        val before = ledger()

        val run = run("pre-reserve-burst")

        assertTrue(run.executed, run.message)
        assertEquals(date, run.stayDate, "stay date")
        assertEquals(10, run.requests.size, "requests")
        run.requests.forEach { request ->
            assertEquals("CREATE", request.action)
            assertEquals(200, request.httpStatus, "HTTP status of ${request.channelReservationId}")
            assertTrue(request.channelCode in PRE_RESERVE_CHANNELS, "channel ${request.channelCode}")
        }
        val confirmed = run.requests.filter { it.result == "CONFIRMED" }
        val soldOut = run.requests.filter { it.result == "REJECTED" && it.reason == "SOLD_OUT" }
        assertEquals(2, confirmed.size, "confirmed")
        assertEquals(8, soldOut.size, "sold out")
        assertEquals(2, fixture.inventory(DELUXE_DOUBLE, date)?.sold, "sold on $date")
        assertEquals(before.except(date), ledger().except(date), "every other date and room type")

        // What the flow animation replays: released together, two deductions in lock order, eight rollbacks.
        assertTrue(run.concurrent, "released together")
        assertEquals(0 to 0L, run.before, "ledger row before")
        assertEquals(2 to 2L, run.after, "ledger row after")
        assertEquals(confirmed.map { it.key }.toSet(), run.paths("DEDUCTED").map { it.key }.toSet(), "deducted")
        assertEquals(setOf(1L, 2L), run.paths("DEDUCTED").mapNotNull { it.inventoryVersion }.toSet(), "lock order")
        assertEquals(soldOut.map { it.key }.toSet(), run.paths("REJECTED").map { it.key }.toSet(), "rolled back")
        assertTrue(run.paths("REJECTED").all { it.inventoryVersion == null }, "no version for a rollback")
        assertTimes(run)

        // The requests went through the reservation API: each confirmed one was stored with its receipt time.
        confirmed.forEach { request ->
            assertNotNull(fixture.receivedAt(request.channelCode, request.channelReservationId), "receipt")
        }
        soldOut.forEach { request ->
            assertNull(fixture.reservation(request.channelCode, request.channelReservationId), "sold out key kept")
        }
    }

    @Test
    fun `시연 통보형 초과`() {
        val first = unusedDate()
        val firstRun = run("notify-oversell")
        assertNotifyOversell(firstRun, first)

        val second = unusedDate()
        assertNotEquals(first, second, "the first run used up its date")
        val secondRun = run("notify-oversell")
        assertNotifyOversell(secondRun, second)
    }

    @Test
    fun `시연 유형 혼합`() {
        val before = fixture.contentDigest()
        val nothingToMix = run("mixed-types")
        assertTrue(!nothingToMix.executed, "no oversold date yet")
        assertTrue(nothingToMix.requests.isEmpty(), "requests without an oversold date")
        assertTrue(nothingToMix.message.isNotBlank(), "guidance")
        assertEquals(before, fixture.contentDigest(), "nothing changed")

        val date = assertNotNull(run("notify-oversell").stayDate)
        val oversold = fixture.inventory(DELUXE_DOUBLE, date)

        val run = run("mixed-types")

        assertTrue(run.executed, run.message)
        assertEquals(date, run.stayDate, "the latest oversold date")
        val request = run.requests.single()
        assertTrue(request.channelCode in PRE_RESERVE_CHANNELS, "channel ${request.channelCode}")
        assertEquals(200, request.httpStatus)
        assertEquals("REJECTED", request.result)
        assertEquals("SOLD_OUT", request.reason)
        assertEquals("REJECTED", request.path, "rolled back")
        assertEquals(oversold, fixture.inventory(DELUXE_DOUBLE, date), "ledger row of $date")
    }

    @Test
    fun `시연 초과 예약 취소`() {
        val date = assertNotNull(run("notify-oversell").stayDate)
        val latest =
            fixture
                .ledgerEntries(DELUXE_DOUBLE)
                .filter { it.stayDate == date && it.overbooked }
                .maxBy { fixture.detection(it.channel, it.channelReservationId)?.detectedAt!! }

        val run = run("cancel-overbooked")

        assertTrue(run.executed, run.message)
        val request = run.requests.single()
        assertEquals("CANCEL", request.action)
        assertEquals(latest.channel to latest.channelReservationId, request.key, "the latest overbooked reservation")
        assertEquals(200, request.httpStatus)
        assertEquals("CANCELLED", request.status)
        assertEquals("RESTORED", request.path, "a confirmed reservation gives its room back")
        assertEquals(run.before!!.first - 1, run.after!!.first, "one room restored")
        val row = assertNotNull(fixture.inventory(DELUXE_DOUBLE, date))
        assertTrue(row.remaining <= 0, "still no room left on $date: $row")
        val alert = opsQuery.alerts().single { it.channelReservationId == latest.channelReservationId }
        assertEquals(ReservationStatus.CANCELLED, alert.status, "alert of the cancelled reservation")
    }

    @Test
    fun `시연 중복 재전송과 취소 선도착`() {
        val date = unusedDate()

        val run = run("duplicate-and-early-cancel")

        assertTrue(run.executed, run.message)
        assertEquals(date, run.stayDate, "stay date")
        assertEquals(listOf("CREATE", "CREATE", "CREATE", "CANCEL", "CREATE"), run.requests.map { it.action })
        run.requests.forEach { assertEquals(200, it.httpStatus, "HTTP status of ${it.channelReservationId}") }

        val resent = run.requests.take(3)
        assertEquals(1, resent.map { it.key }.distinct().size, "one key resent")
        assertEquals("CONFIRMED", resent.first().result)
        assertEquals(1, resent.map { it.response }.distinct().size, "the same answer every time")

        val cancelFirst = run.requests[3]
        val lateCreate = run.requests[4]
        assertEquals(cancelFirst.key, lateCreate.key, "the late create carries the cancelled key")
        assertNotEquals(resent.first().channelReservationId, cancelFirst.channelReservationId, "a second key")
        assertEquals("CANCELLED", cancelFirst.status)
        assertEquals("REJECTED", lateCreate.result)
        assertEquals("ALREADY_CANCELLED", lateCreate.reason)

        val row = assertNotNull(fixture.inventory(DELUXE_DOUBLE, date))
        assertEquals(1, row.sold, "deducted once for the resent key, never for the cancelled one")
        assertEquals(1L, row.version, "ledger changes on $date")

        assertTrue(!run.concurrent, "sent one after the other")
        assertEquals(
            listOf("DEDUCTED", "REPLAYED", "REPLAYED", "CANCEL_RECORDED", "ALREADY_CANCELLED"),
            run.requests.map { it.path },
            "paths",
        )
        assertEquals(listOf(1L), run.requests.mapNotNull { it.inventoryVersion }, "one deduction")
        assertTimes(run)
    }

    @Test
    fun `시연 채널 장애`() {
        val failing = api.post("demo/api/channels/OTA_B/fault?enabled=true")
        assertEquals(200, failing.status, "fault on")
        assertEquals(true, failing.body.get("failing")?.booleanValue())

        val date = assertNotNull(run("notify-oversell").stayDate)
        publisher.publishDueNow()

        val whileFailing = latestSnapshotStatuses(date)
        assertEquals("FAILED", whileFailing[OTA_B], "latest snapshot of OTA_B: $whileFailing")
        (ALL_CHANNELS - OTA_B).forEach { channel ->
            assertEquals("DELIVERED", whileFailing[channel], "latest snapshot of $channel: $whileFailing")
        }
        val blocking = api.get("api/v1/ops/metrics").body.get("blockingDelay")
        assertEquals(3, blocking.get("samples").intValue(), "blocking samples")
        assertEquals(3, blocking.get("pending").intValue(), "samples waiting for OTA_B")

        val recovered = api.post("demo/api/channels/OTA_B/fault?enabled=false")
        assertEquals(200, recovered.status, "fault off")
        assertEquals(false, recovered.body.get("failing")?.booleanValue())
        publisher.publishDue(fixture.databaseNow().plusSeconds(3600))

        assertEquals("DELIVERED", latestSnapshotStatuses(date)[OTA_B], "latest snapshot of OTA_B after the retry")
        val after = api.get("api/v1/ops/metrics").body.get("blockingDelay")
        assertEquals(3, after.get("samples").intValue(), "blocking samples")
        assertEquals(0, after.get("pending").intValue(), "samples waiting")
    }

    @Test
    fun `시연 날짜 소진`() {
        jdbcClient
            .sql(
                """
                UPDATE room_inventory SET version = version + 1
                 WHERE room_type_id = (SELECT id FROM room_type WHERE code = :roomType)
                """.trimIndent(),
            ).param("roomType", DELUXE_DOUBLE)
            .update()
        val before = fixture.contentDigest()

        listOf("pre-reserve-burst", "notify-oversell", "duplicate-and-early-cancel").forEach { scenario ->
            val run = run(scenario)
            assertTrue(!run.executed, "$scenario without an unused date")
            assertTrue(run.requests.isEmpty(), "$scenario sent requests")
            assertTrue(run.message.isNotBlank(), "$scenario guidance")
        }
        assertEquals(before, fixture.contentDigest(), "nothing changed")
    }

    private fun assertNotifyOversell(
        run: ScenarioRun,
        date: LocalDate,
    ) {
        assertTrue(run.executed, run.message)
        assertEquals(date, run.stayDate, "stay date")
        assertEquals(5, run.requests.size, "notices")
        run.requests.forEach { request ->
            assertEquals("CREATE", request.action)
            assertEquals(200, request.httpStatus, "HTTP status of ${request.channelReservationId}")
            assertTrue(request.channelCode in NOTIFY_CHANNELS, "channel ${request.channelCode}")
            assertEquals("CONFIRMED", request.result, request.channelReservationId)
        }
        val keys = run.requests.map { it.key }.toSet()
        val overbooked = keys.count { (channel, id) -> fixture.detection(channel, id)?.overbooked == true }
        assertEquals(3, overbooked, "overbooked reservations on $date")
        assertEquals(3, fixture.alerts().count { (it.channel to it.channelReservationId) in keys }, "ops alerts")

        assertTrue(run.concurrent, "released together")
        val oversold = run.paths("OVERSOLD").map { it.key }.toSet()
        val detected = keys.filter { (channel, id) -> fixture.detection(channel, id)?.overbooked == true }
        assertEquals(detected.toSet(), oversold, "oversold")
        assertEquals(2, run.paths("DEDUCTED").size, "deducted within stock")
        assertEquals((1L..5L).toList(), run.requests.mapNotNull { it.inventoryVersion }.sorted(), "lock order")
        assertEquals(5 to 5L, run.after, "ledger row after")
        assertTimes(run)
    }

    /** Each request has its own time on the run's axis, and the axis starts at the release. */
    private fun assertTimes(run: ScenarioRun) {
        run.requests.forEach { request ->
            assertTrue(request.startedMs >= 0.0, "start of ${request.channelReservationId}")
            assertTrue(request.finishedMs >= request.startedMs, "end of ${request.channelReservationId}")
        }
    }

    /** The earliest seeded date whose deluxe double row was never changed. */
    private fun unusedDate(): LocalDate = seededDates.first { fixture.inventory(DELUXE_DOUBLE, it)?.version == 0L }

    /** Every ledger row of the seeded days, by room type and date. */
    private fun ledger(): Map<Pair<String, LocalDate>, Any?> =
        SEEDED_TOTALS.keys
            .flatMap { roomType -> seededDates.map { date -> (roomType to date) to fixture.inventory(roomType, date) } }
            .toMap()

    /** The ledger without the deluxe double row of [date], the one row a run on [date] may change. */
    private fun Map<Pair<String, LocalDate>, Any?>.except(date: LocalDate) = filterKeys { it != DELUXE_DOUBLE to date }

    /** Status of the highest version snapshot row of [date] per target channel. */
    private fun latestSnapshotStatuses(date: LocalDate): Map<String, String> =
        fixture
            .snapshots()
            .filter { it.roomTypeCode == DELUXE_DOUBLE && it.stayDate == date }
            .groupBy { it.targetChannel }
            .mapValues { (_, rows) -> rows.maxBy { it.version }.status }

    private fun run(scenario: String): ScenarioRun {
        val response = api.post("demo/api/scenarios/$scenario")
        assertEquals(200, response.status, "run of $scenario: ${response.body}")
        return response.toScenarioRun()
    }

    private fun count(sql: String): Int = jdbcClient.sql(sql).query(Int::class.java).single()
}

private fun ApiResponse.rawBody(): String = body.get("rawBody")?.stringValue() ?: body.toString()

private fun ApiResponse.toScenarioRun(): ScenarioRun =
    ScenarioRun(
        executed = body.get("executed").booleanValue(),
        stayDate = body.get("stayDate")?.stringValue()?.let(LocalDate::parse),
        message = body.get("message")?.stringValue().orEmpty(),
        requests =
            body.get("requests").elements().map { request ->
                SentRequest(
                    action = request.get("action").stringValue(),
                    channelCode = request.get("channelCode").stringValue(),
                    channelReservationId = request.get("channelReservationId").stringValue(),
                    httpStatus = request.get("httpStatus").intValue(),
                    response = request.get("response"),
                    path = request.get("path").stringValue(),
                    inventoryVersion = request.get("inventoryVersion")?.longValue(),
                    startedMs = request.get("startedMs").doubleValue(),
                    finishedMs = request.get("finishedMs").doubleValue(),
                )
            },
        concurrent = body.get("concurrent").booleanValue(),
        before = body.get("before")?.toLedgerRow(),
        after = body.get("after")?.toLedgerRow(),
    )

private fun JsonNode.toLedgerRow(): Pair<Int, Long>? =
    takeUnless { it.isNull }?.let { it.get("sold").intValue() to it.get("version").longValue() }

/** The elements of an array node, or none when the field is missing. */
private fun JsonNode?.elements(): List<JsonNode> = this?.let { node -> List(node.size()) { node.get(it) } }.orEmpty()
