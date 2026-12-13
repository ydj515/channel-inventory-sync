package com.channelsync.reservation.infrastructure.demo

import com.channelsync.reservation.application.demo.DEMO_ENABLED_PROPERTY
import com.channelsync.reservation.application.demo.port.out.ChannelFaultPort
import com.channelsync.reservation.application.outbox.port.out.ChannelInventoryPort
import com.channelsync.reservation.domain.outbox.model.InventorySnapshot
import com.channelsync.reservation.infrastructure.channel.LoggingChannelInventoryAdapter
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Component
import java.util.concurrent.ConcurrentHashMap

/** Thrown for a snapshot to a channel whose fault switch is on. */
class ChannelFaultException(
    channelCode: String,
) : RuntimeException("Channel $channelCode refused the snapshot: its demo fault switch is on")

/**
 * The channels as the scenario console runs them: the logging adapter, with a fault switch per channel.
 *
 * A snapshot to a failing channel throws, which the publisher records as a failed delivery and retries
 * with backoff (rule 9). Once the switch is off, the next retry delivers the latest version.
 */
@Component
@Primary
@ConditionalOnProperty(name = [DEMO_ENABLED_PROPERTY], havingValue = "true")
class FaultInjectingChannelAdapter(
    private val delegate: LoggingChannelInventoryAdapter,
) : ChannelInventoryPort,
    ChannelFaultPort {
    private val failing = ConcurrentHashMap.newKeySet<String>()

    override fun send(snapshot: InventorySnapshot) {
        if (snapshot.channelCode in failing) throw ChannelFaultException(snapshot.channelCode)
        delegate.send(snapshot)
    }

    override fun setFailing(
        channelCode: String,
        failing: Boolean,
    ) {
        if (failing) this.failing.add(channelCode) else this.failing.remove(channelCode)
    }

    override fun failingChannels(): Set<String> = failing.toSet()
}
