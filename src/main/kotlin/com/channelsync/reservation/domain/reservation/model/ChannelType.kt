package com.channelsync.reservation.domain.reservation.model

/** How a channel sells: it asks before selling, or it reports a sale that already happened. */
enum class ChannelType {
    /** Asks for a room before it sells; a create without a room is refused. */
    PRE_RESERVE,

    /** Reports a sale it already made; the reservation is always received (task 04). */
    NOTIFY,
}
