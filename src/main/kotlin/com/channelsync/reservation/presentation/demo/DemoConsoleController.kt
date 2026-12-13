package com.channelsync.reservation.presentation.demo

import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.result.DemoScenario
import com.channelsync.reservation.application.demo.service.DemoConsoleService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam

/** One button of the console: what it does, what that proves, and the scenarios of docs/scenarios.md it shows. */
data class ScenarioCard(
    val slug: String,
    val title: String,
    val description: String,
    val scenarioNames: List<String>,
)

private val CARDS: List<ScenarioCard> =
    listOf(
        ScenarioCard(
            DemoScenario.PRE_RESERVE_BURST.slug,
            "사전 확보형 폭주",
            "잔여 2실에 예약 10건을 동시에 보냅니다. 2건만 확정되고 나머지는 매진으로 거절됩니다.",
            listOf("사전 확보형 오버부킹 0건"),
        ),
        ScenarioCard(
            DemoScenario.NOTIFY_OVERSELL.slug,
            "통보형 초과",
            "잔여 2실에 통보 5건이 동시에 옵니다. 모두 확정되고, 넘친 3건이 알림으로 뜹니다.",
            listOf("통보형 초과 감지와 알림", "재배정 후보 제안"),
        ),
        ScenarioCard(
            DemoScenario.MIXED_TYPES.slug,
            "유형 혼합",
            "초과된 날짜에 사전 확보형 예약 1건을 보냅니다. 매진으로 거절됩니다.",
            listOf("유형 혼합"),
        ),
        ScenarioCard(
            DemoScenario.CANCEL_OVERBOOKED.slug,
            "초과 예약 취소",
            "가장 최근 초과 예약을 취소합니다. 알림은 남고 상태가 취소로 바뀝니다.",
            listOf("초과 상태의 취소"),
        ),
        ScenarioCard(
            DemoScenario.DUPLICATE_AND_EARLY_CANCEL.slug,
            "중복 재전송과 취소 선도착",
            "같은 예약을 3번 보내고, 취소가 먼저 온 예약을 생성합니다. 차감은 한 번뿐입니다.",
            listOf("순차 재전송 멱등성", "취소 선도착"),
        ),
    )

/** Title of each scenario by its slug, for the heading of a run. */
private val TITLES: Map<String, String> = CARDS.associate { it.slug to it.title }

/**
 * The scenario console page (task 08): buttons that act as the channels, next to the ops screen.
 *
 * The console changes data only through the reservation API, as a channel does; the ops screen beside it
 * stays read-only. htmx posts a button and swaps in the result fragment.
 */
@Controller
@RequestMapping("/demo")
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class DemoConsoleController(
    private val console: DemoConsoleService,
) {
    @GetMapping
    fun page(model: Model): String {
        model.addAttribute("cards", CARDS)
        model.addAttribute("faults", console.faults())
        return "demo/index"
    }

    @PostMapping("/scenarios/{scenario}")
    fun run(
        @PathVariable scenario: String,
        model: Model,
    ): String {
        val run = console.run(scenarioOf(scenario))
        model.addAttribute("view", runView(TITLES.getValue(run.scenario.slug), run))
        return "demo/index :: result"
    }

    @PostMapping("/channels/{channelCode}/fault")
    fun fault(
        @PathVariable channelCode: String,
        @RequestParam enabled: Boolean,
        model: Model,
    ): String {
        faultOf(console, channelCode, enabled)
        model.addAttribute("faults", console.faults())
        return "demo/index :: faults"
    }
}
