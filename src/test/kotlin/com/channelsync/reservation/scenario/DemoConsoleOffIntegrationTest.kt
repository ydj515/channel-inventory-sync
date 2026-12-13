package com.channelsync.reservation.scenario

import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.ReservationApi
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationContext
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * "시연 콘솔 꺼짐" (task 08): an application that does not turn `reservation.demo.enabled` on, as the
 * shared [IntegrationTest] context does not, has no console, no seed and no fault switch.
 *
 * The console sends write requests and can make a channel fail, so it must not exist where nobody asked
 * for it. Every class of the console lives in a `demo` package; none of them may be a bean here.
 */
@IntegrationTest
class DemoConsoleOffIntegrationTest(
    @Autowired private val context: ApplicationContext,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @Test
    fun `시연 콘솔 꺼짐`() {
        assertEquals(404, api.get("demo").status, "console page")
        assertEquals(404, api.post("demo/api/scenarios/notify-oversell").status, "scenario run")
        assertEquals(404, api.post("demo/scenarios/notify-oversell").status, "scenario button")
        assertEquals(404, api.post("demo/api/seed").status, "seed")
        assertEquals(404, api.post("demo/api/channels/OTA_B/fault?enabled=true").status, "fault switch")
        assertEquals(404, api.get("demo/api/outbox").status, "outbox")
        assertEquals(404, api.get("demo/outbox").status, "outbox panel")

        val demoBeans =
            context.beanDefinitionNames.filter { name ->
                context
                    .getType(name)
                    ?.packageName
                    ?.split('.')
                    ?.contains("demo") == true
            }
        assertTrue(demoBeans.isEmpty(), "beans of the console: $demoBeans")
    }
}
