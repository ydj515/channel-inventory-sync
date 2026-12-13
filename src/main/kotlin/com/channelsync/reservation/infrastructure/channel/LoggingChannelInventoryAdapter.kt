package com.channelsync.reservation.infrastructure.channel

import com.channelsync.reservation.application.outbox.port.out.ChannelInventoryPort
import com.channelsync.reservation.domain.outbox.model.InventorySnapshot
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/** Stands in for the channel APIs, which are out of scope: logs each snapshot and always succeeds. */
@Component
class LoggingChannelInventoryAdapter : ChannelInventoryPort {
    override fun send(snapshot: InventorySnapshot) {
        log.info("Inventory snapshot to {}: {}", snapshot.channelCode, snapshot)
    }

    private companion object {
        private val log = LoggerFactory.getLogger(LoggingChannelInventoryAdapter::class.java)
    }
}
