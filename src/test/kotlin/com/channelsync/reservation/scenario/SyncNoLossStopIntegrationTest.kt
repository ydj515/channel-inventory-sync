package com.channelsync.reservation.scenario

import com.channelsync.reservation.application.outbox.service.OutboxPublisher
import com.channelsync.reservation.domain.outbox.model.InventorySnapshot
import com.channelsync.reservation.support.CreateRequest
import com.channelsync.reservation.support.DELUXE_DOUBLE
import com.channelsync.reservation.support.DIRECT
import com.channelsync.reservation.support.DatabaseFixture
import com.channelsync.reservation.support.DeliveryRow
import com.channelsync.reservation.support.FakeChannelReceiver
import com.channelsync.reservation.support.IntegrationTest
import com.channelsync.reservation.support.OTA_A
import com.channelsync.reservation.support.PublisherCrash
import com.channelsync.reservation.support.ReservationApi
import com.channelsync.reservation.support.RowLock
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val NIGHT: LocalDate = LocalDate.of(2027, 10, 1)
private val SECOND_NIGHT: LocalDate = NIGHT.plusDays(1)

private const val TOTAL = 5

/**
 * "동기화 무유실" cases (6) and (7): what the publisher must not do with the order of commits and with
 * a stop in the middle of a delivery (rule 9, and the two publisher items of the forbidden list).
 *
 * The polling scheduler is off in tests; each test calls [OutboxPublisher.publishDue] itself. A second
 * call stands for the next poll, or for the publisher after a restart.
 */
@IntegrationTest
class SyncNoLossStopIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val publisher: OutboxPublisher,
    @Autowired private val channels: FakeChannelReceiver,
    @Autowired private val dataSource: DataSource,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        channels.reset()
        listOf(NIGHT, SECOND_NIGHT).forEach { fixture.openInventory(DELUXE_DOUBLE, it, total = TOTAL) }
    }

    /**
     * A transaction takes the lowest outbox id and stays open; the test controls its commit, so the
     * order does not depend on timing. A later transaction takes higher ids, commits, and is published.
     * Only then does the first one commit. The next poll must still find its row: a cursor that only
     * reads ids above the last published one would skip it for good.
     */
    @Test
    fun `동기화 무유실 (6) id가 앞선 전달 행의 트랜잭션이 id가 뒤인 행이 발행된 뒤에 커밋`() {
        val lateRow = snapshot(OTA_A, NIGHT, available = TOTAL - 1, version = 1)

        RowLock
            .insertingSnapshotDelivery(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), lateRow)
            .use { late ->
                late.releaseIfFails {
                    confirm(CreateRequest("D-0001", DELUXE_DOUBLE, SECOND_NIGHT, SECOND_NIGHT.plusDays(1)))
                    publisher.publishDue(fixture.databaseNow())
                    val published = fixture.deliveries()
                    assertEquals(fixture.channelCodes().size, published.size, "the late row is not committed yet")
                    published.forEach { assertEquals(DELIVERED, it.status, "$it") }
                }
                late.commit()
            }
        val late = fixture.deliveries().single { it.stayDate == NIGHT }
        assertTrue(
            fixture.deliveries().filter { it.stayDate == SECOND_NIGHT }.all { it.id > late.id },
            "the late row took the lowest id: ${fixture.deliveries()}",
        )
        assertEquals(PENDING, late.status)

        publisher.publishDue(fixture.databaseNow())

        assertEquals(DELIVERED, fixture.deliveries().single { it.id == late.id }.status)
        assertEquals(lateRow, channels.holds(OTA_A, DELUXE_DOUBLE, NIGHT))
    }

    /**
     * The publisher stops at the moment it calls the channel. Read from another connection at that
     * moment, the row is not delivered yet: success is recorded only after the channel took the
     * snapshot. After the restart the next poll sends the same row again, and the channel takes it.
     */
    @Test
    fun `동기화 무유실 (7) 어댑터가 호출된 시점에 발행기를 중단`() {
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        val stopped = AtomicReference<InventorySnapshot>()
        val stateAtCall = AtomicReference<DeliveryRow>()
        channels.beforeTaking { snapshot ->
            if (stopped.compareAndSet(null, snapshot)) {
                stateAtCall.set(rowOf(snapshot))
                throw PublisherCrash("Publisher stopped while calling the channel")
            }
        }

        assertFailsWith<PublisherCrash> { publisher.publishDue(fixture.databaseNow()) }

        val atCall = stateAtCall.get()
        assertEquals(PENDING, atCall.status, "not delivered while the channel is called: $atCall")
        assertNull(atCall.deliveredAt, "$atCall")
        assertEquals(PENDING, rowOf(stopped.get()).status, "a stop is not a failure of the channel")
        assertTrue(channels.taken.isEmpty(), "the channel took nothing before the stop")

        channels.beforeTaking(null)
        publisher.publishDue(fixture.databaseNow())

        fixture.deliveries().forEach { assertEquals(DELIVERED, it.status, "$it") }
        assertEquals(1, channels.taken.count { it == stopped.get() }, "sent again after the restart")
    }

    /**
     * The channel failed the row once, and the publisher stops at the moment it calls the channel for the
     * retry. Read from another connection at that moment, the row is still FAILED with no delivery time:
     * a retry records its success after the channel took the snapshot, as a first delivery does. After
     * the restart the same row is sent again and delivered.
     */
    @Test
    fun `동기화 무유실 (7) 어댑터가 호출된 시점에 발행기를 중단 (재시도 중인 행도 호출 전에 성공을 기록하지 않음)`() {
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        channels.failChannel(OTA_A)
        publisher.publishDue(fixture.databaseNow())
        val failed = fixture.deliveries().single { it.targetChannel == OTA_A }
        assertEquals(FAILED, failed.status, "$failed")
        val retryAt = assertNotNull(failed.nextRetryAt)
        channels.recover(OTA_A)
        val stateAtCall = AtomicReference<DeliveryRow>()
        channels.beforeTaking { snapshot ->
            if (snapshot.channelCode == OTA_A && stateAtCall.compareAndSet(null, rowOf(snapshot))) {
                throw PublisherCrash("Publisher stopped while retrying the channel")
            }
        }

        assertFailsWith<PublisherCrash> { publisher.publishDue(retryAt) }

        val atCall = stateAtCall.get()
        assertEquals(FAILED, atCall.status, "not delivered while the retry is called: $atCall")
        assertNull(atCall.deliveredAt, "$atCall")
        assertEquals(FAILED, rowOf(atCall.id).status, "a stop is not a failure of the channel")

        channels.beforeTaking(null)
        publisher.publishDue(retryAt)

        assertEquals(DELIVERED, rowOf(atCall.id).status)
        assertEquals(1, channels.taken.count { it.channelCode == OTA_A }, "sent again after the restart")
    }

    /**
     * The publisher stops right after the channel took the snapshot, before it recorded the success.
     * The row stays undelivered and the restarted publisher sends it again: the channel gets it twice,
     * which at-least-once delivery allows.
     */
    @Test
    fun `동기화 무유실 (7) 수신 측이 받은 직후에 발행기를 중단`() {
        confirm(CreateRequest("D-0001", DELUXE_DOUBLE, NIGHT, SECOND_NIGHT))
        val stopped = AtomicReference<InventorySnapshot>()
        val crashed = AtomicBoolean()
        channels.afterTaking { snapshot ->
            if (crashed.compareAndSet(false, true)) {
                stopped.set(snapshot)
                throw PublisherCrash("Publisher stopped after the channel took the snapshot")
            }
        }

        assertFailsWith<PublisherCrash> { publisher.publishDue(fixture.databaseNow()) }

        val afterStop = rowOf(stopped.get())
        assertEquals(PENDING, afterStop.status, "success is not recorded before the stop: $afterStop")
        assertNull(afterStop.deliveredAt, "$afterStop")

        channels.afterTaking(null)
        publisher.publishDue(fixture.databaseNow())

        fixture.deliveries().forEach { assertEquals(DELIVERED, it.status, "$it") }
        assertEquals(2, channels.taken.count { it == stopped.get() }, "taken before the stop and again after")
        assertEquals(stopped.get(), channels.holds(stopped.get().channelCode, DELUXE_DOUBLE, NIGHT))
    }

    private fun confirm(request: CreateRequest) {
        assertOk(confirmedBody(DIRECT, request), api.create(DIRECT, request))
    }

    /** The delivery row of [snapshot], read on a connection of its own, outside the publisher's work. */
    private fun rowOf(snapshot: InventorySnapshot): DeliveryRow =
        fixture.deliveries().single {
            it.targetChannel == snapshot.channelCode &&
                it.roomTypeCode == snapshot.roomTypeCode &&
                it.stayDate == snapshot.stayDate &&
                it.version == snapshot.version
        }

    private fun rowOf(id: Long): DeliveryRow = fixture.deliveries().single { it.id == id }

    private fun snapshot(
        channel: String,
        night: LocalDate,
        available: Int,
        version: Long,
    ) = InventorySnapshot(channel, DELUXE_DOUBLE, night, available, version)

    private companion object {
        const val DELIVERED = "DELIVERED"
        const val PENDING = "PENDING"
        const val FAILED = "FAILED"
    }
}
