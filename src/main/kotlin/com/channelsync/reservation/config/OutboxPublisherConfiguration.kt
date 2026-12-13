package com.channelsync.reservation.config

import com.channelsync.reservation.application.outbox.port.out.ChannelInventoryPort
import com.channelsync.reservation.application.outbox.port.out.OpsAlertPort
import com.channelsync.reservation.application.outbox.port.out.OutboxDeliveryPort
import com.channelsync.reservation.application.outbox.service.OutboxPublisher
import com.channelsync.reservation.application.reservation.port.out.ReassignmentCandidatePort
import com.channelsync.reservation.domain.outbox.model.DeliveryRetryPolicy
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock

@Configuration(proxyBeanMethods = false)
class OutboxPublisherConfiguration {
    @Bean
    fun outboxPublisher(
        deliveries: OutboxDeliveryPort,
        channels: ChannelInventoryPort,
        operators: OpsAlertPort,
        candidates: ReassignmentCandidatePort,
        properties: ReservationProperties,
    ): OutboxPublisher {
        val publisher = properties.outbox.publisher
        return OutboxPublisher(
            deliveries = deliveries,
            channels = channels,
            operators = operators,
            candidates = candidates,
            retryPolicy =
                DeliveryRetryPolicy(
                    backoff = publisher.retryBackoff,
                    maxBackoff = publisher.maxRetryBackoff,
                    maxAttempts = publisher.maxAttempts,
                    exhaustedInterval = publisher.exhaustedRetryInterval,
                ),
            batchSize = publisher.batchSize,
        )
    }
}

/**
 * Polls the outbox every `reservation.outbox.publisher.poll-interval` after the previous poll ended.
 * Off when `reservation.outbox.publisher.enabled` is false, as in the tests, which poll by hand.
 *
 * A poll that fails is logged by the scheduler and the next one runs on time: every row it did not
 * finish is still due.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = ["reservation.outbox.publisher.enabled"], havingValue = "true", matchIfMissing = true)
class OutboxPollingScheduler(
    private val publisher: OutboxPublisher,
    private val clock: Clock,
) {
    @Scheduled(fixedDelayString = "\${reservation.outbox.publisher.poll-interval}")
    fun poll() {
        publisher.publishDue(clock.instant())
    }
}
