package com.channelsync.reservation.support

import com.channelsync.reservation.application.reservation.port.out.InventoryPort
import com.channelsync.reservation.domain.reservation.model.InventoryChange
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.time.LocalDate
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
 * Disarmed it does nothing. Tests that arm it must call [disarm] when they end, as the application
 * context and with it this instance are shared by all integration tests.
 */
class DeadlockInjector(
    private val jdbcClient: JdbcClient,
) {
    private val failuresLeft = AtomicInteger()
    private val calls = AtomicInteger()
    private val firstFailure = AtomicReference<Instant?>()

    @Volatile
    private var injectedState = DEADLOCK_DETECTED

    /** Inventory updates that reached the ledger, failed or not, since the last [arm]. */
    val inventoryCalls: Int
        get() = calls.get()

    /** Wall-clock time of the first injected failure since the last [arm], or `null` when none. */
    val firstFailureAt: Instant?
        get() = firstFailure.get()

    /** Fails the next [failures] inventory updates with [sqlState]. [Int.MAX_VALUE] fails every one. */
    fun arm(
        failures: Int,
        sqlState: String = DEADLOCK_DETECTED,
    ) {
        require(SQL_STATE.matches(sqlState)) { "Not a SQLState: $sqlState" }
        calls.set(0)
        firstFailure.set(null)
        injectedState = sqlState
        failuresLeft.set(failures)
    }

    fun disarm() = arm(0)

    internal fun beforeInventoryUpdate() {
        calls.incrementAndGet()
        if (failuresLeft.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) {
            firstFailure.compareAndSet(null, Instant.now())
            jdbcClient
                .sql("DO $$ BEGIN RAISE EXCEPTION 'injected failure' USING ERRCODE = '$injectedState'; END $$")
                .update()
        }
    }
}

const val DEADLOCK_DETECTED = "40P01"

/** FOR UPDATE NOWAIT or lock_timeout gave up: a lock failure that is not a deadlock. */
const val LOCK_NOT_AVAILABLE = "55P03"

private val SQL_STATE = Regex("[0-9A-Z]{5}")

/** Routes every inventory update of the application through the [DeadlockInjector]. */
class DeadlockInjectingPostProcessor(
    private val injector: ObjectProvider<DeadlockInjector>,
) : BeanPostProcessor {
    override fun postProcessAfterInitialization(
        bean: Any,
        beanName: String,
    ): Any = if (bean is InventoryPort) InjectingInventoryPort(bean, injector) else bean
}

private class InjectingInventoryPort(
    private val delegate: InventoryPort,
    private val injector: ObjectProvider<DeadlockInjector>,
) : InventoryPort {
    override fun deductIfAvailable(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange? {
        injector.getObject().beforeInventoryUpdate()
        return delegate.deductIfAvailable(roomTypeId, stayDate)
    }

    override fun isOpen(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): Boolean = delegate.isOpen(roomTypeId, stayDate)

    override fun restore(
        roomTypeId: Long,
        stayDate: LocalDate,
    ): InventoryChange {
        injector.getObject().beforeInventoryUpdate()
        return delegate.restore(roomTypeId, stayDate)
    }
}
