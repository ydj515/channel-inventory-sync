package com.channelsync.reservation.support

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

private val STAY_DATE: LocalDate = LocalDate.of(2026, 12, 25)

@IntegrationTest
class DatabaseFixtureIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val jdbcClient: JdbcClient,
) {
    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
    }

    @Test
    fun `seed has two channels of each type`() {
        assertEquals(listOf(DIRECT, PARTNER), channelCodesOf(PRE_RESERVE))
        assertEquals(listOf(OTA_A, OTA_B), channelCodesOf(NOTIFY))
    }

    @Test
    fun `seed room types belong to one property and rise in grade`() {
        val roomTypeCodesByGrade =
            jdbcClient
                .sql(
                    """
                    SELECT room_type.code
                      FROM room_type
                      JOIN property ON property.id = room_type.property_id
                     WHERE property.code = :propertyCode
                     ORDER BY room_type.grade
                    """.trimIndent(),
                ).param("propertyCode", PROPERTY_CODE)
                .query(String::class.java)
                .list()

        assertEquals(listOf(STANDARD_DOUBLE, DELUXE_DOUBLE, JUNIOR_SUITE, PRESIDENTIAL_SUITE), roomTypeCodesByGrade)
    }

    @Test
    fun `seed opens no inventory so that every date starts as not open`() {
        assertNull(fixture.inventory(DELUXE_DOUBLE, STAY_DATE))
    }

    @Test
    fun `openInventory adds a ledger row at version 0`() {
        fixture.openInventory(DELUXE_DOUBLE, STAY_DATE, total = 10, sold = 8)

        val row = fixture.inventory(DELUXE_DOUBLE, STAY_DATE)

        assertEquals(InventoryRow(total = 10, sold = 8, version = 0), row)
        assertEquals(2, row?.remaining)
    }

    @Test
    fun `reset removes rows written by an earlier test and restarts identities`() {
        fixture.openInventory(DELUXE_DOUBLE, STAY_DATE, total = 10)
        val roomTypeIdBefore = fixture.roomTypeId(DELUXE_DOUBLE)

        fixture.reset()

        assertNull(fixture.inventory(DELUXE_DOUBLE, STAY_DATE))
        assertEquals(roomTypeIdBefore, fixture.roomTypeId(DELUXE_DOUBLE))
    }

    private fun channelCodesOf(type: String): List<String> =
        jdbcClient
            .sql("SELECT code FROM channel WHERE channel_type = :type ORDER BY code")
            .param("type", type)
            .query(String::class.java)
            .list()
            .filterNotNull()
}
