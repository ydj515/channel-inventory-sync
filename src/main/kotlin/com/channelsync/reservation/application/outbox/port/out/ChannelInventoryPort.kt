package com.channelsync.reservation.application.outbox.port.out

import com.channelsync.reservation.domain.outbox.model.InventorySnapshot

/** Sends inventory snapshots to the channels (docs/api-contract.md, "채널 재고 스냅샷"). */
interface ChannelInventoryPort {
    /**
     * Sends [snapshot] to its channel. Returning means the channel took it; an exception means it did
     * not, and the snapshot is sent again later.
     */
    fun send(snapshot: InventorySnapshot)
}
