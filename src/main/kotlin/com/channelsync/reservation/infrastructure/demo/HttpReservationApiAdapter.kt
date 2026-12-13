package com.channelsync.reservation.infrastructure.demo

import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.port.out.ReservationApiPort
import com.channelsync.reservation.application.demo.result.ApiReply
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.LocalDate

private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(30)

/**
 * Calls the reservation API of this application over HTTP, on the port it listens on, so that a
 * console request goes through everything a channel request goes through: the controller's checks, the
 * exception handlers and the receipt time taken on entry.
 */
@Component
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class HttpReservationApiAdapter(
    private val environment: Environment,
) : ReservationApiPort {
    private val json: JsonMapper = JsonMapper.shared()
    private val client: HttpClient =
        HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(CONNECT_TIMEOUT)
            .build()

    override fun create(
        channelCode: String,
        channelReservationId: String,
        roomTypeCode: String,
        checkIn: LocalDate,
        checkOut: LocalDate,
    ): ApiReply {
        val body =
            json.writeValueAsString(
                mapOf(
                    "channelReservationId" to channelReservationId,
                    "roomTypeCode" to roomTypeCode,
                    "checkIn" to checkIn.toString(),
                    "checkOut" to checkOut.toString(),
                ),
            )
        return send(
            HttpRequest
                .newBuilder(uri("${segment(channelCode)}/reservations"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)),
        )
    }

    override fun cancel(
        channelCode: String,
        channelReservationId: String,
    ): ApiReply =
        send(
            HttpRequest
                .newBuilder(uri("${segment(channelCode)}/reservations/${segment(channelReservationId)}/cancel"))
                .POST(HttpRequest.BodyPublishers.noBody()),
        )

    private fun send(request: HttpRequest.Builder): ApiReply {
        val response = client.send(request.timeout(REQUEST_TIMEOUT).build(), HttpResponse.BodyHandlers.ofString())
        return ApiReply(response.statusCode(), parse(response.body()))
    }

    /** The body as a JSON object; a body that is not one is kept as `rawBody`. */
    private fun parse(text: String): Map<String, Any?> =
        try {
            json
                .readValue(text, Map::class.java)
                ?.entries
                ?.associate { (key, value) -> key.toString() to value }
                ?: mapOf("rawBody" to text)
        } catch (_: JacksonException) {
            mapOf("rawBody" to text)
        }

    /** Read per call: the port is known only once the web server listens, after this bean was created. */
    private fun uri(path: String): URI {
        val port = environment.getRequiredProperty("local.server.port")
        return URI.create("http://localhost:$port/api/v1/channels/$path")
    }

    /** Channel codes and console reservation numbers are unreserved characters; encoding keeps it a single segment. */
    private fun segment(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
}
