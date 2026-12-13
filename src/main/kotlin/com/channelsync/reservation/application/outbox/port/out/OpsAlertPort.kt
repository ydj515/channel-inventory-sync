package com.channelsync.reservation.application.outbox.port.out

import com.channelsync.reservation.domain.outbox.model.OverbookingAlert

/** Sends ops alerts to the operators (docs/api-contract.md, "오버부킹 알림"). */
interface OpsAlertPort {
    /**
     * Sends [alert]. Returning means it was taken; an exception means it was not, and the alert is sent
     * again later.
     */
    fun send(alert: OverbookingAlert)
}
