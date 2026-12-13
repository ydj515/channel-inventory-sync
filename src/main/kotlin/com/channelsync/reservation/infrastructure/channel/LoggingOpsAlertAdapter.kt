package com.channelsync.reservation.infrastructure.channel

import com.channelsync.reservation.application.outbox.port.out.OpsAlertPort
import com.channelsync.reservation.domain.outbox.model.OverbookingAlert
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/** Stands in for the operators' notification channel, which is out of scope: logs each alert. */
@Component
class LoggingOpsAlertAdapter : OpsAlertPort {
    override fun send(alert: OverbookingAlert) {
        log.warn("Overbooking alert: {}", alert)
    }

    private companion object {
        private val log = LoggerFactory.getLogger(LoggingOpsAlertAdapter::class.java)
    }
}
