package com.channelsync.reservation.application.outbox.port.out

import com.channelsync.reservation.domain.outbox.model.OutboxDelivery
import com.channelsync.reservation.domain.outbox.model.UnreadableDelivery
import java.time.Duration
import java.time.Instant

/**
 * The delivery state of the outbox. Each call is a statement of its own: the publisher holds no
 * transaction or lock while it calls a channel.
 */
interface OutboxDeliveryPort {
    /** The highest id committed so far, or 0 without any row. */
    fun lastId(): Long

    /**
     * The database time of now. A poll is timed by it because a failure records its retry time on the
     * same clock: comparing one clock with the other would shift every retry by their difference.
     */
    fun databaseNow(): Instant

    /**
     * Up to [limit] rows due at [now], lowest id first: `PENDING`, or `FAILED` with a retry time at or
     * before [now]. Read anew from the lowest id on every call, never from a position remembered from an
     * earlier call: a row whose transaction committed late may have a lower id than rows already
     * published (rule 9, `id > last_id` is forbidden).
     *
     * Rows above [upTo] are left for a later call. That bounds one poll while rows keep coming in; it is
     * not a cursor, since the lower end is always the lowest due id.
     *
     * A row that does not read as a message comes back as an [UnreadableDelivery] instead of failing the
     * whole read.
     */
    fun due(
        now: Instant,
        upTo: Long,
        limit: Int,
    ): List<OutboxDelivery>

    /**
     * Ends the snapshot row [id] as `SUPERSEDED` when its channel has a higher version of the same room
     * type and night, in any state and whenever it was committed. Another channel's rows do not count
     * (rule 9).
     *
     * @return whether the row was superseded
     */
    fun supersedeIfOutdated(id: Long): Boolean

    /**
     * The highest version of the key of snapshot row [id], in any state, if it is due at [now]: the row to
     * send in place of one that was superseded. Nothing when the highest version waits for its retry or
     * was already sent, so that a version below it, already stale, is never sent instead.
     */
    fun latestIfDue(
        id: Long,
        now: Instant,
    ): OutboxDelivery?

    /** Records that the channel took row [id], with the database time of now as its delivery time. */
    fun markDelivered(id: Long)

    /**
     * Records the [attemptCount]th failure of row [id], to be retried [delay] after it failed: after the
     * later of [notBefore] and the database time of now. A poll that ran long does not shorten the wait.
     */
    fun markFailed(
        id: Long,
        attemptCount: Int,
        notBefore: Instant,
        delay: Duration,
    )
}
