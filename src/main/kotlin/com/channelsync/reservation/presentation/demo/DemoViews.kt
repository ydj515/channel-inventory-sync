package com.channelsync.reservation.presentation.demo

import com.channelsync.reservation.application.demo.result.RequestPath
import com.channelsync.reservation.application.demo.result.ScenarioRun
import com.channelsync.reservation.presentation.demo.response.ScenarioRunResponse
import tools.jackson.databind.json.JsonMapper

private const val PERCENT = 100.0

/** Least width of a timing bar, so that a request of a fraction of a millisecond still shows. */
private const val MIN_BAR_PERCENT = 1.5

/**
 * Spread of the finish times, as a share of the slowest request, from which the log says that the
 * requests finished one after the other rather than together.
 */
private const val QUEUED_SPREAD = 0.25

private val JSON: JsonMapper = JsonMapper.shared()

/** How the request log colours a path: what happened to the reservation, not whether the HTTP call worked. */
enum class PathTone { OK, OVERSOLD, REFUSED, NEUTRAL }

/** Words the console uses for each path, in the log and in the flow animation. */
fun RequestPath.label(): String =
    when (this) {
        RequestPath.DEDUCTED -> "확정(1실 차감)"
        RequestPath.OVERSOLD -> "확정(초과 감지)"
        RequestPath.REJECTED -> "거절(롤백)"
        RequestPath.REPLAYED -> "저장된 응답 반환"
        RequestPath.ALREADY_CANCELLED -> "거절(이미 취소됨)"
        RequestPath.CANCEL_RECORDED -> "취소만 먼저 기록"
        RequestPath.RESTORED -> "취소(1실 복구)"
        RequestPath.REFUSED -> "요청 오류"
    }

fun RequestPath.tone(): PathTone =
    when (this) {
        RequestPath.DEDUCTED -> PathTone.OK
        RequestPath.OVERSOLD -> PathTone.OVERSOLD
        RequestPath.REJECTED, RequestPath.ALREADY_CANCELLED, RequestPath.REFUSED -> PathTone.REFUSED
        RequestPath.REPLAYED, RequestPath.CANCEL_RECORDED, RequestPath.RESTORED -> PathTone.NEUTRAL
    }

/**
 * One row of the request log. [offsetPercent] and [widthPercent] place the request's own time on the
 * run's time axis, so that requests that waited for the row lock show as bars that end later.
 */
data class RequestRow(
    val number: Int,
    val action: String,
    val channelCode: String,
    val channelReservationId: String,
    val httpStatus: Int,
    val outcome: String,
    val pathLabel: String,
    val tone: String,
    val elapsedMs: String,
    val offsetPercent: String,
    val widthPercent: String,
)

/** The result fragment of one run: the log rows and the data the flow animation replays. */
data class RunView(
    val title: String,
    val run: ScenarioRun,
    val rows: List<RequestRow>,
    val pathCounts: Map<String, Int>,
    /** Id of the element the page swaps this run into. */
    val slot: String,
    /** Expected against actual for the two main steps; empty for the other scenarios. */
    val checks: List<StepCheck>,
    val slowestMs: String?,
    val fastestMs: String?,
    /** Whether the finish times spread out enough to show the requests queueing, rather than finishing together. */
    val finishedInTurn: Boolean,
    /** [ScenarioRunResponse] as JSON, safe to put inside a `<script>` element. */
    val flowJson: String,
)

fun runView(
    title: String,
    run: ScenarioRun,
): RunView {
    val span = run.requests.maxOfOrNull { it.finishedMs }?.takeIf { it > 0.0 } ?: 1.0
    val rows =
        run.requests.mapIndexed { index, request ->
            val elapsed = request.finishedMs - request.startedMs
            RequestRow(
                number = index + 1,
                action = request.action.name,
                channelCode = request.channelCode,
                channelReservationId = request.channelReservationId,
                httpStatus = request.reply.httpStatus,
                outcome = request.outcome,
                pathLabel = request.path.label(),
                tone =
                    request.path
                        .tone()
                        .name
                        .lowercase(),
                elapsedMs = oneDecimal(elapsed),
                offsetPercent = oneDecimal(request.startedMs / span * PERCENT),
                widthPercent = oneDecimal(maxOf(elapsed / span * PERCENT, MIN_BAR_PERCENT)),
            )
        }
    val elapsed = run.requests.map { it.finishedMs - it.startedMs }
    val finished = run.requests.map { it.finishedMs }
    val spread = (finished.maxOrNull() ?: 0.0) - (finished.minOrNull() ?: 0.0)
    return RunView(
        title = title,
        run = run,
        rows = rows,
        pathCounts = rows.groupingBy { it.pathLabel }.eachCount(),
        slot = resultSlot(run.scenario),
        checks = stepChecks(run),
        slowestMs = elapsed.maxOrNull()?.let(::oneDecimal),
        fastestMs = elapsed.minOrNull()?.let(::oneDecimal),
        finishedInTurn = spread >= QUEUED_SPREAD * span,
        // "</" would end the script element early; "<\/" reads the same in JSON.
        flowJson = JSON.writeValueAsString(ScenarioRunResponse.of(run)).replace("</", "<\\/"),
    )
}

private fun oneDecimal(value: Double): String = "%.1f".format(java.util.Locale.ROOT, value)
