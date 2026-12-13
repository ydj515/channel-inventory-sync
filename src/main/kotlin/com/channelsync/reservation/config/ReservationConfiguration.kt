package com.channelsync.reservation.config

import com.channelsync.reservation.application.reservation.service.DeadlockRetry
import com.channelsync.reservation.domain.reservation.model.StayLimits
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/** `reservation.*` settings. */
@ConfigurationProperties("reservation")
data class ReservationProperties(
    /** Longest stay one request may ask for (docs/api-contract.md, `STAY_TOO_LONG`). */
    val maxNights: Int = 30,
    val deadlockRetry: DeadlockRetryProperties = DeadlockRetryProperties(),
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
