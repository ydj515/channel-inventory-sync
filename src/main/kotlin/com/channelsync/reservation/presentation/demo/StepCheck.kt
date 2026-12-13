package com.channelsync.reservation.presentation.demo

import com.channelsync.reservation.application.demo.result.DemoScenario
import com.channelsync.reservation.application.demo.result.RequestPath
import com.channelsync.reservation.application.demo.result.ScenarioRun

/**
 * One line of a step's check: what the channel rules predict from the rooms left before the run, against
 * what the API answered and the ledger row holds after it.
 */
data class StepCheck(
    val label: String,
    val expected: Int,
    val actual: Int,
) {
    val matches: Boolean get() = expected == actual
}

/** Where the page shows a run: the result column of the scenario's own pane. */
fun resultSlot(scenario: DemoScenario): String = "result-${scenario.slug}"

/**
 * The checks of a run. The expected side comes from the rooms left before the run and the requests the
 * scenario sends; the actual side from the paths the API answers took and the ledger row after the run.
 *
 * Pre-reserve channels ask before selling, so at most the rooms left are confirmed and nothing is
 * oversold; notify channels have sold already, so every notice is taken and the ones beyond the rooms left
 * are detected. A cancel of an overbooked reservation gives its room back; a resent create is answered
 * from the stored response, and a create after its cancel is refused.
 */
fun stepChecks(run: ScenarioRun): List<StepCheck> {
    val before = run.before
    val after = run.after
    if (!run.executed || before == null || after == null) return emptyList()
    val sent = run.requests.size
    val left = (before.total - before.sold).coerceAtLeast(0)
    val soldChange = after.sold - before.sold

    fun count(vararg paths: RequestPath) = run.requests.count { it.path in paths }
    return when (run.scenario) {
        DemoScenario.PRE_RESERVE_BURST -> {
            val fits = minOf(sent, left)
            listOf(
                StepCheck("확정", fits, count(RequestPath.DEDUCTED)),
                StepCheck("매진 거절", sent - fits, count(RequestPath.REJECTED)),
                StepCheck("초과 판매", 0, (after.sold - after.total).coerceAtLeast(0)),
            )
        }

        DemoScenario.NOTIFY_OVERSELL -> {
            listOf(
                StepCheck("접수", sent, count(RequestPath.DEDUCTED, RequestPath.OVERSOLD)),
                StepCheck("초과 감지", (sent - left).coerceAtLeast(0), count(RequestPath.OVERSOLD)),
                StepCheck("남은 방", left - sent, after.total - after.sold),
            )
        }

        DemoScenario.MIXED_TYPES -> {
            listOf(
                StepCheck("확정", minOf(sent, left), count(RequestPath.DEDUCTED, RequestPath.OVERSOLD)),
                StepCheck("매진 거절", sent - minOf(sent, left), count(RequestPath.REJECTED)),
                StepCheck("판매 수 변화", minOf(sent, left), soldChange),
            )
        }

        DemoScenario.CANCEL_OVERBOOKED -> {
            listOf(
                StepCheck("취소(1실 복구)", sent, count(RequestPath.RESTORED)),
                StepCheck("판매 수 변화", -sent, soldChange),
                StepCheck(
                    "남은 초과",
                    (before.sold - sent - before.total).coerceAtLeast(0),
                    (after.sold - after.total).coerceAtLeast(0),
                ),
            )
        }

        DemoScenario.DUPLICATE_AND_EARLY_CANCEL -> {
            val resends = run.requests.count { it.channelReservationId == run.requests.first().channelReservationId }
            listOf(
                StepCheck("1실 차감", 1, count(RequestPath.DEDUCTED)),
                StepCheck("저장된 응답", resends - 1, count(RequestPath.REPLAYED)),
                StepCheck("늦은 생성 거절", 1, count(RequestPath.ALREADY_CANCELLED)),
                StepCheck("판매 수 변화", 1, soldChange),
            )
        }
    }
}
