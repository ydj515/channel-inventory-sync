package com.channelsync.reservation.scenario

import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.JUNIOR_SUITE
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.PROPERTY_CODE
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.STANDARD_DOUBLE
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.LocalDate
import kotlin.test.assertEquals

private val JSON: JsonMapper = JsonMapper.shared()

private val DAY_1: LocalDate = LocalDate.of(2028, 1, 10)
private val DAY_2: LocalDate = DAY_1.plusDays(1)
private val DAY_3: LocalDate = DAY_1.plusDays(2)

/** Longest range one query may ask for, both ends included (docs/api-contract.md, "재고 조회"). */
private const val MAX_RANGE_DAYS = 31L

// Grade 2 like Deluxe Double, with a code that sorts before it.
private const val SAME_GRADE_TYPE = "GN-AAA-DBL"

/**
 * "재고 조회 API" (task 06): `GET /api/v1/inventory` returns the opened ledger rows of a date range, so
 * that the ops screen and other readers see the remainder and the oversale of every date.
 *
 * Deluxe Double has 2 rooms on day 1 and day 2. Three notices take day 1 one room past its total; one
 * pre-reserve request takes a room of day 2. Standard Double is open on day 1 only, Junior Suite on day 3
 * only, which is outside the range asked for.
 */
@IntegrationTest
class InventoryQueryApiIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        fixture.openInventory(STANDARD_DOUBLE, DAY_1, total = 3)
        fixture.openInventory(DELUXE_DOUBLE, DAY_1, total = 2)
        fixture.openInventory(DELUXE_DOUBLE, DAY_2, total = 2)
        fixture.openInventory(JUNIOR_SUITE, DAY_3, total = 1)
        listOf("N-0001", "N-0002", "N-0003").forEach {
            assertEquals(200, api.create(OTA_A, CreateRequest(it, DELUXE_DOUBLE, DAY_1, DAY_2)).status)
        }
        assertEquals(200, api.create(DIRECT, CreateRequest("D-0001", DELUXE_DOUBLE, DAY_2, DAY_3)).status)
    }

    /**
     * Without a room type every type is listed, lowest grade first, then by date. An oversold date shows
     * 0 left and how many rooms it is over; a date outside the range is not listed.
     */
    @Test
    fun `재고 조회 API (기간 안의 개방된 날짜를 등급 순으로 잔여와 초과 수와 함께 돌려줌)`() {
        val response = api.get("api/v1/inventory?from=$DAY_1&to=$DAY_2")

        assertOk(
            body(
                DAY_1,
                DAY_2,
                item(STANDARD_DOUBLE, "Standard Double", grade = 1, DAY_1, total = 3, sold = 0, version = 0),
                item(DELUXE_DOUBLE, "Deluxe Double", grade = 2, DAY_1, total = 2, sold = 3, version = 3),
                item(DELUXE_DOUBLE, "Deluxe Double", grade = 2, DAY_2, total = 2, sold = 1, version = 1),
            ),
            response,
        )
    }

    @Test
    fun `재고 조회 API (객실 타입을 주면 그 타입만 돌려줌)`() {
        val response = api.get("api/v1/inventory?roomTypeCode=$DELUXE_DOUBLE&from=$DAY_2&to=$DAY_3")

        assertOk(
            body(
                DAY_2,
                DAY_3,
                item(DELUXE_DOUBLE, "Deluxe Double", grade = 2, DAY_2, total = 2, sold = 1, version = 1),
            ),
            response,
        )
    }

    /** A range with no opened date is not an error: the list is empty. */
    @Test
    fun `재고 조회 API (개방된 날짜가 없으면 빈 목록)`() {
        val later = DAY_3.plusDays(10)

        assertOk(body(later, later), api.get("api/v1/inventory?from=$later&to=$later"))
    }

    @Test
    fun `재고 조회 API (잘못된 조회 조건은 400)`() {
        assertProblem(400, "VALIDATION_FAILED", api.get("api/v1/inventory?to=$DAY_2"))
        assertProblem(400, "VALIDATION_FAILED", api.get("api/v1/inventory?from=$DAY_1"))
        assertProblem(400, "VALIDATION_FAILED", api.get("api/v1/inventory?from=2028-01-1&to=$DAY_2"))
        assertProblem(400, "INVALID_DATE_RANGE", api.get("api/v1/inventory?from=$DAY_2&to=$DAY_1"))
        val tooFar = DAY_1.plusDays(MAX_RANGE_DAYS)
        assertProblem(400, "INVALID_DATE_RANGE", api.get("api/v1/inventory?from=$DAY_1&to=$tooFar"))
        assertProblem(400, "UNKNOWN_ROOM_TYPE", api.get("api/v1/inventory?roomTypeCode=GN-XXX&from=$DAY_1&to=$DAY_2"))
    }

    /**
     * A request that breaks several conditions gets the code of the first one, in the order of the
     * contract's table: date format, then range, then room type.
     */
    @Test
    fun `재고 조회 API (조건이 여럿 어긋나면 날짜 형식, 기간, 객실 타입 순으로 하나만 돌려줌)`() {
        assertProblem(
            400,
            "VALIDATION_FAILED",
            api.get("api/v1/inventory?roomTypeCode=GN-XXX&from=2028-01-1&to=${DAY_1.minusDays(1)}"),
        )
        assertProblem(400, "INVALID_DATE_RANGE", api.get("api/v1/inventory?roomTypeCode=GN-XXX&from=$DAY_2&to=$DAY_1"))
    }

    /** The longest range allowed, 31 days with both ends, is answered. */
    @Test
    fun `재고 조회 API (31일 범위까지 조회)`() {
        val last = DAY_1.plusDays(MAX_RANGE_DAYS - 1)

        assertEquals(200, api.get("api/v1/inventory?from=$DAY_1&to=$last").status)
    }

    /** Reading changes nothing: no version moves and no delivery row is written (docs/design.md, "운영 화면"). */
    @Test
    fun `재고 조회 API (조회는 예약, 재고, Outbox를 바꾸지 않음)`() {
        val before = fixture.contentDigest()

        assertEquals(200, api.get("api/v1/inventory?from=$DAY_1&to=$DAY_3").status)

        assertEquals(before, fixture.contentDigest())
    }

    /**
     * A second room type of grade 2 whose code sorts before Deluxe Double, open on day 2 only: within a
     * grade the code comes before the date, so it is listed between Standard Double and both days of
     * Deluxe Double. Sorting by date before code would put it after day 1 of Deluxe Double.
     */
    @Test
    fun `재고 조회 API (같은 등급 안에서는 객실 타입 코드, 날짜 순)`() {
        fixture.addRoomType(PROPERTY_CODE, SAME_GRADE_TYPE, grade = 2)
        fixture.openInventory(SAME_GRADE_TYPE, DAY_2, total = 4)

        assertOk(
            body(
                DAY_1,
                DAY_2,
                item(STANDARD_DOUBLE, "Standard Double", grade = 1, DAY_1, total = 3, sold = 0, version = 0),
                item(SAME_GRADE_TYPE, SAME_GRADE_TYPE, grade = 2, DAY_2, total = 4, sold = 0, version = 0),
                item(DELUXE_DOUBLE, "Deluxe Double", grade = 2, DAY_1, total = 2, sold = 3, version = 3),
                item(DELUXE_DOUBLE, "Deluxe Double", grade = 2, DAY_2, total = 2, sold = 1, version = 1),
            ),
            api.get("api/v1/inventory?from=$DAY_1&to=$DAY_2"),
        )
    }

    /** `roomTypeCode=` with no value, as the contract's notation reads, asks for every room type. */
    @Test
    fun `재고 조회 API (빈 객실 타입 값은 전체 조회)`() {
        val all = api.get("api/v1/inventory?from=$DAY_1&to=$DAY_2")
        val blank = api.get("api/v1/inventory?roomTypeCode=&from=$DAY_1&to=$DAY_2")

        assertEquals(200, blank.status, "${blank.body}")
        assertEquals(all.body, blank.body)
    }

    private fun body(
        from: LocalDate,
        to: LocalDate,
        vararg items: Map<String, Any>,
    ): JsonNode {
        val expected = linkedMapOf("from" to from.toString(), "to" to to.toString(), "items" to items.toList())
        // Through text, as the response arrives: a number node then has the type its digits read as.
        return JSON.readTree(JSON.writeValueAsString(expected))
    }

    @Suppress("LongParameterList")
    private fun item(
        roomTypeCode: String,
        roomTypeName: String,
        grade: Int,
        stayDate: LocalDate,
        total: Int,
        sold: Int,
        version: Long,
    ): Map<String, Any> =
        linkedMapOf(
            "roomTypeCode" to roomTypeCode,
            "roomTypeName" to roomTypeName,
            "grade" to grade,
            "stayDate" to stayDate.toString(),
            "total" to total,
            "sold" to sold,
            "available" to maxOf(total - sold, 0),
            "oversoldBy" to maxOf(sold - total, 0),
            "version" to version,
        )
}
