package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.demo.service.OUTBOX_ROWS_SHOWN
import com.channelsync.reservation.application.ops.service.OpsQueryService
import com.channelsync.reservation.application.outbox.service.OutboxPublisher
import com.channelsync.reservation.domain.reservation.model.ReservationStatus
import com.channelsync.reservation.support.ApiResponse
import com.channelsync.reservation.support.CreateRequest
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
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.DefaultApplicationArguments
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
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

/** Grade of each room type and type of each channel in the seed, as in demo/reset.sql. */
private val SEEDED_GRADES =
    mapOf(STANDARD_DOUBLE to 1, DELUXE_DOUBLE to 2, JUNIOR_SUITE to 3, PRESIDENTIAL_SUITE to 4)
private val SEEDED_CHANNEL_TYPES =
    mapOf(DIRECT to "PRE_RESERVE", PARTNER to "PRE_RESERVE", OTA_A to "NOTIFY", OTA_B to "NOTIFY")

/** The script element of the result fragment that holds the run the flow animation replays. */
private val FLOW_DATA =
    Regex("""<script type="application/json" id="flow-data">(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)

/** Notices of "통보형 초과": every one changes the night, so each channel gets one snapshot per notice. */
private const val OVERSELL_NOTICES = 5

/** Target of the ops alert rows in the outbox panel, after the four channels. */
private const val ALERT = "ALERT"
private val OUTBOX_TARGETS = listOf(DIRECT, PARTNER, OTA_A, OTA_B, ALERT)
private val OUTBOX_STATUSES = listOf("PENDING", "FAILED", "DELIVERED", "SUPERSEDED")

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
    /** The ledger row of [stayDate] before and after the run. */
    val before: LedgerState?,
    val after: LedgerState?,
    val body: JsonNode,
) {
    fun paths(path: String) = requests.filter { it.path == path }

    /** Whether the response left out every one of [fields], as it does for a run that sent nothing. */
    fun omits(vararg fields: String) = fields.none { body.has(it) }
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
    @Autowired @Qualifier("demoSeedOnStartup") private val startupSeed: ApplicationRunner,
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
        // Faults live in the application's memory, not in the database: a test that failed while a fault
        // was on must not leave it on for the next one.
        ALL_CHANNELS.forEach { channel ->
            val off = api.post("demo/api/channels/$channel/fault?enabled=false")
            assertEquals(200, off.status, "fault of $channel off")
        }
    }

    @Test
    fun `시연 시드`() {
        // A database that was never seeded, not even with reference data: the seed run at startup fills it.
        fixture.empty()
        startupSeed.run(DefaultApplicationArguments())

        assertEquals(1, count("SELECT count(*) FROM property"), "properties")
        val grades = codeTo("SELECT code, grade::text AS value FROM room_type").mapValues { it.value.toInt() }
        assertEquals(SEEDED_GRADES, grades, "room types")
        assertEquals(SEEDED_CHANNEL_TYPES, codeTo("SELECT code, channel_type AS value FROM channel"), "channels")
        SEEDED_TOTALS.forEach { (roomType, total) ->
            seededDates.forEach { date ->
                val row = assertNotNull(fixture.inventory(roomType, date), "$roomType on $date")
                assertEquals(total, row.total, "$roomType on $date")
            }
            assertNull(fixture.inventory(roomType, today.plusDays(SEEDED_DAYS)), "$roomType on the 15th day")
            assertNull(fixture.inventory(roomType, today.minusDays(1)), "$roomType yesterday")
        }
        assertEquals(SEEDED_TOTALS.size * SEEDED_DAYS.toInt(), count("SELECT count(*) FROM room_inventory"), "rows")

        // The seed again, after a scenario changed the ledger and someone changed a total and a channel
        // name: it adds nothing and changes nothing.
        assertTrue(run("notify-oversell").executed)
        jdbcClient
            .sql("UPDATE room_inventory SET total = 7 WHERE stay_date = :date AND total = 10")
            .param("date", today)
            .update()
        jdbcClient.sql("UPDATE channel SET name = 'Renamed' WHERE code = :code").param("code", OTA_A).update()
        val before = fixture.contentDigest()

        assertEquals(200, api.post("demo/api/seed").status, "seed again")

        assertEquals(before, fixture.contentDigest(), "reservations, ledger and outbox after the second seed")
        assertEquals(7, fixture.inventory(STANDARD_DOUBLE, today)?.total, "changed total")
        assertEquals("Renamed", codeTo("SELECT code, name AS value FROM channel")[OTA_A], "changed channel name")
        assertEquals(SEEDED_TOTALS.size * SEEDED_DAYS.toInt(), count("SELECT count(*) FROM room_inventory"), "rows")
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
        ALL_CHANNELS.forEach { channel ->
            assertTrue("demo/channels/$channel/fault?enabled=true" in html, "fault switch of $channel")
        }
        assertTrue("src=\"/ops\"" in html, "expandable ops screen")

        val date = unusedDate()
        val fragment = api.post("demo/scenarios/notify-oversell")
        assertEquals(200, fragment.status, "button")
        val result = fragment.rawBody()
        assertTrue(date.toString() in result, "stay date in the result")
        assertTrue("CONFIRMED" in result, "results in the result")
        assertTrue("예약 5건 보내기" in html, "primary scenario")
        assertEquals(2, Regex("<i class=\"ok\"").findAll(result).count(), "two reservations within inventory")
        assertEquals(3, Regex("<i class=\"oversold\"").findAll(result).count(), "three overbooked reservations")
        val sent = fixture.ledgerEntries(DELUXE_DOUBLE).filter { it.stayDate == date }
        assertEquals(5, sent.size, "notices sent")
        sent.forEach { entry ->
            assertTrue("<td class=\"id\">${entry.channelReservationId}</td>" in result, "log row of $entry")
        }
        assertEquals(5, Regex("<td class=\"id\">").findAll(result).count(), "log rows")
        assertStepSummaries(result)

        // The data the flow animation replays reads as JSON, with the path of every request.
        val flow = JsonMapper.shared().readTree(assertNotNull(FLOW_DATA.find(result), "flow data").groupValues[1])
        assertEquals(date.toString(), flow.get("stayDate").stringValue(), "stay date of the flow")
        val paths =
            flow
                .get("requests")
                .elements()
                .groupingBy { it.get("path").stringValue() }
                .eachCount()
        assertEquals(mapOf("DEDUCTED" to 2, "OVERSOLD" to 3), paths, "paths of the flow")
        assertEquals(
            sent.map { it.channelReservationId }.toSet(),
            flow
                .get("requests")
                .elements()
                .map {
                    it.get("channelReservationId").stringValue()
                }.toSet(),
            "reservation numbers of the flow",
        )

        assertEquals(404, api.post("demo/scenarios/no-such-scenario").status, "button of no scenario")
        assertEquals(404, api.post("demo/api/scenarios/no-such-scenario").status, "run of no scenario")
    }

    /** The summary of each main step: expected from the rooms left before, actual from the answers and the ledger. */
    private fun assertStepSummaries(result: String) {
        assertTrue("id=\"result-notify-oversell\"" in result, "the summary goes into its own step")
        assertTrue("hx-swap-oob=\"true\"" in result, "swapped into the step out of band")
        assertEquals(3, Regex("class=\"metric match\"").findAll(result).count(), "checks that hold: $result")
        assertTrue("mismatch" !in result, "no check that fails")
        assertTrue("<b>-3</b>" in result, "rooms left after the run, read from the ledger row")

        val burst = api.post("demo/scenarios/pre-reserve-burst").rawBody()
        assertTrue("id=\"result-pre-reserve-burst\"" in burst, "the burst summary goes into the first step")
        assertEquals(3, Regex("class=\"metric match\"").findAll(burst).count(), "checks of the burst: $burst")
        assertEquals(8, Regex("<i class=\"refused\"").findAll(burst).count(), "refused by the burst")
    }

    @Test
    fun `시연 콘솔 화면에서 운영 화면으로 이동하면 이번 실행의 초과 예약과 후보를 표시`() {
        val result = api.post("demo/scenarios/notify-oversell").rawBody()
        val link = assertNotNull(Regex("""href="/ops\?demoRun=([^"]+)"""").find(result), "scoped ops link")
        val batch = link.groupValues[1]
        val expected = fixture.alerts().map { it.channelReservationId }
        assertEquals(3, expected.size)
        val later = run("notify-oversell").paths("OVERSOLD")
        assertEquals(3, later.size)

        listOf("ops", "ops/alerts").forEach { path ->
            val page = api.get("$path?demoRun=$batch")
            assertEquals(200, page.status)
            val html = page.rawBody()
            expected.forEach { assertTrue(it in html, "missing reservation $it") }
            later.forEach { assertTrue(it.channelReservationId !in html, "mixed in a later run") }
            assertTrue("Junior Suite" in html && "최소 잔여 3실" in html, "current candidate and quantity")
            assertTrue("3건 필요, 3실 가능" in html, "the candidate rooms cover the reservations to move: $html")
            assertTrue("hx-get=\"/ops/alerts?demoRun=$batch\"" in html, "polling keeps this run")
        }
    }

    /**
     * The other scenarios of the picker also predict their result: the summary goes into their own pane
     * and every check holds against the answers and the ledger row.
     */
    @Test
    fun `시연 콘솔 화면 (다른 시나리오도 예상 결과와 비교)`() {
        val skipped = api.post("demo/scenarios/mixed-types").rawBody()
        assertTrue("id=\"result-mixed-types\"" in skipped, "a skipped run still answers in its pane")
        assertTrue("먼저 실행하세요." in skipped, "what to run first: $skipped")

        run("notify-oversell")
        val checksOf = mapOf("mixed-types" to 3, "cancel-overbooked" to 3, "duplicate-and-early-cancel" to 4)
        checksOf.forEach { (slug, checks) ->
            val result = api.post("demo/scenarios/$slug").rawBody()
            assertTrue("id=\"result-$slug\"" in result, "$slug answers in its pane")
            assertEquals(checks, Regex("class=\"metric match\"").findAll(result).count(), "$slug: $result")
            assertTrue("mismatch" !in result, "$slug: no check that fails")
        }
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
        assertReleasedTogether(run)
        assertEquals(LedgerState(sold = 0, version = 0), run.before, "ledger row before")
        assertEquals(LedgerState(sold = 2, version = 2), run.after, "ledger row after")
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
        assertTrue(nothingToMix.omits("stayDate", "before", "after"), "fields of a run that sent nothing")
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
        // A later overbooked reservation of another room type: the presidential suite has no room at all.
        val otherRoomType =
            api.create(OTA_A, CreateRequest("OTHER-ROOM-TYPE", PRESIDENTIAL_SUITE, today, today.plusDays(1)))
        assertEquals(true, fixture.detection(OTA_A, "OTHER-ROOM-TYPE")?.overbooked, "other overbooked: $otherRoomType")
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
        assertNull(request.inventoryVersion, "a restore records no version")
        assertTrue(
            !run.body
                .get("requests")
                .get(0)
                .has("inventoryVersion"),
            "field of a restore",
        )
        assertEquals(run.before!!.sold - 1, run.after!!.sold, "one room restored")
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

        ALL_CHANNELS.forEach { channel ->
            listOf(true, false).forEach { enabled ->
                val switched = api.post("demo/api/channels/$channel/fault?enabled=$enabled")
                assertEquals(200, switched.status, "fault of $channel to $enabled")
                assertEquals(channel, switched.body.get("channelCode")?.stringValue())
                assertEquals(enabled, switched.body.get("failing")?.booleanValue(), "fault of $channel")
            }
        }
        assertEquals(404, api.post("demo/api/channels/NO_SUCH/fault?enabled=true").status, "channel not seeded")
        assertEquals(404, api.post("demo/channels/NO_SUCH/fault?enabled=true").status, "switch of no channel")

        // The switch of the console page: it answers with the switches, the pressed one turned.
        val pressed = api.post("demo/channels/$OTA_A/fault?enabled=true")
        assertEquals(200, pressed.status, "switch of $OTA_A")
        val switches = pressed.rawBody()
        assertTrue("demo/channels/$OTA_A/fault?enabled=false" in switches, "switch of $OTA_A turns it off next")
        assertTrue("$OTA_A 장애 중" in switches, "state of $OTA_A")
        assertEquals(200, api.post("demo/channels/$OTA_A/fault?enabled=false").status, "switch of $OTA_A back")
        assertTrue("$OTA_A 정상" in api.get("demo").rawBody(), "state of $OTA_A after the switch")
    }

    @Test
    fun `시연 Outbox 전달 현황`() {
        assertOutboxEmpty()

        // An earlier night, all delivered, that the panel must leave out once a later night is written.
        val earlier = assertNotNull(run("notify-oversell").stayDate)
        publisher.publishDueNow()
        assertEquals(
            earlier.toString(),
            api
                .get("demo/api/outbox")
                .body
                .get("stayDate")
                ?.stringValue(),
        )

        assertEquals(200, api.post("demo/api/channels/$OTA_B/fault?enabled=true").status, "fault on")
        val date = assertNotNull(run("notify-oversell").stayDate)
        assertNotEquals(earlier, date, "the second run takes another night")
        publisher.publishDueNow()

        val failing = api.get("demo/api/outbox").body
        assertEquals(date.toString(), failing.get("stayDate")?.stringValue(), "the date of the latest snapshot")
        val counts = failing.outboxCounts()
        ALL_CHANNELS.forEach { channel ->
            val count = counts.getValue(channel)
            assertEquals(0, count.getValue("PENDING"), "pending of $channel: $count")
            assertEquals(OVERSELL_NOTICES, count.values.sum(), "one snapshot per change for $channel: $count")
        }
        assertEquals(1, counts.getValue(OTA_B).getValue("FAILED"), "the failing channel keeps its latest snapshot")
        (ALL_CHANNELS - OTA_B).forEach { channel ->
            assertEquals(0, counts.getValue(channel).getValue("FAILED"), "failed of $channel")
            assertEquals(1, counts.getValue(channel).getValue("DELIVERED"), "delivered of $channel")
        }
        assertEquals(mapOf("PENDING" to 0, "FAILED" to 0, "DELIVERED" to 3, "SUPERSEDED" to 0), counts.getValue(ALERT))

        assertRowsOfFailingNight(failing)

        // The panel of the console page, as it polls the fragment.
        val polling = Regex("""<section[^>]*id="outbox"[^>]*hx-get="/demo/outbox"[^>]*hx-trigger="every 2s[^"]*"""")
        assertNotNull(polling.find(api.get("demo").rawBody()), "the page reads the outbox panel every 2 seconds")
        val panel = api.get("demo/outbox")
        assertEquals(200, panel.status, "outbox panel")
        assertEquals(1, panel.rawBody().outboxCell(OTA_B, "FAILED"), "failed of $OTA_B in the panel")
        assertEquals(0, panel.rawBody().outboxCell(OTA_A, "FAILED"), "failed of $OTA_A in the panel")

        assertEquals(200, api.post("demo/api/channels/$OTA_B/fault?enabled=false").status, "fault off")
        publisher.publishDue(fixture.databaseNow().plusSeconds(3600))

        val recovered = api.get("demo/api/outbox").body
        assertEquals(0, recovered.outboxCounts().getValue(OTA_B).getValue("FAILED"), "no failed row after the retry")
        assertEquals(1, recovered.outboxCounts().getValue(OTA_B).getValue("DELIVERED"), "delivered by the retry")
        val delivered = recovered.outboxRow(OTA_B, OVERSELL_NOTICES.toLong())
        assertEquals("DELIVERED", delivered.get("status").stringValue())
        assertEquals(1, delivered.get("attemptCount").intValue(), "the failed attempt; a delivery is not counted")
        assertNotNull(delivered.get("deliveredAt")?.stringValue(), "delivered at")
        assertEquals(0, api.get("demo/outbox").rawBody().outboxCell(OTA_B, "FAILED"), "failed of $OTA_B in the panel")
    }

    /** Before any run: no date, five targets at 0, no row, and a panel without its count table. */
    private fun assertOutboxEmpty() {
        val empty = api.get("demo/api/outbox")
        assertEquals(200, empty.status, "outbox before any run")
        assertTrue(!empty.body.has("stayDate"), "no date before any snapshot: ${empty.body}")
        assertEquals(
            OUTBOX_TARGETS,
            empty.body
                .get("targets")
                .elements()
                .map { it.get("target").stringValue() },
        )
        empty.body.get("targets").elements().forEach { target ->
            OUTBOX_STATUSES.forEach { status -> assertEquals(0, target.get(status.lowercase()).intValue(), "$target") }
        }
        assertEquals(0, empty.body.get("rows").size(), "no row before any run")
        val emptyPanel = api.get("demo/outbox")
        assertEquals(200, emptyPanel.status, "outbox panel before any run")
        assertTrue("data-target=" !in emptyPanel.rawBody(), "no count table before any snapshot")
    }

    /** The rows while OTA_B fails: its latest snapshot waits for a retry, the alerts carry no snapshot fields. */
    private fun assertRowsOfFailingNight(failing: JsonNode) {
        val retried = failing.outboxRow(OTA_B, OVERSELL_NOTICES.toLong())
        assertEquals("FAILED", retried.get("status").stringValue())
        assertEquals("INVENTORY_SNAPSHOT", retried.get("eventType").stringValue())
        assertEquals(0, retried.get("available").intValue(), "an oversold night is sent as 0")
        assertEquals(1, retried.get("attemptCount").intValue(), "failed attempts of the row")
        assertNotNull(retried.get("nextRetryAt")?.stringValue(), "a failed row waits for its retry")
        assertNull(retried.get("deliveredAt"), "not delivered yet")
        val alerts =
            failing.get("rows").elements().filter { it.get("eventType").stringValue() == "OVERBOOKING_DETECTED" }
        assertEquals(3, alerts.size, "the alerts of the date: $alerts")
        assertTrue(alerts.none { it.has("channelCode") || it.has("version") || it.has("available") }, "$alerts")
        // 4 channels x 5 snapshots and 3 alerts on the night: the newest 20, newest first.
        val ids = failing.get("rows").elements().map { it.get("id").longValue() }
        assertEquals(OUTBOX_ROWS_SHOWN, ids.size, "rows shown")
        assertEquals(ids.sortedDescending(), ids, "newest first")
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

        // With a fault on, a run that sends nothing still reports no failing channel: nothing was delivered.
        assertEquals(200, api.post("demo/api/channels/$OTA_B/fault?enabled=true").status, "fault on")
        assertSendsNothing()

        // The button of the console page answers with the guidance alone: no log rows, no flow to replay.
        val fragment = api.post("demo/scenarios/notify-oversell")
        assertEquals(200, fragment.status, "button")
        val result = fragment.rawBody()
        assertTrue("다시 시작" in result, "guidance in the result")
        assertTrue("docker compose down -v" in result, "compose reset in the result")
        assertTrue("flow-data" !in result, "flow data of a run that sent nothing")
        assertTrue("<td class=\"id\">" !in result, "log rows of a run that sent nothing")
        assertEquals(before, fixture.contentDigest(), "nothing changed")
    }

    private fun assertSendsNothing() {
        listOf("pre-reserve-burst", "notify-oversell", "duplicate-and-early-cancel").forEach { scenario ->
            val run = run(scenario)
            assertTrue(!run.executed, "$scenario without an unused date")
            assertTrue(run.requests.isEmpty(), "$scenario sent requests")
            assertTrue("다시 시작" in run.message, "$scenario asks for a restart: ${run.message}")
            assertTrue("docker compose down -v" in run.message, "$scenario names the compose reset: ${run.message}")
            assertTrue(run.omits("stayDate", "before", "after"), "fields of $scenario that sent nothing")
            assertEquals(false, run.body.get("concurrent").booleanValue(), "$scenario released nothing")
            assertEquals(0, run.body.get("failingChannels").size(), "failing channels of $scenario")
        }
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

        assertReleasedTogether(run)
        val oversold = run.paths("OVERSOLD").map { it.key }.toSet()
        val detected = keys.filter { (channel, id) -> fixture.detection(channel, id)?.overbooked == true }
        assertEquals(detected.toSet(), oversold, "oversold")
        assertEquals(2, run.paths("DEDUCTED").size, "deducted within stock")
        assertEquals((1L..5L).toList(), run.requests.mapNotNull { it.inventoryVersion }.sorted(), "lock order")
        assertEquals(LedgerState(sold = 5, version = 5), run.after, "ledger row after")
        assertTimes(run)
    }

    /**
     * Every request left before the first answer came back: requests sent one after the other would
     * each start after the previous one finished. The console's flag alone proves nothing.
     */
    private fun assertReleasedTogether(run: ScenarioRun) {
        assertTrue(run.concurrent, "released together")
        val lastStart = run.requests.maxOf { it.startedMs }
        val firstFinish = run.requests.minOf { it.finishedMs }
        assertTrue(lastStart < firstFinish, "last start $lastStart ms, first answer $firstFinish ms")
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

    /** Rows of [sql] as `code` to `value`. */
    private fun codeTo(sql: String): Map<String, String> =
        jdbcClient
            .sql(sql)
            .query { rs, _ -> rs.getString("code") to rs.getString("value") }
            .list()
            .toMap()
}

private fun ApiResponse.rawBody(): String = body.get("rawBody")?.stringValue() ?: body.toString()

/** Rows of each target by status, as `GET /demo/api/outbox` counts them. */
private fun JsonNode.outboxCounts(): Map<String, Map<String, Int>> =
    get("targets").elements().associate { target ->
        target.get("target").stringValue() to OUTBOX_STATUSES.associateWith { target.get(it.lowercase()).intValue() }
    }

/** The snapshot row of [channel] with [version] among the rows of the outbox panel. */
private fun JsonNode.outboxRow(
    channel: String,
    version: Long,
): JsonNode =
    get("rows").elements().single {
        it.get("channelCode")?.stringValue() == channel && it.get("version")?.longValue() == version
    }

/** The count the outbox panel shows for [target] and [status]. */
private fun String.outboxCell(
    target: String,
    status: String,
): Int {
    val rowPattern = Regex("""<tr data-target="$target"[^>]*>(.*?)</tr>""", RegexOption.DOT_MATCHES_ALL)
    val row = assertNotNull(rowPattern.find(this), "row of $target")
    val cell = assertNotNull(Regex("""data-status="$status"[^>]*>\s*(\d+)\s*<""").find(row.groupValues[1]), row.value)
    return cell.groupValues[1].toInt()
}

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
        body = body,
    )

/** Sold rooms and version of one ledger row, as the run reports it. */
private data class LedgerState(
    val sold: Int,
    val version: Long,
)

/** A ledger row of the response; an explicit `null` is not a row, since the contract leaves the field out. */
private fun JsonNode.toLedgerRow(): LedgerState {
    assertTrue(isObject, "ledger row: $this")
    return LedgerState(sold = get("sold").intValue(), version = get("version").longValue())
}

/** The elements of an array node, or none when the field is missing. */
private fun JsonNode?.elements(): List<JsonNode> = this?.let { node -> List(node.size()) { node.get(it) } }.orEmpty()
