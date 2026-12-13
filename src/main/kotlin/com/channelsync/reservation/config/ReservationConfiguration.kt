package com.channelsync.reservation.config

import com.channelsync.reservation.application.reservation.service.DeadlockRetry
import com.channelsync.reservation.domain.reservation.model.StayLimits
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration

/** `reservation.*` settings. */
@ConfigurationProperties("reservation")
data class ReservationProperties(
    /** Longest stay one request may ask for (docs/api-contract.md, `STAY_TOO_LONG`). */
    val maxNights: Int = 30,
    val deadlockRetry: DeadlockRetryProperties = DeadlockRetryProperties(),
    val outbox: OutboxProperties = OutboxProperties(),
)

/** `reservation.outbox.*`. */
data class OutboxProperties(
    val publisher: OutboxPublisherProperties = OutboxPublisherProperties(),
)

private const val EXHAUSTED_RETRY_MINUTES = 10L

/** `reservation.outbox.publisher.*`: the polling publisher of rule 9. */
data class OutboxPublisherProperties(
    /** Whether the polling scheduler runs. Tests turn it off and poll by hand. */
    val enabled: Boolean = true,
    /** Pause between the end of one poll and the start of the next; 07 L2 measures against it. */
    val pollInterval: Duration = Duration.ofSeconds(1),
    /** Rows read per query. One poll reads batches until no row is due. */
    val batchSize: Int = 100,
    /** Wait before the first retry of a failed row, doubled per failure up to [maxRetryBackoff]. */
    val retryBackoff: Duration = Duration.ofSeconds(1),
    val maxRetryBackoff: Duration = Duration.ofMinutes(1),
    /**
     * Failures after which a row raises one alert and is retried only every [exhaustedRetryInterval]: the
     * alert threshold of the retry policy, not a limit that gives the row up.
     */
    val maxAttempts: Int = 10,
    val exhaustedRetryInterval: Duration = Duration.ofMinutes(EXHAUSTED_RETRY_MINUTES),
)

/**
 * `reservation.deadlock-retry.*`: the retry of rule 3, a safety net for deadlocks that the lock order
 * should already prevent.
 */
data class DeadlockRetryProperties(
    /** Attempts per request, the first one included. */
    val maxAttempts: Int = 3,
)

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ReservationProperties::class)
class ReservationConfiguration {
    /** Receipt times are instants; the system clock in UTC is enough. */
    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun stayLimits(properties: ReservationProperties): StayLimits = StayLimits(properties.maxNights)

    @Bean
    fun deadlockRetry(properties: ReservationProperties): DeadlockRetry {
        val retry = properties.deadlockRetry
        return DeadlockRetry(retry.maxAttempts)
    }
}
