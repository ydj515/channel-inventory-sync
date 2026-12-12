package com.channelsync.reservation.infrastructure.persistence.reservation

import com.channelsync.reservation.application.reservation.port.out.ReferenceDataPort
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
class ReferenceDataJdbcAdapter(
    private val jdbcClient: JdbcClient,
) : ReferenceDataPort {
    override fun channelExists(channelCode: String): Boolean =
        jdbcClient
            .sql("SELECT EXISTS (SELECT 1 FROM channel WHERE code = :code)")
            .param("code", channelCode)
            .query(Boolean::class.java)
            .single()

    override fun roomTypeId(roomTypeCode: String): Long? =
        jdbcClient
            .sql("SELECT id FROM room_type WHERE code = :code")
            .param("code", roomTypeCode)
            .query(Long::class.java)
            .optional()
            .orElse(null)
}
