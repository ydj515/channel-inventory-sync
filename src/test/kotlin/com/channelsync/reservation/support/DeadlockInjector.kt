package com.channelsync.reservation.support

import com.channelsync.reservation.application.reservation.port.out.InventoryPort
import com.channelsync.reservation.application.reservation.port.out.OutboxPort
import com.channelsync.reservation.domain.reservation.model.DetectedDate
import com.channelsync.reservation.domain.reservation.model.InventoryChange
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Makes inventory updates of the application fail with a deadlock (SQLState 40P01) on demand, or with
 * another SQLState to check that only deadlocks are retried.
 *
 * The scenarios never deadlock, since every write path locks rows in the same order (rule 3), so the
 * retry that rule 3 keeps as a safety net is tested with this stand-in. The failure is raised by the
 * database inside the application's own transaction, exactly as a real deadlock would be: the
 * transaction is aborted, and any further statement in it fails with 25P02. A retry inside the
 * transaction therefore cannot succeed; only a retry in a new transaction can.
 *
 * It can also fail a transaction right after it wrote its outbox snapshots or its overbooking alert, to
 * check that the outbox rolls back with the reservation (rule 3: one transaction).
 *
 * Every inventory update and every outbox write records its database transaction, armed or not, so a
 * test can check the order in which each transaction locked the nights and wrote the outbox (rule 3).
 *
 * Disarmed it does nothing. Tests that arm it must call [disarm] when they end, as the application
 * context and with it this instance are shared by all integration tests.
 */
class DeadlockInjector(
    private val jdbcClient: JdbcClient,
) {
    private val failuresLeft = AtomicInteger()
    private val passesLeft = AtomicInteger()
    private val calls = CopyOnWriteArrayList<InventoryCall>()
    private val writes = CopyOnWriteArrayList<LedgerWrite>()
    private val firstFailure = AtomicReference<Instant?>()

    @Volatile
    private var injectedState = DEADLOCK_DETECTED
    private val afterSnapshots = AtomicReference<String?>()
    private val afterAlert = AtomicReference<String?>()

    /** Inventory updates that reached the ledger, failed or not, since the last [arm], in call order. */
    val inventoryCalls: List<InventoryCall>
        get() = calls.toList()

    /** Inventory updates and outbox writes since the last [arm], in call order. */
    val ledgerWrites: List<LedgerWrite>
        get() = writes.toList()

    /** Wall-clock time of the first injected failure since the last [arm], or `null` when none. */
    val firstFailureAt: Instant?
        get() = firstFailure.get()

    /**
     * Lets [passes] inventory updates through, then fails the next [failures] with [sqlState].
     * [Int.MAX_VALUE] failures fail every one after that.
     */
    fun arm(
        failures: Int,
        sqlState: String = DEADLOCK_DETECTED,
        passes: Int = 0,
    ) {
        require(SQL_STATE.matches(sqlState)) { "Not a SQLState: $sqlState" }
        calls.clear()
        writes.clear()
        firstFailure.set(null)
        injectedState = sqlState
        passesLeft.set(passes)
        failuresLeft.set(failures)
        afterSnapshots.set(null)
        afterAlert.set(null)
    }

    /** Fails the next transaction that writes outbox snapshots with [sqlState], right after it wrote them. */
    fun armAfterSnapshots(sqlState: String) {
        arm(failures = 0)
        require(SQL_STATE.matches(sqlState)) { "Not a SQLState: $sqlState" }
        afterSnapshots.set(sqlState)
    }

    /** Fails the next transaction that writes an overbooking alert with [sqlState], right after it wrote it. */
    fun armAfterAlert(sqlState: String) {
        arm(failures = 0)
        require(SQL_STATE.matches(sqlState)) { "Not a SQLState: $sqlState" }
        afterAlert.set(sqlState)
    }

    fun disarm() = arm(0)

    internal fun beforeInventoryUpdate(stayDate: LocalDate) {
        val transactionId = currentTransactionId()
        calls += InventoryCall(stayDate, transactionId)
        writes += LedgerWrite(transactionId, LedgerTable.INVENTORY)
        if (passesLeft.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) return
        if (failuresLeft.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
            firstFailure.compareAndSet(null, Instant.now())
            raise(injectedState)
        }
    }

    internal fun beforeOutboxWrite() {
        writes += LedgerWrite(currentTransactionId(), LedgerTable.OUTBOX)
    }

    private fun currentTransactionId(): Long = jdbcClient.sql("SELECT txid_current()").query(Long::class.java).single()

    internal fun afterSnapshotsWritten() {
        afterSnapshots.getAndSet(null)?.let { raise(it) }
    }

    internal fun afterAlertWritten() {
        afterAlert.getAndSet(null)?.let { raise(it) }
    }

    private fun raise(sqlState: String) {
        jdbcClient.sql("DO $$ BEGIN RAISE EXCEPTION 'injected failure' USING ERRCODE = '$sqlState'; END $$").update()
    }
}

/** One inventory update the application started: the night, and the database transaction it ran in. */
data class InventoryCall(
    val stayDate: LocalDate,
    val transactionId: Long,
)

/** Which table a transaction wrote, in [DeadlockInjector.ledgerWrites]. */
enum class LedgerTable { INVENTORY, OUTBOX }

data class LedgerWrite(
    val transactionId: Long,
    val table: LedgerTable,
)

const val DEADLOCK_DETECTED = "40P01"

/** FOR UPDATE NOWAIT or lock_timeout gave up: a lock failure that is not a deadlock. */
const val LOCK_NOT_AVAILABLE = "55P03"

/** What PL/pgSQL `RAISE EXCEPTION` reports by default: a failure that no code retries. */
const val RAISED_EXCEPTION = "P0001"

private val SQL_STATE = Regex("[0-9A-Z]{5}")

/** Routes every inventory update of the application through the [DeadlockInjector]. */
class DeadlockInjectingPostProcessor(
    private val injector: ObjectProvider<DeadlockInjector>,
) : BeanPostProcessor {
    override fun postProcessAfterInitialization(
        bean: Any,
        beanName: String,
    ): Any =
        when (bean) {
            is InventoryPort -> InjectingInventoryPort(bean, injector)
            is OutboxPort -> InjectingOutboxPort(bean, injector)
            else -> bean
        }
}

private class InjectingInventoryPort(
    private val delegate: InventoryPort,
    private val injector: ObjectProvider<DeadlockInjector>,
) : InventoryPort {
    override fun deductIfAvailable(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange? {
        injector.getObject().beforeInventoryUpdate(stayDate)
        return delegate.deductIfAvailable(roomTypeId, stayDate)
    }

    override fun deduct(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange? {
        injector.getObject().beforeInventoryUpdate(stayDate)
        return delegate.deduct(roomTypeId, stayDate)
    }

    override fun isOpen(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): Boolean = delegate.isOpen(roomTypeId, stayDate)

    override fun restore(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange {
        injector.getObject().beforeInventoryUpdate(stayDate)
        return delegate.restore(roomTypeId, stayDate)
    }
}

private class InjectingOutboxPort(
    private val delegate: OutboxPort,
    private val injector: ObjectProvider<DeadlockInjector>,
) : OutboxPort {
    override fun recordSnapshots(
        roomTypeId: Long,
        changes: List<InventoryChange>,
    ) {
        injector.getObject().beforeOutboxWrite()
        delegate.recordSnapshots(roomTypeId, changes)
        injector.getObject().afterSnapshotsWritten()
    }

    override fun recordOverbookingAlert(
        reservationId: Long,
        dates: List<DetectedDate>,
    ) {
        injector.getObject().beforeOutboxWrite()
        delegate.recordOverbookingAlert(reservationId, dates)
        injector.getObject().afterAlertWritten()
    }
}
