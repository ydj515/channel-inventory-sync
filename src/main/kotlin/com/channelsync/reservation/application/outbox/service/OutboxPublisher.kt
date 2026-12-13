package com.channelsync.reservation.application.outbox.service

import org.springframework.stereotype.Service
import java.time.Instant

private const val NOT_IMPLEMENTED = "The outbox publisher is not implemented yet"

/**
 * Delivers the outbox to the channels and the operators (rule 9).
 *
 * A scheduler calls [publishDue] once per poll; tests call it directly to decide when a poll happens.
 */
@Service
class OutboxPublisher {
    /**
     * One poll: publishes every delivery row that is due at [now], in id order. A row is due when it is
     * `PENDING`, or `FAILED` with `next_retry_at` at or before [now].
     */
    fun publishDue(now: Instant): Unit = throw UnsupportedOperationException("$NOT_IMPLEMENTED (poll at $now)")
}
