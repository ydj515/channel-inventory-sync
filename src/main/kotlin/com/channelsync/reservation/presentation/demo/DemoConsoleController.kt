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
            "잔여 2실인 날짜에 사전 확보형 요청 10건을 동시에 보냅니다. 2건만 확정되고 8건은 SOLD_OUT으로 거절되어, " +
                "격자의 그 날짜는 잔여 0이 되고 초과가 생기지 않습니다.",
            listOf("사전 확보형 오버부킹 0건"),
        ),
        ScenarioCard(
            DemoScenario.NOTIFY_OVERSELL.slug,
            "통보형 초과",
            "잔여 2실인 날짜에 통보형 통보 5건을 동시에 보냅니다. 거절할 수 없으므로 5건 모두 확정되고, 넘친 3건이 " +
                "수신과 같은 트랜잭션에서 감지되어 알림 3건과 재배정 후보가 나타납니다.",
            listOf("통보형 초과 감지와 알림", "재배정 후보 제안"),
        ),
        ScenarioCard(
            DemoScenario.MIXED_TYPES.slug,
            "유형 혼합",
            "가장 최근에 초과된 날짜로 사전 확보형 요청 1건을 보냅니다. 장부가 이미 0 이하이므로 SOLD_OUT으로 거절되고 " +
                "재고는 바뀌지 않습니다.",
            listOf("유형 혼합"),
        ),
        ScenarioCard(
            DemoScenario.CANCEL_OVERBOOKED.slug,
            "초과 예약 취소",
            "가장 최근에 감지된 확정 초과 예약 1건을 취소합니다. 차감이 복구되어도 잔여는 아직 0 이하이고, " +
                "알림 카드는 지워지지 않고 취소로 바뀝니다.",
            listOf("초과 상태의 취소"),
        ),
        ScenarioCard(
            DemoScenario.DUPLICATE_AND_EARLY_CANCEL.slug,
            "중복 재전송과 취소 선도착",
            "같은 예약번호로 생성 3건을 차례로 보내 한 번만 차감되고 같은 응답을 받는지, 다른 번호는 취소를 먼저 " +
                "보낸 뒤 생성해 ALREADY_CANCELLED로 거절되는지 보여 줍니다.",
            listOf("순차 재전송 멱등성", "취소 선도착"),
        ),
    )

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
        model.addAttribute("run", console.run(scenarioOf(scenario)))
        model.addAttribute("cards", CARDS)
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
