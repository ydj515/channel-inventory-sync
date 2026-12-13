package com.channelsync.reservation.presentation.demo

import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.result.DemoScenario
import com.channelsync.reservation.application.demo.service.DemoConsoleService
import com.channelsync.reservation.application.demo.service.DemoOutboxService
import com.channelsync.reservation.presentation.demo.response.ChannelFaultResponse
import com.channelsync.reservation.presentation.demo.response.OutboxResponse
import com.channelsync.reservation.presentation.demo.response.ScenarioRunResponse
import com.channelsync.reservation.presentation.demo.response.SeedResponse
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

/** JSON side of the scenario console (docs/api-contract.md, "시나리오 콘솔"), for tests and scripts. */
@RestController
@RequestMapping("/demo/api")
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class DemoApiController(
    private val console: DemoConsoleService,
    private val outbox: DemoOutboxService,
) {
    @GetMapping("/outbox")
    fun outbox(): OutboxResponse = OutboxResponse.of(outbox.board())

    @PostMapping("/seed")
    fun seed(): SeedResponse = SeedResponse.of(console.seed())

    @PostMapping("/scenarios/{scenario}")
    fun run(
        @PathVariable scenario: String,
    ): ScenarioRunResponse = ScenarioRunResponse.of(console.run(scenarioOf(scenario)))

    @PostMapping("/channels/{channelCode}/fault")
    fun fault(
        @PathVariable channelCode: String,
        @RequestParam enabled: Boolean,
    ): ChannelFaultResponse = ChannelFaultResponse.of(faultOf(console, channelCode, enabled))
}

/** @throws ResponseStatusException 404 when no scenario has [slug] as its path segment */
internal fun scenarioOf(slug: String): DemoScenario =
    DemoScenario.ofSlug(slug) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown scenario $slug")

/** @throws ResponseStatusException 404 when [channelCode] is not a channel of the seed */
internal fun faultOf(
    console: DemoConsoleService,
    channelCode: String,
    enabled: Boolean,
) = console.setFault(channelCode, enabled)
    ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown channel $channelCode")
