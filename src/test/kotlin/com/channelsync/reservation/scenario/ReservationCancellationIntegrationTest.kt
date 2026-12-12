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
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.RowLock
import com.channelsync.reservation.support.SnapshotRow
import com.channelsync.reservation.support.StoredReservation
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private val CHECK_IN: LocalDate = LocalDate.of(2026, 12, 25)
private val CHECK_OUT: LocalDate = LocalDate.of(2026, 12, 27)
private val STAY: List<LocalDate> = stayDatesOf(CHECK_IN, CHECK_OUT)

// Large enough for every racing create to hold a room at the same moment: in this task a create that
// finds no room fails instead of being rejected, and rejection is not what these tests are about.
private const val TOTAL = 30
private const val SOLD_BEFORE = 3
private const val REPEATED_CANCELS = 3
private const val RACING_KEYS = 20

private val CANCEL_BEFORE_CREATE = StoredReservation("CANCELLED_BEFORE_CREATE", null, null, null, null)

/**
 * Scenarios around cancellation: a cancel before its create, a create after its cancel, repeated
 * cancels, and a create and a cancel of the same key at the same time.
 */
@IntegrationTest
class ReservationCancellationIntegrationTest(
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
    fun `취소 선도착`() {
        val id = request.channelReservationId

        assertOk(cancelledBody(DIRECT, id, stored = null), api.cancel(DIRECT, id))
        assertEquals(CANCEL_BEFORE_CREATE, fixture.reservation(DIRECT, id))
        assertInventoryUntouched()

        assertOk(alreadyCancelledBody(DIRECT, id, stored = null), api.create(DIRECT, request))
        assertEquals(1, fixture.reservationCount())
        assertEquals(CANCEL_BEFORE_CREATE, fixture.reservation(DIRECT, id))
        assertInventoryUntouched()
    }

    /**
     * A create for a cancelled key is answered by the state, not by its payload: the same payload is
     * not replayed as a confirmation, and another payload is not a 409 (rule 2).
     */
    @Test
    fun `취소 후 늦은 중복 생성`() {
        val id = request.channelReservationId
        assertOk(confirmedBody(DIRECT, request), api.create(DIRECT, request))
        assertOk(cancelledBody(DIRECT, id, stored = request), api.cancel(DIRECT, id))
        val afterCancel = observeTables()

        assertOk(alreadyCancelledBody(DIRECT, id, stored = request), api.create(DIRECT, request))
        assertOk(
            alreadyCancelledBody(DIRECT, id, stored = request),
            api.create(DIRECT, request.copy(checkOut = CHECK_OUT.plusDays(1))),
        )

        assertEquals(afterCancel, observeTables())
        assertLedgerBack(version = 2)
    }

    /**
     * Two parts: cancels sent one after another, then cancels that arrive together.
     *
     * For the second part the test holds the reservation row with a plain row lock, so every cancel
     * finds the key and has to wait in its locking read of the row (rule 1). When the lock is released
     * the first cancel restores the rooms and the others read the cancelled row. An implementation that
     * reads the row without FOR UPDATE lets all of them read it confirmed, and each one restores the
     * rooms again.
     */
    @Test
    fun `중복 취소`() {
        val id = request.channelReservationId
        assertOk(confirmedBody(DIRECT, request), api.create(DIRECT, request))

        val responses = List(REPEATED_CANCELS) { api.cancel(DIRECT, id) }

        responses.forEach { assertOk(cancelledBody(DIRECT, id, stored = request), it) }
        assertEquals("CANCELLED", fixture.reservation(DIRECT, id)?.status)
        // One deduction and one restore per date: version 2, the rooms sold before are back.
        assertLedgerBack(version = 2)
        val channels = fixture.channelCodes()
        assertSameSnapshots(STAY.flatMap { deductedAndRestored(channels, it, firstVersion = 1) }, fixture.snapshots())

        val together = request.copy(channelReservationId = "D-TOGETHER")
        assertOk(confirmedBody(DIRECT, together), api.create(DIRECT, together))
        val (waits, cancels) = cancelTogetherOnLockedRow(together.channelReservationId)

        assertEquals(REPEATED_CANCELS, waits.size, "every cancel should wait on the reservation row: $waits")
        waits.forEach { assertTrue(it.runs("for update"), "a cancel should wait in its locking read: $it") }
        cancels.forEach { assertOk(cancelledBody(DIRECT, together.channelReservationId, stored = together), it) }
        // A second deduction and a single restore: version 4.
        assertLedgerBack(version = 4)
        assertSameSnapshots(
            STAY.flatMap { deductedAndRestored(channels, it, firstVersion = 1) + deductedAndRestored(channels, it, 3) },
            fixture.snapshots(),
        )
    }

    /**
     * Two parts, one per way the arrival can go.
     *
     * First, deterministic: the create inserts the key and waits on an inventory row held by the test;
     * the cancel arrives while the create is in flight and has to wait on the create's key. When the
     * create commits, the cancel finds the confirmed reservation and restores it.
     *
     * Then [RACING_KEYS] keys whose create and cancel leave the start gate together, so the database
     * picks the order per key. A cancel that wins inserts the key as cancelled-before-create, and the
     * create that waited behind it sees that row. Whatever the order, each key ends cancelled and the
     * ledger ends with the rooms it started with.
     */
    @Test
    fun `생성·취소 동시 도착`() {
        val raced = request.copy(channelReservationId = "D-RACE")
        val race = createInFlightThenCancel(raced)

        assertCancelWaitedOnCreatorKey(race)
        assertOk(confirmedBody(DIRECT, raced), race.create)
        assertOk(cancelledBody(DIRECT, raced.channelReservationId, stored = raced), race.cancel)
        assertEquals("CANCELLED", fixture.reservation(DIRECT, raced.channelReservationId)?.status)
        assertLedgerBack(version = 2)

        val keys = List(RACING_KEYS) { request.copy(channelReservationId = "D-GATE-$it") }
        val results =
            runner
                .runConcurrently(
                    keys.flatMap { key ->
                        listOf({ api.create(DIRECT, key) }, { api.cancel(DIRECT, key.channelReservationId) })
                    },
                ).map { it.getOrThrow() }
        val createdFirst =
            keys.withIndex().count { (index, key) ->
                assertEndedCancelled(key, create = results[2 * index], cancel = results[2 * index + 1])
            }

        val changes = 2L + 2L * createdFirst
        assertLedgerBack(version = changes)
        val channels = fixture.channelCodes()
        val snapshotChannels = fixture.snapshots().groupBy({ it.stayDate to it.version }, { it.targetChannel })
        assertEquals(
            STAY.flatMap { date -> (1..changes).map { (date to it) to channels } }.toMap(),
            snapshotChannels.mapValues { it.value.toSet() },
        )
    }

    private fun deductedAndRestored(
        channels: Set<String>,
        date: LocalDate,
        firstVersion: Long,
    ): List<SnapshotRow> =
        snapshotsOfChange(channels, DELUXE_DOUBLE, date, firstVersion, available = TOTAL - SOLD_BEFORE - 1) +
            snapshotsOfChange(channels, DELUXE_DOUBLE, date, firstVersion + 1, available = TOTAL - SOLD_BEFORE)

    private fun cancelTogetherOnLockedRow(id: String): Pair<List<LockWait>, List<ApiResponse>> =
        RowLock.onReservation(dataSource, DIRECT, id).use { lock ->
            runner.start(List(REPEATED_CANCELS) { { api.cancel(DIRECT, id) } }).use { running ->
                val waits =
                    lock.releaseIfFails {
                        lockWaitProbe.awaitWaitingBackends(expected = REPEATED_CANCELS)
                        lockWaitProbe.lockWaits()
                    }
                lock.release()
                waits to running.await().map { it.getOrThrow() }
            }
        }

    private data class Race(
        val lockHolderPid: Int,
        val lockWaits: List<LockWait>,
        val create: ApiResponse,
        val cancel: ApiResponse,
    )

    private fun createInFlightThenCancel(raced: CreateRequest): Race =
        RowLock.onInventory(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), CHECK_IN).use { lock ->
            runner.start(listOf { api.create(DIRECT, raced) }).use { create ->
                lock.releaseIfFails { lockWaitProbe.awaitWaitingBackends(expected = 1) }
                runner.start(listOf { api.cancel(DIRECT, raced.channelReservationId) }).use { cancel ->
                    val waits =
                        lock.releaseIfFails {
                            lockWaitProbe.awaitWaitingBackends(expected = 2)
                            lockWaitProbe.lockWaits()
                        }
                    lock.release()
                    Race(lock.pid, waits, create.await().single().getOrThrow(), cancel.await().single().getOrThrow())
                }
            }
        }

    /** The create waits in its inventory update on the held row; the cancel waits on the create in its key insert. */
    private fun assertCancelWaitedOnCreatorKey(race: Race) {
        val create = race.lockWaits.single { race.lockHolderPid in it.blockedBy }
        assertTrue(create.runs("update room_inventory"), "the create should wait in its inventory update: $create")
        val cancel = (race.lockWaits - create).single()
        assertTrue(create.pid in cancel.blockedBy, "the cancel should wait for the create: $cancel")
        assertTrue(cancel.runs("insert into reservation"), "the cancel should wait in its key insert: $cancel")
    }

    /**
     * Checks one key of the start-gate race and returns whether its create came first.
     *
     * Create first: confirmed, then cancelled and restored. Cancel first: the key is stored as
     * cancelled-before-create without room info, and the create is refused as already cancelled.
     */
    private fun assertEndedCancelled(
        key: CreateRequest,
        create: ApiResponse,
        cancel: ApiResponse,
    ): Boolean {
        val id = key.channelReservationId
        val createdFirst = create.status == 200 && create.body == confirmedBody(DIRECT, key)
        if (createdFirst) {
            assertOk(cancelledBody(DIRECT, id, stored = key), cancel)
            assertEquals("CANCELLED", fixture.reservation(DIRECT, id)?.status)
        } else {
            assertOk(alreadyCancelledBody(DIRECT, id, stored = null), create)
            assertOk(cancelledBody(DIRECT, id, stored = null), cancel)
            assertEquals(CANCEL_BEFORE_CREATE, fixture.reservation(DIRECT, id))
        }
        return createdFirst
    }

    /** Every stay date holds the rooms it started with, after [version] changes. */
    private fun assertLedgerBack(version: Long) {
        STAY.forEach { assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, version), fixture.inventory(DELUXE_DOUBLE, it)) }
    }

    private fun assertInventoryUntouched() {
        assertLedgerBack(version = 0)
        assertEquals(0, fixture.outboxRowCount())
    }

    /** Everything a create for a cancelled key must leave as it was. */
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
            inventory = STAY.map { fixture.inventory(DELUXE_DOUBLE, it) },
            outboxRows = fixture.outboxRowCount(),
        )
}
