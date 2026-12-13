package com.channelsync.reservation.application.demo.service

import com.channelsync.reservation.application.demo.port.out.ChannelFaultPort
import com.channelsync.reservation.application.demo.port.out.DemoDataPort
import com.channelsync.reservation.application.demo.port.out.ReservationApiPort
import com.channelsync.reservation.application.demo.result.ApiReply
import com.channelsync.reservation.application.demo.result.DemoInventory
import com.channelsync.reservation.application.demo.result.DemoReservation
import com.channelsync.reservation.application.demo.result.DemoScenario
import com.channelsync.reservation.application.demo.result.ReservationFacts
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Long enough for ten virtual threads to reach the barrier, short enough to fail a sequential send fast. */
private const val WAIT_SECONDS = 5L

private const val BURST_REQUESTS = 10

private val STAY_DATE: LocalDate = LocalDate.of(2026, 12, 13)

private val CONFIRMED = ApiReply(200, mapOf("result" to "CONFIRMED"))

/**
 * How the console sends, without the database or HTTP: the integration test cannot tell requests that
 * left together from requests sent one after the other, since both end in the same rows.
 */
class DemoConsoleServiceTest {
    @Test
    fun `시연 사전 확보형 폭주에서 요청이 모두 함께 출발`() {
        // Every create waits until all ten creates are in flight: a console that sends them one after
        // the other never gets past the first one.
        val barrier = CyclicBarrier(BURST_REQUESTS)
        val console =
            console(
                FakeApi { _ ->
                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    CONFIRMED
                },
            )

        val run = console.run(DemoScenario.PRE_RESERVE_BURST)

        assertTrue(run.executed, run.message)
        assertTrue(run.concurrent, "released together")
        assertEquals(BURST_REQUESTS, run.requests.size, "requests")
        assertFalse(barrier.isBroken, "every request was in flight at once")
    }

    @Test
    fun `시연 사전 확보형 폭주 실행 중 다른 버튼`() {
        // The second press comes once every create of the burst is in flight, so that any later create
        // could only come from the second press.
        val entered = CountDownLatch(BURST_REQUESTS)
        val release = CountDownLatch(1)
        val api =
            FakeApi { _ ->
                entered.countDown()
                release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                CONFIRMED
            }
        val console = console(api)

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val first = executor.submit<Any> { console.run(DemoScenario.PRE_RESERVE_BURST) }
            assertTrue(entered.await(WAIT_SECONDS, TimeUnit.SECONDS), "every create of the burst in flight")
            val creates = api.creates.get()
            assertEquals(BURST_REQUESTS, creates, "creates of the burst")

            val second = console.run(DemoScenario.NOTIFY_OVERSELL)

            assertFalse(second.executed, "a press while another scenario runs")
            assertTrue(second.requests.isEmpty(), "requests of the second press")
            assertTrue("실행 중" in second.message, second.message)
            assertEquals(creates, api.creates.get(), "creates sent by the second press")
            release.countDown()
            first.get(WAIT_SECONDS, TimeUnit.SECONDS)
        }
        assertEquals(BURST_REQUESTS, api.creates.get(), "only the burst's creates were sent")
        assertTrue(console.run(DemoScenario.NOTIFY_OVERSELL).executed, "a press after the run ended")
    }

    private fun console(api: ReservationApiPort) =
        DemoConsoleService(
            data = FakeData(),
            api = api,
            faults = NoFaults,
            clock = Clock.fixed(Instant.parse("2026-12-13T00:00:00Z"), ZoneOffset.UTC),
            timeZone = "UTC",
        )
}

private class FakeApi(
    private val onCreate: (String) -> ApiReply,
) : ReservationApiPort {
    val creates = AtomicInteger()

    override fun create(
        channelCode: String,
        channelReservationId: String,
        roomTypeCode: String,
        checkIn: LocalDate,
        checkOut: LocalDate,
    ): ApiReply {
        creates.incrementAndGet()
        return onCreate(channelReservationId)
    }

    override fun cancel(
        channelCode: String,
        channelReservationId: String,
    ): ApiReply = CONFIRMED
}

/** A ledger that always has an unused date and records nothing. */
private class FakeData : DemoDataPort {
    override fun seed(
        from: LocalDate,
        to: LocalDate,
    ) = Unit

    override fun unusedDate(
        roomTypeCode: String,
        from: LocalDate,
        to: LocalDate,
    ): LocalDate = STAY_DATE

    override fun latestOversoldDate(roomTypeCode: String): LocalDate? = null

    override fun latestOverbookedReservation(roomTypeCode: String): DemoReservation? = null

    override fun inventory(
        roomTypeCode: String,
        stayDate: LocalDate,
    ): DemoInventory = DemoInventory(total = 2, sold = 0, version = 0)

    override fun reservationFacts(
        stayDate: LocalDate,
        channelReservationIds: Collection<String>,
    ): List<ReservationFacts> = emptyList()
}

private object NoFaults : ChannelFaultPort {
    override fun setFailing(
        channelCode: String,
        failing: Boolean,
    ) = Unit

    override fun failingChannels(): Set<String> = emptySet()
}
