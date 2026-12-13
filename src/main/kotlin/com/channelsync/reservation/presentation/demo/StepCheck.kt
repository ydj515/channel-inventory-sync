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

/** Where the page shows a run: under its own step for the two main scenarios, in "more" for the rest. */
fun resultSlot(scenario: DemoScenario): String =
    when (scenario) {
        DemoScenario.PRE_RESERVE_BURST -> "result-pre"
        DemoScenario.NOTIFY_OVERSELL -> "result-notify"
        else -> "result-more"
    }

/**
 * The checks of the two main steps. Pre-reserve channels ask before selling, so at most the rooms left are
 * confirmed and nothing is oversold; notify channels have sold already, so every notice is taken and the
 * ones beyond the rooms left are detected. Other scenarios have no check.
 */
fun stepChecks(run: ScenarioRun): List<StepCheck> {
    val before = run.before
    val after = run.after
    if (!run.executed || before == null || after == null) return emptyList()
    val sent = run.requests.size
    val left = (before.total - before.sold).coerceAtLeast(0)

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

        else -> {
            emptyList()
        }
    }
}
