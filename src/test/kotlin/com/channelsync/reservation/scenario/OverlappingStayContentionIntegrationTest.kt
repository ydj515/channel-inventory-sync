package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.reservation.service.DeadlockRetry
import com.channelsync.reservation.support.ApiResponse
import com.channelsync.reservation.support.ConcurrentRequestRunner
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.DeadlockInjector
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.InventoryCall
import com.channelsync.reservation.support.LedgerEntry
import com.channelsync.reservation.support.LedgerTable
import com.channelsync.reservation.support.LedgerWrite
import com.channelsync.reservation.support.LockWaitProbe
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.OTA_B
import com.channelsync.reservation.support.PARTNER
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.RowLock
import com.channelsync.reservation.support.SnapshotRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val NIGHTS: List<LocalDate> = List(4) { LocalDate.of(2027, 8, 1).plusDays(it.toLong()) }
private val CHECK_OUT: LocalDate = NIGHTS.last().plusDays(1)

private const val TOTAL = 4

private val PRE_RESERVE_CHANNELS = setOf(DIRECT, PARTNER)
private val CHANNELS = listOf(DIRECT, OTA_A, PARTNER, OTA_B)

/** Stays that overlap on some nights only, as (first night, check-out). */
private val STAYS: List<Pair<LocalDate, LocalDate>> =
    listOf(
        NIGHTS[0] to NIGHTS[2],
        NIGHTS[1] to NIGHTS[3],
        NIGHTS[2] to CHECK_OUT,
        NIGHTS[0] to CHECK_OUT,
        NIGHTS[1] to CHECK_OUT,
        NIGHTS[0] to NIGHTS[3],
    )

/** One request of the run: a create, or a cancel of a reservation confirmed before the run. */
private data class Sent(
    val channel: String,
    val request: CreateRequest,
    val cancel: Boolean,
)

/**
 * Creates and cancels of stays that overlap on some nights, from both channel types, all at once.
 *
 * Creates deduct and cancels restore one night at a time in ascending date order (rule 3), so two
 * requests never wait for each other in opposite orders. A deadlock would still end in a success here,
 * because the retry of rule 3 hides it; the scenario therefore counts the retries instead of server
 * errors. The test holds every night until all requests wait in an inventory update, then lets them go
 * together, so requests that lock the nights in opposite orders would meet.
 *
 * A run without a deadlock does not prove the order, though: requests that lock in opposite orders
 * only deadlock when they happen to interleave. So the test also records every inventory update with
 * its database transaction and checks that each transaction updated its nights in ascending order, and
 * wrote the outbox only after its last inventory update.
 *
 * The ledger is replayed from what the requests left behind: every deduction is a stay date row with
 * the version its update returned, and every other version of a night is a restore by a cancel. Walking
 * the versions of a night in order gives the rooms sold after each change, which is what each
 * snapshot, each pre-reserve confirmation and each notify detection must agree with.
 *
 * The constructor takes one more collaborator than detekt allows; grouping them would only hide what
 * the test uses.
 */
@Suppress("LongParameterList")
@IntegrationTest
class OverlappingStayContentionIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val runner: ConcurrentRequestRunner,
    @Autowired private val lockWaitProbe: LockWaitProbe,
    @Autowired private val dataSource: DataSource,
    @Autowired private val deadlockRetry: DeadlockRetry,
    @Autowired private val injector: DeadlockInjector,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    /** Confirmed before the run, then cancelled during it. */
    private val confirmedBefore: List<Sent> =
        listOf(
            Sent(DIRECT, CreateRequest("C-P0", DELUXE_DOUBLE, NIGHTS[0], NIGHTS[2]), cancel = true),
            Sent(PARTNER, CreateRequest("C-P1", DELUXE_DOUBLE, NIGHTS[1], CHECK_OUT), cancel = true),
            Sent(OTA_A, CreateRequest("C-N0", DELUXE_DOUBLE, NIGHTS[0], NIGHTS[3]), cancel = true),
            Sent(OTA_B, CreateRequest("C-N1", DELUXE_DOUBLE, NIGHTS[2], CHECK_OUT), cancel = true),
        )

    /** Every stay with every channel once. */
    private val creates: List<Sent> =
        List(STAYS.size * CHANNELS.size) { index ->
            val (checkIn, checkOut) = STAYS[index % STAYS.size]
            val channel = CHANNELS[index / STAYS.size]
            val request = CreateRequest("X-${"$index".padStart(4, '0')}", DELUXE_DOUBLE, checkIn, checkOut)
            Sent(channel, request, cancel = false)
        }

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        NIGHTS.forEach { fixture.openInventory(DELUXE_DOUBLE, it, total = TOTAL) }
    }

    @AfterEach
    fun disarmInjector() {
        injector.disarm()
    }

    @Test
    fun `겹치는 연박 경합`() {
        confirmedBefore.forEach { (channel, request) ->
            assertOk(confirmedBody(channel, request), api.create(channel, request))
        }
        val sent = creates + confirmedBefore
        val retriesBefore = deadlockRetry.retries
        // Armed without failures: only starts a fresh record of inventory updates.
        injector.arm(failures = 0)

        val (waits, responses) =
            RowLock.onInventoryDates(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), NIGHTS).use { lock ->
                runner.start(sent.map { { send(it) } }).use { running ->
                    val waits =
                        lock.releaseIfFails {
                            lockWaitProbe.awaitWaitingBackends(expected = sent.size)
                            lockWaitProbe.lockWaits()
                        }
                    lock.release()
                    // getOrThrow: a request that timed out or failed to connect fails the test as well.
                    waits to running.await().map { it.getOrThrow() }
                }
            }

        waits.forEach {
            assertTrue(it.runs("update room_inventory"), "a request should wait in an inventory update: $it")
        }
        // The order is checked first: a reversed order fails here whether or not it happened to deadlock.
        assertAscendingLockOrder(injector.inventoryCalls)
        assertOutboxAfterInventory(injector.ledgerWrites)
        assertEquals(0, deadlockRetry.retries - retriesBefore, "deadlocks retried")
        val confirmedNow = sent.zip(responses).filter { (it, response) -> assertAnswer(it, response) }.map { it.first }

        val stored = confirmedBefore + confirmedNow
        val entries = fixture.ledgerEntries(DELUXE_DOUBLE)
        assertNoPartialDeduction(stored, entries)
        assertEquals(stored.size, fixture.reservationCount())

        val detected = replayLedger(entries)
        assertTrue(detected.isNotEmpty(), "the notices should have oversold some night")
        assertDetections(stored, entries, detected)
    }

    /** Each transaction updated each of its nights once, in ascending date order (rule 3). */
    private fun assertAscendingLockOrder(calls: List<InventoryCall>) {
        val byTransaction = calls.groupBy({ it.transactionId }, { it.stayDate })
        assertEquals(creates.size + confirmedBefore.size, byTransaction.size, "transactions that updated the ledger")
        byTransaction.forEach { (transactionId, nights) ->
            assertEquals(nights.sorted().distinct(), nights, "nights of transaction $transactionId in update order")
        }
    }

    /**
     * A transaction locks every night before it writes the outbox (rule 3). A snapshot written inside
     * the deduction loop leaves the same rows behind, so only the order of the writes tells it apart.
     */
    private fun assertOutboxAfterInventory(writes: List<LedgerWrite>) {
        writes.groupBy({ it.transactionId }, { it.table }).forEach { (transactionId, tables) ->
            val firstOutbox = tables.indexOf(LedgerTable.OUTBOX)
            if (firstOutbox >= 0) {
                assertEquals(
                    emptyList(),
                    tables.drop(firstOutbox).filter { it == LedgerTable.INVENTORY },
                    "inventory updated after the outbox in transaction $transactionId: $tables",
                )
            }
        }
    }

    private fun send(sent: Sent): ApiResponse =
        if (sent.cancel) {
            api.cancel(sent.channel, sent.request.channelReservationId)
        } else {
            api.create(sent.channel, sent.request)
        }

    /** Checks the answer to one request; returns whether a create was confirmed. */
    private fun assertAnswer(
        sent: Sent,
        response: ApiResponse,
    ): Boolean {
        val (channel, request) = sent
        val confirmed =
            !sent.cancel &&
                (channel !in PRE_RESERVE_CHANNELS || response.body.get("result")?.stringValue() == "CONFIRMED")
        when {
            sent.cancel -> {
                assertOk(cancelledBody(channel, request.channelReservationId, stored = request), response)
            }

            confirmed -> {
                assertOk(confirmedBody(channel, request), response)
            }

            else -> {
                val failedStayDate =
                    LocalDate.parse(
                        response.body
                            .get("failedStayDate")
                            ?.stringValue()
                            .orEmpty(),
                    )
                val id = request.channelReservationId
                val nights = stayDatesOf(request.checkIn, request.checkOut)
                assertTrue(failedStayDate in nights, "refused on $failedStayDate, outside $nights")
                assertOk(rejectedBody(channel, id, "SOLD_OUT", failedStayDate), response)
                assertNull(fixture.reservation(channel, id), "a refusal must not store the key")
            }
        }
        return confirmed
    }

    /** Every stored reservation deducted every night of its stay, and nothing else did. */
    private fun assertNoPartialDeduction(
        stored: List<Sent>,
        entries: List<LedgerEntry>,
    ) {
        val byKey = entries.groupBy { it.channel to it.channelReservationId }
        assertEquals(stored.map { it.channel to it.request.channelReservationId }.toSet(), byKey.keys)
        stored.forEach { (channel, request, cancel) ->
            val rows = byKey.getValue(channel to request.channelReservationId)
            assertEquals(stayDatesOf(request.checkIn, request.checkOut), rows.map { it.stayDate }, "nights of $request")
            assertTrue(rows.all { it.deducted && it.inventoryVersion != null }, "partial deduction: $rows")
            assertEquals(if (cancel) "CANCELLED" else "CONFIRMED", rows.first().status)
        }
    }

    /**
     * Replays each night version by version and checks every snapshot against the rooms sold after its
     * change. A pre-reserve deduction must never leave more rooms sold than the total.
     *
     * @return the dates each notify reservation oversold, with the rooms over after its own deduction
     */
    private fun replayLedger(entries: List<LedgerEntry>): Map<Pair<String, String>, List<DetectedDate>> {
        val detected = mutableMapOf<Pair<String, String>, MutableList<DetectedDate>>()
        val expectedSnapshots = mutableListOf<SnapshotRow>()
        val channels = fixture.channelCodes()
        NIGHTS.forEach { night ->
            val ledger = checkNotNull(fixture.inventory(DELUXE_DOUBLE, night))
            val deductions = entries.filter { it.stayDate == night }.associateBy { checkNotNull(it.inventoryVersion) }
            assertEquals(
                entries.count { it.stayDate == night },
                deductions.size,
                "two deductions of $night returned the same version",
            )
            val cancelled = deductions.values.count { it.status == "CANCELLED" }
            assertEquals(deductions.size + cancelled, ledger.version.toInt(), "changes of $night")
            var sold = 0
            (1L..ledger.version).forEach { version ->
                val deduction = deductions[version]
                sold += if (deduction == null) -1 else 1
                if (deduction != null && deduction.channel in PRE_RESERVE_CHANNELS) {
                    assertTrue(sold <= TOTAL, "pre-reserve ${deduction.channelReservationId} oversold $night")
                }
                if (deduction != null && deduction.channel !in PRE_RESERVE_CHANNELS && sold > TOTAL) {
                    detected
                        .getOrPut(deduction.channel to deduction.channelReservationId) { mutableListOf() }
                        .add(oversold(night, by = sold - TOTAL))
                }
                expectedSnapshots += snapshotsOfChange(channels, DELUXE_DOUBLE, night, version, maxOf(TOTAL - sold, 0))
            }
            assertEquals(ledger.sold, sold, "rooms sold on $night")
        }
        assertSameSnapshots(expectedSnapshots, fixture.snapshots())
        return detected
    }

    /** Every oversold notify reservation, and only those, is marked and has one alert with its dates. */
    private fun assertDetections(
        stored: List<Sent>,
        entries: List<LedgerEntry>,
        detected: Map<Pair<String, String>, List<DetectedDate>>,
    ) {
        val overbooked = entries.filter { it.overbooked }.map { it.channel to it.channelReservationId }.toSet()
        assertEquals(detected.keys, overbooked, "reservations marked as overbooked")
        val alerts = fixture.alerts()
        assertEquals(detected.size, alerts.size, "one alert per overbooked reservation: $alerts")
        detected.forEach { (key, dates) ->
            val (channel, request) = stored.single { it.channel to it.request.channelReservationId == key }
            val alert =
                alerts.singleOrNull { it.channel to it.channelReservationId == key }
                    ?: error("no single alert for $key: $alerts")
            assertAlert(channel, request, dates.sortedBy { it.stayDate }, fixture.detection(channel, key.second), alert)
        }
    }
}
