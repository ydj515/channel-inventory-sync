package com.channelsync.reservation.domain.outbox.model

import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals

private const val ALERT_THRESHOLD = 10

/** When a failed delivery raises its alert and how long it waits, without the database (rule 9). */
class DeliveryRetryPolicyTest {
    private val policy =
        DeliveryRetryPolicy(
            backoff = Duration.ofSeconds(1),
            maxBackoff = Duration.ofMinutes(1),
            alertThreshold = ALERT_THRESHOLD,
            exhaustedInterval = Duration.ofMinutes(10),
        )

    @Test
    fun `동기화 무유실 (4) 최신 버전이 FAILED가 된 뒤 어댑터 복구 (알림은 임계에 닿은 실패에서 한 번만)`() {
        val alerted = (1..ALERT_THRESHOLD * 3).filter { policy.shouldAlertOnFailure(it) }

        assertEquals(listOf(ALERT_THRESHOLD), alerted)
    }

    @Test
    fun `동기화 무유실 (4) 최신 버전이 FAILED가 된 뒤 어댑터 복구 (임계부터는 긴 간격으로 계속 재시도)`() {
        assertEquals(Duration.ofSeconds(1), policy.retryDelay(1))
        assertEquals(Duration.ofSeconds(2), policy.retryDelay(2))
        assertEquals(Duration.ofMinutes(1), policy.retryDelay(ALERT_THRESHOLD - 1))
        assertEquals(Duration.ofMinutes(10), policy.retryDelay(ALERT_THRESHOLD))
        assertEquals(Duration.ofMinutes(10), policy.retryDelay(ALERT_THRESHOLD * 3))
    }
}
