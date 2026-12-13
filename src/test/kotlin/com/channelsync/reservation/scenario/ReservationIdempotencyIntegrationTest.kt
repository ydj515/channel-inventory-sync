package com.channelsync.reservation.scenario

import com.channelsync.reservation.support.ApiResponse
import com.channelsync.reservation.support.ConcurrentRequestRunner
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.InventoryRow
import com.channelsync.reservation.support.LockWait
import com.channelsync.reservation.support.LockWaitProbe
import com.channelsync.reservation.support.PARTNER
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.RowLock
import com.channelsync.reservation.support.STANDARD_DOUBLE
import com.channelsync.reservation.support.StayDateRow
import com.channelsync.reservation.support.StoredReservation
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private val CHECK_IN: LocalDate = LocalDate.of(2026, 12, 25)
private val CHECK_OUT: LocalDate = LocalDate.of(2026, 12, 27)
private val STAY: List<LocalDate> = stayDatesOf(CHECK_IN, CHECK_OUT)

private const val TOTAL = 10

// Rooms already sold before each test, so that "deducted once" is told apart from a ledger that was
// reset or deducted from zero.
private const val SOLD_BEFORE = 3
private const val DUPLICATES = 5

/**
 * Scenarios in which the same key arrives more than once: sequential and concurrent retries, a retry
 * with another payload, and the same reservation number on two channels.
 *
 * All requests go to pre-reserve channels with enough inventory, so every create that is evaluated is
 * confirmed. What these tests check is that it is evaluated at most once per key.
 */
@IntegrationTest
class ReservationIdempotencyIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val runner: ConcurrentRequestRunner,
    @Autowired private val lockWaitProbe: LockWaitProbe,
    @Autowired private val dataSource: DataSource,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)
    private val request = CreateRequest("D-0001", DELUXE_DOUBLE, CHECK_IN, CHECK_OUT)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        STAY.forEach { fixture.openInventory(DELUXE_DOUBLE, it, total = TOTAL, sold = SOLD_BEFORE) }
    }

    @Test
    fun `순차 재전송 멱등성`() {
        val responses = List(DUPLICATES) { api.create(DIRECT, request) }

        responses.forEach { assertOk(confirmedBody(DIRECT, request), it) }
        assertDeductedOnce()
    }

    /**
     * Two parts.
     *
     * First, the test holds the first inventory row, so the request that inserts the key cannot commit.
     * The other four reach the key while it is still uncommitted: that is the moment the entry pattern
     * is for (rule 1). An implementation that inserts the key with a plain INSERT and catches the unique
     * violation answers these four with 5xx.
     *
     * Then the key is committed and the test holds its reservation row with a plain row lock. Duplicates
     * find the key without waiting in the insert and must wait in the locking read of the row before
     * they answer (rule 1). An implementation that reads the row without FOR UPDATE answers at once.
     */
    @Test
    fun `동시 중복 멱등성`() {
        val (waits, results) =
            RowLock.onInventory(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), CHECK_IN).use { lock ->
                runner.start(List(DUPLICATES) { { api.create(DIRECT, request) } }).use { running ->
                    val waits =
                        try {
                            lockWaitProbe.awaitWaitingBackends(expected = DUPLICATES)
                            lockWaitProbe.lockWaits()
                        } finally {
                            lock.release()
                        }
                    Observed(lock.pid, waits) to running.await()
                }
            }

        assertOneCreatorAndDuplicatesOnItsKey(waits.lockWaits, waits.lockHolderPid)
        results.forEach { assertOk(confirmedBody(DIRECT, request), it.getOrThrow()) }
        assertDeductedOnce()

        val (rowLockPid, rowWaits, replays) =
            RowLock.onReservation(dataSource, DIRECT, request.channelReservationId).use { lock ->
                runner.start(List(DUPLICATES) { { api.create(DIRECT, request) } }).use { running ->
                    val rowWaits =
                        lock.releaseIfFails {
                            lockWaitProbe.awaitWaitingBackends(expected = DUPLICATES)
                            lockWaitProbe.lockWaits()
                        }
                    lock.release()
                    Triple(lock.pid, rowWaits, running.await())
                }
            }
        rowWaits.forEach { assertTrue(it.runs("for update"), "a duplicate should wait in its locking read: $it") }
        assertTrue(rowWaits.any { rowLockPid in it.blockedBy }, "a duplicate should wait for the row lock: $rowWaits")
        replays.forEach { assertOk(confirmedBody(DIRECT, request), it.getOrThrow()) }
        assertDeductedOnce()
    }

    @Test
    fun `페이로드 불일치`() {
        val otherCheckIn = request.copy(checkIn = CHECK_IN.plusDays(1))
        val otherDates = request.copy(checkOut = CHECK_OUT.plusDays(1))
        val otherRoomType = request.copy(roomTypeCode = STANDARD_DOUBLE)
        // Open what the other payloads would deduct, so that evaluating them as new reservations would
        // succeed and show up in the ledger.
        fixture.openInventory(DELUXE_DOUBLE, CHECK_OUT, total = TOTAL, sold = SOLD_BEFORE)
        STAY.forEach { fixture.openInventory(STANDARD_DOUBLE, it, total = TOTAL, sold = SOLD_BEFORE) }
        assertOk(confirmedBody(DIRECT, request), api.create(DIRECT, request))
        val before = observeTables()

        listOf(otherCheckIn, otherDates, otherRoomType).forEach {
            assertProblem(409, "PAYLOAD_MISMATCH", api.create(DIRECT, it))
        }

        assertEquals(before, observeTables())
    }

    /**
     * Two pre-reserve channels use the same reservation number for different dates. The key is the
     * pair (channel, number), so the cancel of one channel must neither find nor touch the other one.
     *
     * Both channels cancel, the one created first (DIRECT) and then the one created last (PARTNER): an
     * implementation that looks the number up without the channel and happens to take the oldest or
     * the newest row passes one of the two cancels, never both.
     */
    @Test
    fun `채널 간 같은 예약번호`() {
        val partnerDate = CHECK_OUT
        val direct = request.copy(channelReservationId = "SHARED-0001")
        val partner = direct.copy(checkIn = partnerDate, checkOut = partnerDate.plusDays(1))
        fixture.openInventory(DELUXE_DOUBLE, partnerDate, total = TOTAL, sold = SOLD_BEFORE)

        assertOk(confirmedBody(DIRECT, direct), api.create(DIRECT, direct))
        assertOk(confirmedBody(PARTNER, partner), api.create(PARTNER, partner))
        val partnerInventory = fixture.inventory(DELUXE_DOUBLE, partnerDate)
        val partnerSnapshots = fixture.snapshots().filter { it.stayDate == partnerDate }

        assertOk(
            cancelledBody(DIRECT, direct.channelReservationId, stored = direct),
            api.cancel(DIRECT, direct.channelReservationId),
        )

        assertEquals("CANCELLED", fixture.reservation(DIRECT, direct.channelReservationId)?.status)
        assertStoredConfirmed(PARTNER, partner)
        assertEquals(partnerInventory, fixture.inventory(DELUXE_DOUBLE, partnerDate))
        assertEquals(partnerSnapshots, fixture.snapshots().filter { it.stayDate == partnerDate })
        STAY.forEach { assertEquals(SOLD_BEFORE, fixture.inventory(DELUXE_DOUBLE, it)?.sold) }

        val directInventory = STAY.map { fixture.inventory(DELUXE_DOUBLE, it) }
        val directSnapshots = fixture.snapshots().filter { it.stayDate in STAY }

        assertOk(
            cancelledBody(PARTNER, partner.channelReservationId, stored = partner),
            api.cancel(PARTNER, partner.channelReservationId),
        )

        assertEquals("CANCELLED", fixture.reservation(PARTNER, partner.channelReservationId)?.status)
        assertEquals("CANCELLED", fixture.reservation(DIRECT, direct.channelReservationId)?.status)
        assertEquals(SOLD_BEFORE, fixture.inventory(DELUXE_DOUBLE, partnerDate)?.sold)
        assertEquals(directInventory, STAY.map { fixture.inventory(DELUXE_DOUBLE, it) })
        assertEquals(directSnapshots, fixture.snapshots().filter { it.stayDate in STAY })
    }

    /**
     * Not a scenario of docs/scenarios.md: rule 4 under contention. Two different reservations wait on
     * the same held inventory row and deduct it one after the other; then their cancels wait on it and
     * restore it one after the other. Each snapshot must carry the remainder its own update returned,
     * so consecutive versions differ by one room. An implementation that reads the remainder before its
     * update reads the same value in both and announces it twice.
     */
    @Test
    fun `snapshots carry the remainder each update returned when two reservations wait on one row`() {
        val first = request.copy(channelReservationId = "D-WAIT-1")
        val second = request.copy(channelReservationId = "D-WAIT-2")

        val creates = callTogetherOnHeldCheckIn({ api.create(DIRECT, first) }, { api.create(DIRECT, second) })
        assertOk(confirmedBody(DIRECT, first), creates[0])
        assertOk(confirmedBody(DIRECT, second), creates[1])
        val cancels =
            callTogetherOnHeldCheckIn(
                { api.cancel(DIRECT, first.channelReservationId) },
                { api.cancel(DIRECT, second.channelReservationId) },
            )
        assertOk(cancelledBody(DIRECT, first.channelReservationId, stored = first), cancels[0])
        assertOk(cancelledBody(DIRECT, second.channelReservationId, stored = second), cancels[1])

        val channels = fixture.channelCodes()
        val remainders = listOf(1L to -1, 2L to -2, 3L to -1, 4L to 0)
        assertSameSnapshots(
            STAY.flatMap { date ->
                remainders.flatMap { (version, change) ->
                    snapshotsOfChange(channels, DELUXE_DOUBLE, date, version, available = TOTAL - SOLD_BEFORE + change)
                }
            },
            fixture.snapshots(),
        )
    }

    /**
     * Not a scenario of docs/scenarios.md: the inventory part of rule 3. The test holds the second
     * night of the stay; a create, and later a cancel, waits there. While it waits, the first night must
     * already be locked by that request. A request that went through the nights in another order would
     * wait on the second night holding nothing, and two such paths can deadlock each other.
     */
    @Test
    fun `create and cancel lock inventory rows in ascending date order`() {
        val created = callWhileSecondNightHeld { api.create(DIRECT, request) }
        assertFalse(created.firstNightFree, "a create waiting on the second night should hold the first")
        assertOk(confirmedBody(DIRECT, request), created.response)

        val cancelled = callWhileSecondNightHeld { api.cancel(DIRECT, request.channelReservationId) }
        assertFalse(cancelled.firstNightFree, "a cancel waiting on the second night should hold the first")
        assertOk(cancelledBody(DIRECT, request.channelReservationId, stored = request), cancelled.response)
    }

    /** Runs [calls] together while the test holds the check-in row, and releases it once all of them wait there. */
    private fun callTogetherOnHeldCheckIn(vararg calls: () -> ApiResponse): List<ApiResponse> =
        RowLock.onInventory(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), CHECK_IN).use { lock ->
            runner.start(calls.toList()).use { running ->
                val waits =
                    lock.releaseIfFails {
                        lockWaitProbe.awaitWaitingBackends(expected = calls.size)
                        lockWaitProbe.lockWaits()
                    }
                lock.release()
                waits.forEach { assertTrue(it.runs("update room_inventory"), "a request should wait on the row: $it") }
                running.await().map { it.getOrThrow() }
            }
        }

    private data class SecondNightWait(
        val firstNightFree: Boolean,
        val response: ApiResponse,
    )

    private fun callWhileSecondNightHeld(call: () -> ApiResponse): SecondNightWait {
        val roomTypeId = fixture.roomTypeId(DELUXE_DOUBLE)
        return RowLock.onInventory(dataSource, roomTypeId, STAY[1]).use { lock ->
            runner.start(listOf(call)).use { running ->
                val firstNightFree =
                    lock.releaseIfFails {
                        lockWaitProbe.awaitWaitingBackends(expected = 1)
                        val wait = lockWaitProbe.lockWaits().single()
                        assertTrue(wait.runs("update room_inventory"), "the request should wait on a row: $wait")
                        RowLock.isInventoryRowFree(dataSource, roomTypeId, STAY[0])
                    }
                lock.release()
                SecondNightWait(firstNightFree, running.await().single().getOrThrow())
            }
        }
    }

    /**
     * Exactly one create was evaluated: one confirmed reservation, one deduction per stay date, and
     * one snapshot per channel for each of those deductions.
     */
    private fun assertDeductedOnce() {
        assertEquals(1, fixture.reservationCount())
        assertStoredConfirmed(DIRECT, request)
        STAY.forEach {
            assertEquals(InventoryRow(TOTAL, SOLD_BEFORE + 1, version = 1), fixture.inventory(DELUXE_DOUBLE, it))
        }
        assertEquals(
            STAY.map { StayDateRow(it, deducted = true, inventoryVersion = 1) },
            fixture.stayDates(DIRECT, request.channelReservationId),
        )
        val channels = fixture.channelCodes()
        assertSameSnapshots(
            STAY.flatMap {
                snapshotsOfChange(channels, DELUXE_DOUBLE, it, version = 1, available = TOTAL - SOLD_BEFORE - 1)
            },
            fixture.snapshots(),
        )
    }

    /**
     * One request inserted the key and waits on the inventory row held by the test (rule 3: key row
     * first, then inventory). Every other request waits on that request inside its key INSERT, not on
     * the inventory row and not on the lock holder.
     */
    private fun assertOneCreatorAndDuplicatesOnItsKey(
        waits: List<LockWait>,
        lockHolderPid: Int,
    ) {
        val creators = waits.filter { lockHolderPid in it.blockedBy }
        assertEquals(1, creators.size, "requests waiting on the held inventory row: $waits")
        val creator = creators.single()
        assertTrue(creator.runs("update room_inventory"), "the creator should wait in its inventory update: $creator")
        (waits - creator).forEach { duplicate ->
            assertTrue(creator.pid in duplicate.blockedBy, "a duplicate should wait for the creator: $duplicate")
            assertTrue(
                duplicate.runs("insert into reservation"),
                "a duplicate should wait in its key insert: $duplicate",
            )
        }
    }

    /** The key is stored as confirmed with the room info of [request] and a payload hash. */
    private fun assertStoredConfirmed(
        channel: String,
        request: CreateRequest,
    ) {
        val stored = assertNotNull(fixture.reservation(channel, request.channelReservationId))
        assertNotNull(stored.payloadHash, "a confirmed reservation needs its payload hash for rule 2")
        assertEquals(
            StoredReservation("CONFIRMED", request.roomTypeCode, request.checkIn, request.checkOut, stored.payloadHash),
            stored,
        )
    }

    private data class Observed(
        val lockHolderPid: Int,
        val lockWaits: List<LockWait>,
    )

    /** Everything a refused or replayed request must leave as it was. */
    private data class Tables(
        val reservations: Int,
        val stored: StoredReservation?,
        val inventory: List<InventoryRow?>,
        val outboxRows: Int,
    )

    private fun observeTables(): Tables =
        Tables(
            reservations = fixture.reservationCount(),
            stored = fixture.reservation(DIRECT, request.channelReservationId),
            inventory =
                (STAY + CHECK_OUT).map { fixture.inventory(DELUXE_DOUBLE, it) } +
                    STAY.map { fixture.inventory(STANDARD_DOUBLE, it) },
            outboxRows = fixture.outboxRowCount(),
        )
}
