package com.channelsync.reservation.domain.reservation.exception

/** The channel code of a request is not registered. */
class UnknownChannelException(
    val channelCode: String,
) : RuntimeException("Channel $channelCode is not registered")
