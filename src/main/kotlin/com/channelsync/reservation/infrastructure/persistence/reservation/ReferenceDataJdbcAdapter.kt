package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.reservation.port.out.ReferenceDataPort
import com.channelsync.reservation.domain.reservation.model.ChannelType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
class ReferenceDataJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : ReferenceDataPort {
    override fun channelType(channelCode: String): ChannelType? =
        jdbcClient
            .sql("SELECT channel_type FROM channel WHERE code = :code")
            .param("code", channelCode)
            .query { rs, _ -> ChannelType.valueOf(rs.getString("channel_type")) }
            .optional()
            .orElse(null)

    override fun roomTypeId(roomTypeCode: String): Long? =
        jdbcClient
            .sql("SELECT id FROM room_type WHERE code = :code")
            .param("code", roomTypeCode)
            .query(Long::class.java)
            .optional()
            .orElse(null)
}
