package com.channelsync.reservation.application.outbox.port.out

import com.channelsync.reservation.domain.outbox.model.OutboxDelivery
import java.time.Instant

/**
 * The delivery state of the outbox. Each call is a statement of its own: the publisher holds no
 * transaction or lock while it calls a channel.
 */
interface OutboxDeliveryPort {
    /**
     * Up to [limit] rows due at [now], lowest id first: `PENDING`, or `FAILED` with a retry time at or
     * before [now]. Read anew from the lowest id on every call, never from a position remembered from an
     * earlier call: a row whose transaction committed late may have a lower id than rows already
     * published (rule 9, `id > last_id` is forbidden).
     */
    fun due(
        now: Instant,
        limit: Int,
    ): List<OutboxDelivery>

    /**
     * Ends the snapshot row [id] as `SUPERSEDED` when its channel has a higher version of the same room
     * type and night, in any state. Another channel's rows do not count (rule 9).
     *
     * @return whether the row was superseded
     */
    fun supersedeIfOutdated(id: Long): Boolean

    /** Records that the channel took row [id], with the database time of now as its delivery time. */
    fun markDelivered(id: Long)

    /** Records the [attemptCount]th failure of row [id], to be retried at [nextRetryAt]. */
    fun markFailed(
        id: Long,
        attemptCount: Int,
        nextRetryAt: Instant,
    )
}
