package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.reservation.service.DeadlockRetry
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.DeadlockInjector
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.InventoryCall
import com.channelsync.reservation.support.InventoryRow
import com.channelsync.reservation.support.LOCK_NOT_AVAILABLE
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.RAISED_EXCEPTION
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.StayDateRow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val CHECK_IN: LocalDate = LocalDate.of(2027, 4, 1)
private val CHECK_OUT: LocalDate = CHECK_IN.plusDays(2)
private val STAY: List<LocalDate> = stayDatesOf(CHECK_IN, CHECK_OUT)

private const val TOTAL = 5
private const val SOLD_BEFORE = 2

/**
 * Not a scenario of docs/scenarios.md. Rule 3 keeps a retry of deadlocked transactions (40P01) as a
 * safety net, bounded and outside the transaction boundary. The scenarios never deadlock, so the
 * [DeadlockInjector] raises a real 40P01 inside the application's transaction.
 *
 * - The deadlock is raised on the second night, after the first one was updated. A retry of the whole
 *   transaction starts over from the first night in a new database transaction; a retry of the failed
 *   statement alone, e.g. behind a savepoint, keeps the first night locked and runs in the same one.
 * - Only deadlocks are retried. Another failure, such as a lock that could not be taken (55P03), is
 *   answered at once.
 * - A retry that captures the received time again would store a time after the first attempt.
 * - An unbounded retry never answers; one that gives up must leave nothing behind.
 *
 * Each test also checks the retry count that later tasks read (04 "겹치는 연박 경합", 07 L1): one per
 * attempt after a deadlock.
 */
@IntegrationTest
class DeadlockRetryIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val injector: DeadlockInjector,
    @Autowired private val deadlockRetry: DeadlockRetry,
    @Value("\${local.server.port}") port: Int,
    @Value("\${reservation.deadlock-retry.max-attempts:3}") private val maxAttempts: Int,
) {
    private val api = ReservationApi(port)
    private val request = CreateRequest("D-0001", DELUXE_DOUBLE, CHECK_IN, CHECK_OUT)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        STAY.forEach { fixture.openInventory(DELUXE_DOUBLE, it, total = TOTAL, sold = SOLD_BEFORE) }
    }

    @AfterEach
    fun disarmInjector() {
        injector.disarm()
    }

    @Test
    fun `retries a create that hit a deadlock in a new transaction and keeps the first received time`() {
        injector.arm(failures = 1, passes = 1)
        val retriesBefore = deadlockRetry.retries

        val response = api.create(DIRECT, request)

        assertOk(confirmedBody(DIRECT, request), response)
        assertEquals(1, deadlockRetry.retries - retriesBefore, "retries counted")
        assertRetriedFromScratchInNewTransaction(injector.inventoryCalls)
        STAY.forEach { assertEquals(InventoryRow(TOTAL, SOLD_BEFORE + 1, 1), fixture.inventory(DELUXE_DOUBLE, it)) }
        assertEquals(STAY.map { StayDateRow(it, true, 1) }, fixture.stayDates(DIRECT, request.channelReservationId))
        assertSameSnapshots(
            STAY.flatMap { snapshotsOfChange(fixture.channelCodes(), DELUXE_DOUBLE, it, 1, TOTAL - SOLD_BEFORE - 1) },
            fixture.snapshots(),
        )
        val failedAt = assertNotNull(injector.firstFailureAt)
        val receivedAt = assertNotNull(fixture.receivedAt(DIRECT, request.channelReservationId))
        assertTrue(receivedAt < failedAt, "received at $receivedAt, after the first attempt failed at $failedAt")
    }

    @Test
    fun `retries a cancel that hit a deadlock in a new transaction`() {
        assertOk(confirmedBody(DIRECT, request), api.create(DIRECT, request))
        injector.arm(failures = 1, passes = 1)
        val retriesBefore = deadlockRetry.retries

        val response = api.cancel(DIRECT, request.channelReservationId)

        assertOk(cancelledBody(DIRECT, request.channelReservationId, stored = request), response)
        assertEquals(1, deadlockRetry.retries - retriesBefore, "retries counted")
        assertRetriedFromScratchInNewTransaction(injector.inventoryCalls)
        assertEquals("CANCELLED", fixture.reservation(DIRECT, request.channelReservationId)?.status)
        STAY.forEach { assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 2), fixture.inventory(DELUXE_DOUBLE, it)) }
        assertEquals(STAY.size * 2 * fixture.channelCodes().size, fixture.snapshots().size)
    }

    @Test
    fun `does not retry a failure that is not a deadlock`() {
        injector.arm(failures = 1, sqlState = LOCK_NOT_AVAILABLE)
        val retriesBefore = deadlockRetry.retries

        val response = api.create(DIRECT, request)

        assertTrue(response.status in SERVER_ERRORS, "expected a server error, got $response")
        assertEquals(1, injector.inventoryCalls.size, "a single attempt")
        assertEquals(0, deadlockRetry.retries - retriesBefore, "retries counted")
        assertNull(fixture.reservation(DIRECT, request.channelReservationId))
        STAY.forEach { assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, it)) }
        assertEquals(0, fixture.outboxRowCount())
    }

    /**
     * What every retry relies on: a failed attempt leaves nothing, the outbox included. The failure comes
     * after the snapshots were written and is not a deadlock, so it is answered without a retry. An
     * outbox written in a transaction of its own would keep its rows and announce rooms nobody took.
     */
    @Test
    fun `rolls back the outbox with the reservation when the transaction fails after writing it`() {
        injector.armAfterSnapshots(RAISED_EXCEPTION)
        val retriesBefore = deadlockRetry.retries

        val response = api.create(DIRECT, request)

        assertTrue(response.status in SERVER_ERRORS, "expected a server error, got $response")
        assertEquals(0, deadlockRetry.retries - retriesBefore, "retries counted")
        assertNull(fixture.reservation(DIRECT, request.channelReservationId))
        STAY.forEach { assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, it)) }
        assertEquals(0, fixture.outboxRowCount())
    }

    /**
     * The same for a cancel: its snapshots are written after the restore, so a failure right after them
     * must take back the restore as well. A snapshot committed apart from the restore would tell the
     * channels about rooms that the still confirmed reservation holds. The resend then restores and
     * writes the snapshots exactly once.
     */
    @Test
    fun `rolls back a cancel with its snapshots when the transaction fails after writing them`() {
        assertOk(confirmedBody(DIRECT, request), api.create(DIRECT, request))
        val ledgerBefore = STAY.map { fixture.inventory(DELUXE_DOUBLE, it) }
        val snapshotsBefore = fixture.snapshots()
        injector.armAfterSnapshots(RAISED_EXCEPTION)
        val retriesBefore = deadlockRetry.retries

        val failed = api.cancel(DIRECT, request.channelReservationId)

        assertTrue(failed.status in SERVER_ERRORS, "expected a server error, got $failed")
        assertEquals(0, deadlockRetry.retries - retriesBefore, "retries counted")
        assertEquals("CONFIRMED", fixture.reservation(DIRECT, request.channelReservationId)?.status)
        assertEquals(ledgerBefore, STAY.map { fixture.inventory(DELUXE_DOUBLE, it) })
        assertSameSnapshots(snapshotsBefore, fixture.snapshots())

        injector.disarm()
        repeat(2) {
            assertOk(
                cancelledBody(DIRECT, request.channelReservationId, stored = request),
                api.cancel(DIRECT, request.channelReservationId),
            )
        }

        STAY.forEach { assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 2), fixture.inventory(DELUXE_DOUBLE, it)) }
        val channels = fixture.channelCodes()
        val restored = STAY.flatMap { snapshotsOfChange(channels, DELUXE_DOUBLE, it, 2, TOTAL - SOLD_BEFORE) }
        assertSameSnapshots(snapshotsBefore + restored, fixture.snapshots())
    }

    /**
     * The same for a notify reservation and its alert. The failure comes right after the alert was
     * written. An alert written apart from the reservation would survive the failure, or be lost when the
     * reservation committed without it: a resend of the key then gets the stored confirmation and never
     * writes the alert again. So the resend after the failure must deduct and alert exactly once.
     */
    @Test
    fun `rolls back a notify reservation with its alert when the transaction fails after writing the alert`() {
        STAY.forEach { fixture.setTotal(DELUXE_DOUBLE, it, SOLD_BEFORE) }
        val notice = CreateRequest("N-0001", DELUXE_DOUBLE, CHECK_IN, CHECK_OUT)
        injector.armAfterAlert(RAISED_EXCEPTION)
        val retriesBefore = deadlockRetry.retries

        val failed = api.create(OTA_A, notice)

        assertTrue(failed.status in SERVER_ERRORS, "expected a server error, got $failed")
        assertEquals(0, deadlockRetry.retries - retriesBefore, "retries counted")
        assertNull(fixture.reservation(OTA_A, notice.channelReservationId))
        STAY.forEach { assertEquals(InventoryRow(SOLD_BEFORE, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, it)) }
        assertEquals(0, fixture.outboxRowCount())

        injector.disarm()
        repeat(2) { assertOk(confirmedBody(OTA_A, notice), api.create(OTA_A, notice)) }

        val oversoldOnce = InventoryRow(SOLD_BEFORE, SOLD_BEFORE + 1, 1)
        STAY.forEach { assertEquals(oversoldOnce, fixture.inventory(DELUXE_DOUBLE, it)) }
        val alert = fixture.alerts().singleOrNull() ?: error("expected one alert: ${fixture.alerts()}")
        assertAlert(
            OTA_A,
            notice,
            STAY.map { oversold(it, by = 1) },
            fixture.detection(OTA_A, notice.channelReservationId),
            alert,
        )
    }

    @Test
    fun `gives up after the configured attempts and leaves nothing behind`() {
        injector.arm(failures = Int.MAX_VALUE)
        val retriesBefore = deadlockRetry.retries

        val response = api.create(DIRECT, request)

        assertTrue(response.status in SERVER_ERRORS, "expected a server error, got $response")
        val calls = injector.inventoryCalls
        assertEquals(maxAttempts, calls.size, "one failed update per attempt")
        assertEquals(maxAttempts, calls.map { it.transactionId }.toSet().size, "one transaction per attempt")
        assertEquals(maxAttempts - 1L, deadlockRetry.retries - retriesBefore, "retries counted")
        assertNull(fixture.reservation(DIRECT, request.channelReservationId))
        STAY.forEach { assertEquals(InventoryRow(TOTAL, SOLD_BEFORE, 0), fixture.inventory(DELUXE_DOUBLE, it)) }
        assertEquals(0, fixture.outboxRowCount())
    }

    /** The first attempt updated the first night and failed on the second; the retry did both again. */
    private fun assertRetriedFromScratchInNewTransaction(calls: List<InventoryCall>) {
        assertEquals(STAY + STAY, calls.map { it.stayDate }, "nights updated, in call order")
        val (first, retry) = calls.chunked(STAY.size).map { attempt -> attempt.map { it.transactionId }.toSet() }
        assertEquals(1, first.size, "the first attempt runs in one transaction: $calls")
        assertEquals(1, retry.size, "the retry runs in one transaction: $calls")
        assertNotEquals(first, retry, "the retry must run in a new transaction: $calls")
    }

    private companion object {
        val SERVER_ERRORS = 500..599
    }
}
