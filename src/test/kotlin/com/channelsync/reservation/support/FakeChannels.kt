package com.channelsync.reservation.support

import com.channelsync.reservation.application.outbox.port.out.ChannelInventoryPort
import com.channelsync.reservation.application.outbox.port.out.OpsAlertPort
import com.channelsync.reservation.domain.outbox.model.InventorySnapshot
import com.channelsync.reservation.domain.outbox.model.OverbookingAlert
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stands for the publisher process dying, e.g. killed between two statements.
 *
 * Not a failure of the channel: a process that dies runs no handler, so the publisher must let it
 * through instead of recording the delivery as failed. It is an [Error] for that reason, and a
 * publisher that catches adapter failures as [Exception] does not see it.
 */
class PublisherCrash(
    message: String,
) : Error(message)

/** Thrown by [FakeChannelReceiver] when a channel does not take a snapshot. */
class ChannelUnavailableException(
    message: String,
) : RuntimeException(message)

/**
 * The channels, as the publisher sees them through [ChannelInventoryPort].
 *
 * Like a real channel it keeps the highest version it got for each room type and night and ignores
 * lower ones (docs/api-contract.md, "수신 측은 자기가 가진 버전보다 낮은 스냅샷을 무시합니다").
 *
 * A test can make calls fail, and hook into a call before or after the channel took the snapshot.
 * The application context and with it this instance are shared by all integration tests, so tests that
 * use it call [reset] before they start.
 */
class FakeChannelReceiver : ChannelInventoryPort {
    private val calls = CopyOnWriteArrayList<InventorySnapshot>()
    private val received = CopyOnWriteArrayList<InventorySnapshot>()
    private val latest = ConcurrentHashMap<SnapshotKey, InventorySnapshot>()
    private val failuresLeft = AtomicInteger()
    private val failingChannels = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var beforeTaking: ((InventorySnapshot) -> Unit)? = null

    @Volatile
    private var afterTaking: ((InventorySnapshot) -> Unit)? = null

    /** Every call the publisher made, taken or failed, in call order. */
    val sendCalls: List<InventorySnapshot>
        get() = calls.toList()

    /** Every snapshot a channel took, duplicates and ignored lower versions included, in call order. */
    val taken: List<InventorySnapshot>
        get() = received.toList()

    fun reset() {
        calls.clear()
        received.clear()
        latest.clear()
        failuresLeft.set(0)
        failingChannels.clear()
        beforeTaking = null
        afterTaking = null
    }

    /** Fails the next [count] calls, whatever their channel. */
    fun failNext(count: Int) {
        failuresLeft.set(count)
    }

    /** Fails every call to [channelCode] until [recover]. */
    fun failChannel(channelCode: String) {
        failingChannels += channelCode
    }

    fun recover(channelCode: String) {
        failingChannels -= channelCode
    }

    /** Runs [hook] on each call before the channel takes the snapshot, e.g. to read the outbox then. */
    fun beforeTaking(hook: ((InventorySnapshot) -> Unit)?) {
        beforeTaking = hook
    }

    /** Runs [hook] on each call right after the channel took the snapshot. */
    fun afterTaking(hook: ((InventorySnapshot) -> Unit)?) {
        afterTaking = hook
    }

    /** What [channelCode] holds for the room type and night: its highest version, or `null`. */
    fun holds(
        channelCode: String,
        roomTypeCode: String,
        stayDate: LocalDate,
    ): InventorySnapshot? = latest[SnapshotKey(channelCode, roomTypeCode, stayDate)]

    override fun send(snapshot: InventorySnapshot) {
        calls += snapshot
        beforeTaking?.invoke(snapshot)
        val failing = failuresLeft.getAndUpdate { if (it > 0) it - 1 else 0 } > 0
        if (failing || snapshot.channelCode in failingChannels) {
            throw ChannelUnavailableException("Channel ${snapshot.channelCode} did not take $snapshot")
        }
        received += snapshot
        latest.merge(snapshot.key(), snapshot) { held, new -> if (new.version > held.version) new else held }
        afterTaking?.invoke(snapshot)
    }

    private fun InventorySnapshot.key() = SnapshotKey(channelCode, roomTypeCode, stayDate)

    private data class SnapshotKey(
        val channelCode: String,
        val roomTypeCode: String,
        val stayDate: LocalDate,
    )
}

/** The operators, as the publisher sees them through [OpsAlertPort]. Call [reset] before a test. */
class FakeOpsAlertReceiver : OpsAlertPort {
    private val received = CopyOnWriteArrayList<OverbookingAlert>()

    /** Every alert taken, in call order. */
    val taken: List<OverbookingAlert>
        get() = received.toList()

    fun reset() {
        received.clear()
    }

    override fun send(alert: OverbookingAlert) {
        received += alert
    }
}
