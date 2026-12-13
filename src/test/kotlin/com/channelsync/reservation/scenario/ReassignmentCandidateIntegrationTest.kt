package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.reservation.port.out.ReassignmentCandidatePort
import com.channelsync.reservation.domain.reservation.model.ReassignmentCandidate
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.InventoryRow
import com.channelsync.reservation.support.JUNIOR_SUITE
import com.channelsync.reservation.support.PRESIDENTIAL_SUITE
import com.channelsync.reservation.support.PROPERTY_CODE
import com.channelsync.reservation.support.STANDARD_DOUBLE
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.LocalDate
import kotlin.test.assertEquals

private val FIRST_NIGHT: LocalDate = LocalDate.of(2027, 7, 1)
private val SECOND_NIGHT: LocalDate = FIRST_NIGHT.plusDays(1)
private val CHECK_OUT: LocalDate = FIRST_NIGHT.plusDays(2)

/** A deluxe of the same grade as the overbooked room type: not an upgrade. */
private const val DELUXE_TWIN = "GN-DLX-TWN"
private const val OTHER_PROPERTY = "BS"

/** A higher grade than every room type of the seeded property, but in another property. */
private const val OTHER_PROPERTY_SUITE = "BS-RYL-STE"

/**
 * Reassignment candidates for a deluxe double (grade 2) booked for two nights.
 *
 * The lookup is called directly here; the publisher calls it when it publishes an alert (task 05).
 * Every case also has room types that must never be suggested although they have rooms on both
 * nights: a lower grade, the same grade, and a higher grade of another property. Each case checks that
 * the lookup leaves the ledger and the outbox as they were: a candidate is a suggestion, not a hold.
 */
@IntegrationTest
class ReassignmentCandidateIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val candidates: ReassignmentCandidatePort,
) {
    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        fixture.addRoomType(PROPERTY_CODE, DELUXE_TWIN, grade = 2)
        fixture.addProperty(OTHER_PROPERTY)
        fixture.addRoomType(OTHER_PROPERTY, OTHER_PROPERTY_SUITE, grade = 9)
        listOf(DELUXE_DOUBLE, STANDARD_DOUBLE, DELUXE_TWIN, OTHER_PROPERTY_SUITE).forEach { roomType ->
            open(roomType, first = 0 to 5, second = 0 to 5)
        }
    }

    @Test
    fun `재배정 후보 제안 (전 숙박일에 잔여가 있는 상위 등급만 등급 순)`() {
        open(JUNIOR_SUITE, first = 3 to 5, second = 4 to 5)
        open(PRESIDENTIAL_SUITE, first = 1 to 4, second = 0 to 4)

        assertEquals(
            listOf(
                ReassignmentCandidate(JUNIOR_SUITE, grade = 3, minAvailable = 1),
                ReassignmentCandidate(PRESIDENTIAL_SUITE, grade = 4, minAvailable = 3),
            ),
            lookUpWithoutHolding(),
        )
    }

    /** The junior suite has no room left on the second night only, so it is left out. */
    @Test
    fun `재배정 후보 제안 (연박 중 하루만 잔여가 없는 타입은 제외)`() {
        open(JUNIOR_SUITE, first = 0 to 5, second = 5 to 5)
        open(PRESIDENTIAL_SUITE, first = 2 to 4, second = 2 to 4)

        assertEquals(
            listOf(ReassignmentCandidate(PRESIDENTIAL_SUITE, grade = 4, minAvailable = 2)),
            lookUpWithoutHolding(),
        )
    }

    /**
     * No higher grade has a room on both nights: the junior suite is not open on the second night and
     * the presidential suite is oversold there (remainder below zero, which is not a room left).
     */
    @Test
    fun `재배정 후보 제안 (후보가 없으면 빈 목록)`() {
        fixture.openInventory(JUNIOR_SUITE, FIRST_NIGHT, total = 5)
        open(PRESIDENTIAL_SUITE, first = 0 to 4, second = 5 to 4)

        assertEquals(emptyList(), lookUpWithoutHolding())
    }

    /** Opens both nights of [roomTypeCode]; each pair is (sold, total). */
    private fun open(
        roomTypeCode: String,
        first: Pair<Int, Int>,
        second: Pair<Int, Int>,
    ) {
        fixture.openInventory(roomTypeCode, FIRST_NIGHT, total = first.second, sold = first.first)
        fixture.openInventory(roomTypeCode, SECOND_NIGHT, total = second.second, sold = second.first)
    }

    private fun lookUpWithoutHolding(): List<ReassignmentCandidate> {
        val ledgerBefore = ledger()
        val outboxBefore = fixture.outboxRowCount()

        val found = candidates.candidates(DELUXE_DOUBLE, FIRST_NIGHT, CHECK_OUT)

        assertEquals(ledgerBefore, ledger(), "a lookup must not change the ledger")
        assertEquals(outboxBefore, fixture.outboxRowCount(), "a lookup must not write the outbox")
        return found
    }

    private fun ledger(): Map<Pair<String, LocalDate>, InventoryRow?> =
        listOf(STANDARD_DOUBLE, DELUXE_DOUBLE, DELUXE_TWIN, JUNIOR_SUITE, PRESIDENTIAL_SUITE, OTHER_PROPERTY_SUITE)
            .flatMap { roomType -> listOf(FIRST_NIGHT, SECOND_NIGHT).map { roomType to it } }
            .associateWith { (roomType, stayDate) -> fixture.inventory(roomType, stayDate) }
}
