package com.channelsync.reservation.support

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate

private val JSON: JsonMapper = JsonMapper.shared()
private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(5)
private val UNRESERVED: Set<Char> = (('A'..'Z') + ('a'..'z') + ('0'..'9')).toSet() + "-._~".toSet()
private const val BYTE_MASK = 0xFF

/** Longer than the statement timeout, so that a request stuck on a lock ends in the application first. */
private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(TEST_STATEMENT_TIMEOUT_SECONDS + 10L)

/** Body of a create request, as a channel sends it. */
data class CreateRequest(
    val channelReservationId: String,
    val roomTypeCode: String,
    val checkIn: LocalDate,
    val checkOut: LocalDate,
)

/** Status and parsed body of one response. A body that is not JSON is kept as `{"rawBody": ...}`. */
data class ApiResponse(
    val status: Int,
    val body: JsonNode,
) {
    /** The `code` of a problem detail, or `null` when the body has none. */
    val code: String?
        get() = body.get("code")?.stringValue()
}

/**
 * Calls the reservation API of the running application over HTTP.
 *
 * Thread-safe: concurrency tests share one instance between their worker threads.
 */
class ReservationApi(
    port: Int,
) {
    private val root = URI.create("http://localhost:$port/")
    private val channels = root.resolve("api/v1/channels/")
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build()

    fun create(
        channelCode: String,
        request: CreateRequest,
    ): ApiResponse =
        createWithBody(
            channelCode,
            JSON.writeValueAsString(
                mapOf(
                    "channelReservationId" to request.channelReservationId,
                    "roomTypeCode" to request.roomTypeCode,
                    "checkIn" to request.checkIn.toString(),
                    "checkOut" to request.checkOut.toString(),
                ),
            ),
        )

    /** Sends [json] as it is, for requests that a [CreateRequest] cannot express. */
    fun createWithBody(
        channelCode: String,
        json: String,
    ): ApiResponse =
        send(
            HttpRequest
                .newBuilder(channels.resolve("${pathSegment(channelCode)}/reservations"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)),
        )

    fun cancel(
        channelCode: String,
        channelReservationId: String,
    ): ApiResponse =
        send(
            HttpRequest
                .newBuilder(
                    channels.resolve(
                        "${pathSegment(channelCode)}/reservations/${pathSegment(channelReservationId)}/cancel",
                    ),
                ).POST(HttpRequest.BodyPublishers.noBody()),
        )

    /**
     * Sends a cancel whose reservation number segment is put into the path as written, without
     * encoding, for segments such as `D-0001;x=1` that a client could send.
     */
    fun cancelWithRawSegment(
        channelCode: String,
        rawSegment: String,
    ): ApiResponse =
        send(
            HttpRequest
                .newBuilder(channels.resolve("${pathSegment(channelCode)}/reservations/$rawSegment/cancel"))
                .POST(HttpRequest.BodyPublishers.noBody()),
        )

    /** GET of [pathAndQuery] below the application root, e.g. `api/v1/ops/metrics`. Query values are sent as given. */
    fun get(pathAndQuery: String): ApiResponse = send(HttpRequest.newBuilder(root.resolve(pathAndQuery)).GET())

    /** POST without a body to [pathAndQuery] below the application root, e.g. `demo/api/seed`. */
    fun post(pathAndQuery: String): ApiResponse =
        send(HttpRequest.newBuilder(root.resolve(pathAndQuery)).POST(HttpRequest.BodyPublishers.noBody()))

    private fun send(request: HttpRequest.Builder): ApiResponse {
        val response = client.send(request.timeout(REQUEST_TIMEOUT).build(), HttpResponse.BodyHandlers.ofString())
        val text = response.body()
        val body =
            runCatching { JSON.readTree(text) }
                .getOrNull()
                ?.takeUnless { it.isMissingNode }
                ?: JSON.createObjectNode().put("rawBody", text)
        return ApiResponse(response.statusCode(), body)
    }

    /**
     * Percent-encodes [value] as one path segment (RFC 3986): every UTF-8 byte outside the unreserved
     * characters is escaped, `/` included, so a test can send values the API must refuse.
     */
    private fun pathSegment(value: String): String =
        value.toByteArray(Charsets.UTF_8).joinToString("") { byte ->
            val char = byte.toInt().toChar()
            if (byte >= 0 && char in UNRESERVED) char.toString() else "%%%02X".format(byte.toInt() and BYTE_MASK)
        }
}
