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
import com.channelsync.reservation.support.StoredReservation
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import java.time.LocalDate
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val NIGHT: LocalDate = LocalDate.of(2027, 2, 1)
private val CHECK_OUT: LocalDate = NIGHT.plusDays(1)

private const val ROOMS = 10
private const val REQUESTS = 100

/**
 * Pre-reserve creates that contend for the last rooms of a date.
 *
 * A pre-reserve channel asks before it sells, so a create that finds no room left is refused and the
 * ledger never goes past its total (rule 4). The refusal rolls back everything the request did,
 * including its key row (rule 7).
 */
@IntegrationTest
class PreReserveConcurrencyIntegrationTest(
    @Autowired private val fixture: DatabaseFixture,
    @Autowired private val runner: ConcurrentRequestRunner,
    @Autowired private val lockWaitProbe: LockWaitProbe,
    @Autowired private val dataSource: DataSource,
    @Value("\${local.server.port}") port: Int,
) {
    private val api = ReservationApi(port)

    @BeforeEach
    fun resetDatabase() {
        fixture.reset()
        fixture.openInventory(DELUXE_DOUBLE, NIGHT, total = ROOMS)
    }

    /**
     * 100 creates of different keys leave the start gate together, each on its own connection. The
     * runner refuses to start when the pool could not serve them all at once, so they do not queue at
     * the pool.
     *
     * A start gate alone does not prove that they meet on the inventory row: requests that happen to
     * run one after another give the same totals. So the test holds the row until all 100 wait in
     * their inventory update, and only then lets them go. An implementation that reads the remainder
     * before an unconditional update lets every one of them through.
     */
    @Test
    fun `사전 확보형 오버부킹 0건`() {
        val requests = List(REQUESTS) { CreateRequest("D-${"$it".padStart(4, '0')}", DELUXE_DOUBLE, NIGHT, CHECK_OUT) }

        val (lockHolderPid, waits, responses) =
            RowLock.onInventory(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), NIGHT).use { lock ->
                runner.start(requests.map { { api.create(DIRECT, it) } }).use { running ->
                    val waits =
                        lock.releaseIfFails {
                            lockWaitProbe.awaitWaitingBackends(expected = REQUESTS)
                            lockWaitProbe.lockWaits()
                        }
                    lock.release()
                    // getOrThrow: a request that timed out or failed to connect fails the test as well.
                    Triple(lock.pid, waits, running.await().map { it.getOrThrow() })
                }
            }

        waits.forEach {
            assertTrue(it.runs("update room_inventory"), "a create should wait in its inventory update: $it")
        }
        assertTrue(waits.any { lockHolderPid in it.blockedBy }, "a create should wait for the held row: $waits")

        val (confirmed, rejected) =
            requests.zip(responses).partition { (_, response) ->
                response.body.get("result")?.stringValue() == "CONFIRMED"
            }
        assertEquals(ROOMS, confirmed.size, "confirmed creates")
        confirmed.forEach { (request, response) -> assertOk(confirmedBody(DIRECT, request), response) }
        rejected.forEach { (request, response) ->
            assertOk(rejectedBody(DIRECT, request.channelReservationId, "SOLD_OUT", NIGHT), response)
        }
        assertEquals(InventoryRow(ROOMS, ROOMS, ROOMS.toLong()), fixture.inventory(DELUXE_DOUBLE, NIGHT))
        assertEquals(ROOMS, fixture.reservationCount())
        confirmed.forEach { (request, _) ->
            assertEquals("CONFIRMED", fixture.reservation(DIRECT, request.channelReservationId)?.status)
        }
        // Each confirmed reservation points at the ledger version its own deduction returned (rule 4).
        val deductions = confirmed.flatMap { (request, _) -> fixture.stayDates(DIRECT, request.channelReservationId) }
        assertTrue(deductions.all { it.stayDate == NIGHT && it.deducted }, "deducted nights: $deductions")
        assertEquals((1L..ROOMS).toList(), deductions.map { it.inventoryVersion ?: 0L }.sorted())
        val channels = fixture.channelCodes()
        assertSameSnapshots(
            (1..ROOMS).flatMap { snapshotsOfChange(channels, DELUXE_DOUBLE, NIGHT, it.toLong(), ROOMS - it) },
            fixture.snapshots(),
        )
    }

    /**
     * The order is set by locks, not by sleeping. Another transaction takes the last room and holds it
     * uncommitted. The create inserts its key and waits on the inventory row; the cancel of the same key
     * waits on the create's uncommitted key. Only after both waits are seen does the holder commit.
     *
     * The create then finds no room and rolls back its key, which lets the cancel insert the key as
     * cancelled-before-create (rule 1). That row is what refuses the same key later, even once rooms are
     * free again.
     */
    @Test
    fun `거절과 취소의 동시 도착`() {
        fixture.setTotal(DELUXE_DOUBLE, NIGHT, total = 1)
        val raced = CreateRequest("D-RACE", DELUXE_DOUBLE, NIGHT, CHECK_OUT)
        val id = raced.channelReservationId

        val race = createThenCancelWhileLastRoomIsTaken(raced)

        assertCancelWaitedOnCreatorKey(race)
        assertOk(rejectedBody(DIRECT, id, "SOLD_OUT", NIGHT), race.create)
        assertOk(cancelledBody(DIRECT, id, stored = null), race.cancel)
        assertEquals(
            StoredReservation("CANCELLED_BEFORE_CREATE", null, null, null, null),
            fixture.reservation(DIRECT, id),
        )
        assertEquals(InventoryRow(total = 1, sold = 1, version = 1), fixture.inventory(DELUXE_DOUBLE, NIGHT))
        assertEquals(0, fixture.outboxRowCount())

        fixture.setTotal(DELUXE_DOUBLE, NIGHT, total = 2)
        assertOk(alreadyCancelledBody(DIRECT, id, stored = null), api.create(DIRECT, raced))
        assertEquals(InventoryRow(total = 2, sold = 1, version = 1), fixture.inventory(DELUXE_DOUBLE, NIGHT))
        assertEquals(0, fixture.outboxRowCount())
    }

    private data class Race(
        val holderPid: Int,
        val lockWaits: List<LockWait>,
        val create: ApiResponse,
        val cancel: ApiResponse,
    )

    /**
     * The atomicity of a stay when the night that runs out is taken while the request waits for it.
     * Another transaction holds the last room of the second night without committing; the request
     * deducts the first night, waits in its update of the second, and finds no room once that
     * transaction commits. The refusal must name the second night, the night whose update came back
     * empty, and undo the first night along with the key row.
     */
    @Test
    fun `연박 원자성 (둘째 날 차감을 기다린 뒤 거절)`() {
        val secondNight = NIGHT.plusDays(1)
        fixture.openInventory(DELUXE_DOUBLE, secondNight, total = 1)
        val request = CreateRequest("D-STAY", DELUXE_DOUBLE, NIGHT, secondNight.plusDays(1))

        val (holderPid, waits, response) =
            RowLock.deductingInventory(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), secondNight).use { holder ->
                runner.start(listOf { api.create(DIRECT, request) }).use { create ->
                    val waits =
                        holder.releaseIfFails {
                            lockWaitProbe.awaitWaitingBackends(expected = 1)
                            lockWaitProbe.lockWaits()
                        }
                    holder.commit()
                    Triple(holder.pid, waits, create.await().single().getOrThrow())
                }
            }

        val wait = waits.single()
        assertTrue(holderPid in wait.blockedBy, "the request should wait for the holder: $wait")
        assertTrue(wait.runs("update room_inventory"), "the request should wait in an inventory update: $wait")
        assertOk(rejectedBody(DIRECT, request.channelReservationId, "SOLD_OUT", secondNight), response)
        assertEquals(InventoryRow(ROOMS, 0, 0), fixture.inventory(DELUXE_DOUBLE, NIGHT))
        assertEquals(InventoryRow(total = 1, sold = 1, version = 1), fixture.inventory(DELUXE_DOUBLE, secondNight))
        assertNull(fixture.reservation(DIRECT, request.channelReservationId), "a refusal must not store the key")
        assertEquals(emptyList(), fixture.stayDates(DIRECT, request.channelReservationId))
        assertEquals(0, fixture.outboxRowCount())
    }

    private fun createThenCancelWhileLastRoomIsTaken(raced: CreateRequest): Race =
        RowLock.deductingInventory(dataSource, fixture.roomTypeId(DELUXE_DOUBLE), NIGHT).use { holder ->
            runner.start(listOf { api.create(DIRECT, raced) }).use { create ->
                holder.releaseIfFails { lockWaitProbe.awaitWaitingBackends(expected = 1) }
                runner.start(listOf { api.cancel(DIRECT, raced.channelReservationId) }).use { cancel ->
                    val waits =
                        holder.releaseIfFails {
                            lockWaitProbe.awaitWaitingBackends(expected = 2)
                            lockWaitProbe.lockWaits()
                        }
                    holder.commit()
                    Race(holder.pid, waits, create.await().single().getOrThrow(), cancel.await().single().getOrThrow())
                }
            }
        }

    /** The create waits in its inventory update on the held row; the cancel waits on the create in its key insert. */
    private fun assertCancelWaitedOnCreatorKey(race: Race) {
        val create = race.lockWaits.single { race.holderPid in it.blockedBy }
        assertTrue(create.runs("update room_inventory"), "the create should wait in its inventory update: $create")
        val cancel = (race.lockWaits - create).single()
        assertTrue(create.pid in cancel.blockedBy, "the cancel should wait for the create: $cancel")
        assertTrue(cancel.runs("insert into reservation"), "the cancel should wait in its key insert: $cancel")
    }
}
