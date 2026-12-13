package com.channelsync.reservation.application.demo.service

import com.channelsync.reservation.application.demo.DEMO_CHANNELS
import com.channelsync.reservation.application.demo.DEMO_DAYS
import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.DEMO_ROOM_TYPE
import com.channelsync.reservation.application.demo.DIRECT
import com.channelsync.reservation.application.demo.OTA_A
import com.channelsync.reservation.application.demo.OTA_B
import com.channelsync.reservation.application.demo.PARTNER
import com.channelsync.reservation.application.demo.port.out.ChannelFaultPort
import com.channelsync.reservation.application.demo.port.out.DemoDataPort
import com.channelsync.reservation.application.demo.port.out.ReservationApiPort
import com.channelsync.reservation.application.demo.result.ChannelFault
import com.channelsync.reservation.application.demo.result.DemoScenario
import com.channelsync.reservation.application.demo.result.RequestAction
import com.channelsync.reservation.application.demo.result.ScenarioRun
import com.channelsync.reservation.application.demo.result.SeedRange
import com.channelsync.reservation.application.demo.result.SentRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/** Pre-reserve requests of one burst: five times the rooms of a night. */
private const val BURST_REQUESTS = 10

/** Notices of one oversell: 3 more than the 2 rooms of a night, as in "통보형 초과 감지와 알림". */
private const val OVERSELL_NOTICES = 5

/** Times the console resends one create in "중복 재전송". */
private const val RESENDS = 3

private const val RESTART_MESSAGE =
    "쓰지 않은 날짜가 없습니다. 앱을 다시 시작하면 빈 DB에 14일치 재고가 새로 열립니다(mise run dev)."

/**
 * The scenario console of task 08: acts as the channels and sends real requests to the reservation API,
 * so that what a scenario proves shows on the ops screen.
 *
 * It never deletes a row (rule 6). A scenario that needs a fresh situation takes an unused date of the
 * seeded days, the earliest whose deluxe double row was never changed, and new reservation numbers. When
 * no date is left, it sends nothing and asks for a restart.
 *
 * One scenario runs at a time: a press while another one runs is answered at once and sends nothing,
 * so that two runs never pick the same unused date.
 */
@Service
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class DemoConsoleService(
    private val data: DemoDataPort,
    api: ReservationApiPort,
    private val faults: ChannelFaultPort,
    private val clock: Clock,
    @Value("\${reservation.ops.time-zone:Asia/Seoul}") timeZone: String,
) {
    private val zone: ZoneId = ZoneId.of(timeZone)
    private val running = ReentrantLock()
    private val runs = AtomicLong()
    private val sender = ChannelRequests(api)

    /** Opens the seeded days from today of the property, adding only what is missing. */
    fun seed(): SeedRange {
        val range = seededRange(clock, zone)
        data.seed(range.from, range.to)
        return range
    }

    fun run(scenario: DemoScenario): ScenarioRun {
        if (!running.tryLock()) {
            return skipped(scenario, "다른 시나리오가 실행 중입니다. 끝난 뒤 다시 누르세요.")
        }
        try {
            // Unique per run of this process; `mise run dev` starts every process on an empty database.
            val tag = "DEMO-${clock.millis().toString(Character.MAX_RADIX).uppercase()}-${runs.incrementAndGet()}"
            return when (scenario) {
                DemoScenario.PRE_RESERVE_BURST -> preReserveBurst(tag)
                DemoScenario.NOTIFY_OVERSELL -> notifyOversell(tag)
                DemoScenario.MIXED_TYPES -> mixedTypes(tag)
                DemoScenario.CANCEL_OVERBOOKED -> cancelOverbooked()
                DemoScenario.DUPLICATE_AND_EARLY_CANCEL -> duplicateAndEarlyCancel(tag)
            }
        } finally {
            running.unlock()
        }
    }

    /** @return `null` when [channelCode] is not a channel of the seed */
    fun setFault(
        channelCode: String,
        failing: Boolean,
    ): ChannelFault? {
        if (channelCode !in DEMO_CHANNELS) return null
        faults.setFailing(channelCode, failing)
        return ChannelFault(channelCode, failing)
    }

    fun faults(): List<ChannelFault> {
        val failing = faults.failingChannels()
        return DEMO_CHANNELS.map { ChannelFault(it, it in failing) }
    }

    private fun preReserveBurst(tag: String): ScenarioRun {
        val date = unusedDate() ?: return skipped(DemoScenario.PRE_RESERVE_BURST, RESTART_MESSAGE)
        val channels = listOf(DIRECT, PARTNER)
        val requests =
            sender.together(
                (1..BURST_REQUESTS).map { n ->
                    { sender.create(channels[n % channels.size], reservationId(tag, n), date) }
                },
            )
        return executed(DemoScenario.PRE_RESERVE_BURST, date, requests)
    }

    private fun notifyOversell(tag: String): ScenarioRun {
        val date = unusedDate() ?: return skipped(DemoScenario.NOTIFY_OVERSELL, RESTART_MESSAGE)
        val channels = listOf(OTA_A, OTA_B)
        val requests =
            sender.together(
                (1..OVERSELL_NOTICES).map { n ->
                    { sender.create(channels[n % channels.size], reservationId(tag, n), date) }
                },
            )
        return executed(DemoScenario.NOTIFY_OVERSELL, date, requests)
    }

    private fun mixedTypes(tag: String): ScenarioRun {
        val date =
            data.latestOversoldDate(DEMO_ROOM_TYPE)
                ?: return skipped(DemoScenario.MIXED_TYPES, "초과된 날짜가 없습니다. 먼저 '통보형 초과'를 실행하세요.")
        return executed(DemoScenario.MIXED_TYPES, date, listOf(sender.create(DIRECT, reservationId(tag, 1), date)))
    }

    private fun cancelOverbooked(): ScenarioRun {
        val reservation =
            data.latestOverbookedReservation()
                ?: return skipped(DemoScenario.CANCEL_OVERBOOKED, "확정 상태의 초과 예약이 없습니다. 먼저 '통보형 초과'를 실행하세요.")
        val request = sender.cancel(reservation.channelCode, reservation.channelReservationId)
        return executed(DemoScenario.CANCEL_OVERBOOKED, reservation.checkIn, listOf(request))
    }

    private fun duplicateAndEarlyCancel(tag: String): ScenarioRun {
        val date = unusedDate() ?: return skipped(DemoScenario.DUPLICATE_AND_EARLY_CANCEL, RESTART_MESSAGE)
        val resent = reservationId(tag, 1)
        val cancelledFirst = reservationId(tag, 2)
        val requests =
            List(RESENDS) { sender.create(DIRECT, resent, date) } +
                sender.cancel(DIRECT, cancelledFirst) +
                sender.create(DIRECT, cancelledFirst, date)
        return executed(DemoScenario.DUPLICATE_AND_EARLY_CANCEL, date, requests)
    }

    private fun unusedDate(): LocalDate? {
        val range = seededRange(clock, zone)
        return data.unusedDate(DEMO_ROOM_TYPE, range.from, range.to)
    }
}

/** The seeded days: today of the property and the [DEMO_DAYS] - 1 days after it. */
private fun seededRange(
    clock: Clock,
    zone: ZoneId,
): SeedRange {
    val today = LocalDate.now(clock.withZone(zone))
    return SeedRange(today, today.plusDays(DEMO_DAYS - 1L))
}

private fun reservationId(
    tag: String,
    n: Int,
): String = "$tag-${n.toString().padStart(2, '0')}"

private fun executed(
    scenario: DemoScenario,
    date: LocalDate,
    requests: List<SentRequest>,
): ScenarioRun {
    val summary =
        requests
            .groupingBy { it.outcome }
            .eachCount()
            .entries
            .joinToString(", ") { (outcome, count) -> "$outcome ${count}건" }
    return ScenarioRun(scenario, executed = true, stayDate = date, message = "$date: $summary", requests = requests)
}

private fun skipped(
    scenario: DemoScenario,
    message: String,
): ScenarioRun = ScenarioRun(scenario, executed = false, stayDate = null, message = message, requests = emptyList())

/** The requests of the console, sent to the reservation API as the channels send them. */
private class ChannelRequests(
    private val api: ReservationApiPort,
) {
    fun create(
        channelCode: String,
        channelReservationId: String,
        date: LocalDate,
    ): SentRequest {
        val reply = api.create(channelCode, channelReservationId, DEMO_ROOM_TYPE, date, date.plusDays(1))
        return SentRequest(RequestAction.CREATE, channelCode, channelReservationId, reply)
    }

    fun cancel(
        channelCode: String,
        channelReservationId: String,
    ): SentRequest {
        val reply = api.cancel(channelCode, channelReservationId)
        return SentRequest(RequestAction.CANCEL, channelCode, channelReservationId, reply)
    }

    /**
     * Sends every call from its own thread and releases them together once all threads wait, so that
     * the requests contend in the application rather than arrive one after the other.
     */
    fun together(calls: List<() -> SentRequest>): List<SentRequest> {
        val ready = CountDownLatch(calls.size)
        val start = CountDownLatch(1)
        return Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val futures =
                calls.map { call ->
                    executor.submit(
                        Callable {
                            ready.countDown()
                            start.await()
                            call()
                        },
                    )
                }
            ready.await()
            start.countDown()
            futures.map { it.get() }
        }
    }
}
