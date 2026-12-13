package com.channelsync.reservation.application.outbox.service

import com.channelsync.reservation.application.outbox.port.out.ChannelInventoryPort
import com.channelsync.reservation.application.outbox.port.out.OpsAlertPort
import com.channelsync.reservation.application.outbox.port.out.OutboxDeliveryPort
import com.channelsync.reservation.application.reservation.port.out.ReassignmentCandidatePort
import com.channelsync.reservation.domain.outbox.model.AlertDelivery
import com.channelsync.reservation.domain.outbox.model.DeliveryRetryPolicy
import com.channelsync.reservation.domain.outbox.model.OutboxDelivery
import com.channelsync.reservation.domain.outbox.model.SnapshotDelivery
import com.channelsync.reservation.domain.outbox.model.UnreadableDelivery
import org.slf4j.LoggerFactory
import java.time.Instant

/**
 * Delivers the outbox to the channels and the operators (rule 9). One instance polls; it does not lock
 * rows, so a second instance would need `FOR UPDATE SKIP LOCKED`, which is out of scope.
 *
 * A row is recorded as delivered only after its port returned. A port that throws an [Exception] did not
 * take the row: it is recorded as failed and retried later. Anything else, such as the process going
 * down, leaves the row as it was, so the next poll sends it again. A channel may then get a snapshot
 * twice, which its version comparison absorbs.
 *
 * A scheduler calls [publishDue] once per poll; tests call it directly to decide when a poll happens.
 */
class OutboxPublisher(
    private val deliveries: OutboxDeliveryPort,
    private val channels: ChannelInventoryPort,
    private val operators: OpsAlertPort,
    private val candidates: ReassignmentCandidatePort,
    private val retryPolicy: DeliveryRetryPolicy,
    private val batchSize: Int,
) {
    init {
        require(batchSize >= 1) { "batchSize must be at least 1, got $batchSize" }
    }

    /** One poll timed by the database clock, which also times the retries: what the scheduler calls. */
    fun publishDueNow() {
        publishDue(deliveries.databaseNow())
    }

    /**
     * One poll: publishes every delivery row that is due at [now], in id order. A row is due when it is
     * `PENDING`, or `FAILED` with `next_retry_at` at or before [now].
     *
     * Each batch is read again from the lowest due id. Every row handled leaves the due set (delivered,
     * superseded, or failed with a retry time after [now]), so the poll ends when a read comes back empty.
     * The batches read only up to the highest id at the start of the poll, so that the poll ends while
     * reservations keep coming in and the next one comes round to the failed rows again. Rows above it are
     * left for the next poll, except the latest version that replaces a superseded snapshot: that one is
     * sent at once (see [publish]).
     *
     * Only the ids of the last batch are kept, to see that a row handled once is not due again: memory
     * does not grow with the backlog.
     */
    fun publishDue(now: Instant) {
        val maxIdAtPollStart = deliveries.lastId()
        var previous: Set<Long> = emptySet()
        while (true) {
            val batch = deliveries.due(now, maxIdAtPollStart, batchSize)
            if (batch.isEmpty()) return
            check(batch.none { it.id in previous }) { "Rows ${batch.map { it.id }} stayed due once published" }
            batch.forEach { publish(it, now, maxIdAtPollStart) }
            previous = batch.mapTo(HashSet()) { it.id }
        }
    }

    /**
     * A snapshot with a higher version of its key is superseded and not sent, whenever that version was
     * committed: the channel must not get a remainder that is already stale. The latest version is sent in
     * its place; if it was committed after the poll started it is beyond the batches, so it is sent now
     * rather than a poll later. A key that keeps changing thus still gets a snapshot in every poll.
     */
    private fun publish(
        delivery: OutboxDelivery,
        now: Instant,
        maxIdAtPollStart: Long,
    ) {
        if (delivery is SnapshotDelivery && deliveries.supersedeIfOutdated(delivery.id)) {
            // A latest version within the poll's range is reached by a later batch of this poll.
            deliveries.latestIfDue(delivery.id, now)?.takeIf { it.id > maxIdAtPollStart }?.let { deliver(it, now) }
        } else {
            deliver(delivery, now)
        }
    }

    private fun deliver(
        delivery: OutboxDelivery,
        now: Instant,
    ) {
        try {
            send(delivery)
        } catch (
            // A port may fail with any exception, and each one means the row was not taken. An Error is
            // not caught: it stands for the process going down, which records nothing.
            @Suppress("TooGenericExceptionCaught") failure: Exception,
        ) {
            val failures = delivery.attemptCount + 1
            val delay = retryPolicy.retryDelay(failures)
            if (retryPolicy.shouldAlertOnFailure(failures)) {
                log.error(
                    "Delivery {} reached the alert threshold of {} failures, still retrying every {}: " +
                        "hand it over to reconciliation or manual reprocessing ({})",
                    delivery.id,
                    failures,
                    delay,
                    delivery,
                    failure,
                )
            } else {
                log.warn("Delivery {} failed {} times, retrying in {}", delivery.id, failures, delay, failure)
            }
            deliveries.markFailed(delivery.id, failures, now, delay)
            return
        }
        // Recorded only after the port returned (rule 9), and outside the try: an exception while recording
        // is not the channel refusing the row, so it is not counted as a failure. If the success record was
        // not committed, a later poll may send the row again, a duplicate that rule 9 allows.
        deliveries.markDelivered(delivery.id)
    }

    private fun send(delivery: OutboxDelivery) {
        when (delivery) {
            is SnapshotDelivery -> {
                channels.send(delivery.snapshot)
            }

            is UnreadableDelivery -> {
                error("Delivery ${delivery.id} cannot be read: ${delivery.reason}")
            }

            is AlertDelivery -> {
                operators.send(
                    delivery.toAlert(candidates.candidates(delivery.roomTypeCode, delivery.checkIn, delivery.checkOut)),
                )
            }
        }
    }

    private companion object {
        private val log = LoggerFactory.getLogger(OutboxPublisher::class.java)
    }
}
