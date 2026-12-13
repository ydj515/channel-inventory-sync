package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.outbox.service.OutboxPublisher
import com.channelsync.reservation.domain.outbox.model.InventorySnapshot
import com.channelsync.reservation.support.ChannelUnavailableException
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.DeliveryRow
import com.channelsync.reservation.support.FakeChannelReceiver
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.STANDARD_DOUBLE
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.env.Environment
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val NIGHT: LocalDate = LocalDate.of(2027, 9, 1)
private val SECOND_NIGHT: LocalDate = NIGHT.plusDays(1)

private const val TOTAL = 5

// Cap of the rows a test writes while a poll runs, so that a poll that never ends still ends the test.
private const val MAX_INFLOW = 20

// Far enough after a failure for every retry backoff to have passed, short of the exhausted interval.
private val NEXT_DAY: Duration = Duration.ofDays(1)

private const val DELIVERED = "DELIVERED"
private const val FAILED = "FAILED"
private const val PENDING = "PENDING"
private const val SUPERSEDED = "SUPERSEDED"

/**
 * "동기화 무유실" cases (1) to (5): the publisher delivers every snapshot, retries what failed, and
 * ends an old snapshot only with a higher version of the same channel, room type and night (rule 9).
 *
 * The polling scheduler is off in tests; each test calls [OutboxPublisher.publishDue] itself and passes
 * the time of the poll, so that a failed row becomes due without the test sleeping. A test that only
 * needs a poll at the present calls [OutboxPublisher.publishDueNow], as the scheduler does.
 */
@IntegrationTest
class SyncNoLossIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val publisher: OutboxPublisher,
    @Autowired private val channels: FakeChannelReceiver,
    @Autowired private val environment: Environment,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        channels.reset()
    }

    /**
     * Two nights give eight rows, one per channel and night. The first five calls fail: those rows are
     * kept as `FAILED` with a later retry time and skipped by a poll at the same time, and the rest are
     * delivered with their delivery time. A later poll delivers the five.
     */
    @Test
    fun `동기화 무유실 (1) 발행 어댑터가 처음 N회 예외`() {
        openNights(NIGHT, SECOND_NIGHT)
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT.plusDays(1)))
        val failures = 5
        channels.failNext(failures)
        val pollAt = fixture.databaseNow()

        val before = fixture.databaseNow()
        publisher.publishDue(pollAt)
        val after = fixture.databaseNow()

        val firstPoll = fixture.deliveries()
        assertEquals(2 * fixture.channelCodes().size, firstPoll.size)
        firstPoll.take(failures).forEach { row ->
            assertEquals(FAILED, row.status, "$row")
            assertEquals(1, row.attemptCount, "$row")
            assertTrue(row.nextRetryAt?.isAfter(pollAt) == true, "a failed row is retried later: $row")
            assertNull(row.deliveredAt, "$row")
        }
        firstPoll.drop(failures).forEach { assertDeliveredBetween(before, after, it) }

        publisher.publishDue(pollAt)
        assertEquals(firstPoll.size, channels.sendCalls.size, "a failed row is skipped until its retry time")

        publisher.publishDue(pollAt.plus(NEXT_DAY))

        fixture.deliveries().forEach { assertEquals(DELIVERED, it.status, "$it") }
        fixture.channelCodes().forEach { channel ->
            listOf(NIGHT, SECOND_NIGHT).forEach { night ->
                assertEquals(snapshot(channel, night, available = TOTAL - 1, version = 1), held(channel, night))
            }
        }
    }

    /**
     * Rows written while no publisher runs are all delivered by the first poll once it starts. There
     * are more of them than one batch, so the poll has to read on past the first batch.
     */
    @Test
    fun `동기화 무유실 (2) 발행기를 멈춘 상태에서 커밋 후 기동`() {
        val batchSize = environment.getRequiredProperty("reservation.outbox.publisher.batch-size", Int::class.java)
        val channelCount = fixture.channelCodes().size
        val nights = List(batchSize / channelCount + 2) { NIGHT.plusDays(it.toLong()) }
        openNights(*nights.toTypedArray())
        nights.forEachIndexed { index, night ->
            confirm(CreateRequest("D-${"$index".padStart(4, '0')}", DELUXE_DOUBLE, night, night.plusDays(1)))
        }
        val written = fixture.deliveries()
        assertTrue(written.size > batchSize, "more rows than one batch: ${written.size}")
        written.forEach { assertEquals(PENDING, it.status, "nothing is published while the publisher is stopped") }

        val before = fixture.databaseNow()
        publisher.publishDue(before)
        val after = fixture.databaseNow()

        fixture.deliveries().forEach { assertDeliveredBetween(before, after, it) }
        fixture.channelCodes().forEach { channel ->
            nights.forEach { night ->
                assertEquals(snapshot(channel, night, available = TOTAL - 1, version = 1), held(channel, night))
            }
        }
    }

    /**
     * Version 2 of a key is committed while a poll runs, after the poll fixed its upper bound. Version 1
     * is superseded and not sent, since its remainder is already stale; version 2 is sent in its place in
     * the same poll, although it is beyond the bound. Neither a stale remainder reaches the channel nor
     * does a key that keeps changing go without a snapshot for a poll.
     */
    @Test
    fun `동기화 무유실 (2) 발행기를 멈춘 상태에서 커밋 후 기동 (폴링 중에 커밋된 같은 키의 상위 버전을 낡은 버전 대신 같은 폴링에서 발행)`() {
        openNights(NIGHT)
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        val newer = mutableListOf<Long>()
        channels.beforeTaking { taking ->
            if (newer.isEmpty() && taking.channelCode != OTA_A) {
                newer += fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, NIGHT, TOTAL - 2, version = 2)
            }
        }

        publisher.publishDue(fixture.databaseNow())

        val older = fixture.deliveries().single { it.targetChannel == OTA_A && it.version == 1L }
        assertTrue(newer.single() > older.id, "version 2 was committed during the poll")
        assertEquals(SUPERSEDED, older.status, "$older")
        assertTrue(channels.sendCalls.none { it.channelCode == OTA_A && it.version == 1L }, "no stale remainder")
        assertEquals(DELIVERED, rowOf(newer.single()).status, "sent in the same poll")
        assertEquals(snapshot(OTA_A, NIGHT, available = TOTAL - 2, version = 2), held(OTA_A, NIGHT))
        fixture.deliveries().forEach { assertTrue(it.status in setOf(DELIVERED, SUPERSEDED), "published: $it") }
        fixture.channelCodes().forEach { assertNotNull(held(it, NIGHT), "$it took a snapshot in this poll") }
    }

    /**
     * The channel failed version 1, and version 2 of the same key is committed before the retry. Once
     * the channel is back, the retry does not send the failed version again: it is superseded by version
     * 2, which is delivered.
     */
    @Test
    fun `동기화 무유실 (4) 최신 버전이 FAILED가 된 뒤 어댑터 복구 (실패한 낡은 버전은 상위 버전으로 대체되고 다시 보내지 않음)`() {
        openNights(NIGHT)
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        channels.failChannel(OTA_A)

        publisher.publishDueNow()

        val failed = latestOf(OTA_A)
        assertEquals(FAILED, failed.status, "$failed")
        confirm(CreateRequest("D-0002", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        channels.recover(OTA_A)

        publisher.publishDue(assertNotNull(failed.nextRetryAt))

        assertEquals(SUPERSEDED, rowOf(failed.id).status, "the failed version is not sent again")
        assertEquals(1, channels.sendCalls.count { it.channelCode == OTA_A && it.version == 1L })
        assertEquals(DELIVERED, latestOf(OTA_A).status)
        assertEquals(snapshot(OTA_A, NIGHT, available = TOTAL - 2, version = 2), held(OTA_A, NIGHT))
    }

    /**
     * Two stale versions of a key are in the poll, and two higher ones are committed while it runs. The
     * first stale one is replaced by the highest, whose delivery fails; the second must not then be
     * replaced by the one in between, whose remainder is already stale. Once the retry is due, the highest
     * version is delivered and the one in between is superseded.
     */
    @Test
    fun `동기화 무유실 (4) 최신 버전이 FAILED가 된 뒤 어댑터 복구 (재시도를 기다리는 최신 버전 대신 낮은 버전을 보내지 않음)`() {
        fixture.insertSnapshotDelivery(DIRECT, DELUXE_DOUBLE, NIGHT, available = 3, version = 1)
        fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, NIGHT, available = 3, version = 1)
        fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, NIGHT, available = 2, version = 2)
        val committedDuringPoll = mutableListOf<Long>()
        channels.beforeTaking { taking ->
            if (committedDuringPoll.isEmpty() && taking.channelCode == DIRECT) {
                committedDuringPoll += fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, NIGHT, 1, version = 3)
                committedDuringPoll += fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, NIGHT, 0, version = 4)
            }
            if (taking.channelCode == OTA_A && taking.version == 4L && channels.sendCalls.count { it == taking } == 1) {
                throw ChannelUnavailableException("OTA_A refuses version 4 once")
            }
        }
        val pollAt = fixture.databaseNow()

        publisher.publishDue(pollAt)

        val (between, highest) = committedDuringPoll.map(::rowOf)
        assertEquals(FAILED, highest.status, "$highest")
        assertEquals(PENDING, between.status, "not sent in place of the highest: $between")
        assertTrue(channels.sendCalls.none { it.channelCode == OTA_A && it.version < 4L }, "${channels.sendCalls}")

        channels.beforeTaking(null)
        publisher.publishDue(pollAt.plus(NEXT_DAY))

        assertEquals(DELIVERED, rowOf(highest.id).status)
        assertEquals(SUPERSEDED, rowOf(between.id).status)
        assertEquals(snapshot(OTA_A, NIGHT, available = 0, version = 4), held(OTA_A, NIGHT))
    }

    /**
     * A poll that started long ago, as one that worked through a long backlog. The row failing at its end
     * still waits the whole backoff, counted from when it failed rather than from when the poll started.
     */
    @Test
    fun `동기화 무유실 (1) 발행 어댑터가 처음 N회 예외 (재시도 시각은 실패한 시각부터 셈)`() {
        val backoff =
            environment.getRequiredProperty("reservation.outbox.publisher.retry-backoff", Duration::class.java)
        openNights(NIGHT)
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        channels.failNext(1)
        val before = fixture.databaseNow()

        publisher.publishDue(before.minus(Duration.ofHours(1)))

        val failed = fixture.deliveries().single { it.status == FAILED }
        val retryAt = assertNotNull(failed.nextRetryAt)
        assertTrue(!retryAt.isBefore(before.plus(backoff)), "the backoff counts from the failure: $failed")

        publisher.publishDue(retryAt)

        fixture.deliveries().forEach { assertEquals(DELIVERED, it.status, "$it") }
    }

    /**
     * Version 2 of one channel's night is queued ahead of version 1, as a replay or a second publisher
     * could leave them. Version 2 is delivered; version 1 is ended as superseded by version, not by its
     * place in the queue, and the channel keeps version 2.
     */
    @Test
    fun `동기화 무유실 (3) 같은 키의 이벤트를 역순으로 전달`() {
        openNights(NIGHT)
        val newer = fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, NIGHT, available = 3, version = 2)
        val older = fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, NIGHT, available = 4, version = 1)
        assertTrue(newer < older, "the newer version must come first in id order")

        publisher.publishDue(fixture.databaseNow())

        val rows = fixture.deliveries().associateBy { it.id }
        assertEquals(DELIVERED, rows.getValue(newer).status)
        assertEquals(SUPERSEDED, rows.getValue(older).status)
        assertTrue(channels.sendCalls.none { it.version == 1L }, "a superseded row is not sent")
        assertEquals(snapshot(OTA_A, NIGHT, available = 3, version = 2), held(OTA_A, NIGHT))
    }

    /**
     * Rows keep coming in while a poll runs, as reservations do. The poll still ends: it publishes the
     * rows that were there when it started and leaves the later ones to the next poll, which starts again
     * from the lowest due id and so also comes round to the rows that failed.
     */
    @Test
    fun `동기화 무유실 (2) 발행기를 멈춘 상태에서 커밋 후 기동 (폴링 중에 커밋된 행은 다음 폴링에서 발행)`() {
        openNights(NIGHT)
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        val atStart = fixture.deliveries().map { it.id }
        val writtenDuringPoll = mutableListOf<Long>()
        channels.afterTaking {
            if (writtenDuringPoll.size < MAX_INFLOW) {
                val night = NIGHT.plusDays(writtenDuringPoll.size + 1L)
                writtenDuringPoll += fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, night, TOTAL, version = 1)
            }
        }

        publisher.publishDue(fixture.databaseNow())

        val rows = fixture.deliveries().associateBy { it.id }
        atStart.forEach { assertEquals(DELIVERED, rows.getValue(it).status, "${rows[it]}") }
        assertEquals(atStart.size, writtenDuringPoll.size, "one row written per delivery of the poll")
        writtenDuringPoll.forEach {
            assertEquals(PENDING, rows.getValue(it).status, "left to the next poll: ${rows[it]}")
        }

        channels.afterTaking(null)
        publisher.publishDue(fixture.databaseNow())

        fixture.deliveries().forEach { assertEquals(DELIVERED, it.status, "$it") }
    }

    /**
     * Two changes are queued before the first poll, so version 1 of every channel is superseded by
     * version 2 and never sent. One channel then fails past the retry limit: its version 2 stays
     * `FAILED` and is retried only after the long interval, but it is not given up. Once the channel is
     * back, that retry delivers the latest remainder without any further change of the inventory.
     */
    @Test
    fun `동기화 무유실 (4) 최신 버전이 FAILED가 된 뒤 어댑터 복구`() {
        val maxAttempts = environment.getRequiredProperty("reservation.outbox.publisher.max-attempts", Int::class.java)
        val exhausted =
            environment.getRequiredProperty(
                "reservation.outbox.publisher.exhausted-retry-interval",
                Duration::class.java,
            )
        openNights(NIGHT)
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        confirm(CreateRequest("D-0002", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        channels.failChannel(OTA_A)

        var pollAt = fixture.databaseNow()
        repeat(maxAttempts + 1) { attempt ->
            pollAt = pollAt.plus(if (attempt == 0) Duration.ZERO else NEXT_DAY)
            publisher.publishDue(pollAt)
        }

        val latest = latestOf(OTA_A)
        assertEquals(FAILED, latest.status, "a row past the retry limit is not given up: $latest")
        assertEquals(maxAttempts + 1, latest.attemptCount, "$latest")
        val retryAt = assertNotNull(latest.nextRetryAt)
        assertTrue(!retryAt.isBefore(pollAt.plus(exhausted)), "retried only after $exhausted: $latest")
        fixture.deliveries().filter { it.version == 1L }.forEach {
            assertEquals(SUPERSEDED, it.status, "version 2 was queued before the first poll: $it")
        }
        assertTrue(channels.sendCalls.none { it.version == 1L }, "a superseded row is not sent")
        assertNull(held(OTA_A, NIGHT))

        channels.recover(OTA_A)
        publisher.publishDue(retryAt.minusSeconds(1))
        assertEquals(FAILED, latestOf(OTA_A).status, "not retried before its retry time")

        publisher.publishDue(retryAt)

        assertEquals(DELIVERED, latestOf(OTA_A).status)
        assertEquals(snapshot(OTA_A, NIGHT, available = TOTAL - 2, version = 2), held(OTA_A, NIGHT))
    }

    /**
     * One channel fails while the others take the snapshot. The others are sent once and never again;
     * only the failed channel is retried. Neither the others' delivery of the same version nor a higher
     * version queued for another channel ends the failed row, nor one of the same channel for another
     * room type or another night: the key of SUPERSEDED is the channel, room type and night together. The
     * higher versions are written by hand, since the application writes every channel's row of a change
     * together.
     */
    @Test
    fun `동기화 무유실 (5) 두 채널 중 한 채널 어댑터만 실패`() {
        openNights(NIGHT)
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        channels.failChannel(OTA_A)
        val pollAt = fixture.databaseNow()

        publisher.publishDue(pollAt)

        fixture.deliveries().forEach {
            assertEquals(if (it.targetChannel == OTA_A) FAILED else DELIVERED, it.status, "$it")
        }
        val failedId = fixture.deliveries().single { it.targetChannel == OTA_A }.id
        val otherChannelNewer =
            fixture.insertSnapshotDelivery(DIRECT, DELUXE_DOUBLE, NIGHT, available = TOTAL - 1, version = 2)
        fixture.insertSnapshotDelivery(OTA_A, STANDARD_DOUBLE, NIGHT, available = TOTAL, version = 2)
        fixture.insertSnapshotDelivery(OTA_A, DELUXE_DOUBLE, SECOND_NIGHT, available = TOTAL, version = 2)

        publisher.publishDue(pollAt.plus(NEXT_DAY))

        val failed = rowOf(failedId)
        assertEquals(FAILED, failed.status, "no higher version of another key ends it: $failed")
        assertEquals(2, failed.attemptCount, "$failed")
        assertEquals(DELIVERED, fixture.deliveries().single { it.id == otherChannelNewer }.status)

        channels.recover(OTA_A)
        publisher.publishDue(pollAt.plus(NEXT_DAY).plus(NEXT_DAY))

        assertEquals(DELIVERED, rowOf(failedId).status)
        assertEquals(snapshot(OTA_A, NIGHT, available = TOTAL - 1, version = 1), held(OTA_A, NIGHT))
        val sentPerChannel = channels.sendCalls.groupingBy { it.channelCode to it.version }.eachCount()
        fixture.channelCodes().filter { it != OTA_A }.forEach { channel ->
            assertEquals(1, sentPerChannel[channel to 1L], "$channel took version 1 and is not sent it again")
        }
        assertEquals(3, sentPerChannel[OTA_A to 1L], "the failed channel is retried until it takes it")
    }

    private fun openNights(vararg nights: LocalDate) {
        nights.forEach { fixture.openInventory(DELUXE_DOUBLE, it, total = TOTAL) }
    }

    private fun confirm(request: CreateRequest) {
        assertOk(confirmedBody(DIRECT, request), api.create(DIRECT, request))
    }

    private fun rowOf(id: Long): DeliveryRow = fixture.deliveries().single { it.id == id }

    private fun latestOf(channel: String): DeliveryRow =
        fixture.deliveries().filter { it.targetChannel == channel }.maxBy { it.version ?: 0L }

    private fun held(
        channel: String,
        night: LocalDate,
    ): InventorySnapshot? = channels.holds(channel, DELUXE_DOUBLE, night)

    private fun snapshot(
        channel: String,
        night: LocalDate,
        available: Int,
        version: Long,
    ) = InventorySnapshot(channel, DELUXE_DOUBLE, night, available, version)

    /** Delivered with its delivery time, stamped while the poll ran: the per-channel time of rule 9. */
    private fun assertDeliveredBetween(
        before: Instant,
        after: Instant,
        row: DeliveryRow,
    ) {
        assertEquals(DELIVERED, row.status, "$row")
        val deliveredAt = assertNotNull(row.deliveredAt, "$row")
        assertTrue(!deliveredAt.isBefore(before) && !deliveredAt.isAfter(after), "delivered during the poll: $row")
    }
}
