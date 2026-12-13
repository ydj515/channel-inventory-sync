package com.channelsync.reservation.presentation.demo

import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.result.DemoScenario
import com.channelsync.reservation.application.demo.service.DemoConsoleService
import com.channelsync.reservation.application.demo.service.DemoOutboxService
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import java.time.ZoneId

/**
 * One scenario of the console, told in three parts: the [situation] at the hotel, how the service
 * [handles] it, and the [setup] another scenario has to make first. [claim] is the result to check, and
 * [scenarioNames] the scenarios of docs/scenarios.md that check the same in tests.
 */
data class ScenarioCard(
    val slug: String,
    val title: String,
    val claim: String,
    val situation: String,
    val handles: String,
    val setup: String?,
    val expectation: String,
    val button: String,
    val requests: Int,
    val proof: String,
    val scenarioNames: List<String>,
)

/** Title of the scenario that makes the oversold date the others need. */
private const val OVERSELL_TITLE = "OTA가 이미 판 예약 5건"

private val CARDS: List<ScenarioCard> =
    listOf(
        ScenarioCard(
            slug = DemoScenario.PRE_RESERVE_BURST.slug,
            title = "예약 10건이 한꺼번에",
            claim = "초과 판매 0건",
            situation = "남은 방이 2실인 날에 자사 홈페이지와 직접 연동 채널에서 예약 10건이 동시에 들어옵니다.",
            handles = "이 채널들은 팔기 전에 재고를 확인합니다. 2건만 확정하고 나머지 8건은 매진으로 거절해, 방보다 많이 팔지 않습니다.",
            setup = null,
            expectation = "예상 결과: 확정 2, 매진 거절 8, 초과 판매 0",
            button = "예약 10건 동시에 보내기",
            requests = 10,
            proof = """자동 테스트 "사전 확보형 오버부킹 0건"에서 동시 요청 100건으로 확인""",
            scenarioNames = listOf("사전 확보형 오버부킹 0건"),
        ),
        ScenarioCard(
            slug = DemoScenario.NOTIFY_OVERSELL.slug,
            title = OVERSELL_TITLE,
            claim = "넘친 3건 즉시 알림",
            situation = "남은 방이 2실인 날에 OTA 두 곳이 이미 판매한 예약 5건을 동시에 알려 옵니다.",
            handles = "이미 팔린 예약이라 거절할 수 없으니 5건을 모두 받습니다. 넘친 3건은 즉시 운영 알림으로 올리고, 모든 채널에 남은 방 0을 보내 추가 판매를 막습니다.",
            setup = null,
            expectation = "예상 결과: 접수 5, 초과 감지 3, 남은 방 -3",
            button = "OTA 예약 5건 보내기",
            requests = 5,
            proof = """자동 테스트 "통보형 초과 감지와 알림"으로 확인. 부하 테스트 2,000건에서 감지까지 p95 6.3ms""",
            scenarioNames = listOf("통보형 초과 감지와 알림", "재배정 후보 제안"),
        ),
        ScenarioCard(
            slug = DemoScenario.MIXED_TYPES.slug,
            title = "방이 넘친 날에 또 들어온 예약",
            claim = "추가 판매 0건",
            situation = "OTA 예약으로 방이 이미 넘친 날에 자사 홈페이지로 예약 1건이 또 들어옵니다.",
            handles = "남은 방이 없으니 매진으로 거절하고 재고는 건드리지 않습니다. 이미 넘친 날이라도 더 팔지 않습니다.",
            setup = "'$OVERSELL_TITLE'을 먼저 실행해 방이 넘친 날을 만드세요.",
            expectation = "예상 결과: 확정 0, 매진 거절 1, 판매 수 변화 0",
            button = "예약 1건 보내기",
            requests = 1,
            proof = """자동 테스트 "유형 혼합"으로 확인""",
            scenarioNames = listOf("유형 혼합"),
        ),
        ScenarioCard(
            slug = DemoScenario.CANCEL_OVERBOOKED.slug,
            title = "넘친 예약 1건이 취소됨",
            claim = "1실 복구, 알림 유지",
            situation = "방이 넘친 날의 OTA 예약 가운데 가장 최근 1건을 고객이 취소합니다.",
            handles = "차감했던 1실을 되돌려 넘친 방이 1실 줄어듭니다. 운영 알림은 지우지 않고 '취소됨'으로 바꿔 기록을 남깁니다.",
            setup = "'$OVERSELL_TITLE'을 먼저 실행해 방이 넘친 날을 만드세요.",
            expectation = "예상 결과: 취소 1, 판매 수 변화 -1, 남은 초과 1실 감소",
            button = "넘친 예약 1건 취소하기",
            requests = 1,
            proof = """자동 테스트 "초과 상태의 취소"로 확인""",
            scenarioNames = listOf("초과 상태의 취소"),
        ),
        ScenarioCard(
            slug = DemoScenario.DUPLICATE_AND_EARLY_CANCEL.slug,
            title = "같은 요청이 여러 번",
            claim = "중복 차감 0건",
            situation = "네트워크 재시도로 같은 예약이 3번 들어옵니다. 다른 예약 1건은 취소가 생성보다 먼저 도착합니다.",
            handles = "같은 예약번호는 1실만 차감하고, 다시 온 요청에는 처음 응답을 그대로 돌려줍니다. 취소가 먼저 온 예약은 뒤늦은 생성을 거절합니다.",
            setup = null,
            expectation = "예상 결과: 1실 차감 1, 저장된 응답 2, 늦은 생성 거절 1, 판매 수 변화 +1",
            button = "중복 3건과 선취소 보내기",
            requests = 5,
            proof = """자동 테스트 "순차 재전송 멱등성", "취소 선도착"으로 확인. 부하 테스트 L3에서 중복 재전송 혼합 확인""",
            scenarioNames = listOf("순차 재전송 멱등성", "취소 선도착"),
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
    private val outbox: DemoOutboxService,
    @Value("\${reservation.ops.time-zone:Asia/Seoul}") timeZone: String,
) {
    private val zone: ZoneId = ZoneId.of(timeZone)

    @GetMapping
    fun page(model: Model): String {
        model.addAttribute("cards", CARDS)
        model.addAttribute("faults", console.faults())
        model.addAttribute("outbox", outboxView(outbox.board(), zone))
        return "demo/index"
    }

    /** The outbox panel, which the page reads again every 2 seconds and after each run or switch. */
    @GetMapping("/outbox")
    fun outbox(model: Model): String {
        model.addAttribute("outbox", outboxView(outbox.board(), zone))
        return "demo/index :: outbox"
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
